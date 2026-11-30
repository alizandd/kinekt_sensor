package com.milo.motion;

/**
 * Geometry and scoring rules for Milo Slice (plain Java, unit-tested in MotionTest).
 * The blade moves from one frame's point to the next; a fruit is cut when that segment
 * passes through it and the blade is fast enough (a swing, not a slow drag).
 */
public final class SliceMath {
    public static final double MIN_SWING_PX_S = 1100;   // slower than this the blade only pushes the air
    public static final double COMBO_GAP_S = 0.35;      // cuts closer than this belong to one swing

    private SliceMath() { }

    /** True when segment (x1,y1)-(x2,y2) comes within r of (cx,cy). */
    public static boolean segmentHitsCircle(double x1, double y1, double x2, double y2, double cx, double cy, double r) {
        double dx = x2 - x1, dy = y2 - y1;
        double len2 = dx * dx + dy * dy;
        double t = len2 > 0 ? ((cx - x1) * dx + (cy - y1) * dy) / len2 : 0;
        t = Math.max(0, Math.min(1, t));
        double px = x1 + t * dx - cx, py = y1 + t * dy - cy;
        return px * px + py * py <= r * r;
    }

    /** Blade speed of one frame, px/s. */
    public static double speed(double x1, double y1, double x2, double y2, double dt) {
        return dt > 0 ? Math.hypot(x2 - x1, y2 - y1) / dt : 0;
    }

    /** Groups cuts into swings: count = fruits cut in the current swing. */
    public static final class Combo {
        public int count = 0;
        private double lastT = -10;

        /** A fruit was cut at t; returns the swing's count so far. */
        public int cut(double t) {
            count = t - lastT <= COMBO_GAP_S ? count + 1 : 1;
            lastT = t;
            return count;
        }

        /** True once, when a swing of 3+ ended: (count, then reset). */
        public int endedSwing(double t) {
            if (count > 0 && t - lastT > COMBO_GAP_S) {
                int c = count;
                count = 0;
                return c;
            }
            return 0;
        }
    }

    /** Points for a swing that cut n fruits: 1 each, plus a bonus of n for 3 or more. */
    public static int swingBonus(int n) { return n >= 3 ? n : 0; }
}
