package com.milo.motion;

import java.util.ArrayList;
import java.util.List;

/**
 * Roll/pitch -> smooth, normalized 2-D movement vector.
 * Same algorithm as game/motion_processor.py (keep them in sync):
 * low-pass (wrap-aware) -> minus calibrated center -> clamp -> per-axis dead zone
 * -> sensitivity -> normalize diagonals -> invert -> velocity = vector * maxSpeed.
 * Drift-free angles come from the firmware's complementary filter; no gyro integration here.
 */
public final class MotionProcessor {
    // ---- config (public so the settings menu can change them) ----
    public double deadzoneDeg = 4.0;
    public double fullTiltDeg = 30.0;
    public double sensitivity = 1.0;
    public double maxSpeed = 600.0;        // px/s on a 1920x1080 canvas
    public double filterTau = 0.05;        // s
    public double maxAngleDeg = 60.0;
    public boolean invertX = false;
    public boolean invertY = false;
    public double staleTimeout = 0.5;      // s
    public double calibSeconds = 0.5;
    public double calibMaxSpread = 3.0;    // deg

    // ---- state ----
    public double centerRoll = 0, centerPitch = 0;
    public boolean calibrated = false;
    public Double fRoll = null, fPitch = null;
    public double rawRoll = 0, rawPitch = 0;
    public Double lastT = null;
    private List<double[]> calibBuf = null;
    private double calibUntil = 0;
    public double[] lastCalibration = null;   // {roll, pitch, spread, ok(1/0)}
    public double calibTime = 0;
    public double vx = 0, vy = 0;             // normalized vector (-1..1)
    public double offX = 0, offY = 0;

    // ---------------- pure helpers ----------------
    public static double wrap180(double a) {
        double r = (a + 180.0) % 360.0;
        if (r < 0) r += 360.0;
        return r - 180.0;
    }

    public static double clamp(double v, double lo, double hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    public static double circularMean(List<Double> angles) {
        if (angles.isEmpty()) throw new IllegalArgumentException("no angles");
        double s = 0, c = 0;
        for (double a : angles) {
            double r = Math.toRadians(a);
            s += Math.sin(r);
            c += Math.cos(r);
        }
        return Math.toDegrees(Math.atan2(s, c));
    }

    public static double applyDeadzone(double v, double dz) {
        if (Math.abs(v) <= dz) return 0.0;
        return Math.copySign(Math.abs(v) - dz, v);
    }

    /** Returns {x, y} with length <= 1. */
    public static double[] tiltToVector(double dx, double dy, double dz, double fullTilt) {
        double span = Math.max(fullTilt - dz, 1e-6);
        double x = applyDeadzone(dx, dz) / span;
        double y = applyDeadzone(dy, dz) / span;
        double mag = Math.hypot(x, y);
        if (mag > 1.0) { x /= mag; y /= mag; }
        return new double[]{x, y};
    }

    public static double[] limitSpeed(double vx, double vy, double max) {
        if (max <= 0) return new double[]{0, 0};
        double mag = Math.hypot(vx, vy);
        if (mag > max) { double k = max / mag; return new double[]{vx * k, vy * k}; }
        return new double[]{vx, vy};
    }

    private static final String[] DIRS = {"RIGHT", "DOWN-RIGHT", "DOWN", "DOWN-LEFT", "LEFT", "UP-LEFT", "UP", "UP-RIGHT"};

    public static String directionName(double x, double y) {
        if (Math.hypot(x, y) < 0.05) return "STOP";
        int idx = (int) Math.round(Math.toDegrees(Math.atan2(y, x)) / 45.0);
        idx = ((idx % 8) + 8) % 8;
        return DIRS[idx];
    }

    /** samples: {roll, pitch}[] -> {centerRoll, centerPitch, spread}. */
    public static double[] calibrateCenter(List<double[]> samples) {
        if (samples.isEmpty()) throw new IllegalArgumentException("no samples");
        List<Double> rolls = new ArrayList<>();
        double sp = 0;
        for (double[] s : samples) { rolls.add(s[0]); sp += s[1]; }
        double cr = circularMean(rolls);
        double cp = sp / samples.size();
        double spread = 0;
        for (double[] s : samples) {
            spread = Math.max(spread, Math.max(Math.abs(wrap180(s[0] - cr)), Math.abs(s[1] - cp)));
        }
        return new double[]{cr, cp, spread};
    }

    // ---------------- input ----------------
    public void update(double roll, double pitch, double t) {
        if (!Double.isFinite(roll) || !Double.isFinite(pitch)) return;
        roll = wrap180(roll);
        pitch = clamp(pitch, -90, 90);
        rawRoll = roll;
        rawPitch = pitch;
        if (fRoll == null || lastT == null) {
            fRoll = roll;
            fPitch = pitch;
        } else {
            double dt = Math.max(0, t - lastT);
            double a = filterTau <= 0 ? 1.0 : dt / (filterTau + dt);
            fRoll = wrap180(fRoll + a * wrap180(roll - fRoll));
            fPitch = fPitch + a * (pitch - fPitch);
        }
        lastT = t;
        if (calibBuf != null) {
            calibBuf.add(new double[]{roll, pitch});
            if (t >= calibUntil) finishCalibration();
        }
    }

    // ---------------- calibration ----------------
    public void startCalibration(double now) {
        calibBuf = new ArrayList<>();
        calibUntil = now + calibSeconds;
    }

    public boolean isCalibrating() { return calibBuf != null; }

    private void finishCalibration() {
        List<double[]> buf = calibBuf;
        calibBuf = null;
        if (buf == null || buf.isEmpty()) return;
        double[] c = calibrateCenter(buf);
        setCenter(c[0], c[1]);
        lastCalibration = new double[]{c[0], c[1], c[2], c[2] <= calibMaxSpread ? 1 : 0};
        calibTime = lastT == null ? 0 : lastT;
    }

    public void setCenter(double roll, double pitch) {
        centerRoll = wrap180(roll);
        centerPitch = pitch;
        calibrated = true;
        fRoll = rawRoll;
        fPitch = rawPitch;
    }

    // ---------------- output ----------------
    public boolean isStale(double now) {
        return lastT == null || (now - lastT) > staleTimeout;
    }

    /** Returns {vx, vy} in px/s. Zero when stale, calibrating or no data. */
    public double[] compute(double now) {
        if (isStale(now) || isCalibrating() || fRoll == null) {
            vx = vy = 0;
            return new double[]{0, 0};
        }
        double dx = clamp(wrap180(fRoll - centerRoll), -maxAngleDeg, maxAngleDeg);
        double dy = clamp(fPitch - centerPitch, -maxAngleDeg, maxAngleDeg);
        offX = dx;
        offY = dy;
        double full = fullTiltDeg / Math.max(sensitivity, 0.05);
        full = Math.max(full, deadzoneDeg + 1.0);
        double[] v = tiltToVector(dx, dy, deadzoneDeg, full);
        if (invertX) v[0] = -v[0];
        if (invertY) v[1] = -v[1];
        vx = v[0];
        vy = v[1];
        return limitSpeed(v[0] * maxSpeed, v[1] * maxSpeed, maxSpeed);
    }

    public String direction() { return directionName(vx, vy); }

    public double filterDelayMs() { return filterTau * 1000.0; }
}
