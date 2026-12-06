package com.milo.motion;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.util.Log;
import android.view.Choreographer;
import android.view.KeyEvent;
import android.view.View;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Full-screen game drawn on a 1920x1080 logical canvas, 60 fps via Choreographer.
 * Two control modes: AIR MOUSE (default: move the hand -> Milo moves the same way) and TILT.
 * Setup (air-mouse directions, tilt center) is saved, so a reconnect needs no calibration.
 */
public final class GameView extends View implements Choreographer.FrameCallback {
    public interface Host {
        void exitGame();
        /** Milo Driver: open the PS1 Driver game and feed it this wheel. */
        default void launchDriver(CarScene wheel) { }
        /** "Retro Games" tile: open the PS1 Stream game list. Returns an error message, or null. */
        default String openRetroGames() { return "not available"; }
    }

    private static final float W = 1920f, H = 1080f;
    private static final String TAG = "MiloBle";
    private final LinkManager ble;   // BLE + Wi-Fi
    private final Host host;
    private final SharedPreferences prefs;
    final MotionProcessor proc = new MotionProcessor();
    final AirMouse air = new AirMouse();
    final World world = new World(W, H, System.nanoTime());

    // screens
    static final int HOME = -1, STARS = 0, LAB = 1, BONK = 2, JUMP = 3, RACER = 4, BALLOON = 5, NOTES = 6, SLICE = 7, MELODY = 8, DRIVER = 9, RETRO = 10;
    private static final String[] GAMES = {"Milo Stars", "Sensor Lab", "Milo Bonk", "Milo Jump", "Milo Racer", "Milo Balloon", "Milo Notes", "Milo Slice", "Milo Melody", "Milo Driver", "Retro Games"};
    private static final String[] GAMES_INFO = {"Move your hand: air mouse, collect stars",
            "Live accelerometer, gyro and attitude (test)", "Point, then flick down like a hammer: bonk the moles",
            "Flick the sensor up to jump over rocks", "Steer like a wheel, dodge the traffic",
            "Blow or sing: louder flies higher (mic)",
            "Hear a note, sing it back: learn Do Re Mi (mic)",
            "Swing it like a sword: slice fruit, dodge bombs",
            "Play the falling notes in a row: build the song",
            "PS1 Driver: turn the wheel to steer, OK = gas",
            "PS1 and SEGA games list (play with the remote)"};
    private int screen = HOME, homeSel = 0;
    private String homeMsg = null;          // error shown in the info bar (e.g. PS1 Stream missing)
    private double homeMsgAt = -10;
    private static final int HOME_COLS = 6, HOME_ROWS = (GAMES.length + HOME_COLS - 1) / HOME_COLS;
    private final Gfx gfx = new Gfx();
    private StarsGame stars;
    private final AccelTools.LinearAccel la = new AccelTools.LinearAccel();
    private final Scene[] scenes = new Scene[10];
    private int micSeen = -1;

    private boolean airMode = true;
    private AirMouse.Setup setup = null;     // non-null while the direction setup runs
    private boolean hasTiltCenter = false;

    private final Set<Integer> keys = new HashSet<>();
    private Link.Sample last = null;
    private boolean needAutocal = true;
    private boolean wasStreaming = false;
    private double lastFrame = BleClient.now();
    private double fps = 0, rateHz = 0, statT0 = BleClient.now();
    private int fpsCount = 0, rateCount = 0;
    private String source = "-";
    private double speedNow = 0;
    private double readyAt = -100;           // time the "Ready! Play" banner was triggered
    private double seenCalibTime = -1;
    private double setupMsgAt = -100;        // "step done" feedback time

    // settings menu
    private boolean menuOpen = false;
    private int menuSel = 0;
    private static final int M_MODE = 0, M_SETUP = 1, M_INVX = 2, M_INVY = 3, M_SENS = 4, M_SPEED = 5, M_DZ = 6,
            M_RECENTER = 7, M_GYRO = 8, M_RECONNECT = 9, M_LINK = 10, M_POINTER = 11, M_GAMES = 12, M_EXIT = 13;
    private static final String[] MENU = {"Control mode", "Direction setup (air mouse)", "Invert X (left/right)",
            "Invert Y (up/down)", "Sensitivity", "Max speed (tilt)", "Dead zone", "Recenter",
            "Recalibrate gyro (hold still)", "Reconnect sensor", "Connection", "TV pointer (outside Milo)", "Back to game list", "Exit app"};

    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bg = new Paint();
    private final Path path = new Path();
    private final RectF rect = new RectF();

    private final Bitmap logo;               // Miloo wordmark (res/drawable-nodpi/logo.png) for the top bar
    private final RectF logoDst = new RectF();
    private final Paint logoPaint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);

    public GameView(Context ctx, LinkManager ble, Host host) {
        super(ctx);
        logo = BitmapFactory.decodeResource(ctx.getResources(), R.drawable.logo);
        this.ble = ble;
        this.host = host;
        setFocusable(true);
        setFocusableInTouchMode(true);
        prefs = ctx.getSharedPreferences("milo", Context.MODE_PRIVATE);
        airMode = prefs.getBoolean("airMode", true);
        proc.invertX = air.invertX = prefs.getBoolean("invX", false);
        proc.invertY = air.invertY = prefs.getBoolean("invY", false);
        proc.sensitivity = air.sensitivity = prefs.getFloat("sens", 1.0f);
        proc.maxSpeed = prefs.getFloat("speed", 600f);
        proc.deadzoneDeg = prefs.getFloat("dz", 4f);
        air.deadzoneDps = prefs.getFloat("airDz", 3f);
        proc.filterTau = 0.03;   // sensor noise is ~0.04 deg, so a lighter filter keeps latency low
        // V2 setup: left/right sign is fixed by physics and the up axis needs 2 matching strokes.
        // Setups saved by the old single-stroke version were often wrong, so they are redone once.
        if (prefs.contains("airU0") && prefs.getBoolean("airSetupV2", false)) {
            air.axisU = new double[]{prefs.getFloat("airU0", 0), prefs.getFloat("airU1", 0), prefs.getFloat("airU2", 0)};
        }
        if (prefs.contains("cRoll")) {
            proc.setCenter(prefs.getFloat("cRoll", 0), prefs.getFloat("cPitch", 0));
            hasTiltCenter = true;
        }
        bg.setShader(new LinearGradient(0, 0, 0, H, Color.rgb(16, 29, 44), Color.rgb(9, 17, 27), Shader.TileMode.CLAMP));
        stars = new StarsGame(world, prefs);
        scenes[LAB] = new LabScene();
        scenes[BONK] = new BonkScene(prefs, air);
        scenes[JUMP] = new JumpScene(prefs, getResources());
        scenes[RACER] = new CarScene(prefs);
        scenes[BALLOON] = new BalloonScene(prefs);
        scenes[NOTES] = new NotesScene(prefs);
        scenes[SLICE] = new SliceScene(prefs, air);
        scenes[MELODY] = new MelodyScene(prefs, air);
        scenes[DRIVER] = new CarScene(prefs, () -> host.launchDriver((CarScene) scenes[DRIVER]));
        homeSel = Math.max(0, Math.min(GAMES.length - 1, prefs.getInt("lastGame", 0)));
    }

    CarScene driverScene() { return (CarScene) scenes[DRIVER]; }

    /** Test hook (adb: am start ... --ei screen 4). */
    void openScreenForTest(int s) { if (s >= HOME && s < RETRO) openScreen(s); }

    private void openScreen(int s) {
        screen = s;
        if (s >= 0) prefs.edit().putInt("lastGame", s).apply();
        keys.clear();
        Log.i(TAG, "screen " + (s < 0 ? "HOME" : GAMES[s]));
    }

    private void save() {
        SharedPreferences.Editor e = prefs.edit().putBoolean("airMode", airMode)
                .putBoolean("invX", proc.invertX).putBoolean("invY", proc.invertY)
                .putFloat("sens", (float) proc.sensitivity).putFloat("speed", (float) proc.maxSpeed)
                .putFloat("dz", (float) proc.deadzoneDeg).putFloat("airDz", (float) air.deadzoneDps);
        if (air.axisU != null) {
            e.putFloat("airU0", (float) air.axisU[0]).putFloat("airU1", (float) air.axisU[1])
                    .putFloat("airU2", (float) air.axisU[2]).putBoolean("airSetupV2", true);
        }
        if (hasTiltCenter) e.putFloat("cRoll", (float) proc.centerRoll).putFloat("cPitch", (float) proc.centerPitch);
        e.apply();
    }

    private void syncSettings() {
        air.invertX = proc.invertX;
        air.invertY = proc.invertY;
        air.sensitivity = proc.sensitivity;
    }

    public void startLoop() { Choreographer.getInstance().postFrameCallback(this); }

    public void stopLoop() { Choreographer.getInstance().removeFrameCallback(this); }

    @Override public void doFrame(long frameTimeNanos) {
        tick();
        invalidate();
        Choreographer.getInstance().postFrameCallback(this);
    }

    // ---------------- game logic ----------------
    private void tick() {
        double now = BleClient.now();
        double dt = now - lastFrame;
        lastFrame = now;
        boolean streaming = BleClient.STREAMING.equals(ble.state);

        Link.Sample s;
        while ((s = ble.poll()) != null) {
            last = s;
            rateCount++;
            proc.update(s.p.roll, s.p.pitch, s.t);
            if (s.p.hasAccelAxes) la.update(s.p.ax, s.p.ay, s.p.az, s.p.roll, s.p.pitch, s.p.gyro, s.t);
            if (screen > STARS) scenes[screen].onSample(s.p, s.t, la);
            if (s.p.hasGyroAxes) {
                air.update(s.p.gx, s.p.gy, s.p.gz, s.p.roll, s.p.pitch, s.t);
                if (setup != null) {
                    boolean accepted = setup.feed(air.lastW, air.lastUp, air.lastDt, s.t);
                    if (setup.log != null) { Log.i(TAG, "setup: " + setup.log); setup.log = null; }
                    if (accepted) onSetupStep(s.t);
                }
            }
            if (!airMode && needAutocal && !hasTiltCenter && !proc.isCalibrating()) {
                needAutocal = false;
                proc.startCalibration(s.t);
            }
        }

        // connection edges
        if (streaming && !wasStreaming) {
            Log.i(TAG, "connected; mode=" + (airMode ? "air" : "tilt") + " airSetUp=" + air.isSetUp() + " tiltCenter=" + hasTiltCenter);
            if (!(screen == STARS && airMode && !air.isSetUp())) readyAt = now;   // saved setup: play immediately
        }
        wasStreaming = streaming;
        // the air-mouse direction setup is only needed (and shown) in Milo Stars
        if (streaming && screen == STARS && airMode && !air.isSetUp() && setup == null) startSetup();
        Link ml = ble.micLink();                          // Milo X microphone (voice game)
        if (ml.micCount != micSeen) {
            micSeen = ml.micCount;
            if (screen > STARS) scenes[screen].onMic(ml.micRms, ml.micPp, ml.micHz, ml.micAper, ml.micT);
        }
        if (screen > STARS) scenes[screen].update(now, dt);
        String bs = ble.state;
        if (BleClient.SCANNING.equals(bs) || BleClient.DISCONNECTED.equals(bs) || BleClient.BT_OFF.equals(bs)) needAutocal = true;

        // tilt calibration results
        if (proc.lastCalibration != null && proc.calibTime != seenCalibTime) {
            seenCalibTime = proc.calibTime;
            boolean ok = proc.lastCalibration[3] == 1;
            Log.i(TAG, String.format(Locale.US, "calibration %s center roll=%.1f pitch=%.1f spread=%.1f",
                    ok ? "OK" : "MOVED", proc.lastCalibration[0], proc.lastCalibration[1], proc.lastCalibration[2]));
            if (ok) {
                hasTiltCenter = true;
                save();
                if (streaming) readyAt = now;
            } else if (streaming) {
                proc.startCalibration(now);   // no button on the sensor: just try again
            }
        }

        syncSettings();
        double[] v;
        if (setup != null) v = new double[]{0, 0};
        else if (airMode) v = air.compute(now);
        else v = proc.compute(now);
        source = (v[0] != 0 || v[1] != 0) ? "SENSOR" : "-";
        int kx = (keys.contains(KeyEvent.KEYCODE_DPAD_RIGHT) ? 1 : 0) - (keys.contains(KeyEvent.KEYCODE_DPAD_LEFT) ? 1 : 0);
        int ky = (keys.contains(KeyEvent.KEYCODE_DPAD_DOWN) ? 1 : 0) - (keys.contains(KeyEvent.KEYCODE_DPAD_UP) ? 1 : 0);
        if (!menuOpen && (kx != 0 || ky != 0)) {
            double n = Math.hypot(kx, ky);
            double sp = 600;
            v = MotionProcessor.limitSpeed(v[0] + kx / n * sp, v[1] + ky / n * sp, Math.max(sp, air.maxSpeed));
            source = "REMOTE";
        }
        speedNow = Math.hypot(v[0], v[1]);
        if (screen == STARS) stars.update(now, dt, v[0], v[1], streaming && setup == null && !menuOpen);

        fpsCount++;
        if (now - statT0 >= 1.0) {
            fps = fpsCount / (now - statT0);
            rateHz = rateCount / (now - statT0);
            fpsCount = rateCount = 0;
            statT0 = now;
        }
    }

    private void startSetup() {
        setup = new AirMouse.Setup();
        Log.i(TAG, "air-mouse direction setup started");
    }

    private void onSetupStep(double t) {
        setupMsgAt = t;
        if (setup.step == AirMouse.Setup.DONE) {
            air.signX = setup.resultSignX;
            air.axisU = setup.resultAxisU;
            Log.i(TAG, String.format(Locale.US, "setup: done, axisU=(%.2f,%.2f,%.2f) -> saved",
                    air.axisU[0], air.axisU[1], air.axisU[2]));
            setup = null;
            save();
            world.x = W / 2;
            world.y = H / 2;
            stars.snap();
            readyAt = BleClient.now();
        }
    }

    private void recenter() {
        if (airMode) {                       // air mouse: bring Milo back to the middle
            world.x = W / 2;
            world.y = H / 2;
            stars.snap();
        } else if (proc.lastT != null) {
            proc.startCalibration(BleClient.now());
        }
    }

    /** Estimated motion->screen latency: BLE one-way + half sample period + filter (tilt only) + one frame. */
    private double latencyEstimateMs() {
        if (ble.rttMs < 0) return -1;
        double period = rateHz > 1 ? 1000.0 / rateHz : 20.0;
        return ble.rttMs / 2 + period / 2 + (airMode ? 0 : proc.filterDelayMs()) + 16.7;
    }

    // ---------------- input ----------------
    public boolean onKey(KeyEvent e) {
        int code = e.getKeyCode();
        boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
        if (!down) {
            keys.remove(code);
            if (screen > STARS && !menuOpen) scenes[screen].onKey(code, false);
            return isGameKey(code);
        }
        if (wifiConsentVisible()) {          // explanation screen before Android's Wi-Fi prompt
            if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_BUTTON_A) {
                if (e.getRepeatCount() == 0) ble.wifi.proceed();
                return true;
            }
            if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_BUTTON_B) {
                ble.wifi.skip();
                return true;
            }
            return true;
        }
        if (menuOpen) return menuKey(code);
        boolean ok = code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_BUTTON_A;
        boolean back = code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_MENU || code == KeyEvent.KEYCODE_BUTTON_B
                || code == KeyEvent.KEYCODE_SETTINGS || code == KeyEvent.KEYCODE_INFO;
        if (screen == HOME) {
            int n = GAMES.length, cells = HOME_ROWS * HOME_COLS;
            if (code == KeyEvent.KEYCODE_DPAD_LEFT) homeSel = (homeSel + n - 1) % n;
            else if (code == KeyEvent.KEYCODE_DPAD_RIGHT) homeSel = (homeSel + 1) % n;
            else if (code == KeyEvent.KEYCODE_DPAD_UP) homeSel = Math.min(n - 1, (homeSel - HOME_COLS + cells) % cells);
            else if (code == KeyEvent.KEYCODE_DPAD_DOWN) homeSel = Math.min(n - 1, (homeSel + HOME_COLS) % cells);
            else if (ok && e.getRepeatCount() == 0 && homeSel == RETRO) {   // not a scene: the built-in retro games list
                homeMsg = host.openRetroGames();
                homeMsgAt = BleClient.now();
            }
            else if (ok && e.getRepeatCount() == 0) openScreen(homeSel);
            else if (code == KeyEvent.KEYCODE_BACK) host.exitGame();
            else return false;
            return true;
        }
        if (screen > STARS) {
            if (ok && e.getRepeatCount() == 0) scenes[screen].onOk(BleClient.now());
            else if (back) openScreen(HOME);
            else if (e.getRepeatCount() == 0 && scenes[screen].onKey(code, true)) return true;
            return ok || back || isGameKey(code);
        }
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: case KeyEvent.KEYCODE_BUTTON_A:
                if (e.getRepeatCount() == 0 && !stars.onOk(BleClient.now())) recenter();
                return true;
            case KeyEvent.KEYCODE_MENU: case KeyEvent.KEYCODE_SETTINGS: case KeyEvent.KEYCODE_INFO:
            case KeyEvent.KEYCODE_BUTTON_Y: case KeyEvent.KEYCODE_BACK: case KeyEvent.KEYCODE_BUTTON_START:
                menuOpen = true;
                menuSel = 0;
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT: case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_DPAD_UP: case KeyEvent.KEYCODE_DPAD_DOWN:
                keys.add(code);
                return true;
            default:
                return false;
        }
    }

    private static boolean isGameKey(int code) {
        return code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT
                || code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN
                || code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_BACK
                || code == KeyEvent.KEYCODE_MENU || code == KeyEvent.KEYCODE_ENTER;
    }

    private boolean menuKey(int code) {
        switch (code) {
            case KeyEvent.KEYCODE_BACK: case KeyEvent.KEYCODE_MENU: case KeyEvent.KEYCODE_SETTINGS:
            case KeyEvent.KEYCODE_BUTTON_B: case KeyEvent.KEYCODE_INFO:
                menuOpen = false;
                save();
                return true;
            case KeyEvent.KEYCODE_DPAD_UP:
                menuSel = (menuSel + MENU.length - 1) % MENU.length;
                return true;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                menuSel = (menuSel + 1) % MENU.length;
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
                adjust(-1);
                return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                adjust(+1);
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: case KeyEvent.KEYCODE_BUTTON_A:
                activate();
                return true;
            default:
                return true;
        }
    }

    private void adjust(int dir) {
        switch (menuSel) {
            case M_MODE:
                airMode = !airMode;
                if (!airMode && !hasTiltCenter) needAutocal = true;
                if (airMode && !air.isSetUp() && BleClient.STREAMING.equals(ble.state)) startSetup();
                break;
            case M_LINK: ble.setMode((ble.mode() + (dir > 0 ? 1 : 2)) % 3); break;
            case M_POINTER: {
                int n = MouseService.POINTER_NAMES.length;
                prefs.edit().putInt("tvPointer", (prefs.getInt("tvPointer", MouseService.MILO) + n + dir) % n).apply();
                break;
            }
            case M_INVX: proc.invertX = !proc.invertX; break;
            case M_INVY: proc.invertY = !proc.invertY; break;
            case M_SENS: proc.sensitivity = MotionProcessor.clamp(proc.sensitivity + 0.1 * dir, 0.3, 3.0); break;
            case M_SPEED: proc.maxSpeed = MotionProcessor.clamp(proc.maxSpeed + 50 * dir, 150, 1400); break;
            case M_DZ:
                if (airMode) air.deadzoneDps = MotionProcessor.clamp(air.deadzoneDps + 0.5 * dir, 0, 15);
                else proc.deadzoneDeg = MotionProcessor.clamp(proc.deadzoneDeg + 0.5 * dir, 0, 12);
                break;
            default: break;
        }
        syncSettings();
        save();
    }

    private void activate() {
        switch (menuSel) {
            case M_MODE: case M_INVX: case M_INVY: case M_LINK: case M_POINTER: adjust(1); break;
            case M_SETUP: menuOpen = false; airMode = true; startSetup(); save(); break;
            case M_RECENTER: menuOpen = false; recenter(); break;
            case M_GYRO: ble.sendCommand("c"); menuOpen = false; break;
            case M_RECONNECT: ble.reconnect(); menuOpen = false; break;
            case M_GAMES: menuOpen = false; setup = null; save(); openScreen(HOME); break;
            case M_EXIT: save(); host.exitGame(); break;
            default: break;
        }
    }

    // ---------------- drawing ----------------
    private void text(Canvas c, String s, float x, float y, float size, int color, Paint.Align a, boolean bold) {
        p.setStyle(Paint.Style.FILL);
        p.setTextSize(size);
        p.setColor(color);
        p.setTextAlign(a);
        p.setTypeface(bold ? Typeface.DEFAULT_BOLD : Typeface.MONOSPACE);
        c.drawText(s, x, y, p);
    }

    /** Text in the default (non-monospace) font: needed for correct Persian shaping. */
    private void textFa(Canvas c, String s, float x, float y, float size, int color) {
        p.setStyle(Paint.Style.FILL);
        p.setTypeface(Typeface.DEFAULT);
        p.setTextSize(size);
        p.setColor(color);
        p.setTextAlign(Paint.Align.CENTER);
        c.drawText(s, x, y, p);
    }

    @Override protected void onDraw(Canvas c) {
        float sc = Math.min(getWidth() / W, getHeight() / H);
        c.save();
        c.translate((getWidth() - W * sc) / 2, (getHeight() - H * sc) / 2);
        c.scale(sc, sc);
        double now = BleClient.now();

        c.drawRect(0, 0, W, H, bg);
        p.setColor(Color.rgb(27, 42, 58));
        p.setStrokeWidth(2);
        for (int i = 0; i < W; i += 80) c.drawLine(i, 0, i, H, p);
        for (int i = 0; i < H; i += 80) c.drawLine(0, i, W, i, p);
        if (screen == STARS || screen == HOME) stars.drawBackground(c, now);
        else if (screen > STARS) scenes[screen].drawBackground(c, now, gfx);

        if (logo != null) {                       // fits in the 30..220 px slot left of the status text
            float lh = 52, lw = lh * logo.getWidth() / logo.getHeight();
            logoDst.set(28, 24, 28 + lw, 24 + lh);
            c.drawBitmap(logo, null, logoDst, logoPaint);
        } else {
            text(c, "MILO", 40, 70, 60, Color.rgb(233, 240, 253), Paint.Align.LEFT, true);
        }
        text(c, String.format(Locale.US, "FPS %3.0f  %2.0fHz", fps, rateHz), W - 40, 105, 26, Color.rgb(164, 192, 222), Paint.Align.RIGHT, false);

        String st = ble.state;
        int stColor = BleClient.STREAMING.equals(st) ? Color.rgb(95, 211, 141)
                : (BleClient.SCANNING.equals(st) || BleClient.CONNECTING.equals(st) || BleClient.NO_DATA.equals(st)
                   || Link.NEEDS_OK.equals(st) || Link.SKIPPED.equals(st))
                ? Color.rgb(244, 201, 93) : Color.rgb(255, 123, 114);
        text(c, "● " + (Link.NEEDS_OK.equals(st) ? "WAITING FOR OK" : Link.SKIPPED.equals(st) ? "WI-FI SKIPPED" : st)
                + "  " + ble.type() + (screen == STARS ? "  •  " + (airMode ? "AIR MOUSE" : "TILT") : ""),
                230, 66, 32, stColor, Paint.Align.LEFT, true);

        if (screen == HOME) {
            drawHome(c);
        } else if (screen == STARS) {
            if (menuOpen) drawHud(c, now);        // sensor diagnostics only with the settings open
            stars.draw(c, now, gfx);
            text(c, "Catch the stars  •  avoid the bombs    OK = Milo to center    BACK = settings", W / 2, H - 24, 26,
                    Color.rgb(150, 160, 210), Paint.Align.CENTER, false);
        } else {
            scenes[screen].draw(c, now, gfx);
        }

        String msg = null;
        boolean bannerState = BleClient.SCANNING.equals(st) || BleClient.CONNECTING.equals(st)
                || BleClient.DISCONNECTED.equals(st) || BleClient.STREAMING.equals(st);
        if (!bannerState && !wifiConsentVisible()) msg = ble.detail;     // BT off, no data, sensor error, skipped
        if (msg != null && !msg.isEmpty())
            text(c, msg, W / 2, 120, 34, Color.rgb(244, 201, 93), Paint.Align.CENTER, true);

        if (screen == STARS && setup != null && BleClient.STREAMING.equals(st)) drawSetup(c, now);
        else if (screen != HOME) drawStatusBanner(c, now);
        if (menuOpen) drawMenu(c);
        if (wifiConsentVisible()) drawWifiConsent(c, now);
        c.restore();
    }

    /** Shown while the Wi-Fi link waits for the user's OK (only before the first-ever approval). */
    private boolean wifiConsentVisible() {
        return ble.wifi.isRunning() && Link.NEEDS_OK.equals(ble.wifi.state) && !BleClient.STREAMING.equals(ble.ble.state);
    }

    private void drawWifiConsent(Canvas c, double now) {
        p.setStyle(Paint.Style.FILL);
        p.setColor(Color.argb(200, 0, 0, 0));
        c.drawRect(0, 0, W, H, p);
        float l = 260, t = 110, r = W - 260, b = H - 90;
        gfx.panel(c, l, t, r, b, Color.rgb(16, 31, 47), 32);

        // Wi-Fi icon (animated arcs)
        float cx = l + 190, cy = t + 230;
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeWidth(16);
        int lit = (int) (now * 2.5) % 4;
        for (int i = 0; i < 3; i++) {
            float rr = 40 + i * 45;
            p.setColor(i < lit ? Gfx.BLUE : Color.argb(90, 110, 170, 255));
            rect.set(cx - rr, cy - rr, cx + rr, cy + rr);
            c.drawArc(rect, 225, 90, false, p);
        }
        p.setStrokeCap(Paint.Cap.BUTT);
        p.setStyle(Paint.Style.FILL);
        p.setColor(Gfx.BLUE);
        c.drawCircle(cx, cy + 5, 14, p);

        boolean retry = ble.wifi.detail.startsWith("Wi-Fi was not");
        float tx = l + 380;
        text(c, retry ? "Wi-Fi was not connected" : "Connect without Bluetooth", tx, t + 120, 54, Color.WHITE, Paint.Align.LEFT, true);
        p.setTypeface(Typeface.DEFAULT);
        p.setTextSize(42);
        p.setColor(Gfx.YELLOW);
        p.setTextAlign(Paint.Align.RIGHT);
        c.drawText(retry ? "اتصال وای‌فای انجام نشد"   // اتصال وای‌فای انجام نشد
                : "اتصال بدون بلوتوث", r - 60, t + 185, p);   // اتصال بدون بلوتوث

        // steps: English left, Persian right (separate strings so text direction stays correct)
        String[][] steps = {
                {"1", "The TV will ask to use the sensor's Wi-Fi", "تلویزیون برای وای‌فای سنسور اجازه می‌خواهد"},   // تلویزیون برای وای‌فای سنسور اجازه می‌خواهد
                {"2", "Choose  «اتصال»  (Connect)", "گزینهٔ «اتصال» را انتخاب کن"},   // گزینهٔ «اتصال» را انتخاب کن
                {"3", "Only once. TV internet stays connected", "فقط یک‌بار؛ اینترنت تلویزیون قطع نمی‌شود"}};   // فقط یک‌بار؛ اینترنت تلویزیون قطع نمی‌شود
        float sy = t + 330;
        for (String[] st : steps) {
            p.setStyle(Paint.Style.FILL);
            p.setColor(Gfx.BLUE);
            c.drawCircle(l + 110, sy - 14, 30, p);
            text(c, st[0], l + 110, sy, 36, Color.WHITE, Paint.Align.CENTER, true);
            text(c, st[1], l + 170, sy, 36, Gfx.WHITE, Paint.Align.LEFT, true);
            p.setTypeface(Typeface.DEFAULT);
            p.setTextSize(32);
            p.setColor(Gfx.MUTED);
            p.setTextAlign(Paint.Align.RIGHT);
            c.drawText(st[2], r - 60, sy + 46, p);
            sy += 105;
        }

        // mini preview of the system dialog, with the button to press highlighted
        float ml = l + 170, mt = sy - 20, mr = r - 60, mb = mt + 130;
        gfx.panel(c, ml, mt, mr, mb, Color.rgb(238, 238, 244), 22);
        text(c, "Milo-Motion", mr - 110, mt + 55, 30, Color.rgb(40, 40, 50), Paint.Align.RIGHT, true);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(5);
        p.setColor(Color.rgb(40, 40, 50));
        rect.set(mr - 90, mt + 25, mr - 40, mt + 75);
        c.drawArc(rect, 225, 90, false, p);
        float pulse = (float) (0.5 + 0.5 * Math.sin(now * 5));
        gfx.panel(c, ml + 20, mt + 30, ml + 190, mt + 105, Color.rgb(225, 225, 232), 30);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(6);
        p.setColor(Color.argb((int) (120 + 135 * pulse), 95, 211, 141));
        rect.set(ml + 14, mt + 24, ml + 196, mt + 111);
        c.drawRoundRect(rect, 34, 34, p);
        p.setStyle(Paint.Style.FILL);
        p.setTypeface(Typeface.DEFAULT_BOLD);
        p.setTextSize(32);
        p.setColor(Color.rgb(40, 40, 50));
        p.setTextAlign(Paint.Align.CENTER);
        c.drawText("اتصال", ml + 105, mt + 78, p);   // اتصال
        text(c, "← press this", ml + 220, mt + 78, 28, Gfx.GREEN, Paint.Align.LEFT, true);

        // buttons
        float by = b - 45;
        gfx.panel(c, W / 2 - 420, by - 52, W / 2 - 20, by + 22, Gfx.GREEN, 36);
        text(c, "OK  Continue", W / 2 - 220, by, 34, Color.rgb(10, 30, 20), Paint.Align.CENTER, true);
        gfx.panel(c, W / 2 + 20, by - 52, W / 2 + 420, by + 22, Color.rgb(50, 70, 95), 36);
        text(c, "BACK  Not now", W / 2 + 220, by, 34, Color.WHITE, Paint.Align.CENTER, true);
    }

    private void drawHome(Canvas c) {
        double tNow = BleClient.now();
        float mb = (float) Math.sin(tNow * 3) * 6;                // Milo mascots bobbing next to the title
        Gfx.drawCatStatic(c, p, path, rect, W / 2 - 380, 160 + mb, 2.4f, ((int) (tNow / 3)) % 3 == 0, false);
        Gfx.drawCatStatic(c, p, path, rect, W / 2 + 380, 160 - mb, 2.4f, ((int) (tNow / 3)) % 3 == 1, false);
        text(c, "CHOOSE A GAME", W / 2 + 4, 179, 64, Color.argb(150, 0, 0, 0), Paint.Align.CENTER, true);
        text(c, "CHOOSE A GAME", W / 2, 175, 64, Gfx.YELLOW, Paint.Align.CENTER, true);
        textFa(c, "یک بازی انتخاب کن", W / 2, 225, 34, Gfx.MUTED);   // یک بازی انتخاب کن

        // 6 x 2 grid of square game tiles
        final int cols = HOME_COLS;
        final float s = 270, gap = 30;
        final float x0 = (W - (cols * s + (cols - 1) * gap)) / 2, y0 = 265;
        int[] colors = {Color.rgb(244, 190, 60), Color.rgb(80, 150, 255), Color.rgb(255, 95, 90), Color.rgb(60, 200, 120),
                Color.rgb(250, 140, 50), Color.rgb(236, 80, 140), Color.rgb(160, 110, 255), Color.rgb(40, 200, 210), Color.rgb(255, 120, 190), Color.rgb(60, 170, 255), Color.rgb(140, 100, 240)};
        for (int i = 0; i < GAMES.length; i++) {
            float x = x0 + (i % cols) * (s + gap), y = y0 + (i / cols) * (s + gap + 10);
            boolean sel = i == homeSel;
            int col = colors[i % colors.length];
            int dark = Color.rgb(Color.red(col) * 45 / 100, Color.green(col) * 45 / 100, Color.blue(col) * 45 / 100);
            c.save();
            if (sel) {                                     // selected tile: pops up, bigger, glowing
                float pulse = (float) Math.sin(tNow * 5);
                c.translate(0, -10 - pulse * 4);
                c.scale(1.1f, 1.1f, x + s / 2, y + s / 2);
                gfx.panel(c, x - 16, y - 16, x + s + 16, y + s + 26, GameFx.withAlpha(col, (int) (90 + 40 * pulse)), 46);
            }
            gfx.panel(c, x + 6, y + 18, x + s + 6, y + s + 22, Color.argb(110, 0, 0, 0), 34);   // shadow
            gfx.panel(c, x, y + 12, x + s, y + s + 12, dark, 34);                                 // 3D button edge
            p.setStyle(Paint.Style.FILL);
            p.setShader(new LinearGradient(0, y, 0, y + s, col, Color.rgb(
                    Color.red(col) * 65 / 100, Color.green(col) * 65 / 100, Color.blue(col) * 65 / 100), Shader.TileMode.CLAMP));
            rect.set(x, y, x + s, y + s);
            c.drawRoundRect(rect, 34, 34, p);
            p.setShader(null);
            p.setColor(Color.argb(55, 255, 255, 255));                    // glossy top half
            rect.set(x + 8, y + 8, x + s - 8, y + s * 0.45f);
            c.drawRoundRect(rect, 28, 28, p);
            p.setColor(Color.argb(70, 0, 0, 0));                          // icon plate
            c.drawCircle(x + s / 2, y + 110, 90, p);
            float cx = x + s / 2, iy = y + 110;
            float iconK = 0.62f;                           // icons were drawn for 330 px cards
            c.save();
            c.scale(iconK, iconK, cx, iy);
            switch (i) {                                   // simple icons
                case STARS:
                    gfx.drawCat(c, cx - 50, iy + 10, 2.2f);
                    text(c, "★", cx + 90, iy - 10, 90, colors[i], Paint.Align.CENTER, true);
                    break;
                case LAB:
                    p.setColor(colors[i]);
                    p.setStrokeWidth(6);
                    for (int k = 0; k < 13; k++)
                        c.drawLine(cx - 130 + k * 20, iy + (float) Math.sin(k * 0.9) * 50, cx - 110 + k * 20, iy + (float) Math.sin((k + 1) * 0.9) * 50, p);
                    break;
                case BONK:                                 // a mole peeking out of its hole, and a mallet
                    p.setColor(Color.rgb(50, 32, 22));
                    rect.set(cx - 110, iy + 50, cx + 50, iy + 100);
                    c.drawOval(rect, p);
                    p.setColor(Color.rgb(150, 100, 70));
                    rect.set(cx - 85, iy - 50, cx + 25, iy + 75);
                    c.drawRoundRect(rect, 55, 55, p);
                    p.setColor(Color.WHITE);
                    c.drawCircle(cx - 52, iy - 12, 13, p);
                    c.drawCircle(cx - 8, iy - 12, 13, p);
                    p.setColor(Color.rgb(30, 25, 30));
                    c.drawCircle(cx - 50, iy - 10, 6, p);
                    c.drawCircle(cx - 6, iy - 10, 6, p);
                    p.setColor(Color.rgb(240, 120, 140));
                    c.drawCircle(cx - 30, iy + 14, 11, p);
                    p.setColor(Color.rgb(150, 104, 66));
                    rect.set(cx - 110, iy + 72, cx + 50, iy + 108);
                    c.drawRect(rect, p);
                    c.save();
                    c.rotate(-30, cx + 70, iy - 20);
                    p.setColor(Color.rgb(175, 120, 70));
                    c.drawRect(cx + 62, iy - 40, cx + 78, iy + 90, p);
                    p.setColor(Color.rgb(220, 70, 60));
                    rect.set(cx + 20, iy - 90, cx + 120, iy - 30);
                    c.drawRoundRect(rect, 16, 16, p);
                    c.restore();
                    break;
                case JUMP:
                    gfx.drawCat(c, cx - 40, iy - 30, 2.0f);
                    gfx.panel(c, cx + 50, iy + 10, cx + 110, iy + 80, Color.rgb(130, 120, 110), 12);
                    p.setColor(Color.rgb(90, 140, 90));
                    c.drawRect(cx - 130, iy + 80, cx + 130, iy + 88, p);
                    break;
                case MELODY:                               // four coloured note bars rising, and a note
                    int[] lc = {Color.rgb(255, 123, 114), Color.rgb(244, 201, 93), Color.rgb(95, 211, 141), Color.rgb(110, 170, 255)};
                    for (int k = 0; k < 4; k++)
                        gfx.panel(c, cx - 130 + k * 66, iy + 40 - k * 32, cx - 78 + k * 66, iy + 80, lc[k], 10);
                    text(c, "♪", cx + 95, iy - 50, 80, colors[i], Paint.Align.CENTER, true);
                    break;
                case SLICE:                                // a cut orange and the blade's streak
                    p.setColor(Color.rgb(245, 150, 40));
                    c.drawArc(cx - 120, iy - 60, cx - 10, iy + 50, 100, 180, true, p);
                    c.drawArc(cx + 10, iy - 40, cx + 120, iy + 70, -80, 180, true, p);
                    p.setColor(Color.rgb(255, 205, 110));
                    c.drawArc(cx - 110, iy - 50, cx - 20, iy + 40, 100, 180, true, p);
                    c.drawArc(cx + 20, iy - 30, cx + 110, iy + 60, -80, 180, true, p);
                    p.setStyle(Paint.Style.STROKE);
                    p.setStrokeCap(Paint.Cap.ROUND);
                    p.setStrokeWidth(12);
                    p.setColor(Color.argb(200, 235, 248, 255));
                    c.drawLine(cx - 140, iy + 90, cx + 140, iy - 90, p);
                    p.setStrokeCap(Paint.Cap.BUTT);
                    p.setStyle(Paint.Style.FILL);
                    break;
                case NOTES:                                // three piano keys and a note
                    for (int k = -1; k <= 1; k++)
                        gfx.panel(c, cx - 45 + k * 92, iy - 70, cx + 45 + k * 92, iy + 80,
                                k == 0 ? colors[i] : Color.rgb(236, 240, 246), 10);
                    gfx.panel(c, cx - 70, iy - 70, cx - 22, iy + 10, Color.rgb(28, 34, 48), 6);
                    gfx.panel(c, cx + 22, iy - 70, cx + 70, iy + 10, Color.rgb(28, 34, 48), 6);
                    text(c, "♫", cx, iy - 90, 70, colors[i], Paint.Align.CENTER, true);
                    break;
                case BALLOON:                              // hot-air balloon with Milo
                    p.setColor(colors[i]);
                    c.drawCircle(cx, iy - 30, 62, p);
                    p.setColor(Color.rgb(250, 205, 92));
                    c.drawRect(cx - 12, iy - 88, cx + 12, iy + 28, p);
                    gfx.panel(c, cx - 32, iy + 48, cx + 32, iy + 82, Color.rgb(150, 100, 60), 8);
                    gfx.drawCat(c, cx, iy + 46, 0.9f);
                    text(c, "♪", cx + 95, iy - 50, 60, colors[i], Paint.Align.CENTER, true);
                    break;
                case RETRO: {                              // a game pad: D-pad and four buttons
                    gfx.panel(c, cx - 150, iy - 70, cx + 150, iy + 70, Color.rgb(40, 44, 60), 60);
                    gfx.panel(c, cx - 140, iy - 60, cx + 140, iy + 60, Color.rgb(70, 76, 100), 52);
                    p.setColor(Color.rgb(230, 235, 245));
                    c.drawRect(cx - 108, iy - 12, cx - 48, iy + 12, p);
                    c.drawRect(cx - 90, iy - 30, cx - 66, iy + 30, p);
                    int[] bc = {Color.rgb(235, 70, 80), Color.rgb(60, 190, 120), Color.rgb(80, 140, 250), Color.rgb(245, 200, 60)};
                    float[][] bp = {{78, -26}, {104, 0}, {78, 26}, {52, 0}};
                    for (int k = 0; k < 4; k++) { p.setColor(bc[k]); c.drawCircle(cx + bp[k][0], iy + bp[k][1], 14, p); }
                    break;
                }
                default:                                   // racer: car + steering wheel
                    gfx.panel(c, cx - 95, iy - 75, cx - 15, iy + 75, colors[i], 22);
                    gfx.panel(c, cx - 85, iy - 55, cx - 25, iy - 25, Color.rgb(170, 210, 240), 8);
                    gfx.drawCat(c, cx - 55, iy + 25, 1.0f);
                    p.setStyle(Paint.Style.STROKE);
                    p.setStrokeWidth(12);
                    p.setColor(Color.rgb(220, 225, 235));
                    c.drawCircle(cx + 75, iy, 55, p);
                    c.drawLine(cx + 20, iy, cx + 130, iy, p);
                    c.drawLine(cx + 75, iy, cx + 75, iy + 55, p);
                    p.setStyle(Paint.Style.FILL);
                    break;
            }
            c.restore();
            String name = GAMES[i].startsWith("Milo ") ? GAMES[i].substring(5) : GAMES[i];   // short label on the tile
            float ts = name.length() > 8 ? 34 : 40;
            text(c, name, cx + 2, y + s - 31, ts, Color.argb(140, 0, 0, 0), Paint.Align.CENTER, true);
            text(c, name, cx, y + s - 34, ts, Color.WHITE, Paint.Align.CENTER, true);
            p.setStyle(Paint.Style.STROKE);                               // border: white + thick when selected
            p.setStrokeWidth(sel ? 8 : 3);
            p.setColor(sel ? Color.WHITE : Color.argb(90, 255, 255, 255));
            rect.set(x, y, x + s, y + s);
            c.drawRoundRect(rect, 34, 34, p);
            p.setStyle(Paint.Style.FILL);
            if (sel) {                                     // round "play" badge on the corner
                float bx = x + s - 18, by = y + 18;
                p.setColor(Color.WHITE);
                c.drawCircle(bx, by, 36, p);
                p.setColor(dark);
                path.reset();
                path.moveTo(bx - 10, by - 17);
                path.lineTo(bx + 18, by);
                path.lineTo(bx - 10, by + 17);
                path.close();
                c.drawPath(path, p);
            }
            c.restore();                                   // tile lift/scale
        }

        // info bar: only the selected game's description
        int sc = colors[homeSel % colors.length];
        float bt = 960, bb = 1036, bl = 210, br = W - 210;
        gfx.panel(c, bl, bt, br, bb, Color.argb(215, 10, 18, 34), 38);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(4);
        p.setColor(GameFx.withAlpha(sc, 200));
        rect.set(bl, bt, br, bb);
        c.drawRoundRect(rect, 38, 38, p);
        p.setStyle(Paint.Style.FILL);
        text(c, GAMES[homeSel], bl + 40, bt + 50, 38, sc, Paint.Align.LEFT, true);
        p.setTypeface(Typeface.DEFAULT_BOLD);
        p.setTextSize(38);
        float nameW = p.measureText(GAMES[homeSel]);
        boolean err = homeMsg != null && tNow - homeMsgAt < 5;
        text(c, err ? homeMsg : GAMES_INFO[homeSel], bl + 70 + nameW, bt + 50, 30, err ? Gfx.RED : Color.rgb(225, 232, 245), Paint.Align.LEFT, false);
        gfx.panel(c, br - 210, bt + 12, br - 14, bb - 12, Gfx.GREEN, 28);
        text(c, "OK ▶ PLAY", br - 112, bt + 50, 30, Color.rgb(10, 30, 20), Paint.Align.CENTER, true);
        text(c, "◀ ▶ ▲ ▼  choose     BACK  exit", W / 2, H - 14, 24, Gfx.MUTED, Paint.Align.CENTER, false);
    }

    private void drawSetup(Canvas c, double now) {
        p.setStyle(Paint.Style.FILL);
        p.setColor(Color.argb(215, 8, 16, 26));
        rect.set(W / 2 - 640, H / 2 - 260, W / 2 + 640, H / 2 + 170);
        c.drawRoundRect(rect, 30, 30, p);
        double prog = setup.progress();
        text(c, "Direction setup", W / 2, H / 2 - 190, 40, Color.rgb(164, 192, 222), Paint.Align.CENTER, true);
        text(c, "Move your hand  UP ↑  and  DOWN ↓  a few times",
                W / 2, H / 2 - 90, 58, Color.rgb(244, 201, 93), Paint.Align.CENTER, true);
        textFa(c, "دستت را چند بار بالا و پایین ببر (اول بالا)",
                W / 2, H / 2 - 10, 48, Color.rgb(230, 238, 250));
        // progress bar
        float bx = W / 2f - 400, by = H / 2f + 50;
        p.setColor(Color.rgb(40, 56, 76));
        rect.set(bx, by, bx + 800, by + 26);
        c.drawRoundRect(rect, 13, 13, p);
        p.setColor(Color.rgb(244, 201, 93));
        rect.set(bx, by, bx + (float) (800 * prog), by + 26);
        c.drawRoundRect(rect, 13, 13, p);
        String sub = setup.error != null ? setup.error : "Start with UP. Slow is fine.";
        text(c, sub, W / 2, H / 2 + 130, 36, setup.error != null ? Color.rgb(255, 160, 120) : Color.rgb(150, 200, 160),
                Paint.Align.CENTER, true);
    }

    private void drawHud(Canvas c, double now) {
        String[] lines = new String[8];
        int n = 0;
        if (last != null) {
            lines[n++] = String.format(Locale.US, "Roll %+7.1f°  Pitch %+6.1f°", last.p.roll, last.p.pitch);
            if (airMode) {
                lines[n++] = String.format(Locale.US, "Hand X %+6.0f°/s  Y %+6.0f°/s", air.rateX, air.rateY);
                double[] b = air.bias();
                lines[n++] = String.format(Locale.US, "Gyro bias %+.1f %+.1f %+.1f", b[0], b[1], b[2]);
            } else {
                lines[n++] = String.format(Locale.US, "Gyro %6.1f°/s  Accel %5.2fg", last.p.gyro, last.p.accel);
                lines[n++] = String.format(Locale.US, "Offset X %+5.1f°  Y %+5.1f°", proc.offX, proc.offY);
            }
        }
        String dir = "REMOTE".equals(source) ? "REMOTE" : (airMode ? air.direction() : proc.direction());
        lines[n++] = String.format(Locale.US, "Move %-10s %5.0f px/s", dir, speedNow);
        double lat = latencyEstimateMs();
        lines[n++] = ble.rttMs >= 0
                ? String.format(Locale.US, "Rate %3.0fHz  RTT %3.0fms  est.lat %3.0fms", rateHz, ble.rttMs, lat)
                : String.format(Locale.US, "Rate %3.0fHz  RTT -", rateHz);
        lines[n++] = String.format(Locale.US, "invalid %d  gaps %d  reconnect %d", ble.invalid, ble.gaps, ble.reconnects);
        lines[n++] = String.format(Locale.US, "inv X:%s Y:%s  sens %.1f  dz %.1f%s", proc.invertX ? "on" : "off",
                proc.invertY ? "on" : "off", proc.sensitivity, airMode ? air.deadzoneDps : proc.deadzoneDeg,
                airMode ? "°/s" : "°");
        float lh = 36, top = H - 60 - lh * n;
        p.setStyle(Paint.Style.FILL);
        p.setColor(Color.argb(150, 11, 21, 32));
        rect.set(24, top - 40, 760, H - 52);
        c.drawRoundRect(rect, 14, 14, p);
        for (int i = 0; i < n; i++)
            text(c, lines[i], 44, top + i * lh, 28, Color.rgb(207, 224, 245), Paint.Align.LEFT, false);
    }

    /** Big center banner: connecting progress, then "Ready! Play" for 3 s. */
    private void drawStatusBanner(Canvas c, double now) {
        String title, sub;
        int color;
        double age = now - readyAt;
        String st = ble.state;
        if (age < 3.0 && BleClient.STREAMING.equals(st)) {
            title = "READY!  PLAY";
            sub = "آماده‌ای، بازی کن!";  // آماده‌ای، بازی کن!
            color = Color.rgb(95, 211, 141);
        } else if (BleClient.STREAMING.equals(st) && !airMode && proc.isCalibrating()) {
            boolean retry = proc.lastCalibration != null && proc.lastCalibration[3] == 0;
            title = retry ? "Hold the sensor still" : "Sensor connected";
            sub = "Hold still to start...  ثابت نگه دار";        // ثابت نگه دار
            color = Color.rgb(244, 201, 93);
        } else if (BleClient.SCANNING.equals(st) || BleClient.CONNECTING.equals(st) || BleClient.DISCONNECTED.equals(st)) {
            int dots = (int) (now * 2) % 4;
            title = (BleClient.CONNECTING.equals(st) ? "Connecting" : "Searching for sensor") + "....".substring(0, dots);
            sub = "Turn on the Milo sensor  •  سنسور را روشن کن";  // سنسور را روشن کن
            color = Color.rgb(164, 192, 222);
        } else {
            return;
        }
        float alpha = (float) (age < 3.0 && age > 2.4 ? (3.0 - age) / 0.6 : 1.0);
        p.setStyle(Paint.Style.FILL);
        p.setColor(Color.argb((int) (200 * alpha), 8, 16, 26));
        rect.set(W / 2 - 520, H / 2 - 170, W / 2 + 520, H / 2 + 80);
        c.drawRoundRect(rect, 30, 30, p);
        int col = Color.argb((int) (255 * alpha), Color.red(color), Color.green(color), Color.blue(color));
        text(c, title, W / 2, H / 2 - 50, 84, col, Paint.Align.CENTER, true);
        textFa(c, sub, W / 2, H / 2 + 30, 44, Color.argb((int) (230 * alpha), 230, 238, 250));
    }

    private void drawMenu(Canvas c) {
        p.setStyle(Paint.Style.FILL);
        p.setColor(Color.argb(170, 0, 0, 0));
        c.drawRect(0, 0, W, H, p);
        float x0 = 520, y0 = 40, rowH = 60;
        p.setColor(Color.rgb(16, 31, 47));
        rect.set(x0, y0 - 20, W - x0, y0 + 150 + rowH * MENU.length);
        c.drawRoundRect(rect, 24, 24, p);
        text(c, "Settings", W / 2, y0 + 45, 44, Color.WHITE, Paint.Align.CENTER, true);
        for (int i = 0; i < MENU.length; i++) {
            float y = y0 + 115 + i * rowH;
            if (i == menuSel) {
                p.setStyle(Paint.Style.FILL);
                p.setColor(Color.rgb(46, 86, 130));
                rect.set(x0 + 20, y - 45, W - x0 - 20, y + 17);
                c.drawRoundRect(rect, 12, 12, p);
            }
            text(c, MENU[i], x0 + 50, y, 32, Color.rgb(230, 238, 250), Paint.Align.LEFT, true);
            String val = "";
            switch (i) {
                case M_MODE: val = airMode ? "◀ AIR MOUSE ▶" : "◀ TILT ▶"; break;
                case M_SETUP: val = air.isSetUp() ? "saved" : "not set"; break;
                case M_LINK: val = "\u25C0 " + LinkManager.MODE_NAMES[ble.mode()] + " \u25B6"; break;
                case M_POINTER: {
                    int st = prefs.getInt("tvPointer", MouseService.MILO);
                    val = "\u25C0 " + MouseService.POINTER_NAMES[st] + " \u25B6";
                    p.setTypeface(Typeface.DEFAULT_BOLD);
                    p.setTextSize(32);
                    float vx = W - x0 - 50 - p.measureText(val) - 40;   // a preview of the pointer left of its name
                    boolean arrow = st == MouseService.ARROW;
                    MouseService.drawPointer(c, p, path, rect, st, vx - (arrow ? 14 : 0), y - 12 - (arrow ? 22 : 0), 0.8f, false);
                    break;
                }
                case M_INVX: val = proc.invertX ? "ON" : "OFF"; break;
                case M_INVY: val = proc.invertY ? "ON" : "OFF"; break;
                case M_SENS: val = String.format(Locale.US, "◀ %.1f ▶", proc.sensitivity); break;
                case M_SPEED: val = String.format(Locale.US, "◀ %.0f ▶", proc.maxSpeed); break;
                case M_DZ: val = airMode ? String.format(Locale.US, "◀ %.1f°/s ▶", air.deadzoneDps)
                        : String.format(Locale.US, "◀ %.1f° ▶", proc.deadzoneDeg); break;
                default: break;
            }
            text(c, val, W - x0 - 50, y, 32, Color.rgb(244, 201, 93), Paint.Align.RIGHT, true);
        }
        text(c, "Up/Down select  Left/Right change  OK activate  BACK close", W / 2,
                y0 + 100 + MENU.length * rowH, 20, Color.rgb(150, 175, 200), Paint.Align.CENTER, false);
    }

}
