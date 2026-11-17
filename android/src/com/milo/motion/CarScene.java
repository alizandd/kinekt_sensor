package com.milo.motion;

import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.view.KeyEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/**
 * Milo Racer: hold the sensor like a steering wheel. Top-down road, dodge traffic, collect stars.
 * One-time setup (saved): hold straight, then turn right once. Remote: OK = re-straighten,
 * Left/Right = steer (comparison), Up = redo the steering setup.
 */
public final class CarScene implements Scene {
    private static final int SETUP_STRAIGHT = 0, SETUP_RIGHT = 1, READY = 2, RUN = 3, CRASH = 4;
    private static final float ROAD_L = 510, ROAD_R = 1410, CAR_W = 110, CAR_H = 190, CAR_Y = 840;
    private static final int[] TRAFFIC_COLORS = {Color.rgb(90, 160, 255), Color.rgb(255, 120, 110),
            Color.rgb(170, 120, 255), Color.rgb(250, 200, 80), Color.rgb(120, 220, 200)};

    private final SharedPreferences prefs;
    private final SteeringWheel wheel = new SteeringWheel();
    private boolean movedSinceStep = false;     // step 1 needs a pick-up first (not "lying on the table")
    private double turnNow = 0;                 // live turn angle during setup step 2
    private final Random rng = new Random();
    private final List<float[]> cars = new ArrayList<>();   // {x, y, color index, own speed}
    private final List<float[]> stars = new ArrayList<>();  // {x, y}
    private int state;
    private double stateT = 0, stillSince = -1, lastT = -1;
    private double[] up = {0, 0, 1};
    private double angle = 0, steer = 0, remoteSteer = 0;
    private float carX = (ROAD_L + ROAD_R) / 2;
    private double speed = 520, distance = 0, nextCar = 1.0, nextStar = 2.0, best;
    private int starCount = 0;
    private boolean newBest = false;
    private String setupMsg = null;
    private double invertedAt = -10;
    private double[] steadyRef = null;
    private double steadySince = 0, steadyFor = 0, liveGyro = 0;

    public CarScene(SharedPreferences prefs) {
        this.prefs = prefs;
        best = prefs.getFloat("carBest", 0);
        if (prefs.contains("carU0")) {
            wheel.u0 = new double[]{prefs.getFloat("carU0", 0), prefs.getFloat("carU1", 0), prefs.getFloat("carU2", 1)};
            wheel.f0 = new double[]{prefs.getFloat("carF0", 0), prefs.getFloat("carF1", 1), prefs.getFloat("carF2", 0)};
        }
        wheel.inverted = prefs.getBoolean("carInv", false);
        if (!prefs.getBoolean("carSetupV2", false)) { wheel.u0 = null; wheel.f0 = null; }   // old stroke-based setup: redo
        state = wheel.isSetUp() ? READY : SETUP_STRAIGHT;
    }

    private void go(int s, double t) { state = s; stateT = t; }

    private void saveWheel() {
        prefs.edit().putFloat("carU0", (float) wheel.u0[0]).putFloat("carU1", (float) wheel.u0[1]).putFloat("carU2", (float) wheel.u0[2])
                .putFloat("carF0", (float) wheel.f0[0]).putFloat("carF1", (float) wheel.f0[1]).putFloat("carF2", (float) wheel.f0[2])
                .putBoolean("carInv", wheel.inverted).putBoolean("carSetupV2", true).apply();
        android.util.Log.i("MiloBle", String.format(Locale.US, "racer wheel saved u0=(%.2f,%.2f,%.2f) f0=(%.2f,%.2f,%.2f) inverted=%b",
                wheel.u0[0], wheel.u0[1], wheel.u0[2], wheel.f0[0], wheel.f0[1], wheel.f0[2], wheel.inverted));
    }

    private void startSetup() {
        movedSinceStep = false;
        stillSince = -1;
        setupMsg = null;
        state = SETUP_STRAIGHT;
    }

    private void restart(double t) {
        cars.clear();
        stars.clear();
        carX = (ROAD_L + ROAD_R) / 2;
        speed = 520;
        distance = 0;
        starCount = 0;
        nextCar = 1.0;
        nextStar = 2.0;
        newBest = false;
        go(RUN, t);
    }

    @Override public void onSample(Packet p, double t, AccelTools.LinearAccel la) {
        double dt = lastT < 0 ? 0.02 : Math.max(0, Math.min(0.1, t - lastT));
        lastT = t;
        up = AirMouse.upFromAngles(p.roll, p.pitch);
        // "Steady" = orientation stays within 3 deg for a while. Works in a hand (tremor is fine),
        // unlike strict gyro/accel thresholds, which a hand-held sensor never meets.
        if (steadyRef == null || SteeringWheel.angleBetween(up, steadyRef) > 3.0 || p.gyro > 40) {
            steadyRef = up.clone();
            steadySince = t;
        }
        steadyFor = t - steadySince;
        liveGyro = p.gyro;
        switch (state) {
            case SETUP_STRAIGHT:
                if (p.gyro > 20) movedSinceStep = true;          // the sensor was picked up / handled
                if (movedSinceStep && steadyFor > 0.7) {
                    wheel.setStraight(up);
                    steadyRef = null;                            // step 2 needs a new steady pose
                    setupMsg = null;
                    go(SETUP_RIGHT, t);
                }
                break;
            case SETUP_RIGHT:
                turnNow = SteeringWheel.angleBetween(up, wheel.u0);
                if (steadyFor > 0.5 && turnNow >= SteeringWheel.MIN_SETUP_TURN_DEG && wheel.setRightHold(up)) {
                    wheel.inverted = false;
                    saveWheel();
                    setupMsg = null;
                    go(READY, t);
                } else {
                    setupMsg = steadyFor > 0.5 && turnNow > 5 ? "Turn a bit more" : null;
                }
                break;
            default:
                angle = wheel.angleDeg(up);
                steer = wheel.steer(angle);
                break;
        }
    }

    @Override public void onOk(double now) {
        switch (state) {
            case SETUP_STRAIGHT:                                   // remote fallback: take this pose as straight
                wheel.setStraight(up);
                steadyRef = null;
                setupMsg = null;
                go(SETUP_RIGHT, now);
                break;
            case SETUP_RIGHT:                                      // remote fallback: take this pose as "turned right"
                if (wheel.setRightHold(up)) { wheel.inverted = false; saveWheel(); setupMsg = null; go(READY, now); }
                else setupMsg = "Turn more first (at least 15°), then OK";
                break;
            case READY: restart(now); break;
            case CRASH: if (now - stateT > 0.8) restart(now); break;
            default: wheel.setStraight(up); saveWheel(); break;   // re-straighten: current grip = centre
        }
    }

    @Override public boolean onKey(int code, boolean down) {
        if (code == KeyEvent.KEYCODE_DPAD_LEFT) { remoteSteer = down ? -1 : 0; return true; }
        if (code == KeyEvent.KEYCODE_DPAD_RIGHT) { remoteSteer = down ? 1 : 0; return true; }
        if (code == KeyEvent.KEYCODE_DPAD_UP && down) {          // redo the steering setup
            startSetup();
            return true;
        }
        if (code == KeyEvent.KEYCODE_DPAD_DOWN) {                // flip steering direction (saved)
            if (down && wheel.isSetUp()) {
                wheel.inverted = !wheel.inverted;
                saveWheel();
                invertedAt = lastT;
            }
            return true;
        }
        return false;
    }

    @Override public void update(double now, double dt) {
        dt = Math.min(dt, 0.05);
        if (state == READY && now - stateT > 2.5) restart(now);  // no button needed to start
        if (state == CRASH && now - stateT > 3.0) restart(now);
        if (state != RUN) return;
        double s = remoteSteer != 0 ? remoteSteer : steer;
        carX = (float) MotionProcessor.clamp(carX + s * 1000 * dt, ROAD_L + CAR_W / 2 + 10, ROAD_R - CAR_W / 2 - 10);
        speed = Math.min(1350, speed + 16 * dt);
        distance += speed * dt;

        nextCar -= dt;
        if (nextCar <= 0) {
            int lane = rng.nextInt(3);
            float x = ROAD_L + 150 + lane * 300;
            cars.add(new float[]{x, -CAR_H, rng.nextInt(TRAFFIC_COLORS.length), (float) (180 + rng.nextInt(160))});
            nextCar = (0.7 + rng.nextDouble() * 0.9) * 600 / speed + 0.25;
        }
        nextStar -= dt;
        if (nextStar <= 0) {
            stars.add(new float[]{ROAD_L + 80 + rng.nextFloat() * (ROAD_R - ROAD_L - 160), -60});
            nextStar = 1.2 + rng.nextDouble() * 1.5;
        }
        for (int i = cars.size() - 1; i >= 0; i--) {
            float[] c = cars.get(i);
            c[1] += (float) ((speed - c[3]) * dt);
            if (c[1] > Gfx.H + CAR_H) cars.remove(i);
            else if (Math.abs(c[0] - carX) < CAR_W - 18 && Math.abs(c[1] - CAR_Y) < CAR_H - 24) {
                double score = distance / 50.0 + starCount * 25;
                newBest = score > best;
                if (newBest) { best = score; prefs.edit().putFloat("carBest", (float) best).apply(); }
                go(CRASH, now);
                return;
            }
        }
        for (int i = stars.size() - 1; i >= 0; i--) {
            float[] st = stars.get(i);
            st[1] += (float) (speed * dt);
            if (st[1] > Gfx.H + 60) stars.remove(i);
            else if (Math.hypot(st[0] - carX, st[1] - CAR_Y) < 90) { starCount++; stars.remove(i); }
        }
    }

    private double score() { return distance / 50.0 + starCount * 25; }

    @Override public void draw(Canvas c, double now, Gfx g) {
        // grass + trees
        g.p.setStyle(Paint.Style.FILL);
        g.p.setColor(Color.rgb(40, 90, 55));
        c.drawRect(0, 0, ROAD_L, Gfx.H, g.p);
        c.drawRect(ROAD_R, 0, Gfx.W, Gfx.H, g.p);
        float off = (float) (distance % 260);
        g.p.setColor(Color.rgb(30, 120, 60));
        for (float y = -260 + off; y < Gfx.H; y += 260) {
            c.drawCircle(ROAD_L - 140, y, 55, g.p);
            c.drawCircle(ROAD_R + 160, y + 120, 60, g.p);
        }
        // road
        g.p.setColor(Color.rgb(55, 58, 66));
        c.drawRect(ROAD_L, 0, ROAD_R, Gfx.H, g.p);
        g.p.setColor(Color.WHITE);
        c.drawRect(ROAD_L, 0, ROAD_L + 10, Gfx.H, g.p);
        c.drawRect(ROAD_R - 10, 0, ROAD_R, Gfx.H, g.p);
        float dash = (float) (distance % 140);
        g.p.setColor(Color.rgb(230, 230, 230));
        for (int lane = 1; lane < 3; lane++) {
            float x = ROAD_L + lane * 300;
            for (float y = -140 + dash; y < Gfx.H; y += 140) c.drawRect(x - 5, y, x + 5, y + 70, g.p);
        }
        // stars, traffic, player
        for (float[] st : stars) {
            g.p.setColor(Color.rgb(255, 220, 100));
            c.drawCircle(st[0], st[1], 34, g.p);
            g.text(c, "★", st[0], st[1] + 15, 44, Color.rgb(128, 86, 13), Paint.Align.CENTER, true);
        }
        for (float[] car : cars) drawCar(c, g, car[0], car[1], TRAFFIC_COLORS[(int) car[2]], 0, false);
        double s = remoteSteer != 0 ? remoteSteer : steer;
        drawCar(c, g, carX, CAR_Y, Color.rgb(244, 160, 70), (float) (s * 14), true);

        // HUD
        g.panel(c, 30, 130, 470, 330, Gfx.PANEL, 18);
        g.text(c, "MILO RACER", 60, 185, 40, Gfx.WHITE, Paint.Align.LEFT, true);
        g.text(c, String.format(Locale.US, "%.0f", state == RUN || state == CRASH ? score() : 0), 60, 255, 60, Gfx.YELLOW, Paint.Align.LEFT, true);
        g.text(c, String.format(Locale.US, "★ %d   best %.0f", starCount, best), 60, 305, 28, Gfx.MUTED, Paint.Align.LEFT, false);
        g.text(c, String.format(Locale.US, "%3.0f km/h", speed / 9), Gfx.W - 60, 190, 44, Gfx.WHITE, Paint.Align.RIGHT, true);
        drawWheel(c, g, Gfx.W - 230, 860, 120, (float) (remoteSteer != 0 ? remoteSteer * 60 : angle));

        String big = null, fa = null, sub = null;
        int col = Gfx.YELLOW;
        switch (state) {
            case SETUP_STRAIGHT:
                big = movedSinceStep ? "Hold it straight and still..." : "Pick up the sensor like a steering wheel";
                fa = "سنسور را مثل فرمان بردار و صاف نگه دار";   // سنسور را مثل فرمان بردار و صاف نگه دار
                sub = "Setup 1/2: straight wheel";
                break;
            case SETUP_RIGHT:
                big = String.format(Locale.US, "Turn RIGHT about 45° and HOLD  ↻   (%.0f°)", turnNow);
                fa = "فرمان را به راست بچرخان و نگه دار";   // فرمان را به راست بچرخان و نگه دار
                sub = setupMsg != null ? setupMsg : "Setup 2/2: hold the turn still for a moment";
                break;
            case READY:
                big = "Turn to steer!";
                fa = "برای رانندگی فرمان را بچرخان";   // برای رانندگی فرمان را بچرخان
                sub = String.format(Locale.US, "Starting in %.0f...", Math.max(0, 2.5 - (now - stateT)) + 0.49);
                col = Gfx.GREEN;
                break;
            case CRASH:
                big = newBest ? "NEW BEST!" : "CRASH!";
                fa = String.format(Locale.US, "%.0f", score());
                sub = "Restarting...   (OK = now)";
                col = newBest ? Gfx.GREEN : Gfx.RED;
                break;
            default: break;
        }
        if (big != null) {
            g.panel(c, 380, 330, Gfx.W - 380, 640, Color.argb(215, 8, 16, 26), 28);
            g.text(c, big, Gfx.W / 2, 430, 58, col, Paint.Align.CENTER, true);
            g.textFa(c, fa, Gfx.W / 2, 510, 46, Gfx.WHITE);
            g.text(c, sub, Gfx.W / 2, 590, 32, setupMsg != null ? Gfx.YELLOW : Gfx.MUTED, Paint.Align.CENTER, true);
        }
        if (state == SETUP_STRAIGHT || state == SETUP_RIGHT) {      // live feedback: what the sensor sees
            double need = state == SETUP_STRAIGHT ? 0.7 : 0.5;
            boolean ready = state == SETUP_STRAIGHT ? movedSinceStep : turnNow >= SteeringWheel.MIN_SETUP_TURN_DEG;
            float bl = 660, br = Gfx.W - 660, bt = 655;
            g.panel(c, 380, bt - 14, Gfx.W - 380, bt + 84, Color.argb(215, 8, 16, 26), 18);
            g.panel(c, bl, bt, br, bt + 26, Color.argb(160, 40, 60, 80), 12);
            float f = (float) Math.min(1, steadyFor / need);
            g.panel(c, bl, bt, bl + (br - bl) * f, bt + 26, ready ? Gfx.GREEN : Gfx.MUTED, 12);
            g.text(c, String.format(Locale.US, "steady %.1fs   gyro %.0f°/s   %s   (OK = confirm this step)", steadyFor, liveGyro,
                    state == SETUP_STRAIGHT ? (movedSinceStep ? "picked up ✓" : "waiting for pick-up")
                            : String.format(Locale.US, "turn %.0f° / need 15°", turnNow)),
                    Gfx.W / 2, bt + 66, 26, Gfx.WHITE, Paint.Align.CENTER, false);
        }
        if (lastT - invertedAt < 2.0)
            g.text(c, wheel.inverted ? "Steering direction: FLIPPED" : "Steering direction: normal", Gfx.W / 2, 290, 40,
                    Gfx.YELLOW, Paint.Align.CENTER, true);
        g.panel(c, 250, Gfx.H - 62, Gfx.W - 400, Gfx.H - 8, Color.argb(190, 8, 16, 26), 14);
        g.text(c, "Turn = steer   OK = straighten   ◀▶ = remote   ▲ = redo setup   ▼ = flip direction   BACK = games",
                (Gfx.W - 150) / 2, Gfx.H - 26, 22, Color.rgb(200, 210, 220), Paint.Align.CENTER, false);
    }

    private void drawCar(Canvas c, Gfx g, float x, float y, int color, float tiltDeg, boolean milo) {
        c.save();
        c.rotate(tiltDeg, x, y);
        g.panel(c, x - CAR_W / 2 - 8, y - CAR_H / 2 + 28, x - CAR_W / 2 + 4, y - CAR_H / 2 + 70, Color.rgb(25, 25, 30), 4);   // wheels
        g.panel(c, x + CAR_W / 2 - 4, y - CAR_H / 2 + 28, x + CAR_W / 2 + 8, y - CAR_H / 2 + 70, Color.rgb(25, 25, 30), 4);
        g.panel(c, x - CAR_W / 2 - 8, y + CAR_H / 2 - 70, x - CAR_W / 2 + 4, y + CAR_H / 2 - 28, Color.rgb(25, 25, 30), 4);
        g.panel(c, x + CAR_W / 2 - 4, y + CAR_H / 2 - 70, x + CAR_W / 2 + 8, y + CAR_H / 2 - 28, Color.rgb(25, 25, 30), 4);
        g.panel(c, x - CAR_W / 2, y - CAR_H / 2, x + CAR_W / 2, y + CAR_H / 2, color, 30);
        g.panel(c, x - CAR_W / 2 + 14, y - CAR_H / 2 + 30, x + CAR_W / 2 - 14, y - CAR_H / 2 + 70, Color.rgb(170, 210, 240), 12);
        if (milo) g.drawCat(c, x, y + 20, 1.35f);
        else g.panel(c, x - CAR_W / 2 + 14, y + 20, x + CAR_W / 2 - 14, y + 60, Color.argb(120, 0, 0, 0), 10);
        c.restore();
    }

    private void drawWheel(Canvas c, Gfx g, float cx, float cy, float r, float angleDeg) {
        g.p.setStyle(Paint.Style.FILL);
        g.p.setColor(Color.argb(150, 11, 21, 32));
        c.drawCircle(cx, cy, r + 30, g.p);
        c.save();
        c.rotate(angleDeg, cx, cy);
        g.p.setStyle(Paint.Style.STROKE);
        g.p.setStrokeWidth(22);
        g.p.setColor(Color.rgb(220, 225, 235));
        c.drawCircle(cx, cy, r, g.p);
        g.p.setStrokeWidth(16);
        c.drawLine(cx - r, cy, cx + r, cy, g.p);
        c.drawLine(cx, cy, cx, cy + r, g.p);
        g.p.setStyle(Paint.Style.FILL);
        g.p.setColor(Gfx.RED);
        c.drawCircle(cx, cy - r, 14, g.p);                      // top marker
        c.restore();
        g.text(c, String.format(Locale.US, "%+.0f°", angleDeg), cx, cy + r + 70, 30, Gfx.WHITE, Paint.Align.CENTER, true);
    }
}
