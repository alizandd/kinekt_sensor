package com.milo.motion;

/**
 * Microphone loudness -> how hard the voice game pushes (0 = quiet .. 1 = loud, up to 1.5).
 * Input: the controller's 40 ms RMS of the sound in mV (Milo X EVENT 0x04).
 *
 * The MAX9814 has automatic gain: a quiet room still reads tens of mV of noise, and loud
 * sound is compressed. So both ends are learned while playing:
 *  - floor: the room's quiet level. Falls fast to any quieter reading, rises slowly, so a
 *    long shout cannot drag it up.
 *  - span: how far above the floor this player gets (decays slowly), at least MIN_SPAN mV.
 * Plain Java (no Android), unit-tested in MotionTest.
 */
public final class VoiceLevel {
    public static final double MIN_SPAN = 60;     // mV above the floor for full power, at least
    public static final double GATE = 1.25;       // ignore the first 25 % above the floor (noise)
    public double floor = -1, span = MIN_SPAN * 2;
    public double level = 0;                      // last output, 0..1.5

    /** One reading; dt = seconds since the previous one. Returns the push 0..1.5. */
    public double update(double rmsMv, double dt) {
        if (rmsMv < 0 || !Double.isFinite(rmsMv)) return level;
        if (floor < 0) floor = rmsMv;
        if (rmsMv < floor) floor += (rmsMv - floor) * Math.min(1, dt * 6);       // quieter: follow fast
        else floor += (rmsMv - floor) * Math.min(1, dt * 0.02);                  // louder: creep up (~50 s)
        double above = rmsMv - floor * GATE;
        if (above > span) span = above;                                          // a louder player
        else span = Math.max(MIN_SPAN, span - span * Math.min(1, dt * 0.03));    // forget slowly
        level = Math.max(0, Math.min(1.5, above / span * 1.25));
        return level;
    }
}
