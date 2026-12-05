package com.milo.motion;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.util.Log;

import java.util.Random;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Game sound effects synthesized in code (no recorded or third-party audio). Each one is rendered
 * once into PCM; one shared mixer thread plays them all through a SINGLE streaming AudioTrack, so
 * any number of overlapping sounds cost one audio track. (The old pool of static tracks per voice
 * failed on the TV with "Cannot create AudioTrack": Android limits the tracks per app.)
 * The thread stops after a few idle seconds and starts again on the next sound.
 */
public final class SoundFx implements Runnable {
    public static final int SWOOSH = 0, SLICE = 1, BOMB = 2, COMBO = 3, LOSE = 4, START = 5, DING = 6,
            MEOW = 7, SAD = 8, GROW = 9, WARN = 10, JUMP = 11, LAND = 12, CAW = 13, HIT = 14, BELL = 15, CHEER = 16;
    private static final int RATE = 22050, BLOCK = 256, MAXV = 12;
    private static final short[][] PCM = new short[17][];
    private static SoundFx shared;

    private final ConcurrentLinkedQueue<float[]> queue = new ConcurrentLinkedQueue<>();
    private final short[][] vPcm = new short[MAXV][];
    private final int[] vPos = new int[MAXV];
    private final float[] vGain = new float[MAXV];
    private Thread thread;
    private volatile long lastPlayNs = 0;
    private volatile boolean failed = false;

    /** The app-wide instance (all games share one audio track). */
    public static synchronized SoundFx shared() {
        if (shared == null) shared = new SoundFx();
        return shared;
    }

    private SoundFx() {
        Random r = new Random(7);
        PCM[SWOOSH] = swoosh(r);
        PCM[SLICE] = slice(r);
        PCM[BOMB] = boom(r);
        PCM[COMBO] = arpeggio(new double[]{660, 880, 1175}, 0.09);
        PCM[LOSE] = arpeggio(new double[]{440, 330, 220}, 0.12);
        PCM[START] = arpeggio(new double[]{523, 659, 784, 1047}, 0.07);
        PCM[DING] = arpeggio(new double[]{1047, 1568}, 0.06);
        PCM[MEOW] = meow(new double[]{520, 780, 700, 470}, 0.42, 1.0);
        PCM[SAD] = meow(new double[]{620, 560, 420, 300}, 0.55, 0.9);
        PCM[GROW] = glide(330, 990, 0.22);
        PCM[WARN] = beeps(1250, 2, 0.07, 0.07);
        PCM[JUMP] = glide(260, 620, 0.16);
        PCM[LAND] = thud(r, 0.12);
        PCM[CAW] = caw(r);
        PCM[HIT] = hit(r);
        PCM[BELL] = bell();
        PCM[CHEER] = cheer(r);
    }

    /** Plays a sound; returns at once. */
    public void play(int k) { play(k, 1f); }

    public synchronized void play(int k, float gain) {
        if (failed || k < 0 || k >= PCM.length) return;
        queue.add(new float[]{k, gain});
        lastPlayNs = System.nanoTime();
        if (thread == null || !thread.isAlive()) {
            thread = new Thread(this, "MiloSfx");
            thread.setPriority(Thread.MAX_PRIORITY);
            thread.start();
        }
    }

    /** Kept for callers; the shared mixer stops by itself when idle. */
    public void release() { }

    @Override public void run() {
        AudioTrack t;
        try {
            int min = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
            t = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                    .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(Math.max(min, BLOCK * 2 * 4)).build();
            t.play();
        } catch (Exception e) {
            failed = true;
            Log.w("MiloBle", "sound effects off: " + e.getMessage());
            return;
        }
        Log.i("MiloBle", "sound effects on");
        short[] out = new short[BLOCK];
        try {
            while (System.nanoTime() - lastPlayNs < 4_000_000_000L) {
                float[] q;
                while ((q = queue.poll()) != null) {
                    int slot = 0;
                    for (int v = 0; v < MAXV; v++) {
                        if (vPcm[v] == null) { slot = v; break; }
                        if (vPos[v] > vPos[slot]) slot = v;          // all busy: replace the oldest
                    }
                    vPcm[slot] = PCM[(int) q[0]];
                    vPos[slot] = 0;
                    vGain[slot] = q[1];
                }
                for (int i = 0; i < BLOCK; i++) {
                    double mix = 0;
                    for (int v = 0; v < MAXV; v++) {
                        short[] s = vPcm[v];
                        if (s == null) continue;
                        mix += s[vPos[v]] / 32767.0 * vGain[v];
                        if (++vPos[v] >= s.length) vPcm[v] = null;
                    }
                    out[i] = (short) (Math.tanh(mix * 1.1) * 30000);
                }
                if (t.write(out, 0, BLOCK) < 0) break;
            }
        } finally {
            for (int v = 0; v < MAXV; v++) vPcm[v] = null;
            try { t.stop(); } catch (Exception ignored) { }
            t.release();
        }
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

    /** Cartoon meow: a buzzy voice gliding through the pitches, with a moving "m-e-ow" formant and vibrato. */
    private static short[] meow(double[] hz, double dur, double gain) {
        int n = (int) (RATE * dur);
        short[] o = new short[n];
        double ph = 0, lp = 0, bp = 0;
        for (int i = 0; i < n; i++) {
            double t = (double) i / n;
            double seg = t * (hz.length - 1);
            int k = Math.min(hz.length - 2, (int) seg);
            double u = seg - k;
            u = u * u * (3 - 2 * u);
            double f = (hz[k] + (hz[k + 1] - hz[k]) * u) * (1 + 0.025 * Math.sin(2 * Math.PI * 6 * i / RATE));
            ph += 2 * Math.PI * f / RATE;
            double x = 0;
            for (int h = 1; h <= 6; h++) x += Math.sin(ph * h) / h;
            double fc = 900 + 1500 * Math.sin(Math.PI * Math.min(1, t * 1.3));
            double g = 2 * Math.sin(Math.PI * fc / RATE);
            lp += g * bp;
            double hp = x - lp - 0.35 * bp;
            bp += g * hp;
            double env = Math.min(1, t * 14) * Math.pow(1 - t, 0.8);
            o[i] = clip((0.55 * bp + 0.15 * x) * env * 0.5 * gain);
        }
        return o;
    }

    /** Rising "bloop" (Milo grows). */
    private static short[] glide(double f0, double f1, double dur) {
        int n = (int) (RATE * dur);
        short[] o = new short[n];
        double ph = 0;
        for (int i = 0; i < n; i++) {
            double t = (double) i / n;
            ph += 2 * Math.PI * (f0 * Math.pow(f1 / f0, t)) / RATE;
            double env = Math.min(1, t * 30) * (1 - t);
            o[i] = clip((Math.sin(ph) + 0.3 * Math.sin(2 * ph)) * env * 0.35);
        }
        return o;
    }

    /** Soft thump (landing). */
    private static short[] thud(Random r, double dur) {
        int n = (int) (RATE * dur);
        short[] o = new short[n];
        double ph = 0, lp = 0;
        for (int i = 0; i < n; i++) {
            double t = (double) i / RATE;
            ph += 2 * Math.PI * (90 + 60 * Math.exp(-t * 40)) / RATE;
            lp += 0.15 * ((r.nextDouble() * 2 - 1) - lp);
            o[i] = clip((0.6 * Math.sin(ph) + 0.8 * lp) * Math.exp(-t * 30) * 0.7);
        }
        return o;
    }

    /** Bird call: two harsh, noisy "caw"s falling in pitch. */
    private static short[] caw(Random r) {
        int one = (int) (RATE * 0.17), gap = (int) (RATE * 0.06), n = one * 2 + gap;
        short[] o = new short[n];
        double ph = 0;
        for (int i = 0; i < n; i++) {
            int j = i < one ? i : i - one - gap;
            if (j < 0 || j >= one) continue;
            double t = (double) j / one;
            double f = (i < one ? 820 : 700) * (1 - 0.35 * t);
            ph += 2 * Math.PI * f / RATE;
            double saw = 2 * ((ph / (2 * Math.PI)) % 1) - 1;
            double x = saw * (0.7 + 0.3 * (r.nextDouble() * 2 - 1));
            double env = Math.min(1, t * 20) * Math.pow(1 - t, 0.7);
            o[i] = clip(x * env * 0.32);
        }
        return o;
    }

    /** Bonk: short punchy hit with a little crunch. */
    private static short[] hit(Random r) {
        int n = (int) (RATE * 0.3);
        short[] o = new short[n];
        double ph = 0;
        for (int i = 0; i < n; i++) {
            double t = (double) i / RATE;
            ph += 2 * Math.PI * (220 * Math.exp(-t * 9) + 70) / RATE;
            double crunch = (r.nextDouble() * 2 - 1) * Math.exp(-t * 35);
            o[i] = clip((0.75 * Math.sin(ph) * Math.exp(-t * 10) + 0.45 * crunch) * 0.85);
        }
        return o;
    }

    /** Boxing bell: inharmonic metallic partials, long ring. */
    private static short[] bell() {
        int n = (int) (RATE * 1.1);
        short[] o = new short[n];
        double[] f = {880, 1320 * 1.02, 2093, 2637 * 0.99, 3520};
        double[] a = {0.5, 0.3, 0.22, 0.14, 0.08};
        for (int i = 0; i < n; i++) {
            double t = (double) i / RATE, v = 0;
            for (int k = 0; k < f.length; k++) v += a[k] * Math.sin(2 * Math.PI * f[k] * t) * Math.exp(-t * (2.5 + k * 1.5));
            o[i] = clip(v * Math.min(1, t * 800) * 0.5);
        }
        return o;
    }

    /** Crowd cheer: band-passed noise that swells and fades, with a few rising "woo" voices. */
    private static short[] cheer(Random r) {
        int n = (int) (RATE * 1.6);
        short[] o = new short[n];
        double lp = 0, bp = 0, ph1 = 0, ph2 = 0;
        for (int i = 0; i < n; i++) {
            double t = (double) i / n;
            double g = 2 * Math.sin(Math.PI * 1400 / RATE);
            double x = r.nextDouble() * 2 - 1;
            lp += g * bp;
            double hp = x - lp - 0.8 * bp;
            bp += g * hp;
            ph1 += 2 * Math.PI * (420 + 260 * t) * (1 + 0.03 * Math.sin(i * 0.002)) / RATE;
            ph2 += 2 * Math.PI * (560 + 200 * t) / RATE;
            double woo = (Math.sin(ph1) + 0.7 * Math.sin(ph2)) * 0.08 * Math.sin(Math.PI * Math.min(1, t * 1.6));
            double env = Math.min(1, t * 6) * Math.pow(1 - t, 1.2);
            o[i] = clip((bp * 0.35 + woo) * env);
        }
        return o;
    }

    /** Short soft warning beeps (a bomb appeared). */
    private static short[] beeps(double hz, int count, double on, double off) {
        int per = (int) (RATE * (on + off)), n = per * count;
        short[] o = new short[n];
        for (int i = 0; i < n; i++) {
            double t = (double) (i % per) / RATE;
            if (t > on) continue;
            double env = Math.min(1, t * 400) * Math.min(1, (on - t) * 400);
            o[i] = clip(Math.signum(Math.sin(2 * Math.PI * hz * t)) * env * 0.12);
        }
        return o;
    }
}
