package com.milo.motion;

/**
 * "Hammer flick" click for an air-mouse pointer (plain Java, unit-tested in MotionTest).
 * A fast DOWNWARD rotation of the hand clicks. The click lands where the pointer was the last time
 * the hand was calm, because a swing usually raises Milo X first and then strikes, and both moves
 * drag the pointer. After a click the pointer holds still while the hand bounces back up.
 *
 * Tuned on real swings (2026-12-01, Milo Bonk): the gyro tops out at ~250 deg/s, strikes peak at
 * 120..250 deg/s, aiming moves stay mostly under 60 deg/s.
 *
 * Per frame: frozen = beforeMove(...); move the pointer unless frozen; then afterMove(...) returns
 * true on a click, with the click point in aimX/aimY.
 */
public final class FlickAim {
    public static final double ONSET = 60, FIRE = 140, STROKE_END = 25, CALM_DPS = 35, CALM_RX = 80;

    private boolean stroke = false, fired = false;
    private double calmStart = -1, calmT = -10, fireT = -10;
    private float calmX, calmY, onsetX, onsetY;
    public float aimX, aimY;

    public void reset() {
        stroke = fired = false;
        calmStart = -1;
        calmT = fireT = -10;
    }

    /** ry = downward rotation deg/s (+ = down), rx = sideways deg/s, (x, y) = pointer now. Returns true
     *  while the pointer must not move (right after a click). */
    public boolean beforeMove(double now, double ry, double rx, boolean live, float x, float y) {
        boolean calm = live && Math.abs(ry) < CALM_DPS && Math.abs(rx) < CALM_RX;
        if (calm) {
            if (calmStart < 0) calmStart = now;
            if (now - calmStart >= 0.08) { calmX = x; calmY = y; calmT = now; }
        } else {
            calmStart = -1;
        }
        return now - fireT < 0.2 || (now - fireT < 0.5 && !calm);
    }

    /** (ox, oy) = pointer before this frame's move. True = click now, at (aimX, aimY). */
    public boolean afterMove(double now, double ry, boolean live, float ox, float oy) {
        if (!live) { stroke = fired = false; return false; }
        boolean click = false;
        if (!stroke && ry > ONSET) { stroke = true; fired = false; onsetX = ox; onsetY = oy; }
        if (stroke) {
            if (!fired && ry > FIRE) {
                fired = true;
                boolean recentCalm = now - calmT < 0.9;
                aimX = recentCalm ? calmX : onsetX;
                aimY = recentCalm ? calmY : onsetY;
                fireT = now;
                click = true;
            }
            if (ry < STROKE_END) { stroke = false; fired = false; }
        }
        return click;
    }
}
