package com.milo.motion;

/**
 * Air-mouse control: move the hand right/left/up/down -> Milo moves the same way, stops when the hand stops.
 *
 * Works for any grip:
 *  - Horizontal = rotation about the world vertical. "Up" in sensor coordinates comes from gravity
 *    (derived from roll/pitch), so how the board sits in the hand does not matter.
 *  - Vertical   = rotation about the learned "up-stroke" axis (one-time setup: wave UP and DOWN), kept horizontal
 *    by removing its component along the current up vector.
 *  - signX = -1, fixed by physics (turning right = negative rotation about "up"); no learning.
 * Gyro bias is re-estimated automatically whenever the hand is still (no drift, no calibration step).
 */
public final class AirMouse {
    // ---- tuning ----
    public double gainPxPerDeg = 40.0;   // 1920 px  ~= 48 degrees of hand rotation
    public double sensitivity = 1.0;
    public double deadzoneDps = 3.0;     // ignore tiny rotations (tremor, residual bias)
    public double maxSpeed = 3000.0;     // px/s
    public boolean invertX = false, invertY = false;
    public double staleTimeout = 0.5;

    // ---- learned setup (saved in preferences) ----
    public double signX = -1;            // physics default: turning right = negative rotation about "up"
    public double[] axisU = null;        // sensor-frame axis of the "move up" rotation; null = not set up

    // ---- state ----
    private final double[] bias = {0, 0, 0};
    private final double[] restSum = {0, 0, 0};
    private int restN = 0;
    private double restStart = -1;
    private final double[] up = {0, 0, 1};
    public double vx = 0, vy = 0;        // last output, px/s
    public double rateX = 0, rateY = 0;  // deg/s after mapping (for HUD)
    private double lastT = -1;
    public double[] lastW = {0, 0, 0};   // last bias-corrected rates (for the setup recognizer)
    public double[] lastUp = {0, 0, 1};
    public double lastDt = 0.02;

    public boolean isSetUp() { return axisU != null; }

    public double[] bias() { return bias.clone(); }

    /** Unit "up" vector in sensor frame from the firmware's roll/pitch definition. */
    public static double[] upFromAngles(double rollDeg, double pitchDeg) {
        double r = Math.toRadians(rollDeg), p = Math.toRadians(pitchDeg);
        return new double[]{-Math.sin(p), Math.sin(r) * Math.cos(p), Math.cos(r) * Math.cos(p)};
    }

    static double dot(double[] a, double[] b) { return a[0] * b[0] + a[1] * b[1] + a[2] * b[2]; }

    static double norm(double[] a) { return Math.sqrt(dot(a, a)); }

    static double[] normalize(double[] a) {
        double n = norm(a);
        return n < 1e-9 ? new double[]{0, 0, 0} : new double[]{a[0] / n, a[1] / n, a[2] / n};
    }

    /** Remove the component of a along unit vector u. */
    static double[] reject(double[] a, double[] u) {
        double d = dot(a, u);
        return new double[]{a[0] - d * u[0], a[1] - d * u[1], a[2] - d * u[2]};
    }

    /**
     * Feed one sample. Returns {vx, vy} in screen px/s (y grows downward).
     */
    public double[] update(double gx, double gy, double gz, double roll, double pitch, double t) {
        double dt = lastT < 0 ? 0.02 : Math.max(0, Math.min(t - lastT, 0.1));
        lastT = t;
        double[] w = {gx - bias[0], gy - bias[1], gz - bias[2]};

        // slow low-pass on "up" so fast hand motion does not shake the reference
        double[] u = upFromAngles(roll, pitch);
        double a = dt / (0.15 + dt);
        for (int i = 0; i < 3; i++) up[i] += a * (u[i] - up[i]);
        double[] upN = normalize(up);

        trackBias(gx, gy, gz, norm(w), t);

        lastW = w;
        lastUp = upN;
        lastDt = dt;
        double yaw = dot(w, upN);                          // + = turning left (counter-clockwise from above)
        double rx = signX * yaw;
        double ry = 0;
        if (axisU != null) {
            double[] h = normalize(reject(axisU, upN));    // keep the up-stroke axis horizontal
            ry = -dot(w, h);                               // screen y grows downward
        }
        rx = MotionProcessor.applyDeadzone(rx, deadzoneDps);
        ry = MotionProcessor.applyDeadzone(ry, deadzoneDps);
        if (invertX) rx = -rx;
        if (invertY) ry = -ry;
        rateX = rx;
        rateY = ry;
        double k = gainPxPerDeg * sensitivity;
        double[] v = MotionProcessor.limitSpeed(rx * k, ry * k, maxSpeed);
        vx = v[0];
        vy = v[1];
        return v;
    }

    private boolean biasKnown = false;

    /**
     * Stillness = the raw rate is STEADY (every sample within 2.5 deg/s of the window mean) for 0.6 s,
     * not "small": a large bias is itself a steady non-zero rate. The window mean becomes the bias.
     * Slow steady turns faster than 20 deg/s away from the current bias are never taken as bias.
     */
    private void trackBias(double gx, double gy, double gz, double corrected, double t) {
        if (restStart >= 0 && restN > 0) {
            double mx = restSum[0] / restN, my = restSum[1] / restN, mz = restSum[2] / restN;
            double dev = Math.max(Math.abs(gx - mx), Math.max(Math.abs(gy - my), Math.abs(gz - mz)));
            if (dev > 2.5) restStart = -1;                     // moving: restart the window
        }
        if (restStart < 0) {
            restStart = t;
            restN = 0;
            restSum[0] = restSum[1] = restSum[2] = 0;
        }
        restSum[0] += gx;
        restSum[1] += gy;
        restSum[2] += gz;
        restN++;
        if (t - restStart >= 0.6 && restN >= 20) {
            double[] m = {restSum[0] / restN, restSum[1] / restN, restSum[2] / restN};
            double away = Math.sqrt(sq(m[0] - bias[0]) + sq(m[1] - bias[1]) + sq(m[2] - bias[2]));
            if (!biasKnown || away < 20) {
                double k = biasKnown ? 0.5 : 1.0;
                for (int i = 0; i < 3; i++) bias[i] += k * (m[i] - bias[i]);
                biasKnown = true;
            }
            restStart = t;
            restN = 0;
            restSum[0] = restSum[1] = restSum[2] = 0;
        }
    }

    private static double sq(double v) { return v * v; }

    public double[] compute(double now) {
        if (lastT < 0 || now - lastT > staleTimeout) {
            vx = vy = 0;
            return new double[]{0, 0};
        }
        return new double[]{vx, vy};
    }

    public String direction() {
        return MotionProcessor.directionName(vx / 600.0, vy / 600.0);
    }


    // ------------------------------------------------------------------
    /**
     * Guided one-time setup: "move your hand UP and DOWN a few times".
     *
     * Left/right needs no setup: it is the rotation about gravity, and its sign is fixed by physics
     * (turning right = negative rotation about "up").
     *
     * The up/down axis is the dominant axis of the HORIZONTAL part of the rotation (yaw removed) while the
     * user waves up and down: a 3x3 scatter matrix of the horizontal rates is summed and its principal
     * eigenvector is the axis. Up and down strokes lie on the same line, so there is no stroke detection,
     * no "hold still first" and no minimum speed beyond 20 deg/s: slow, smooth, real-hand movements work.
     * The sign comes from the FIRST movement (the user is told to start with UP).
     * If the movement is not mostly along one line (twisting, circles), or is mostly one-way (picking the
     * sensor up, turning it over), the setup restarts.
     */
    public static final class Setup {
        public static final int STEP_UP = 1, DONE = 2;
        static final double MIN_RATE = 20;            // deg/s of horizontal rotation to count a sample
        static final double NEED_DEG = 90;            // total horizontal rotation needed (e.g. 2x up+down of 25 deg)
        static final double MIN_LINE = 0.75;          // principal share of the motion (1 = perfectly straight)
        static final double MIN_BALANCE = 0.25;       // each direction must be >= 25% of the motion (even waving ~50%, hard up + soft down ~30%)
        static final double GIVE_UP_DEG = 200;        // still unbalanced after this much motion: restart

        public int step = STEP_UP;
        public String error = null;
        public final double resultSignX = -1;         // fixed by physics
        public double[] resultAxisU = null;
        public double quality = 0;                    // principal share of the last evaluation
        public String log = null;                     // set when something happened (caller logs and clears)

        private final double[][] scatter = new double[3][3];
        private final java.util.ArrayList<double[]> moves = new java.util.ArrayList<>();   // h*dt of counted samples
        private double total = 0;                     // deg of horizontal rotation collected
        private final double[] firstAcc = {0, 0, 0};
        private double[] firstDir = null;

        /** 0..1 progress for the UI. */
        public double progress() { return Math.min(1, total / NEED_DEG); }

        /** Feed bias-corrected rates (deg/s), current up vector, time. Returns true when the setup is done. */
        public boolean feed(double[] w, double[] upN, double dt, double t) {
            if (step == DONE) return false;
            double yaw = dot(w, upN);
            double[] h = {w[0] - yaw * upN[0], w[1] - yaw * upN[1], w[2] - yaw * upN[2]};
            double hMag = norm(h);

            // sign: integrate the first clear movement until it fades or turns back
            if (firstDir == null) {
                boolean moving = hMag > MIN_RATE && hMag > Math.abs(yaw);
                double fa = norm(firstAcc);
                if (moving && !(fa > 3 && dot(h, firstAcc) < 0)) {
                    for (int i = 0; i < 3; i++) firstAcc[i] += h[i] * dt;
                } else if (fa >= 5) {
                    firstDir = normalize(firstAcc);
                } else if (!moving) {
                    firstAcc[0] = firstAcc[1] = firstAcc[2] = 0;   // a twitch: forget it
                }
            }

            if (hMag < MIN_RATE || hMag < 1.5 * Math.abs(yaw)) return false;   // still, or a left/right move
            for (int i = 0; i < 3; i++)
                for (int j = 0; j < 3; j++) scatter[i][j] += h[i] * h[j] / hMag * dt;   // weight: deg, not deg^2
            total += hMag * dt;
            moves.add(new double[]{h[0] * dt, h[1] * dt, h[2] * dt});
            if (total < NEED_DEG || firstDir == null) return false;

            double[] e = principal(scatter);
            double tr = scatter[0][0] + scatter[1][1] + scatter[2][2];
            double lam = dot(e, mulM(scatter, e));
            quality = tr > 0 ? lam / tr : 0;
            if (quality < MIN_LINE) {
                log = String.format(java.util.Locale.US, "not straight (line %.2f) -> restart", quality);
                error = "Only UP and DOWN please (keep it straight)";
                reset();
                return false;
            }
            // back and forth? Random handling (picking the sensor up, turning it over) is mostly one-way.
            double pos = 0, neg = 0;
            for (double[] m : moves) { double d = dot(m, e); if (d > 0) pos += d; else neg -= d; }
            double balance = Math.min(pos, neg) / Math.max(1e-9, pos + neg);
            if (balance < MIN_BALANCE) {
                if (total < GIVE_UP_DEG) return false;   // e.g. "up, down, up" so far: keep collecting, the next "down" balances it
                log = String.format(java.util.Locale.US, "one-way motion (balance %.2f) -> restart", balance);
                error = "Move UP and back DOWN, a few times";
                reset();
                return false;
            }
            if (dot(e, firstDir) < 0) e = new double[]{-e[0], -e[1], -e[2]};
            resultAxisU = e;
            error = null;
            log = String.format(java.util.Locale.US, "done: line %.2f balance %.2f, first move agrees %.2f, axis=(%.2f,%.2f,%.2f)",
                    quality, balance, Math.abs(dot(e, firstDir)), e[0], e[1], e[2]);
            step = DONE;
            return true;
        }

        private void reset() {
            for (double[] row : scatter) row[0] = row[1] = row[2] = 0;
            total = 0;
            moves.clear();
            firstDir = null;
            firstAcc[0] = firstAcc[1] = firstAcc[2] = 0;
        }

        static double[] mulM(double[][] m, double[] v) {
            return new double[]{dot(m[0], v), dot(m[1], v), dot(m[2], v)};
        }

        /** Principal eigenvector of a symmetric positive semi-definite 3x3 matrix (power iteration). */
        static double[] principal(double[][] m) {
            double[] v = {m[0][0] + 1e-3, m[1][1] + 2e-3, m[2][2] + 3e-3};   // start near the largest diagonal
            for (int k = 0; k < 3; k++) if (Math.abs(m[k][k]) >= Math.abs(m[0][0]) && Math.abs(m[k][k]) >= Math.abs(m[1][1])
                    && Math.abs(m[k][k]) >= Math.abs(m[2][2])) { v = new double[]{0.1, 0.1, 0.1}; v[k] = 1; }
            for (int it = 0; it < 60; it++) v = normalize(mulM(m, v));
            return v;
        }
    }
}
