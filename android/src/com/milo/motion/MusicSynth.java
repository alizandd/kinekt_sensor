package com.milo.motion;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.util.Log;

import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * A small real-time synthesizer for Milo Melody: one streaming AudioTrack fed by its own thread.
 * It keeps the song's clock (from the track's playback position, so the falling notes line up
 * with what is heard) and plays the band on the beat by itself, sample-block accurate:
 * count-in ticks, then bass / chords / drums depending on {@link #layer}. Melody notes are
 * played on demand ({@link #note}) when the player hits them. All sounds are made here in code.
 * The thread stops by itself when the game stops calling {@link #ping} (screen left).
 */
public final class MusicSynth implements Runnable {
    public static final int LEAD = 0, BASS = 1, PAD = 2, KICK = 3, SNARE = 4, HAT = 5, TICK = 6, THUD = 7;
    private static final int RATE = 22050, BLOCK = 256, MAXV = 24;

    private final ConcurrentLinkedQueue<double[]> queue = new ConcurrentLinkedQueue<>();
    // voices (only touched by the audio thread)
    private final int[] vType = new int[MAXV];
    private final double[] vPh = new double[MAXV], vHz = new double[MAXV], vGain = new double[MAXV], vLp = new double[MAXV];
    private final long[] vAge = new long[MAXV], vDur = new long[MAXV];
    private final boolean[] vOn = new boolean[MAXV];
    private long noise = 0x9E3779B97F4A7C15L;

    public volatile int layer = 0;
    private volatile Melody.Song song = null, pending = null;
    private volatile boolean stopSong = false;
    private volatile long songFrame = -1;          // written-frame index where the song (count-in) starts
    private volatile long pingNs = 0;
    private volatile AudioTrack track;
    private Thread thread;
    private long written = 0;
    private int halfBeat = 0;                       // next half-beat to schedule (count-in is negative)

    /** Keep the audio running (call every frame while the game is on screen). */
    public synchronized void ping() {
        pingNs = System.nanoTime();
        if (thread == null || !thread.isAlive()) {
            thread = new Thread(this, "MiloMusic");
            thread.setPriority(Thread.MAX_PRIORITY);
            thread.start();
        }
    }

    public void startSong(Melody.Song s) { pending = s; }

    public void stopSong() { stopSong = true; }

    /** Seconds since the song's start as heard now (count-in included); NaN before it starts. */
    public double songTime() {
        AudioTrack t = track;
        long f = songFrame;
        if (t == null || f < 0) return Double.NaN;
        try {
            long head = t.getPlaybackHeadPosition() & 0xFFFFFFFFL;
            return (head - f) / (double) RATE;
        } catch (Exception e) {
            return Double.NaN;
        }
    }

    /** Plays a sound now: type, MIDI note (ignored by drums), seconds, loudness 0..1. */
    public void note(int type, int midi, double seconds, double gain) {
        queue.add(new double[]{type, midi, seconds, gain, 0});
    }

    @Override public void run() {
        AudioTrack t;
        try {
            int min = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
            t = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                    .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(Math.max(min, BLOCK * 2 * 6)).build();
            t.play();
        } catch (Exception e) {
            Log.w("MiloBle", "music off: " + e.getMessage());
            return;
        }
        written = 0;
        song = null;
        songFrame = -1;
        for (int i = 0; i < MAXV; i++) vOn[i] = false;
        track = t;
        short[] out = new short[BLOCK];
        try {
            while (System.nanoTime() - pingNs < 700_000_000L) {
                render(out);
                if (t.write(out, 0, BLOCK) < 0) break;
                written += BLOCK;
            }
        } finally {
            track = null;
            songFrame = -1;
            song = null;
            try { t.stop(); } catch (Exception ignored) { }
            t.release();
        }
    }

    // ---------------- audio thread ----------------
    private void render(short[] out) {
        if (stopSong) { stopSong = false; song = null; songFrame = -1; }
        Melody.Song p = pending;
        if (p != null) {
            pending = null;
            song = p;
            songFrame = written;
            halfBeat = -8;
        }
        double[] q;
        while ((q = queue.poll()) != null) start((int) q[0], (int) q[1], q[2], q[3], 0);
        Melody.Song s = song;
        if (s != null) schedule(s);

        for (int i = 0; i < BLOCK; i++) {
            double mix = 0;
            for (int v = 0; v < MAXV; v++) if (vOn[v]) mix += voice(v);
            out[i] = (short) (Math.tanh(mix * 0.55) * 30000);
        }
    }

    /** Starts the band's sounds that fall inside the next block (delay = offset into the block). */
    private void schedule(Melody.Song s) {
        double hb = s.beatS() / 2;
        while (true) {
            long f = songFrame + Math.round((Melody.LEAD_S + halfBeat * hb) * RATE);
            if (f >= written + BLOCK) return;
            int delay = (int) Math.max(0, f - written);
            int h = halfBeat++;
            boolean onBeat = (h & 1) == 0;
            int b = Math.floorDiv(h, 2);
            if (h < 0) {                                              // count-in: 4 ticks
                if (onBeat) start(TICK, b == -4 ? 96 : 84, 0.08, 0.5, delay);
                continue;
            }
            if (b >= s.lengthBeats) {                                 // song over: one last chord
                if (h == (int) (s.lengthBeats * 2) && layer >= 1) start(KICK, 0, 0.4, 0.6, delay);
                if (b > s.lengthBeats + 2) { song = null; return; }
                continue;
            }
            int ci = Math.min(s.chordRoot.length - 1, b / 2);
            int root = s.chordRoot[ci];
            boolean chordStart = onBeat && b % 2 == 0;
            double twoBeats = s.beatS() * 2;
            if (onBeat) start(HAT, 0, 0.05, layer >= 3 ? 0 : 0.18, delay);    // soft pulse to keep time
            if (layer >= 1 && onBeat) {
                if (chordStart) start(BASS, root - 12, twoBeats * 0.48, 0.75, delay);
                else start(BASS, root - 5, s.beatS() * 0.9, 0.55, delay);     // the fifth below
            }
            if (layer >= 2 && chordStart) {
                int third = s.chordMinor[ci] ? 3 : 4;
                start(PAD, root + 12, twoBeats * 0.95, 0.30, delay);
                start(PAD, root + 12 + third, twoBeats * 0.95, 0.26, delay);
                start(PAD, root + 19, twoBeats * 0.95, 0.26, delay);
            }
            if (layer >= 3) {
                if (onBeat && b % 2 == 0) start(KICK, 0, 0.35, 0.9, delay);
                if (onBeat && b % 2 == 1) start(SNARE, 0, 0.2, 0.55, delay);
                start(HAT, 0, 0.05, onBeat ? 0.3 : 0.2, delay);
            }
        }
    }

    private void start(int type, int midi, double seconds, double gain, int delay) {
        int slot = -1;
        long oldest = Long.MIN_VALUE;
        for (int v = 0; v < MAXV; v++) {
            if (!vOn[v]) { slot = v; break; }
            if (vAge[v] > oldest) { oldest = vAge[v]; slot = v; }    // steal the oldest
        }
        if (gain <= 0) return;
        vOn[slot] = true;
        vType[slot] = type;
        vHz[slot] = Notes.hz(midi);
        vPh[slot] = 0;
        vLp[slot] = 0;
        vGain[slot] = gain;
        vAge[slot] = -delay;
        vDur[slot] = (long) (seconds * RATE);
    }

    private double rnd() {
        noise ^= noise << 13;
        noise ^= noise >>> 7;
        noise ^= noise << 17;
        return (noise >>> 11) * (2.0 / (1L << 53)) - 1;
    }

    /** One sample of voice v. */
    private double voice(int v) {
        long age = vAge[v]++;
        if (age < 0) return 0;
        double t = (double) age / RATE;
        long dur = vDur[v];
        double y;
        switch (vType[v]) {
            case LEAD: {                                    // soft mallet: bright start, round tail
                if (age > dur + RATE / 5) { vOn[v] = false; return 0; }
                vPh[v] += 2 * Math.PI * vHz[v] / RATE;
                double ph = vPh[v];
                double env = Math.min(1, t * 250) * Math.exp(-t * 2.2) * release(age, dur, RATE / 5);
                y = (Math.sin(ph) + 0.3 * Math.sin(2 * ph) * Math.exp(-t * 6) + 0.15 * Math.sin(4 * ph) * Math.exp(-t * 25)) * env;
                break;
            }
            case BASS: {
                if (age > dur + RATE / 20) { vOn[v] = false; return 0; }
                vPh[v] += 2 * Math.PI * vHz[v] / RATE;
                double ph = vPh[v];
                double env = Math.min(1, t * 120) * Math.exp(-t * 1.8) * release(age, dur, RATE / 20);
                y = (Math.sin(ph) + 0.45 * Math.sin(2 * ph)) * env;
                break;
            }
            case PAD: {                                     // warm, slow-in chord tone
                if (age > dur + RATE / 6) { vOn[v] = false; return 0; }
                vPh[v] += 2 * Math.PI * vHz[v] / RATE;
                double ph = vPh[v];
                double env = Math.min(1, t * 10) * release(age, dur, RATE / 6);
                y = (Math.sin(ph) + 0.2 * Math.sin(2 * ph + 0.003 * age)) * env * 0.6;
                break;
            }
            case KICK: {
                if (t > 0.35) { vOn[v] = false; return 0; }
                vPh[v] += 2 * Math.PI * (45 + 120 * Math.exp(-t * 30)) / RATE;
                y = Math.sin(vPh[v]) * Math.exp(-t * 9) * 1.4;
                break;
            }
            case SNARE: {
                if (t > 0.22) { vOn[v] = false; return 0; }
                vPh[v] += 2 * Math.PI * 185 / RATE;
                y = rnd() * Math.exp(-t * 20) * 0.7 + Math.sin(vPh[v]) * Math.exp(-t * 30) * 0.5;
                break;
            }
            case HAT: {
                if (t > 0.06) { vOn[v] = false; return 0; }
                double x = rnd();
                vLp[v] += 0.45 * (x - vLp[v]);
                y = (x - vLp[v]) * Math.exp(-t * 70) * 0.8;
                break;
            }
            case TICK: {
                if (t > 0.08) { vOn[v] = false; return 0; }
                vPh[v] += 2 * Math.PI * vHz[v] / RATE * 4;
                y = Math.sin(vPh[v]) * Math.exp(-t * 60);
                break;
            }
            default: {                                      // THUD: a soft dull bump for a miss
                if (t > 0.25) { vOn[v] = false; return 0; }
                vPh[v] += 2 * Math.PI * (90 + 60 * Math.exp(-t * 20)) / RATE;
                y = Math.sin(vPh[v]) * Math.exp(-t * 14);
                break;
            }
        }
        return y * vGain[v];
    }

    /** Fade-out over `rel` samples after `dur`. */
    private static double release(long age, long dur, long rel) {
        return age <= dur ? 1 : Math.max(0, 1 - (double) (age - dur) / rel);
    }
}
