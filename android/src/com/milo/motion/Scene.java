package com.milo.motion;

import android.graphics.Canvas;

/** A game screen that is driven by sensor samples. */
public interface Scene {
    /** One sensor sample (t = receive time, s). la is already updated for this sample. */
    void onSample(Packet p, double t, AccelTools.LinearAccel la);

    void update(double now, double dt);

    void draw(Canvas c, double now, Gfx g);

    /** Full-screen backdrop, drawn BEFORE the top bar ("MILO", connection) so it stays readable. */
    default void drawBackground(Canvas c, double now, Gfx g) { }

    /** Microphone reading (Milo X, every 40 ms): RMS and peak-to-peak of the sound in mV, the window's
     *  best pitch in Hz (0 = none) and its aperiodicity (0 clear .. 1 noise; see PitchTracker), t = receive time. */
    default void onMic(double rmsMv, double ppMv, double hz, double aper, double t) { }

    /** Remote OK button. */
    void onOk(double now);

    /** Other remote keys (arrows), down and up. Return true if handled. */
    default boolean onKey(int keyCode, boolean down) { return false; }
}
