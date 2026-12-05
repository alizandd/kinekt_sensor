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
    private static final int SETUP_STRAIGHT = 0, SETUP_RIGHT = 1, READY = 2, RUN = 3, CRASH = 4, DRIVING = 5;
    // Milo Driver (PS1 Driver game): push the wheel top away = gas, pull it back = brake (with hysteresis)
    static final double GAS_ON = 12, GAS_OFF = 8, BRAKE_ON = -14, BRAKE_OFF = -10;
    // Off for now: turning the wheel in a different grip also changed the tilt, so turning left braked.
    // The sensor only steers; gas = OK/Enter on the remote (Cross in the game).
    static final boolean PEDALS_FROM_TILT = false;
    private static final float ROAD_L = 510, ROAD_R = 1410, CAR_W = 110, CAR_H = 190, CAR_Y = 840;
    private static final int[] TRAFFIC_COLORS = {Color.rgb(90, 160, 255), Color.rgb(255, 120, 110),
            Color.rgb(170, 120, 255), Color.rgb(250, 200, 80), Color.rgb(120, 220, 200)};

    private final SharedPreferences prefs;
    private final SteeringWheel wheel = new SteeringWheel();
    private final GameFx fx = new GameFx();
    private final MusicSynth music = new MusicSynth();
    private final Paint pp = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bmpPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final android.graphics.Path path = new android.graphics.Path();
    private final android.graphics.RectF rr = new android.graphics.RectF();
    private android.graphics.Bitmap worldTile;
    private int lives = 3;
    private double invulnUntil = -10, scoreBumpT = -10, musicClock = 0;
    private int musicStep = 0;
    private static final double EIGHTH = 60.0 / 140 / 2;
    private static final int[] ROOTS = {45, 41, 48, 43};                       // Am F C G
    private final GravityFilter grav = new GravityFilter();
    private double centerSum = 0; private int centerN = 0;   // auto-centre while waiting to start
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
    /** Non-null = Milo Driver mode: no mini game; READY + OK launches the PS1 Driver game. */
    private final Runnable launchDriver;
    // read by the Driver bridge thread (see DriverBridge)
    public volatile double push = 0, steerOut = 0;
    public volatile boolean gas = false, brake = false;
    private String driverMsg = null;

    public CarScene(SharedPreferences prefs) { this(prefs, null); }

    public CarScene(SharedPreferences prefs, Runnable launchDriver) {
        this.prefs = prefs;
        this.launchDriver = launchDriver;
        best = prefs.getFloat("carBest", 0);
        if (prefs.contains(key("U0"))) {
            wheel.u0 = new double[]{prefs.getFloat(key("U0"), 0), prefs.getFloat(key("U1"), 0), prefs.getFloat(key("U2"), 1)};
            wheel.f0 = new double[]{prefs.getFloat(key("F0"), 0), prefs.getFloat(key("F1"), 1), prefs.getFloat(key("F2"), 0)};
        }
        wheel.inverted = prefs.getBoolean(key("Inv"), false);
        if (!prefs.getBoolean(key("SetupV2"), false)) { wheel.u0 = null; wheel.f0 = null; }   // old stroke-based setup: redo
        state = wheel.isSetUp() ? READY : SETUP_STRAIGHT;
    }

    private void go(int s, double t) { state = s; stateT = t; }

    /** Wheel setup prefs: Milo Driver keeps its own (held the way Driver is played), Racer uses "car*". */
    private String key(String k) { return (launchDriver != null ? "drv" : "car") + k; }

    private void saveWheel() {
        prefs.edit().putFloat(key("U0"), (float) wheel.u0[0]).putFloat(key("U1"), (float) wheel.u0[1]).putFloat(key("U2"), (float) wheel.u0[2])
                .putFloat(key("F0"), (float) wheel.f0[0]).putFloat(key("F1"), (float) wheel.f0[1]).putFloat(key("F2"), (float) wheel.f0[2])
                .putBoolean(key("Inv"), wheel.inverted).putBoolean(key("SetupV2"), true).apply();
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
        // auto-centre: the grip held still while waiting becomes "straight" for this round
        // (Milo Driver: no auto-centre. OK is pressed with the sensor often lying on the table, and that
        //  pose as "straight" made the held wheel read +15 deg, so left turns barely went left.)
        if (launchDriver == null && centerN >= 10 && wheel.isSetUp()) {
            wheel.setStraight(up);
            android.util.Log.i("MiloBle", String.format(Locale.US, "racer auto-centre (was %.1f deg)", centerSum / centerN));
        }
        centerSum = 0; centerN = 0;
        if (launchDriver != null) {                       // Milo Driver: hand the wheel to the PS1 game
            driverMsg = null;
            go(DRIVING, t);
            launchDriver.run();
            return;
        }
        cars.clear();
        stars.clear();
        carX = (ROAD_L + ROAD_R) / 2;
        speed = 520;
        distance = 0;
        starCount = 0;
        lives = 3;
        invulnUntil = t + 1.0;
        fx.clear();
        SoundFx.shared().play(SoundFx.START);
        nextCar = 1.0;
        nextStar = 2.0;
        newBest = false;
        go(RUN, t);
    }

    @Override public void onSample(Packet p, double t, AccelTools.LinearAccel la) {
        double dt = lastT < 0 ? 0.02 : Math.max(0, Math.min(0.1, t - lastT));
        lastT = t;
        // raw gyro + accel when the firmware sends them (fast, no tilt crosstalk); roll/pitch otherwise
        up = p.hasGyroAxes && p.hasAccelAxes ? grav.update(p.gx, p.gy, p.gz, p.ax, p.ay, p.az, dt)
                : AirMouse.upFromAngles(p.roll, p.pitch);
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
                if (p.gyro > 20) { movedSinceStep = true; steadyRef = null; steadySince = t; }   // picked up: be still AFTER this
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
                if ((state == READY || state == CRASH) && steadyFor > 0.3 && Math.abs(angle) < 20) {
                    centerSum += angle; centerN++;
                } else if (state == READY || state == CRASH) { centerSum = 0; centerN = 0; }
                steer = wheel.steer(angle);
                double pd = wheel.pushDeg(up);
                push = pd;
                if (PEDALS_FROM_TILT) {
                    gas = gas ? pd > GAS_OFF : pd > GAS_ON;
                    brake = !gas && (brake ? pd < BRAKE_OFF : pd < BRAKE_ON);
                }
                steerOut = steer;
                break;
        }
        if (t - lastLogT > 0.25) {                                // diagnostics: adb logcat -s MiloBle
            lastLogT = t;
            android.util.Log.i("MiloBle", String.format(Locale.US,
                    "racer st=%d sgn=%d roll=%.1f pitch=%.1f g=(%.2f,%.2f,%.2f) up=(%.2f,%.2f,%.2f) gyro=%.0f steady=%.1f angle=%.1f steer=%.2f",
                    state, grav.sign(), p.roll, p.pitch, p.ax, p.ay, p.az, up[0], up[1], up[2], p.gyro, steadyFor, angle, steer));
        }
    }
    private double lastLogT = -1;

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
                else setupMsg = "Turn more first (at least 25°), then OK";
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
        if (launchDriver != null) return;                        // Milo Driver: OK starts the game
        fx.update(now, dt);
        playMusic(dt);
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
            else if (now > invulnUntil && Math.abs(c[0] - carX) < CAR_W - 18 && Math.abs(c[1] - CAR_Y) < CAR_H - 24) {
                crashFx(c[0], (c[1] + CAR_Y) / 2, now);
                cars.remove(i);
                lives--;
                invulnUntil = now + 2.0;
                if (lives > 0) continue;
                double score = distance / 50.0 + starCount * 25;
                newBest = score > best;
                if (newBest) { best = score; prefs.edit().putFloat("carBest", (float) best).apply(); }
                SoundFx.shared().play(SoundFx.LOSE);
                go(CRASH, now);
                return;
            }
        }
        for (int i = stars.size() - 1; i >= 0; i--) {
            float[] st = stars.get(i);
            st[1] += (float) (speed * dt);
            if (st[1] > Gfx.H + 60) stars.remove(i);
            else if (Math.hypot(st[0] - carX, st[1] - CAR_Y) < 90) {
                starCount++;
                stars.remove(i);
                scoreBumpT = now;
                SoundFx.shared().play(SoundFx.DING);
                fx.burst(st[0], st[1], 20, 160, 420, 0.7, 7, new int[]{Color.rgb(255, 210, 80), Color.WHITE}, true, 0, 60);
                fx.ring(st[0], st[1], now, Color.rgb(255, 220, 110), 180, 0.45);
                fx.popup(st[0], st[1] - 60, now, "+25", Gfx.YELLOW, 48);
            }
        }
    }

    private double score() { return distance / 50.0 + starCount * 25; }

    /** Back from the PS1 game (Milo is in front again). */
    public void driverReturned(double now) { if (state == DRIVING) go(READY, now); }

    /** The PS1 game could not be started (not installed...). */
    public void driverFailed(String msg, double now) { driverMsg = msg; go(READY, now); }

    private void crashFx(float x, float y, double now) {
        SoundFx.shared().play(SoundFx.BOMB);
        SoundFx.shared().play(SoundFx.HIT);
        fx.shake(now, 0.45, 26);
        fx.ring(x, y, now, Color.rgb(255, 170, 60), 240, 0.55);
        fx.burst(x, y, 40, 150, 650, 0.8, 11, new int[]{Color.rgb(255, 245, 200), Color.rgb(255, 150, 40),
                Color.rgb(240, 80, 50), Color.argb(220, 90, 95, 110)}, true, 300, 100);
        fx.popup(x, y - 80, now, lives > 1 ? "BANG!" : "CRASH!", Gfx.RED, 58);
    }

    private void playMusic(double dt) {
        music.ping();
        if (state != RUN) { musicClock = 0; return; }
        musicClock += dt;
        while (musicClock >= EIGHTH) {
            musicClock -= EIGHTH;
            int bar = (musicStep / 8) % 4, pos = musicStep % 8;
            musicStep++;
            music.note(MusicSynth.BASS, ROOTS[bar] + (pos % 2 == 1 ? 12 : 0), 0.18, 0.42);
            if (pos == 0 || pos == 3 || pos == 6) music.note(MusicSynth.LEAD, ROOTS[bar] + 36 + (pos == 3 ? 7 : pos == 6 ? 4 : 0), 0.2, 0.11);
            if (pos == 0 || pos == 4) music.note(MusicSynth.KICK, 0, 0.2, 0.42);
            if (pos == 2 || pos == 6) music.note(MusicSynth.SNARE, 0, 0.1, 0.26);
            music.note(MusicSynth.HAT, 0, 0.04, 0.1);
        }
    }

    /** Grass with trees, kerbs and asphalt, one 1080-high tile that scrolls (all patterns divide 1080). */
    private void buildWorld() {
        worldTile = android.graphics.Bitmap.createBitmap((int) Gfx.W, 1080, android.graphics.Bitmap.Config.RGB_565);
        Canvas b = new Canvas(worldTile);
        java.util.Random r = new java.util.Random(5);
        pp.setStyle(Paint.Style.FILL);
        pp.setColor(Color.rgb(78, 150, 72));
        b.drawRect(0, 0, Gfx.W, 1080, pp);
        for (int i = 0; i < 900; i++) {                                  // grass texture
            pp.setColor(r.nextBoolean() ? Color.rgb(70, 140, 64) : Color.rgb(90, 162, 80));
            float x = r.nextFloat() * Gfx.W, y = r.nextFloat() * 1080;
            b.drawCircle(x, y, 2 + r.nextFloat() * 4, pp);
        }
        for (int side = 0; side < 2; side++) {                           // flowers
            for (int i = 0; i < 40; i++) {
                float x = side == 0 ? 20 + r.nextFloat() * (ROAD_L - 80) : ROAD_R + 60 + r.nextFloat() * (Gfx.W - ROAD_R - 80);
                float y = r.nextFloat() * 1080;
                pp.setColor(i % 3 == 0 ? Color.rgb(255, 120, 150) : i % 3 == 1 ? Color.rgb(255, 230, 90) : Color.WHITE);
                b.drawCircle(x, y, 5, pp);
            }
        }
        // asphalt + texture
        pp.setColor(Color.rgb(62, 65, 74));
        b.drawRect(ROAD_L, 0, ROAD_R, 1080, pp);
        for (int i = 0; i < 1400; i++) {
            pp.setColor(r.nextBoolean() ? Color.rgb(70, 73, 82) : Color.rgb(55, 58, 66));
            b.drawCircle(ROAD_L + r.nextFloat() * (ROAD_R - ROAD_L), r.nextFloat() * 1080, 1.5f + r.nextFloat() * 2, pp);
        }
        pp.setColor(Color.argb(60, 0, 0, 0));                            // worn tyre tracks
        for (int lane = 0; lane < 3; lane++) {
            float cx = ROAD_L + 150 + lane * 300;
            b.drawRect(cx - 45, 0, cx - 25, 1080, pp);
            b.drawRect(cx + 25, 0, cx + 45, 1080, pp);
        }
        // kerbs (red/white, 60 px blocks) + white edge lines
        for (int y = 0; y < 1080; y += 60) {
            pp.setColor((y / 60) % 2 == 0 ? Color.rgb(220, 60, 60) : Color.rgb(240, 240, 240));
            b.drawRect(ROAD_L - 26, y, ROAD_L, y + 60, pp);
            b.drawRect(ROAD_R, y, ROAD_R + 26, y + 60, pp);
        }
        pp.setColor(Color.rgb(235, 235, 235));
        b.drawRect(ROAD_L + 10, 0, ROAD_L + 18, 1080, pp);
        b.drawRect(ROAD_R - 18, 0, ROAD_R - 10, 1080, pp);
        for (int lane = 1; lane < 3; lane++) {                           // dashes, period 135 (= 1080 / 8)
            float x = ROAD_L + lane * 300;
            for (int y = 0; y < 1080; y += 135) b.drawRect(x - 5, y, x + 5, y + 70, pp);
        }
        // trees (shadow, canopy with highlight); placed so none crosses the tile edge
        for (int side = 0; side < 2; side++) {
            for (int k = 0; k < 4; k++) {
                float x = side == 0 ? 110 + (k % 2) * 230 + r.nextFloat() * 40 : ROAD_R + 130 + (k % 2) * 230 + r.nextFloat() * 40;
                float y = 130 + k * 270 + r.nextFloat() * 20;
                if (y > 1080 - 120) y = 1080 - 120;
                float rad = 70 + r.nextFloat() * 30;
                pp.setColor(Color.argb(70, 0, 0, 0));
                b.drawCircle(x + 22, y + 26, rad, pp);
                pp.setColor(Color.rgb(36, 110, 52));
                b.drawCircle(x, y, rad, pp);
                pp.setColor(Color.rgb(52, 140, 66));
                b.drawCircle(x - rad * 0.2f, y - rad * 0.2f, rad * 0.72f, pp);
                pp.setColor(Color.rgb(80, 170, 86));
                b.drawCircle(x - rad * 0.35f, y - rad * 0.35f, rad * 0.35f, pp);
            }
        }
    }

    @Override public void draw(Canvas c, double now, Gfx g) {
        if (launchDriver != null) { drawDriver(c, now, g); return; }
        if (worldTile == null) buildWorld();
        c.save();
        fx.applyShake(c, now);
        float off = (float) (distance % 1080);
        c.drawBitmap(worldTile, 0, off - 1080, bmpPaint);
        c.drawBitmap(worldTile, 0, off, bmpPaint);
        if (speed > 900) {                                              // speed streaks on the grass
            pp.setStyle(Paint.Style.FILL);
            pp.setColor(Color.argb((int) Math.min(90, (speed - 900) / 4), 255, 255, 255));
            for (int i = 0; i < 6; i++) {
                float y = (float) ((i * 197 + distance * 1.6) % Gfx.H);
                c.drawRect(60 + i * 60, y, 64 + i * 60, y + 90, pp);
                c.drawRect(Gfx.W - 64 - i * 60, (y + 400) % Gfx.H, Gfx.W - 60 - i * 60, (y + 400) % Gfx.H + 90, pp);
            }
        }
        for (float[] st : stars) drawStarPickup(c, now, st[0], st[1]);
        for (float[] car : cars) drawCar(c, g, car[0], car[1], TRAFFIC_COLORS[(int) car[2]], 0, false);
        double s = remoteSteer != 0 ? remoteSteer : steer;
        boolean blinkOut = now < invulnUntil && state == RUN && ((int) (now * 10)) % 2 == 0;
        if (!blinkOut) drawCar(c, g, carX, CAR_Y, Color.rgb(244, 140, 50), (float) (s * 14), true);
        fx.draw(c, now);
        fx.drawPopups(c, now, g);
        c.restore();

        // HUD
        g.text(c, "MILO RACER", 42, 162, 46, Color.argb(140, 0, 0, 0), Paint.Align.LEFT, true);
        g.text(c, "MILO RACER", 40, 160, 46, Gfx.WHITE, Paint.Align.LEFT, true);
        float bump = (float) Math.max(0, 1 - (now - scoreBumpT) / 0.3);
        fx.topBar(c, g, now, state == RUN || state == CRASH ? lives : 3, 3,
                String.format(Locale.US, "%.0f", state == RUN || state == CRASH ? score() : 0), String.format(Locale.US, "best %.0f", best), bump);
        drawSpeedo(c, g, Gfx.W - 210, 300, speed / 9);
        drawWheel(c, g, Gfx.W - 230, 860, 120, (float) (remoteSteer != 0 ? remoteSteer * 60 : angle));
        drawOverlay(c, now, g);
        g.panel(c, 250, Gfx.H - 62, Gfx.W - 400, Gfx.H - 8, Color.argb(190, 8, 16, 26), 14);
        g.text(c, "Turn = steer   OK = straighten   ◀▶ = remote   ▲ = redo setup   ▼ = flip direction   BACK = games",
                (Gfx.W - 150) / 2, Gfx.H - 26, 22, Color.rgb(200, 210, 220), Paint.Align.CENTER, false);
    }

    private void drawStarPickup(Canvas c, double now, float x, float y) {
        float r = 34 * (float) (1 + 0.08 * Math.sin(now * 8));
        pp.setStyle(Paint.Style.FILL);
        pp.setColor(Color.argb(80, 255, 230, 120));
        c.drawCircle(x, y, r * 1.8f, pp);
        path.reset();
        for (int i = 0; i < 10; i++) {
            double a = now * 2 + i * Math.PI / 5 - Math.PI / 2;
            float rad = i % 2 == 0 ? r : r * 0.48f;
            if (i == 0) path.moveTo(x + (float) Math.cos(a) * rad, y + (float) Math.sin(a) * rad);
            else path.lineTo(x + (float) Math.cos(a) * rad, y + (float) Math.sin(a) * rad);
        }
        path.close();
        pp.setColor(Color.rgb(255, 212, 70));
        c.drawPath(path, pp);
        pp.setStyle(Paint.Style.STROKE);
        pp.setStrokeWidth(4);
        pp.setColor(Color.rgb(235, 150, 30));
        c.drawPath(path, pp);
    }

    /** Speedometer: arc gauge with a needle. */
    private void drawSpeedo(Canvas c, Gfx g, float cx, float cy, double kmh) {
        float r = 110;
        pp.setStyle(Paint.Style.FILL);
        pp.setColor(Color.argb(190, 10, 16, 30));
        c.drawCircle(cx, cy, r + 24, pp);
        pp.setStyle(Paint.Style.STROKE);
        pp.setStrokeCap(Paint.Cap.ROUND);
        pp.setStrokeWidth(14);
        rr.set(cx - r, cy - r, cx + r, cy + r);
        pp.setColor(Color.argb(90, 255, 255, 255));
        c.drawArc(rr, 150, 240, false, pp);
        float f = (float) Math.min(1, kmh / 150);
        pp.setColor(f < 0.6f ? Gfx.GREEN : f < 0.85f ? Gfx.YELLOW : Gfx.RED);
        c.drawArc(rr, 150, 240 * f, false, pp);
        double a = Math.toRadians(150 + 240 * f);
        pp.setStrokeWidth(6);
        pp.setColor(Color.WHITE);
        c.drawLine(cx, cy, cx + (float) Math.cos(a) * (r - 20), cy + (float) Math.sin(a) * (r - 20), pp);
        pp.setStrokeCap(Paint.Cap.BUTT);
        pp.setStyle(Paint.Style.FILL);
        c.drawCircle(cx, cy, 9, pp);
        g.text(c, String.format(Locale.US, "%.0f", kmh), cx, cy + 62, 42, Gfx.WHITE, Paint.Align.CENTER, true);
        g.text(c, "km/h", cx, cy + 92, 22, Gfx.MUTED, Paint.Align.CENTER, false);
    }

    private void drawDriver(Canvas c, double now, Gfx g) {
        g.p.setStyle(Paint.Style.FILL);
        g.p.setColor(Color.rgb(14, 22, 34));
        c.drawRect(0, 0, Gfx.W, Gfx.H, g.p);
        g.text(c, "MILO DRIVER", Gfx.W / 2, 120, 64, Gfx.WHITE, Paint.Align.CENTER, true);
        g.text(c, "PS1 Driver, steered with Milo X", Gfx.W / 2, 175, 30, Gfx.MUTED, Paint.Align.CENTER, false);
        boolean live = state == READY || state == DRIVING;
        drawWheel(c, g, Gfx.W / 2, 520, 170, (float) (live ? angle : 0));
        // pedals: brake (pull back) on the left, gas (push away) on the right
        if (PEDALS_FROM_TILT) {
            float pv = (float) MotionProcessor.clamp(live ? push / 30.0 : 0, -1, 1);
            drawPedal(c, g, 330, "BRAKE", "ترمز", -pv, brake, Gfx.RED);
            drawPedal(c, g, Gfx.W - 330, "GAS", "گاز", pv, gas, Gfx.GREEN);
        } else {
            g.text(c, "GAS = OK / Enter", 330, 520, 36, Gfx.GREEN, Paint.Align.CENTER, true);
            g.textFa(c, "گاز = دکمه OK ریموت", 330, 580, 30, Gfx.WHITE);
            g.text(c, "Turn = steer", Gfx.W - 330, 520, 36, Gfx.WHITE, Paint.Align.CENTER, true);
            g.textFa(c, "چرخاندن = فرمان", Gfx.W - 330, 580, 30, Gfx.WHITE);
        }
        String big = null, fa = null, sub = null;
        int col = Gfx.YELLOW;
        if (state == READY) {
            big = "Press OK to start Driver";
            fa = "برای شروع بازی دکمه OK را بزن";
            sub = driverMsg != null ? driverMsg : "Hold the wheel straight when you press OK";
            col = driverMsg != null ? Gfx.RED : Gfx.GREEN;
        } else if (state == DRIVING) {
            big = "Driver is running...";
            fa = "بازی در حال اجراست";
            sub = "Long-press BACK in the game to come back here";
        }
        if (big != null) {
            g.panel(c, 380, 800, Gfx.W - 380, 1000, Color.argb(215, 8, 16, 26), 24);
            g.text(c, big, Gfx.W / 2, 860, 46, col, Paint.Align.CENTER, true);
            g.textFa(c, fa, Gfx.W / 2, 920, 36, Gfx.WHITE);
            g.text(c, sub, Gfx.W / 2, 975, 26, Gfx.MUTED, Paint.Align.CENTER, false);
        }
        drawOverlay(c, now, g);
        g.panel(c, 250, Gfx.H - 62, Gfx.W - 250, Gfx.H - 8, Color.argb(190, 8, 16, 26), 14);
        g.text(c, (PEDALS_FROM_TILT ? "Turn = steer   Push away = gas   Pull back = brake" : "Turn = steer   OK / Enter = gas (in the game)")
                + "   ▲ = redo setup   ▼ = flip direction   BACK = games",
                Gfx.W / 2, Gfx.H - 26, 22, Color.rgb(200, 210, 220), Paint.Align.CENTER, false);
    }

    private void drawPedal(Canvas c, Gfx g, float x, String label, String fa, float level, boolean on, int color) {
        float top = 330, bottom = 700, w = 70;
        g.panel(c, x - w, top, x + w, bottom, Color.argb(160, 40, 60, 80), 18);
        float f = Math.max(0, Math.min(1, level));
        if (f > 0.02f) g.panel(c, x - w, bottom - (bottom - top) * f, x + w, bottom, on ? color : Gfx.MUTED, 18);
        g.text(c, label, x, top - 40, 40, on ? color : Gfx.WHITE, Paint.Align.CENTER, true);
        g.textFa(c, fa, x, bottom + 55, 32, Gfx.WHITE);
    }

    private void drawOverlay(Canvas c, double now, Gfx g) {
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
                if (launchDriver != null) break;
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
                            : String.format(Locale.US, "turn %.0f° / need 25°", turnNow)),
                    Gfx.W / 2, bt + 66, 26, Gfx.WHITE, Paint.Align.CENTER, false);
        }
        if (lastT - invertedAt < 2.0)
            g.text(c, wheel.inverted ? "Steering direction: FLIPPED" : "Steering direction: normal", Gfx.W / 2, 290, 40,
                    Gfx.YELLOW, Paint.Align.CENTER, true);
    }

    private void drawCar(Canvas c, Gfx g, float x, float y, int color, float tiltDeg, boolean milo) {
        float w = CAR_W, h = CAR_H, l = x - w / 2, t = y - h / 2;
        c.save();
        c.rotate(tiltDeg, x, y);
        g.panel(c, l + 10, t + 16, l + w + 14, t + h + 18, Color.argb(80, 0, 0, 0), 30);                  // shadow
        int tyre = Color.rgb(25, 25, 30);
        g.panel(c, l - 8, t + 26, l + 6, t + 70, tyre, 5);
        g.panel(c, l + w - 6, t + 26, l + w + 8, t + 70, tyre, 5);
        g.panel(c, l - 8, t + h - 70, l + 6, t + h - 26, tyre, 5);
        g.panel(c, l + w - 6, t + h - 70, l + w + 8, t + h - 26, tyre, 5);
        rr.set(l, t, l + w, t + h);                                                                       // body
        pp.setStyle(Paint.Style.FILL);
        pp.setColor(Color.BLACK);
        pp.setShader(new android.graphics.LinearGradient(l, 0, l + w, 0,
                new int[]{shade(color, 0.75f), shade(color, 1.15f), shade(color, 0.75f)}, null, android.graphics.Shader.TileMode.CLAMP));
        c.drawRoundRect(rr, 32, 32, pp);
        pp.setShader(null);
        g.panel(c, l + 14, t + 30, l + w - 14, t + 66, Color.rgb(150, 200, 235), 12);                       // windshield
        g.panel(c, l + 20, t + 34, l + w * 0.45f, t + 44, Color.argb(150, 255, 255, 255), 5);
        pp.setColor(Color.rgb(255, 245, 190));                                                          // headlights
        c.drawCircle(l + 18, t + 10, 8, pp);
        c.drawCircle(l + w - 18, t + 10, 8, pp);
        pp.setColor(Color.rgb(230, 50, 50));                                                            // tail lights
        g.panel(c, l + 8, t + h - 12, l + 30, t + h - 4, Color.rgb(230, 50, 50), 3);
        g.panel(c, l + w - 30, t + h - 12, l + w - 8, t + h - 4, Color.rgb(230, 50, 50), 3);
        if (milo) {
            g.panel(c, x - 9, t + 4, x + 9, t + h - 4, Color.argb(170, 255, 255, 255), 6);                // racing stripe
            g.panel(c, l + 12, y - 6, l + w - 12, y + 66, Color.rgb(60, 40, 30), 18);                       // open cockpit
            g.drawCat(c, x, y + 26, 1.4f);
        } else {
            g.panel(c, l + 14, y + 6, l + w - 14, y + 60, shade(color, 0.6f), 12);                          // roof + rear window
            g.panel(c, l + 18, y + 66, l + w - 18, y + 84, Color.rgb(120, 160, 190), 6);
        }
        c.restore();
    }

    private static int shade(int c, float k) {
        return Color.rgb(Math.min(255, (int) (Color.red(c) * k)), Math.min(255, (int) (Color.green(c) * k)), Math.min(255, (int) (Color.blue(c) * k)));
    }

    private void drawWheel(Canvas c, Gfx g, float cx, float cy, float r, float angleDeg) {
        pp.setStyle(Paint.Style.FILL);
        pp.setColor(Color.argb(170, 10, 16, 30));
        c.drawCircle(cx, cy, r + 34, pp);
        c.save();
        c.rotate(angleDeg, cx, cy);
        pp.setStyle(Paint.Style.STROKE);
        pp.setStrokeWidth(30);
        pp.setColor(Color.rgb(40, 42, 50));                                   // rim (leather)
        c.drawCircle(cx, cy, r, pp);
        pp.setStrokeWidth(8);
        pp.setColor(Color.argb(90, 255, 255, 255));                           // rim highlight
        rr.set(cx - r, cy - r, cx + r, cy + r);
        c.drawArc(rr, 200, 120, false, pp);
        pp.setStrokeWidth(22);
        pp.setStrokeCap(Paint.Cap.ROUND);
        pp.setColor(Color.rgb(170, 175, 190));                                // spokes
        c.drawLine(cx - r + 10, cy + 6, cx - 30, cy + 6, pp);
        c.drawLine(cx + 30, cy + 6, cx + r - 10, cy + 6, pp);
        c.drawLine(cx, cy + 30, cx, cy + r - 10, pp);
        pp.setStrokeCap(Paint.Cap.BUTT);
        pp.setStyle(Paint.Style.FILL);
        pp.setColor(Color.rgb(70, 74, 88));                                   // hub
        c.drawCircle(cx, cy + 4, 42, pp);
        pp.setColor(Color.rgb(244, 140, 50));
        c.drawCircle(cx, cy + 4, 30, pp);
        g.drawCat(c, cx, cy + 6, 0.9f);
        pp.setColor(Gfx.RED);                                                 // top marker
        g.panel(c, cx - 12, cy - r - 15, cx + 12, cy - r + 15, Gfx.RED, 6);
        c.restore();
        g.text(c, String.format(Locale.US, "%+.0f°", angleDeg), cx, cy + r + 74, 30, Gfx.WHITE, Paint.Align.CENTER, true);
    }
}
