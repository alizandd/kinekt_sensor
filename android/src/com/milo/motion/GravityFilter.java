package com.milo.motion;

/**
 * "Up" (gravity) direction in the sensor frame, from the raw gyro + accelerometer.
 *
 * The firmware's roll/pitch integrate gy into pitch whatever the roll is, so with the sensor held on
 * its edge (like a steering wheel) pitch lags by ~1 s and picks up false swings while the wheel is
 * turned. Here the gravity VECTOR is rotated by the gyro (fast, no gimbal problem) and slowly pulled
 * toward the accelerometer (no drift):  dg/dt = -w x g,  g += k (a - g)  when |a| is close to 1 g.
 *
 * The gyro sign convention of the firmware is not assumed: two filters run (w and -w) and the one
 * that predicts the accelerometer better while the sensor is moving is used.
 */
public final class GravityFilter {
    public double tau = 0.35;                // s, accelerometer correction time constant
    private final double[][] g = new double[2][];
    private final double[] err = {0, 0};     // running prediction error while rotating
    private int best = 0;

    public void reset() { g[0] = null; g[1] = null; err[0] = 0; err[1] = 0; best = 0; }

    /** gx..gz in deg/s, ax..az in g, dt in s. Returns a unit "up" vector (sensor frame). */
    public double[] update(double gx, double gy, double gz, double ax, double ay, double az, double dt) {
        double an = Math.sqrt(ax * ax + ay * ay + az * az);
        double[] a = an > 1e-6 ? new double[]{ax / an, ay / an, az / an} : null;
        if (g[0] == null) {
            if (a == null) return new double[]{0, 0, 1};
            g[0] = a.clone();
            g[1] = a.clone();
            return a.clone();
        }
        double w = Math.toRadians(Math.sqrt(gx * gx + gy * gy + gz * gz));
        double trust = Math.abs(an - 1) < 0.15 ? 1 : (Math.abs(an - 1) < 0.4 ? 0.15 : 0);   // shaking: gyro only
        double k = Math.min(1, dt / tau) * trust;
        for (int i = 0; i < 2; i++) {
            double s = Math.toRadians(i == 0 ? 1 : -1);
            double wx = gx * s, wy = gy * s, wz = gz * s;
            double[] v = g[i];
            double[] p = {v[0] - (wy * v[2] - wz * v[1]) * dt,
                          v[1] - (wz * v[0] - wx * v[2]) * dt,
                          v[2] - (wx * v[1] - wy * v[0]) * dt};
            p = AirMouse.normalize(p);
            if (a != null && trust == 1 && w > 0.5) {           // rotating and accel is clean: score it
                double e = Math.sqrt(sq(p[0] - a[0]) + sq(p[1] - a[1]) + sq(p[2] - a[2]));
                err[i] += (e - err[i]) * 0.02;
            }
            if (a != null && k > 0) for (int j = 0; j < 3; j++) p[j] += (a[j] - p[j]) * k;
            g[i] = AirMouse.normalize(p);
        }
        if (err[1 - best] < err[best] * 0.7) best = 1 - best;   // hysteresis
        return g[best].clone();
    }

    /** +1 = gyro sign as-is, -1 = flipped (diagnostics). */
    public int sign() { return best == 0 ? 1 : -1; }

    private static double sq(double x) { return x * x; }
}
