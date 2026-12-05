import com.milo.motion.AccelTools;
import com.milo.motion.AirMouse;
import com.milo.motion.FlickAim;
import com.milo.motion.MotionProcessor;
import com.milo.motion.Notes;
import com.milo.motion.Packet;
import com.milo.motion.PitchTracker;
import com.milo.motion.SliceMath;
import com.milo.motion.Melody;
import com.milo.motion.SteeringWheel;
import com.milo.motion.GravityFilter;
import com.milo.motion.VoiceLevel;
import com.milo.motion.World;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/** Plain-Java unit tests (no JUnit needed): java -cp build/test-classes MotionTest */
public class MotionTest {
    static int passed = 0, failed = 0;

    static void check(String name, boolean ok) {
        if (ok) passed++;
        else { failed++; System.out.println("FAIL " + name); }
    }

    static boolean near(double a, double b, double tol) { return Math.abs(a - b) <= tol; }

    static double feed(MotionProcessor p, double r, double pi, double t, double sec) {
        for (int i = 0; i < (int) (sec * 50); i++) { t += 0.02; p.update(r, pi, t); }
        return t;
    }

    static double[] calibrated(MotionProcessor p, double r, double pi) {
        double t = feed(p, r, pi, 0, 0.2);
        p.startCalibration(t);
        t = feed(p, r, pi, t, 0.6);
        return new double[]{t};
    }

    // ---------------- air-mouse simulation helpers ----------------
    /** Random rotation matrix (world -> sensor) from a random unit quaternion. */
    static double[][] randomRotation(Random r) {
        double u1 = r.nextDouble(), u2 = r.nextDouble(), u3 = r.nextDouble();
        double qx = Math.sqrt(1 - u1) * Math.sin(2 * Math.PI * u2), qy = Math.sqrt(1 - u1) * Math.cos(2 * Math.PI * u2);
        double qz = Math.sqrt(u1) * Math.sin(2 * Math.PI * u3), qw = Math.sqrt(u1) * Math.cos(2 * Math.PI * u3);
        return new double[][]{
                {1 - 2 * (qy * qy + qz * qz), 2 * (qx * qy - qz * qw), 2 * (qx * qz + qy * qw)},
                {2 * (qx * qy + qz * qw), 1 - 2 * (qx * qx + qz * qz), 2 * (qy * qz - qx * qw)},
                {2 * (qx * qz - qy * qw), 2 * (qy * qz + qx * qw), 1 - 2 * (qx * qx + qy * qy)}};
    }

    static double[] mul(double[][] m, double[] v) {
        return new double[]{m[0][0] * v[0] + m[0][1] * v[1] + m[0][2] * v[2],
                m[1][0] * v[0] + m[1][1] * v[1] + m[1][2] * v[2],
                m[2][0] * v[0] + m[2][1] * v[1] + m[2][2] * v[2]};
    }

    /** Simulated hand: world frame X = right, Y = toward TV, Z = up. */
    static final class Hand {
        final double[][] R;          // world -> sensor
        final double[] bias;
        final Random rng;
        double t = 0;

        Hand(double[][] R, double[] bias, long seed) { this.R = R; this.bias = bias; this.rng = new Random(seed); }

        /** Feed `sec` seconds of a world-frame angular velocity (deg/s) to the air mouse (and setup). */
        double[] run(AirMouse am, AirMouse.Setup setup, double[] wWorld, double sec) {
            double[] last = {0, 0};
            double[] upS = mul(R, new double[]{0, 0, 1});
            double roll = Math.toDegrees(Math.atan2(upS[1], upS[2]));
            double pitch = Math.toDegrees(Math.atan2(-upS[0], Math.hypot(upS[1], upS[2])));
            double[] ws = mul(R, wWorld);
            for (int i = 0; i < (int) Math.round(sec * 50); i++) {
                t += 0.02;
                last = am.update(ws[0] + bias[0] + rng.nextGaussian() * 0.3, ws[1] + bias[1] + rng.nextGaussian() * 0.3,
                        ws[2] + bias[2] + rng.nextGaussian() * 0.3, roll, pitch, t);
                if (setup != null) setup.feed(am.lastW, am.lastUp, am.lastDt, t);
            }
            return last;
        }
    }

    static final double[] RIGHT = {0, 0, -90}, LEFT = {0, 0, 90}, UP = {90, 0, 0}, DOWN = {-90, 0, 0}, STILL = {0, 0, 0};

    /** A real-hand-like stroke: speed rises and falls smoothly (half sine), peak in deg/s. */
    static void smooth(Hand h, AirMouse am, AirMouse.Setup s, double[] dir, double peak, double sec) {
        int n = (int) Math.round(sec * 50);
        for (int i = 0; i < n; i++) {
            double k = peak * Math.sin(Math.PI * (i + 0.5) / n) / 90.0;
            h.run(am, s, new double[]{dir[0] * k, dir[1] * k, dir[2] * k}, 0.02);
        }
    }

    static void smoothSetupTests() {
        Random r = new Random(21);
        int ok = 0;
        final int GRIPS = 25;
        for (int g = 0; g < GRIPS; g++) {
            Hand hand = new Hand(randomRotation(r), new double[]{r.nextGaussian() * 2, r.nextGaussian() * 2, r.nextGaussian() * 2}, 300 + g);
            AirMouse am = new AirMouse();
            AirMouse.Setup s = new AirMouse.Setup();
            hand.run(am, s, STILL, 1.5);
            smooth(hand, am, s, UP, 120, 0.4);        // wave: up, down, up, down, no pauses
            smooth(hand, am, s, DOWN, 100, 0.5);
            smooth(hand, am, s, UP, 110, 0.4);
            smooth(hand, am, s, DOWN, 90, 0.5);
            hand.run(am, s, STILL, 0.5);
            if (s.step != AirMouse.Setup.DONE) { System.out.printf("  smooth grip %d progress=%.2f err=%s%n", g, s.progress(), s.error); continue; }
            am.axisU = s.resultAxisU;
            double[] vu = hand.run(am, null, new double[]{40, 0, 0}, 0.3);
            double[] vd = hand.run(am, null, new double[]{-40, 0, 0}, 0.3);
            if (vu[1] < -500 && vd[1] > 500) ok++;
            else System.out.printf("  smooth grip %d: U(%.0f,%.0f) D(%.0f,%.0f)%n", g, vu[0], vu[1], vd[0], vd[1]);
        }
        check("setup with smooth (real-hand) strokes: up/down correct for " + GRIPS + " grips (" + ok + ")", ok == GRIPS);

        // slow waves with pauses (peak 50 deg/s), a little yaw wobble mixed in: still done, up is up
        Hand h = new Hand(randomRotation(new Random(8)), new double[]{1, -1, 0.5}, 8);
        AirMouse am = new AirMouse();
        AirMouse.Setup s = new AirMouse.Setup();
        h.run(am, s, STILL, 1.0);
        double[] upW = {90, 0, 15}, downW = {-90, 0, -10};
        for (int k = 0; k < 3; k++) {
            smooth(h, am, s, upW, 50, 1.0);
            h.run(am, s, STILL, 0.4);
            smooth(h, am, s, downW, 50, 1.0);
            h.run(am, s, STILL, 0.4);
        }
        am.axisU = s.resultAxisU;
        boolean okSlow = s.step == AirMouse.Setup.DONE && h.run(am, null, new double[]{40, 0, 0}, 0.3)[1] < -500;
        check("setup: slow waves with pauses -> done, up is up", okSlow);
    }

    /** Hard UP (~44 deg), soft DOWN (~18 deg): the 90 deg mark lands after "up, down, up" (unbalanced)
     *  -> must keep collecting, not restart, and finish with up = up. */
    static void unevenEndSetupTest() {
        Random r = new Random(31);
        int ok = 0;
        for (int g = 0; g < 20; g++) {
            Hand h = new Hand(randomRotation(r), new double[]{0, 0, 0}, 500 + g);
            AirMouse am = new AirMouse();
            AirMouse.Setup s = new AirMouse.Setup();
            h.run(am, s, STILL, 1.0);
            for (int k = 0; k < 2 && s.step != AirMouse.Setup.DONE; k++) {        // up, down, up, down
                smooth(h, am, s, UP, 90, 0.8);
                smooth(h, am, s, DOWN, 40, 0.8);
            }
            if (s.step != AirMouse.Setup.DONE) continue;
            am.axisU = s.resultAxisU;
            if (h.run(am, null, new double[]{40, 0, 0}, 0.3)[1] < -500) ok++;
        }
        check("setup: hard up + soft down finishes without restarting (" + ok + "/20)", ok == 20);
    }

    static void airMouseTests() {
        smoothSetupTests();
        unevenEndSetupTest();
        Random r = new Random(7);
        int gripsOk = 0;
        final int GRIPS = 25;
        for (int g = 0; g < GRIPS; g++) {
            Hand hand = new Hand(randomRotation(r), new double[]{r.nextGaussian() * 2, r.nextGaussian() * 2, r.nextGaussian() * 2}, g);
            AirMouse am = new AirMouse();
            AirMouse.Setup setup = new AirMouse.Setup();
            hand.run(am, setup, STILL, 1.5);                      // bias is learned while still
            hand.run(am, setup, UP, 0.3);                         // stroke 1: up...
            hand.run(am, setup, STILL, 0.1);
            hand.run(am, setup, DOWN, 0.3);                       // ...and straight back (must be ignored)
            hand.run(am, setup, STILL, 1.0);
            hand.run(am, setup, UP, 0.3);                         // stroke 2
            hand.run(am, setup, STILL, 1.0);
            hand.run(am, setup, DOWN, 0.3);                       // slow return after a pause: ignored, no reset
            hand.run(am, setup, STILL, 1.0);
            if (setup.step != AirMouse.Setup.DONE) { System.out.println("  grip " + g + " setup step=" + setup.step + " err=" + setup.error); continue; }
            am.signX = setup.resultSignX;
            am.axisU = setup.resultAxisU;
            double[] vr = hand.run(am, null, new double[]{0, 0, -40}, 0.3);
            double[] vl = hand.run(am, null, new double[]{0, 0, 40}, 0.3);
            double[] vu = hand.run(am, null, new double[]{40, 0, 0}, 0.3);
            double[] vd = hand.run(am, null, new double[]{-40, 0, 0}, 0.3);
            hand.run(am, null, STILL, 1.0);
            double[] vs = hand.run(am, null, STILL, 1.0);
            boolean ok = vr[0] > 500 && Math.abs(vr[1]) < 0.15 * vr[0]
                    && vl[0] < -500 && Math.abs(vl[1]) < 0.15 * -vl[0]
                    && vu[1] < -500 && Math.abs(vu[0]) < 0.15 * -vu[1]
                    && vd[1] > 500 && Math.abs(vd[0]) < 0.15 * vd[1]
                    && vs[0] == 0 && vs[1] == 0;
            if (ok) gripsOk++;
            else System.out.printf("  grip %d: R(%.0f,%.0f) L(%.0f,%.0f) U(%.0f,%.0f) D(%.0f,%.0f) S(%.0f,%.0f)%n", g,
                    vr[0], vr[1], vl[0], vl[1], vu[0], vu[1], vd[0], vd[1], vs[0], vs[1]);
        }
        check("air mouse: right/left/up/down correct for " + GRIPS + " random grips (" + gripsOk + ")", gripsOk == GRIPS);

        // bias drift: still hand with 2.5 deg/s bias must not move after the bias is learned
        Hand h = new Hand(randomRotation(new Random(3)), new double[]{2.5, -2.5, 2.0}, 99);
        AirMouse am = new AirMouse();
        am.axisU = new double[]{1, 0, 0};
        h.run(am, null, STILL, 2.0);
        double[] v = h.run(am, null, STILL, 3.0);
        check("air mouse: no drift with gyro bias", v[0] == 0 && v[1] == 0);

        // hand stops -> cat stops immediately (next sample)
        double[] mv = h.run(am, null, new double[]{0, 0, -60}, 0.2);
        double[] st = h.run(am, null, STILL, 0.04);
        check("air mouse: stops when hand stops", Math.abs(mv[0]) > 0 && st[0] == 0 && st[1] == 0);

        // stale data -> zero
        check("air mouse: stale", am.compute(h.t + 0.6)[0] == 0);

        // a tiny wobble during setup is not taken as a stroke
        AirMouse.Setup s2 = new AirMouse.Setup();
        AirMouse am2 = new AirMouse();
        Hand h2 = new Hand(randomRotation(new Random(5)), new double[]{0, 0, 0}, 5);
        h2.run(am2, s2, STILL, 1.0);
        h2.run(am2, s2, new double[]{30, 0, 0}, 0.2);      // 30 deg/s: below stroke threshold
        check("setup ignores small wobble", s2.step != AirMouse.Setup.DONE && s2.progress() < 0.1);

        // a left/right swing (pure yaw) is not taken as an up stroke
        h2.run(am2, s2, STILL, 1.0);
        h2.run(am2, s2, RIGHT, 0.3);
        h2.run(am2, s2, STILL, 0.1);
        h2.run(am2, s2, LEFT, 0.3);
        h2.run(am2, s2, STILL, 1.0);
        check("setup ignores left/right swings", s2.progress() < 0.1);

        // up, then a stroke at 90 degrees (twisted grip) -> rejected and restarted
        h2.run(am2, s2, UP, 0.5);
        h2.run(am2, s2, STILL, 1.0);
        h2.run(am2, s2, new double[]{0, 90, 0}, 0.5);
        h2.run(am2, s2, STILL, 1.0);
        check("setup restarts when the motion is not one line", s2.progress() < 0.1 && s2.error != null && s2.step == AirMouse.Setup.STEP_UP);

        // left/right needs no setup: sign fixed by physics, right turn -> +x for any grip
        Random r3 = new Random(11);
        boolean signOk = true;
        for (int g = 0; g < 20; g++) {
            Hand hh = new Hand(randomRotation(r3), new double[]{0, 0, 0}, 100 + g);
            AirMouse a3 = new AirMouse();
            hh.run(a3, null, STILL, 1.0);
            double[] v3 = hh.run(a3, null, new double[]{0, 0, -40}, 0.3);
            if (!(v3[0] > 500)) signOk = false;
        }
        check("air mouse: right = +x without any setup (20 grips)", signOk);
    }

    static void accelTests() {
        // 19-byte packet: ax=-763 mg, ay=326, az=492, gyro 0
        byte[] b = new byte[19];
        b[0] = 1;
        b[6] = (byte) 0x05; b[7] = (byte) 0xFD;           // -763
        b[8] = (byte) 0x46; b[9] = (byte) 0x01;           // 326
        b[10] = 1;
        b[17] = (byte) 0xEC; b[18] = (byte) 0x01;         // 492
        Packet p = Packet.parseData(b);
        check("packet19 accel", p != null && p.hasAccelAxes && near(p.ax, -0.763, 1e-9) && near(p.ay, 0.326, 1e-9)
                && near(p.az, 0.492, 1e-9) && near(p.accel, Math.sqrt(0.763 * 0.763 + 0.326 * 0.326 + 0.492 * 0.492), 1e-9));

        // gravity removal at random orientations, sensor that reads 0.964 g at rest
        Random r = new Random(11);
        int ok = 0;
        for (int i = 0; i < 20; i++) {
            double[][] R = randomRotation(r);
            double[] upS = mul(R, new double[]{0, 0, 1});
            double roll = Math.toDegrees(Math.atan2(upS[1], upS[2]));
            double pitch = Math.toDegrees(Math.atan2(-upS[0], Math.hypot(upS[1], upS[2])));
            AccelTools.LinearAccel la = new AccelTools.LinearAccel();
            double t = 0;
            for (int k = 0; k < 100; k++) {            // 2 s still: learn gRest
                t += 0.02;
                la.update(upS[0] * 0.964 + r.nextGaussian() * 0.002, upS[1] * 0.964 + r.nextGaussian() * 0.002,
                        upS[2] * 0.964 + r.nextGaussian() * 0.002, roll, pitch, 0.5, t);
            }
            boolean still = la.total < 0.02;
            // 1.5 g upward hand acceleration -> accelerometer reads (1.5 + 0.964) along up
            la.update(upS[0] * 2.464, upS[1] * 2.464, upS[2] * 2.464, roll, pitch, 50, t + 0.02);
            boolean upOk = near(la.vertical, 1.5, 0.05) && la.horizontal < 0.05;
            // 2 g sideways (world X) -> horizontal 2, vertical 0
            double[] side = mul(R, new double[]{2, 0, 0});
            la.update(upS[0] * 0.964 + side[0], upS[1] * 0.964 + side[1], upS[2] * 0.964 + side[2], roll, pitch, 50, t + 0.04);
            boolean sideOk = near(la.horizontal, 2.0, 0.05) && Math.abs(la.vertical) < 0.05;
            if (still && upOk && sideOk && near(la.gRest, 0.964, 0.01)) ok++;
        }
        check("linear accel: gravity removed at 20 random orientations (" + ok + ")", ok == 20);

        // jump detector: one flick = one jump with its peak; noise and slow motion = nothing
        AccelTools.JumpDetector jd = new AccelTools.JumpDetector();
        double t = 0, fired = 0;
        int count = 0;
        double[] flick = {0.1, 0.5, 1.2, 2.0, 1.4, 0.3, -0.8, -1.2, -0.4, 0};
        for (double v : flick) { t += 0.02; double s = jd.feed(v, t); if (s > 0) { count++; fired = s; } }
        check("jump: one flick -> one jump", count == 1 && near(fired, 2.0, 1e-9));
        count = 0;
        Random nr = new Random(1);
        for (int i = 0; i < 500; i++) { t += 0.02; if (jd.feed(nr.nextGaussian() * 0.1, t) > 0) count++; }
        check("jump: no false jumps from noise", count == 0);
        count = 0;
        for (double v : flick) { t += 0.02; if (jd.feed(v, t) > 0) count++; }
        for (double v : flick) { t += 0.02; if (jd.feed(v, t) > 0) count++; }   // second flick right after (refractory 0.45 s)
        check("jump: refractory blocks double trigger", count == 1);

        AccelTools.PunchMeter pm = new AccelTools.PunchMeter();
        pm.feed(0.5, 1); pm.feed(3.2, 1.1); pm.feed(1.0, 1.2);
        check("punch: peak", near(pm.peak, 3.2, 1e-9) && near(pm.peakT, 1.1, 1e-9));
        pm.reset();
        check("punch: reset", pm.peak == 0);
    }

    /** Sensor-frame "up" after turning the wheel by theta (deg, + = right) about world Y (toward TV). */
    static double[] upAfterTurn(double[][] R, double thetaDeg) {
        double t = Math.toRadians(thetaDeg);
        return mul(R, new double[]{-Math.sin(t), 0, Math.cos(t)});
    }

    /** Like upAfterTurn, plus the top of the wheel pushed away from the player by pushDeg (about world X). */
    static double[] upAfterTurnPush(double[][] R, double thetaDeg, double pushDeg) {
        double t = Math.toRadians(thetaDeg), q = Math.toRadians(pushDeg);
        return mul(R, new double[]{-Math.sin(t) * Math.cos(q), -Math.sin(q), Math.cos(t) * Math.cos(q)});
    }

    static void steeringTests() {
        Random r = new Random(21);
        int ok = 0;
        final int GRIPS = 30;
        for (int g = 0; g < GRIPS; g++) {
            double[][] R = randomRotation(r);
            SteeringWheel sw = new SteeringWheel();
            sw.setStraight(upAfterTurn(R, 0));
            // setup step 2: wheel held turned RIGHT ~45 deg (with a little hand error: 38..52 deg)
            double held = 38 + r.nextDouble() * 14;
            if (!sw.setRightHold(upAfterTurn(R, held))) { System.out.println("  steer grip " + g + ": hold not accepted"); continue; }
            boolean good = true;
            for (double th : new double[]{-60, -30, -10, 0, 10, 30, 60, 85}) {
                double a = sw.angleDeg(upAfterTurn(R, th));
                if (Math.abs(a - th) > 1.0) { good = false; System.out.printf("  steer grip %d: %.0f -> %.1f%n", g, th, a); }
            }
            if (sw.steer(sw.angleDeg(upAfterTurn(R, 2))) != 0) good = false;          // dead zone
            if (!near(sw.steer(sw.angleDeg(upAfterTurn(R, 70))), 1, 1e-9)) good = false;  // full lock
            if (sw.steer(sw.angleDeg(upAfterTurn(R, -30))) >= 0) good = false;          // left = negative
            if (good) ok++;
        }
        check("steering wheel: angle within 1 deg for " + GRIPS + " random grips (" + ok + ")", ok == GRIPS);

        double[][] R = randomRotation(new Random(4));
        SteeringWheel sw = new SteeringWheel();
        sw.setStraight(upAfterTurn(R, 0));
        check("steering: 10 deg turn not accepted as setup", !sw.setRightHold(upAfterTurn(R, 10)));
        check("steering: 45 deg turn accepted", sw.setRightHold(upAfterTurn(R, 45)));
        check("steering: right is positive after setup", sw.angleDeg(upAfterTurn(R, 30)) > 25);
        sw.inverted = true;
        check("steering: flip key reverses direction", sw.angleDeg(upAfterTurn(R, 30)) < -25);
        check("steering: not set up -> 0", new SteeringWheel().angleDeg(new double[]{0, 0, 1}) == 0);
        // push / pull (Milo Driver gas and brake), for random grips and while turned
        Random rp = new Random(77);
        int pushOk = 0;
        for (int g = 0; g < 30; g++) {
            double[][] Rg = randomRotation(rp);
            SteeringWheel w = new SteeringWheel();
            w.setStraight(upAfterTurn(Rg, 0));
            if (!w.setRightHold(upAfterTurn(Rg, 45))) continue;
            boolean good = true;
            for (double th : new double[]{-50, 0, 35})
                for (double q : new double[]{-30, -10, 0, 15, 30}) {
                    double[] u = upAfterTurnPush(Rg, th, q);
                    if (Math.abs(w.pushDeg(u) - q) > 1.0 || Math.abs(w.angleDeg(u) - th) > 1.0) {
                        good = false;
                        System.out.printf("  push grip %d: turn %.0f push %.0f -> push %.1f angle %.1f%n", g, th, q, w.pushDeg(u), w.angleDeg(u));
                    }
                }
            if (good) pushOk++;
        }
        check("steering: push/pull angle within 1 deg, turn unaffected, 30 grips (" + pushOk + ")", pushOk == 30);
        {   // re-straighten while tilted: push is measured from the new straight grip
            double[][] Rg = randomRotation(new Random(9));
            SteeringWheel w = new SteeringWheel();
            w.setStraight(upAfterTurn(Rg, 0));
            w.setRightHold(upAfterTurn(Rg, 45));
            w.setStraight(upAfterTurnPush(Rg, 0, -20));
            check("steering: push is relative to the re-straightened grip",
                    Math.abs(w.pushDeg(upAfterTurnPush(Rg, 0, -20))) < 0.5 && Math.abs(w.pushDeg(upAfterTurnPush(Rg, 0, 0)) - 20) < 1.0);
        }
        check("steering: push not set up -> 0", new SteeringWheel().pushDeg(new double[]{0, 1, 0}) == 0);
        gravityTests();
    }

    /** Sensor turns about sensor axis w (deg/s); true up evolves by dg/dt = -w x g (sign s = firmware convention). */
    static void gravityTests() {
        for (int s : new int[]{1, -1}) {
            GravityFilter f = new GravityFilter();
            double[] g = {0, -1, 0};
            double dt = 0.02, maxErr = 0, shakeErr = 0;
            Random r = new Random(7);
            for (int i = 0; i < 1500; i++) {
                double t = i * dt;
                double[] w = {120 * Math.sin(t * 2.1), 60 * Math.sin(t * 1.3 + 1), 90 * Math.sin(t * 0.7 + 2)};   // deg/s
                double k = Math.toRadians(1) * s;
                double[] n = {g[0] - (w[1] * k * g[2] - w[2] * k * g[1]) * dt,
                              g[1] - (w[2] * k * g[0] - w[0] * k * g[2]) * dt,
                              g[2] - (w[0] * k * g[1] - w[1] * k * g[0]) * dt};
                double nn = Math.sqrt(n[0] * n[0] + n[1] * n[1] + n[2] * n[2]);
                g = new double[]{n[0] / nn, n[1] / nn, n[2] / nn};
                boolean shake = i > 1200 && i < 1300;                    // 2 s of shaking: accel is useless
                double[] a = shake ? new double[]{2.5 * g[0] + 0.5 * r.nextGaussian(), 2.5 * g[1] + 0.5 * r.nextGaussian(), 2.5 * g[2]}   // ~2.5 g jolts
                                   : new double[]{g[0] + 0.03 * r.nextGaussian(), g[1] + 0.03 * r.nextGaussian(), g[2] + 0.03 * r.nextGaussian()};
                double[] u = f.update(w[0], w[1], w[2], a[0], a[1], a[2], dt);
                double e = SteeringWheel.angleBetween(u, g);
                if (i > 600 && !shake) maxErr = Math.max(maxErr, e);
                if (shake) shakeErr = Math.max(shakeErr, e);
            }
            check(String.format("gravity filter (gyro sign %+d): picks the sign, tracks within 4 deg (%.1f), shaking within 8 deg (%.1f)",
                    s, maxErr, shakeErr), f.sign() == s && maxErr < 4 && shakeErr < 8);
        }
    }

    /** Runs one frame of FlickAim with pointer motion v (px/s down) and returns true on a click. */
    static boolean flickFrame(FlickAim f, double t, double ry, float[] cur, double dt) {
        boolean frozen = f.beforeMove(t, ry, 0, true, cur[0], cur[1]);
        float ox = cur[0], oy = cur[1];
        if (!frozen) cur[1] += (float) (ry * 40 * dt);          // gain 40 px/deg like the air mouse
        return f.afterMove(t, ry, true, ox, oy);
    }

    static void flickTests() {
        double dt = 1 / 60.0;
        // aim at (500, 500), raise Milo X fast (pointer jumps up), then strike down: the click is at the aim
        FlickAim f = new FlickAim();
        float[] cur = {500, 500};
        double t = 0;
        int clicks = 0;
        float cx = 0, cy = 0;
        for (int i = 0; i < 20; i++, t += dt) flickFrame(f, t, 0, cur, dt);                 // calm
        for (int i = 0; i < 8; i++, t += dt) flickFrame(f, t, -200, cur, dt);              // wind-up
        for (int i = 0; i < 8; i++, t += dt) if (flickFrame(f, t, 200, cur, dt)) { clicks++; cx = f.aimX; cy = f.aimY; }
        for (int i = 0; i < 30; i++, t += dt) if (flickFrame(f, t, 0, cur, dt)) clicks++;
        check(String.format("flick: wind-up + strike = 1 click at the aim (%d at %.0f,%.0f)", clicks, cx, cy),
                clicks == 1 && Math.abs(cx - 500) < 1 && Math.abs(cy - 500) < 1);
        // slow aiming down (50 deg/s) never clicks
        f = new FlickAim();
        cur = new float[]{500, 300};
        clicks = 0;
        for (int i = 0; i < 60; i++, t += dt) if (flickFrame(f, t, 50, cur, dt)) clicks++;
        check("flick: slow aiming down does not click", clicks == 0 && cur[1] > 300);
        // two strikes in a row = two clicks
        f = new FlickAim();
        cur = new float[]{800, 600};
        clicks = 0;
        for (int k = 0; k < 2; k++) {
            for (int i = 0; i < 20; i++, t += dt) flickFrame(f, t, 0, cur, dt);
            for (int i = 0; i < 6; i++, t += dt) if (flickFrame(f, t, 180, cur, dt)) clicks++;
        }
        check("flick: two strikes = two clicks (" + clicks + ")", clicks == 2);
    }

    static void sliceTests() {
        check("slice through the middle", SliceMath.segmentHitsCircle(0, 100, 200, 100, 100, 100, 40));
        check("slice grazes the edge", SliceMath.segmentHitsCircle(0, 139, 200, 139, 100, 100, 40));
        check("slice misses above", !SliceMath.segmentHitsCircle(0, 145, 200, 145, 100, 100, 40));
        check("slice ends before the fruit", !SliceMath.segmentHitsCircle(0, 100, 50, 100, 100, 100, 40));
        check("slice starts inside", SliceMath.segmentHitsCircle(100, 100, 300, 300, 100, 100, 40));
        check("slice zero-length point", SliceMath.segmentHitsCircle(110, 100, 110, 100, 100, 100, 40)
                && !SliceMath.segmentHitsCircle(200, 100, 200, 100, 100, 100, 40));
        check("swing speed", near(SliceMath.speed(0, 0, 30, 40, 0.05), 1000, 1e-9) && SliceMath.speed(0, 0, 1, 1, 0) == 0);
        SliceMath.Combo c = new SliceMath.Combo();
        check("combo counts one swing", c.cut(1.0) == 1 && c.cut(1.1) == 2 && c.cut(1.3) == 3);
        check("combo not ended yet", c.endedSwing(1.5) == 0);
        check("combo ends with its count", c.endedSwing(1.7) == 3 && c.endedSwing(1.8) == 0);
        check("combo new swing restarts", c.cut(3.0) == 1);
        check("combo bonus from 3", SliceMath.swingBonus(2) == 0 && SliceMath.swingBonus(3) == 3 && SliceMath.swingBonus(5) == 5);
    }

    static void melodyTests() {
        check("note names", Melody.parseNote("C4") == 60 && Melody.parseNote("A4") == 69 && Melody.parseNote("G3") == 55
                && Melody.parseNote("F#4") == 66 && Melody.parseNote("C5") == 72);
        int[] lanes = Melody.lanesFor(new int[]{60, 62, 64, 65, 67, 69, 60});
        check("lanes low to high", lanes[0] == 0 && lanes[5] == 3 && lanes[6] == 0);
        boolean mono = true;
        for (int i = 1; i < 6; i++) mono &= lanes[i] >= lanes[i - 1];
        check("lanes never go down with pitch", mono);
        for (Melody.Song s : Melody.SONGS) {
            boolean ok = s.midi.length == s.lane.length && s.midi.length > 10;
            for (int i = 0; i < s.midi.length; i++) {
                ok &= s.lane[i] >= 0 && s.lane[i] < Melody.LANES && Melody.solfege(s.midi[i]) >= 0;
                if (i > 0) ok &= s.time(i) > s.time(i - 1);
            }
            boolean[] used = new boolean[Melody.LANES];
            for (int l : s.lane) used[l] = true;
            check("song " + s.name + " notes and lanes", ok && used[0] && used[1] && used[2] && used[3]);
            check("song " + s.name + " chord per 2 beats", s.chordRoot.length * 2 == (int) Math.ceil(s.lengthBeats)
                    && s.lengthBeats % 4 == 0);
        }
        check("judge windows", Melody.judge(0.05) == Melody.PERFECT && Melody.judge(-0.15) == Melody.GOOD
                && Melody.judge(0.2) == Melody.MISS);
        Melody.Band b = new Melody.Band();
        for (int i = 0; i < 3; i++) b.hit();
        check("band melody only at 3", b.layer == 0 && b.toNext() == 1);
        b.hit();
        check("band bass at 4", b.layer == 1);
        for (int i = 0; i < 10; i++) b.hit();
        check("band full at 14", b.layer == 3 && b.toNext() == 0 && b.bestStreak == 14);
        b.miss();
        check("miss drops one layer", b.layer == 2 && b.streak == 0 && b.bestStreak == 14);
        check("stars", Melody.stars(19, 20) == 3 && Melody.stars(16, 20) == 2 && Melody.stars(10, 20) == 1
                && Melody.stars(9, 20) == 0 && Melody.stars(0, 0) == 0);
        Melody.Flick f = new Melody.Flick();
        check("flick slow is nothing", f.update(800, 0, 0.00) == -1);
        check("flick right", f.update(2000, 300, 0.02) == 3);
        check("flick fires once", f.update(2200, 0, 0.04) == -1);
        f.update(100, 0, 0.15);
        check("flick return is ignored", f.update(-2000, 0, 0.2) == -1);
        f.update(0, 0, 0.6);
        check("flick left later", f.update(-2000, 0, 0.65) == 0);
        f.update(0, 0, 1.0);
        check("flick up (y down)", f.update(100, -1800, 1.1) == 2);
        f.update(0, 0, 1.5);
        check("flick down", f.update(0, 1800, 1.6) == 1);
    }

    static void pitchTrackerTests() {
        // the user's real hum, window by window (Milo X recording): ~122 Hz, clarity 0.17-0.56
        PitchTracker t = new PitchTracker();
        check("tracker clear window at once", near(t.update(121.8, 0.10, true), 121.8, 1e-9));
        t.reset();
        check("tracker unclear first window waits", t.update(121.9, 0.32, true) == 0);
        check("tracker unclear but agreeing is accepted", near(t.update(122.8, 0.45, true), 122.8, 1e-9));
        check("tracker keeps going", near(t.update(121.8, 0.42, true), 121.8, 1e-9));
        check("tracker too unclear is bridged once", near(t.update(121.8, 0.56, true), 121.8, 1e-9));
        check("tracker two misses end it", t.update(0, 1.0, true) == 0);
        PitchTracker lo = new PitchTracker();
        lo.update(70, 0.05, true);
        check("tracker ignores the 70 Hz edge (mains hum)", lo.update(71, 0.05, true) == 0);
        // room noise from the same recording: candidates that never agree
        PitchTracker n = new PitchTracker();
        double[][] noise = {{130.7, .78}, {206.8, .25}, {72.9, .45}, {159.2, .39}, {142.1, .64}, {151.7, .44},
                {163.3, .78}, {282.9, .54}, {258.8, .28}, {73.4, .72}, {170.4, .55}, {193.2, .53}, {189.4, .86}};
        int got = 0;
        for (double[] w : noise) if (n.update(w[0], w[1], true) > 0) got++;
        check("tracker ignores room noise", got == 0);
        PitchTracker q = new PitchTracker();
        check("tracker needs loudness", q.update(122, 0.05, false) == 0);
    }

    static void notesTests() {
        check("notes A4 = 69", near(Notes.midi(440), 69, 1e-9));
        check("notes C4 = 261.63", near(Notes.hz(60), 261.6256, 1e-3));
        check("notes A any octave", near(Notes.centsFromClass(220, 9), 0, 1e-6) && near(Notes.centsFromClass(880, 9), 0, 1e-6));
        check("notes sharp is positive", near(Notes.centsFromClass(Notes.hz(69.3), 9), 30, 1e-6));
        check("notes flat is negative", near(Notes.centsFromClass(Notes.hz(68.6), 9), -40, 1e-6));
        check("notes nearest octave wins", near(Notes.centsFromClass(Notes.hz(64), 0), 400, 1e-6)
                && near(Notes.centsFromClass(Notes.hz(67), 0), -500, 1e-6));     // G is 5 below the next C
        check("notes no pitch", Double.isNaN(Notes.centsFromClass(0, 0)) && Notes.nearestClass(0) == -1);
        check("notes names", Notes.nearestName(261.63).equals("C") && Notes.nearestName(277.18).equals("C#")
                && Notes.nearestClass(493.88) == 11);
        check("notes scale", Notes.SCALE.length == 7 && Notes.SOLFEGE_FA.length == 7 && Notes.SCALE[4] == 7);
    }

    static void voiceTests() {
        VoiceLevel v = new VoiceLevel();
        double lv = 0;
        for (int i = 0; i < 100; i++) lv = v.update(50 + (i % 3), 0.04);       // quiet room ~50 mV
        check("voice quiet is ~0", lv < 0.05);
        check("voice floor learned", near(v.floor, 50, 3));
        for (int i = 0; i < 10; i++) lv = v.update(400, 0.04);                   // a shout
        check("voice loud pushes", lv > 1.0);
        for (int i = 0; i < 25; i++) v.update(400, 0.04);                        // 1 s of shouting
        check("voice shout does not lift the floor much", v.floor < 60);
        lv = v.update(50, 0.04);
        check("voice back to quiet", lv < 0.05);
        double mid = 0;
        for (int i = 0; i < 5; i++) mid = v.update(220, 0.04);                   // half as loud
        check("voice half loud is in between", mid > 0.3 && mid < 1.0);
        VoiceLevel w = new VoiceLevel();
        for (int i = 0; i < 50; i++) w.update(80, 0.04);
        for (int i = 0; i < 50; i++) w.update(30, 0.04);                         // the room got quieter
        check("voice floor follows down fast", w.floor < 35);
        check("voice ignores bad input", w.update(-1, 0.04) == w.level && w.update(Double.NaN, 0.04) == w.level);
    }

    public static void main(String[] a) {
        // wrap
        check("wrap 190", near(MotionProcessor.wrap180(190), -170, 1e-9));
        check("wrap -190", near(MotionProcessor.wrap180(-190), 170, 1e-9));
        check("wrap 180", near(MotionProcessor.wrap180(180), -180, 1e-9));
        check("wrap 540", near(MotionProcessor.wrap180(540), -180, 1e-9));
        // deadzone
        check("dz inside", MotionProcessor.applyDeadzone(3.9, 4) == 0);
        check("dz outside", near(MotionProcessor.applyDeadzone(-10, 4), -6, 1e-9));
        // diagonal normalized, no cross drift
        double[] v = MotionProcessor.tiltToVector(30, 30, 4, 30);
        check("diag norm", near(Math.hypot(v[0], v[1]), 1, 1e-9));
        check("no cross drift", MotionProcessor.tiltToVector(30, 2, 4, 30)[1] == 0);
        // direction
        check("dir left", MotionProcessor.directionName(-1, 0).equals("LEFT"));
        check("dir up", MotionProcessor.directionName(0, -1).equals("UP"));
        check("dir stop", MotionProcessor.directionName(0.01, 0.01).equals("STOP"));
        check("dir down-right", MotionProcessor.directionName(0.7, 0.7).equals("DOWN-RIGHT"));
        // speed limit
        double[] s = MotionProcessor.limitSpeed(300, 400, 250);
        check("limit", near(Math.hypot(s[0], s[1]), 250, 1e-9));
        // calibration across wrap
        List<double[]> cal = new ArrayList<>();
        cal.add(new double[]{179.5, 2}); cal.add(new double[]{-179.5, 2.2}); cal.add(new double[]{180, 1.8});
        double[] c = MotionProcessor.calibrateCenter(cal);
        check("calib wrap", near(Math.abs(MotionProcessor.wrap180(c[0] - 180)), 0, 0.5) && c[2] < 1);

        // still with noise -> no motion
        MotionProcessor p = new MotionProcessor();
        double t = calibrated(p, 0, 0)[0];
        Random rng = new Random(42);
        boolean still = true;
        for (int i = 0; i < 250; i++) {
            t += 0.02;
            p.update(rng.nextGaussian() * 0.8, rng.nextGaussian() * 0.8, t);
            double[] o = p.compute(t);
            if (o[0] != 0 || o[1] != 0) still = false;
        }
        check("still no motion", still);

        // tilt directions
        String[][] cases = {{"-30", "0", "LEFT"}, {"30", "0", "RIGHT"}, {"0", "-30", "UP"}, {"0", "30", "DOWN"}};
        for (String[] cs : cases) {
            MotionProcessor q = new MotionProcessor();
            double tt = calibrated(q, 0, 0)[0];
            tt = feed(q, Double.parseDouble(cs[0]), Double.parseDouble(cs[1]), tt, 0.5);
            double[] o = q.compute(tt);
            check("tilt " + cs[2], q.direction().equals(cs[2]) && near(Math.hypot(o[0], o[1]), q.maxSpeed, q.maxSpeed * 0.02));
        }

        // wrap-around center at 179
        MotionProcessor w = new MotionProcessor();
        double tw = calibrated(w, 179, 0)[0];
        boolean ok = true;
        for (int i = 0; i < 100; i++) {
            tw += 0.02;
            w.update(MotionProcessor.wrap180(179 + (rng.nextDouble() * 4 - 2)), 0, tw);
            double[] o = w.compute(tw);
            if (o[0] != 0 || o[1] != 0) ok = false;
        }
        tw = feed(w, MotionProcessor.wrap180(209), 0, tw, 0.5);
        w.compute(tw);
        check("wrap center still", ok);
        check("wrap center right", w.direction().equals("RIGHT") && near(w.offX, 30, 1));

        // invert
        MotionProcessor inv = new MotionProcessor();
        inv.invertX = true; inv.invertY = true;
        double ti = calibrated(inv, 0, 0)[0];
        ti = feed(inv, -30, -30, ti, 0.5);
        double[] oi = inv.compute(ti);
        check("invert", oi[0] > 0 && oi[1] > 0);

        // stale stops
        check("stale", inv.compute(ti + 0.6)[0] == 0 && inv.isStale(ti + 0.6));

        // stop quickly after returning to center
        MotionProcessor st = new MotionProcessor();
        double ts = calibrated(st, 0, 0)[0];
        ts = feed(st, 30, 0, ts, 0.5);
        int stopMs = -1;
        for (int i = 0; i < 50; i++) {
            ts += 0.02;
            st.update(0, 0, ts);
            double[] o = st.compute(ts);
            if (o[0] == 0 && o[1] == 0 && stopMs < 0) stopMs = i * 20;
        }
        check("stop <= 200ms", stopMs >= 0 && stopMs <= 200);

        // packet decode
        byte[] b = {5, 0, (byte) 0xE2, 0x04, (byte) 0x34, (byte) 0xFC, 21, 0, (byte) 0xE8, 0x03, 1};
        Packet pk = Packet.parseData(b);
        check("packet", pk != null && pk.seq == 5 && near(pk.roll, 12.5, 1e-9) && near(pk.pitch, -9.72, 1e-9)
                && near(pk.gyro, 2.1, 1e-9) && near(pk.accel, 1.0, 1e-9) && pk.sensorOk);
        check("packet short", Packet.parseData(new byte[5]) == null);
        check("packet null", Packet.parseData(null) == null);
        byte[] bad = {0, 0, 0, 0, (byte) 0xE0, 0x2E, 0, 0, 0, 0, 1};   // pitch = 120.00 deg
        check("packet out of range", Packet.parseData(bad) == null);
        check("pong", Packet.pongId(new byte[]{1, 42, 0, 0, 0}) == 42 && Packet.pongId(new byte[]{2, 1, 1, 1}) == -1);

        // world
        World wd = new World(1920, 1080, 1);
        double x0 = wd.x;
        wd.step(-600, 0, 0.05);
        check("world move", near(wd.x, x0 - 30, 1e-9));
        for (int i = 0; i < 100; i++) wd.step(-600, 0, 0.1);
        check("world wall", wd.x == World.CAT_R);
        wd.starX = wd.x + 60; wd.starY = wd.y;
        for (int i = 0; i < 10; i++) wd.step(600, 0, 0.02);
        check("world star", wd.score == 1);

        // packet with gyro axes (17 bytes)
        byte[] b17 = new byte[17];
        System.arraycopy(b, 0, b17, 0, 11);
        b17[11] = (byte) 0xF4; b17[12] = 0x01;              // gx = 500 -> 50.0
        b17[13] = (byte) 0x0C; b17[14] = (byte) 0xFE;       // gy = -500 -> -50.0
        b17[15] = 5; b17[16] = 0;                           // gz = 0.5
        Packet p17 = Packet.parseData(b17);
        check("packet17", p17 != null && p17.hasGyroAxes && near(p17.gx, 50, 1e-9) && near(p17.gy, -50, 1e-9) && near(p17.gz, 0.5, 1e-9));
        check("packet11 no gyro", !pk.hasGyroAxes);

        airMouseTests();
        accelTests();
        steeringTests();
        voiceTests();
        notesTests();
        pitchTrackerTests();
        sliceTests();
        flickTests();
        melodyTests();

        System.out.println("Java tests: " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }
}
