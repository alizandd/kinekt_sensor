package com.milo.motion;

/**
 * Turns Milo X's per-window pitch candidates (every 40 ms: best period + aperiodicity) into a
 * steady sung pitch. The controller's microphone has automatic gain, so in a quiet room it
 * hears the room about as loud as a normal hum, and many windows of a real hum are unclear.
 * What tells a voice from noise is that a voice keeps its pitch from window to window and
 * noise does not. So:
 *  - a clear window (aperiodicity < CLEAR) is believed at once;
 *  - an unclear one (< MAYBE) only if the previous window was within AGREE cents of it;
 *  - nothing below MIN_HZ (the detector's edge, mains hum);
 *  - one missed window inside a held note keeps the last pitch (a crackle, not an end).
 * Plain Java, unit-tested in MotionTest.
 */
public final class PitchTracker {
    // Tuned on 2258 real windows (a hum + a quiet room, Milo X): clear voice kept 10/10, hits at
    // room level 40 -> 10. MIN_HZ: the detector's bottom edge and mains hum; no game note needs it.
    public static final double CLEAR = 0.15, MAYBE = 0.5, AGREE = 50, MIN_HZ = 80;
    private double prevHz = 0, stableHz = 0;
    private int misses = 0;

    /** One window: hz = candidate (0 = none), aper = 0 clear .. 1 noise, loud = louder than the room. */
    public double update(double hz, double aper, boolean loud) {
        boolean cand = loud && hz >= MIN_HZ && aper < MAYBE;
        double out = 0;
        if (cand) {
            boolean agrees = prevHz > 0 && Math.abs(cents(hz, prevHz)) < AGREE;
            if (aper < CLEAR || agrees) out = hz;
        }
        prevHz = cand ? hz : 0;
        if (out > 0) {
            stableHz = out;
            misses = 0;
        } else if (stableHz > 0 && ++misses <= 1) {
            out = stableHz;
        } else {
            stableHz = 0;
        }
        return out;
    }

    public void reset() { prevHz = 0; stableHz = 0; misses = 0; }

    static double cents(double a, double b) { return 1200 * Math.log(a / b) / Math.log(2); }
}
