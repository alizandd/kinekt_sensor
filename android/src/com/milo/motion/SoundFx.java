package com.milo.motion;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.util.Log;

import java.util.Random;

/**
 * Game sound effects synthesized in code (no recorded or third-party audio): each one is
 * rendered once into PCM and played from a small pool of static AudioTracks, so quick
 * repeats (several cuts in one swing) can overlap.
 */
public final class SoundFx {
    public static final int SWOOSH = 0, SLICE = 1, BOMB = 2, COMBO = 3, LOSE = 4, START = 5;
    private static final int RATE = 22050, VOICES = 3;
    private final short[][] pcm = new short[6][];
    private final AudioTrack[][] pool = new AudioTrack[6][VOICES];
    private final int[] next = new int[6];
    private boolean ready = false;

    public SoundFx() {
        Random r = new Random(7);
        pcm[SWOOSH] = swoosh(r);
        pcm[SLICE] = slice(r);
        pcm[BOMB] = boom(r);
        pcm[COMBO] = arpeggio(new double[]{660, 880, 1175}, 0.09);
        pcm[LOSE] = arpeggio(new double[]{440, 330, 220}, 0.12);
        pcm[START] = arpeggio(new double[]{523, 659, 784, 1047}, 0.07);
        try {
            for (int k = 0; k < pcm.length; k++) {
                for (int v = 0; v < VOICES; v++) pool[k][v] = track(pcm[k]);
            }
            ready = true;
        } catch (Exception e) {
            Log.w("MiloBle", "sound effects off: " + e.getMessage());
        }
    }

    /** Plays a sound; returns at once. Silently does nothing if audio failed to start. */
    public void play(int k) {
        if (!ready) return;
        AudioTrack t = pool[k][next[k]];
        next[k] = (next[k] + 1) % VOICES;
        try {
            if (t.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) t.stop();
            t.reloadStaticData();
            t.play();
        } catch (Exception ignored) { }
    }

    public void release() {
        ready = false;
        for (AudioTrack[] ts : pool) for (AudioTrack t : ts) if (t != null) t.release();
    }

    private static AudioTrack track(short[] s) {
        AudioTrack t = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(s.length * 2).build();
        t.write(s, 0, s.length);
        return t;
    }

    private static short clip(double v) { return (short) Math.max(-32767, Math.min(32767, v * 32767)); }

    /** Air whoosh: noise through a resonant band-pass sweeping up, fast attack, soft tail. */
    private static short[] swoosh(Random r) {
        int n = (int) (RATE * 0.22);
        short[] o = new short[n];
        double low = 0, band = 0;
        for (int i = 0; i < n; i++) {
            double t = (double) i / n;
            double f = 2 * Math.sin(Math.PI * (400 + 2600 * t) / RATE);   // state-variable filter
            double x = r.nextDouble() * 2 - 1;
            low += f * band;
            double high = x - low - 0.6 * band;
            band += f * high;
            double env = Math.min(1, t * 12) * Math.pow(1 - t, 1.6);
            o[i] = clip(band * env * 0.5);
        }
        return o;
    }

    /** Juicy cut: a bright noise tick, then a short wet squish falling in pitch. */
    private static short[] slice(Random r) {
        int n = (int) (RATE * 0.18);
        short[] o = new short[n];
        double ph = 0;
        for (int i = 0; i < n; i++) {
            double t = (double) i / RATE;
            double tick = (r.nextDouble() * 2 - 1) * Math.exp(-t * 90);
            ph += 2 * Math.PI * (900 * Math.exp(-t * 14) + 120) / RATE;
            double squish = Math.sin(ph) * Math.exp(-t * 22) * (0.6 + 0.4 * (r.nextDouble() * 2 - 1));
            o[i] = clip((0.55 * tick + 0.5 * squish) * 0.8);
        }
        return o;
    }

    /** Boom: a low sine drop plus rumbling low-passed noise. */
    private static short[] boom(Random r) {
        int n = (int) (RATE * 0.7);
        short[] o = new short[n];
        double ph = 0, lp = 0;
        for (int i = 0; i < n; i++) {
            double t = (double) i / RATE;
            ph += 2 * Math.PI * (40 + 90 * Math.exp(-t * 8)) / RATE;
            lp += 0.06 * ((r.nextDouble() * 2 - 1) - lp);
            double env = Math.exp(-t * 4.5);
            o[i] = clip((0.7 * Math.sin(ph) + 2.2 * lp) * env * 0.9);
        }
        return o;
    }

    /** Short bell-like notes one after another (soft attack, quick decay, a little 2nd harmonic). */
    private static short[] arpeggio(double[] hz, double each) {
        int per = (int) (RATE * each), n = per * hz.length + (int) (RATE * 0.15);
        short[] o = new short[n];
        for (int k = 0; k < hz.length; k++) {
            for (int i = 0; i < n - k * per; i++) {
                double t = (double) i / RATE;
                double env = Math.min(1, t * 200) * Math.exp(-t * 9);
                double w = 2 * Math.PI * hz[k] * t;
                double v = (Math.sin(w) + 0.25 * Math.sin(2 * w)) * env * 0.28;
                int j = k * per + i;
                o[j] = clip(o[j] / 32767.0 + v);
            }
        }
        return o;
    }
}
