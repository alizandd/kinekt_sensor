package com.milo.motion;

/**
 * Accelerometer helpers for the motion games (no Android dependency, unit-tested).
 *
 * LinearAccel: removes gravity. The accelerometer reads (motion - gravity), i.e. +1 g "up" at rest.
 *   "Up" in sensor frame comes from the firmware's roll/pitch (complementary filter, so it stays
 *   correct during short, fast moves). The real size of 1 g for this particular sensor is learned
 *   whenever the sensor is still (factory offset: this unit reads ~0.96 g).
 */
public final class AccelTools {
    private AccelTools() { }

    public static final class LinearAccel {
        public double gRest = 1.0;          // learned magnitude of gravity for this sensor
        public double lx, ly, lz;           // gravity-removed acceleration, sensor frame, g
        public double vertical;             // + = accelerating upward (world), g
        public double horizontal;           // magnitude in the horizontal plane, g
        public double total;                // |linear|, g
        private double stillSum = 0, stillStart = -1;
        private int stillN = 0;

        public void update(double ax, double ay, double az, double roll, double pitch, double gyroMag, double t) {
            double[] up = AirMouse.upFromAngles(roll, pitch);
            double mag = Math.sqrt(ax * ax + ay * ay + az * az);
            // learn gRest while still (gyro quiet and magnitude near 1 g)
            if (gyroMag < 3 && Math.abs(mag - gRest) < 0.08) {
                if (stillStart < 0) { stillStart = t; stillSum = 0; stillN = 0; }
                stillSum += mag;
                stillN++;
                if (t - stillStart > 0.5 && stillN >= 15) {
                    gRest += 0.5 * (stillSum / stillN - gRest);
                    stillStart = -1;
                }
            } else {
                stillStart = -1;
            }
            lx = ax - up[0] * gRest;
            ly = ay - up[1] * gRest;
            lz = az - up[2] * gRest;
            vertical = lx * up[0] + ly * up[1] + lz * up[2];
            double hx = lx - vertical * up[0], hy = ly - vertical * up[1], hz = lz - vertical * up[2];
            horizontal = Math.sqrt(hx * hx + hy * hy + hz * hz);
            total = Math.sqrt(lx * lx + ly * ly + lz * lz);
        }
    }

    /** Upward flick -> jump. Fires once per flick with strength = peak upward accel (g). */
    public static final class JumpDetector {
        public double threshold = 0.7;      // g of upward linear acceleration
        public double refractory = 0.45;    // s between jumps
        private boolean armed = false;
        private double peak = 0, lastFire = -10, startT = 0;

        /** @return jump strength in g (> 0) when a flick completes, else 0. */
        public double feed(double vertical, double t) {
            if (t - lastFire < refractory) return 0;
            if (!armed) {
                if (vertical > threshold) { armed = true; peak = vertical; startT = t; }
                return 0;
            }
            if (vertical > peak) peak = vertical;
            // flick finished when acceleration falls back below half the threshold (or after 120 ms)
            if (vertical < threshold * 0.5 || t - startT > 0.12) {
                armed = false;
                lastFire = t;
                return peak;
            }
            return 0;
        }
    }

    /** Punch / shake meter: peak total linear acceleration inside a time window. */
    public static final class PunchMeter {
        public double peak = 0;
        public double peakT = -1;

        public void reset() { peak = 0; peakT = -1; }

        public void feed(double totalLinear, double t) {
            if (totalLinear > peak) { peak = totalLinear; peakT = t; }
        }
    }
}
