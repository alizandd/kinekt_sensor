package com.milo.motion;

/**
 * Hold the sensor like a steering wheel, in any grip.
 *
 * Setup (once, saved): (1) hold straight -> u0 = "up" in sensor coordinates;
 * (2) turn the wheel RIGHT and HOLD -> from gravity alone: up_turned = u0 cos t - r0 sin t, so
 *     up_turned x u0 = sin t * f0  ->  f0 = normalize(up_turned x u0)   (wheel axis, away from player).
 * Using gravity (not a gyro stroke) means picking the sensor up or a wobble cannot be mistaken
 * for the turn. Then the steering angle also comes from gravity, so it never drifts:
 *   world up seen by the sensor = u0*cos(t) - r0*sin(t), with r0 = f0 x u0  =>  t = atan2(-up.r0, up.u0)
 * Positive angle = turned right (clockwise as seen by the player).
 */
public final class SteeringWheel {
    public double[] u0 = null, f0 = null;
    public double fullLockDeg = 45;      // wheel angle for full steering
    public double deadzoneDeg = 3;
    public boolean inverted = false;     // safety net: remote key flips the direction (saved)
    public static final double MIN_SETUP_TURN_DEG = 25;

    /** Angle between two "up" vectors, degrees. */
    public static double angleBetween(double[] a, double[] b) {
        double c = AirMouse.dot(AirMouse.normalize(a), AirMouse.normalize(b));
        return Math.toDegrees(Math.acos(Math.max(-1, Math.min(1, c))));
    }

    /**
     * Step 2 of the setup: the wheel is held turned RIGHT. Returns false if it is turned less than
     * MIN_SETUP_TURN_DEG (then keep waiting).
     */
    public boolean setRightHold(double[] upTurned) {
        if (u0 == null || angleBetween(upTurned, u0) < MIN_SETUP_TURN_DEG) return false;
        f0 = AirMouse.normalize(cross(AirMouse.normalize(upTurned), u0));
        return true;
    }

    public boolean isSetUp() { return u0 != null && f0 != null; }

    static double[] cross(double[] a, double[] b) {
        return new double[]{a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0]};
    }

    public void setStraight(double[] up) { u0 = AirMouse.normalize(up); }

    /** Wheel angle in degrees (+ = right). */
    public double angleDeg(double[] up) {
        if (!isSetUp()) return 0;
        double[] r0 = AirMouse.normalize(cross(f0, u0));
        double[] u0p = AirMouse.normalize(AirMouse.reject(u0, f0));
        double a = Math.toDegrees(Math.atan2(-AirMouse.dot(up, r0), AirMouse.dot(up, u0p)));
        return inverted ? -a : a;
    }

    /**
     * Wheel tilt in degrees from the straight grip: + = top pushed AWAY from the player (toward the TV), - = pulled back.
     * World up seen by the sensor after a push by p (about r0) and a turn: its f0 component is -sin(p),
     * whatever the turn, so p = atan2(-up.f0, |up without f0|). Uses gravity only: no drift.
     */
    public double pushDeg(double[] up) {
        if (!isSetUp()) return 0;
        return rawPush(up) - rawPush(u0);       // relative to the straight grip (re-straighten resets it)
    }

    private double rawPush(double[] up) {
        double[] n = AirMouse.normalize(up);
        double along = AirMouse.dot(n, f0);
        double across = Math.sqrt(Math.max(0, 1 - along * along));
        return Math.toDegrees(Math.atan2(-along, across));
    }

    /** Steering in [-1, 1] with dead zone; full lock at fullLockDeg. */
    public double steer(double angleDeg) {
        double a = MotionProcessor.applyDeadzone(angleDeg, deadzoneDeg);
        return MotionProcessor.clamp(a / (fullLockDeg - deadzoneDeg), -1, 1);
    }
}
