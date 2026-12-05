package com.milo.motion;

import android.Manifest;
import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Choreographer;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;

/**
 * Milo X as a mouse for the WHOLE TV (outside the Milo app too). An accessibility service:
 * it keeps its own sensor link, moves a pointer drawn in an accessibility overlay with the air
 * mouse, and a flick DOWN (FlickAim, the Milo Bonk hammer flick) taps where the pointer is.
 * While Milo's own activity (or Milo Driver) uses the sensor, the service lets go of the link and
 * hides the pointer. Turn it on/off in TV Settings > Accessibility > "Milo X Air Mouse".
 */
public final class MouseService extends AccessibilityService implements Choreographer.FrameCallback {
    private static final String TAG = "MiloMouse";
    private static final double HIDE_AFTER_S = 8;
    private static volatile MouseService instance;
    private static volatile boolean appUsesSensor = false;

    /** Milo's activity (or Milo Driver) starts/stops using the sensor. Main thread only. */
    static void appUsesSensor(boolean uses) {
        appUsesSensor = uses;
        MouseService s = instance;
        if (s != null) s.sync();
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final AirMouse air = new AirMouse();
    private final FlickAim flick = new FlickAim();
    private LinkManager link;
    private WindowManager wm;
    private Pointer pointer;
    private WindowManager.LayoutParams lp;
    private boolean pointerAdded = false, shown = false, framing = false;
    private int sw = 1920, sh = 1080;
    private float x, y, k = 1;
    private double lastFrame = -1, lastSampleT = -10, lastMove = -10;

    @Override protected void onServiceConnected() {
        instance = this;
        wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        readScreen();
        x = sw / 2f;
        y = sh / 2f;
        lp = new WindowManager.LayoutParams(1, 1,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        Log.i(TAG, "service on, screen " + sw + "x" + sh);
        sync();
    }

    private void readScreen() {
        if (Build.VERSION.SDK_INT >= 30) {
            Rect b = wm.getMaximumWindowMetrics().getBounds();
            sw = b.width();
            sh = b.height();
        } else {
            DisplayMetrics dm = new DisplayMetrics();
            wm.getDefaultDisplay().getRealMetrics(dm);
            sw = dm.widthPixels;
            sh = dm.heightPixels;
        }
        k = sw / Gfx.W;                                               // air-mouse speeds are for a 1920-wide screen
    }

    /** Owns the sensor link only while Milo's app does not. */
    private void sync() {
        if (wm == null) return;
        if (appUsesSensor) {
            main.removeCallbacks(startLink);
            if (link != null) {
                link.stop();
                link = null;
                Log.i(TAG, "Milo app uses the sensor: mouse paused");
            }
            showPointer(false);
        } else if (link == null) {
            main.removeCallbacks(startLink);
            main.postDelayed(startLink, 600);                         // let the app's link close first
        }
    }

    private final Runnable startLink = () -> {
        if (appUsesSensor || link != null || instance != this) return;
        SharedPreferences prefs = getSharedPreferences("milo", Context.MODE_PRIVATE);
        loadAir(prefs);
        makePointer(prefs.getInt("tvPointer", MILO));
        flick.reset();
        link = new LinkManager(this, prefs);
        boolean bt = checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED;
        link.setBleAllowed(bt);
        link.start();
        Log.i(TAG, "mouse link started (ble=" + bt + ", airSetUp=" + air.isSetUp() + ")");
        if (!framing) { framing = true; lastFrame = -1; Choreographer.getInstance().postFrameCallback(this); }
    };

    /** (Re)builds the pointer window for the chosen look (picked in Milo's Settings). */
    private void makePointer(int style) {
        if (pointer != null && pointer.style == style) return;
        boolean was = shown;
        showPointer(false);
        pointer = new Pointer(this, k, style);
        lp.width = lp.height = pointer.size;
        if (was) showPointer(true);
    }

    private void loadAir(SharedPreferences prefs) {
        air.invertX = prefs.getBoolean("invX", false);
        air.invertY = prefs.getBoolean("invY", false);
        air.sensitivity = prefs.getFloat("sens", 1.0f);
        air.deadzoneDps = prefs.getFloat("airDz", 3f);
        if (prefs.contains("airU0") && prefs.getBoolean("airSetupV2", false))
            air.axisU = new double[]{prefs.getFloat("airU0", 0), prefs.getFloat("airU1", 0), prefs.getFloat("airU2", 0)};
    }

    @Override public void doFrame(long frameTimeNanos) {
        if (link == null) { framing = false; return; }
        Choreographer.getInstance().postFrameCallback(this);
        double now = Link.now();
        double dt = lastFrame < 0 ? 0.016 : Math.min(0.05, now - lastFrame);
        lastFrame = now;
        Link.Sample s;
        while ((s = link.poll()) != null) {
            lastSampleT = s.t;
            if (s.p.hasGyroAxes) air.update(s.p.gx, s.p.gy, s.p.gz, s.p.roll, s.p.pitch, s.t);
        }
        if (!air.isSetUp()) return;                                   // up/down unknown: do the setup in Milo Stars
        boolean live = now - lastSampleT < 0.3;
        double[] v = air.compute(now);
        double ry = air.rateY;
        float ox = x, oy = y;
        if (!flick.beforeMove(now, ry, air.rateX, live, x, y)) {
            x = Math.max(0, Math.min(sw - 1, x + (float) (v[0] * k * dt)));
            y = Math.max(0, Math.min(sh - 1, y + (float) (v[1] * k * dt)));
        }
        if (Math.abs(x - ox) + Math.abs(y - oy) > 0.5f) lastMove = now;
        if (flick.afterMove(now, ry, live, ox, oy)) {
            x = flick.aimX;
            y = flick.aimY;
            lastMove = now;
            if (shown) tap(x, y);                                     // the first flick only wakes the pointer up
            pointer.clickT = now;
        }
        boolean want = now - lastMove < HIDE_AFTER_S;
        if (want != shown) showPointer(want);
        if (shown) {
            int px = Math.round(x) - pointer.hot, py = Math.round(y) - pointer.hot;
            if (px != lp.x || py != lp.y) {
                lp.x = px;
                lp.y = py;
                wm.updateViewLayout(pointer, lp);
            }
            if (now - pointer.clickT < 0.6) pointer.invalidate();          // tap ring + Milo smiling
        }
    }

    private void showPointer(boolean on) {
        if (pointer == null) return;
        if (on && !pointerAdded) {
            lp.x = Math.round(x) - pointer.hot;
            lp.y = Math.round(y) - pointer.hot;
            wm.addView(pointer, lp);
            pointerAdded = true;
        } else if (!on && pointerAdded) {
            wm.removeView(pointer);
            pointerAdded = false;
        }
        shown = on;
    }

    private void tap(float tx, float ty) {
        Path p = new Path();
        p.moveTo(tx, ty);
        GestureDescription g = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(p, 0, 60)).build();
        boolean ok = dispatchGesture(g, null, null);
        Log.i(TAG, String.format(java.util.Locale.US, "tap %.0f,%.0f %s", tx, ty, ok ? "sent" : "refused"));
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent e) { }

    @Override public void onInterrupt() { }

    @Override public void onDestroy() {
        instance = null;
        main.removeCallbacks(startLink);
        if (link != null) { link.stop(); link = null; }
        showPointer(false);
        super.onDestroy();
    }

    // pointer looks, chosen in Milo's Settings ("TV pointer"), saved as prefs "tvPointer"
    static final int ARROW = 0, MILO = 1, PAW = 2, STAR = 3, HEART = 4;
    static final String[] POINTER_NAMES = {"ARROW", "MILO CAT", "PAW", "STAR", "HEART"};

    /**
     * Draws a pointer look. (x, y) is the click point: the arrow's tip, or the icon's centre (Milo's
     * nose, the paw's pad, ...). s = scale (1 at 1080p). happy = just clicked (Milo smiles).
     */
    static void drawPointer(Canvas c, Paint p, Path path, RectF rect, int style, float x, float y, float s, boolean happy) {
        p.setShader(null);
        p.setStrokeJoin(Paint.Join.ROUND);
        switch (style) {
            case MILO:
                Gfx.drawCatStatic(c, p, path, rect, x, y + 4 * s, 1.35f * s, happy, false);
                break;
            case PAW: {
                int fill = Color.rgb(255, 170, 190), edge = Color.rgb(120, 70, 60);
                for (int pass = 0; pass < 2; pass++) {
                    p.setStyle(pass == 0 ? Paint.Style.FILL : Paint.Style.STROKE);
                    p.setStrokeWidth(3 * s);
                    p.setColor(pass == 0 ? fill : edge);
                    rect.set(x - 17 * s, y - 6 * s, x + 17 * s, y + 22 * s);      // main pad
                    c.drawOval(rect, p);
                    float[][] toes = {{-20, -16}, {-7, -27}, {7, -27}, {20, -16}};
                    for (float[] t : toes) {
                        rect.set(x + (t[0] - 7) * s, y + (t[1] - 9) * s, x + (t[0] + 7) * s, y + (t[1] + 9) * s);
                        c.drawOval(rect, p);
                    }
                }
                break;
            }
            case STAR:
            case HEART: {
                path.reset();
                if (style == STAR) {
                    for (int k = 0; k < 10; k++) {
                        double a = k * Math.PI / 5 - Math.PI / 2;
                        float r = (k % 2 == 0 ? 28 : 12) * s;
                        float px = x + (float) Math.cos(a) * r, py = y + (float) Math.sin(a) * r;
                        if (k == 0) path.moveTo(px, py); else path.lineTo(px, py);
                    }
                    path.close();
                } else {
                    path.moveTo(x, y + 24 * s);
                    path.cubicTo(x - 40 * s, y - 2 * s, x - 22 * s, y - 34 * s, x, y - 14 * s);
                    path.cubicTo(x + 22 * s, y - 34 * s, x + 40 * s, y - 2 * s, x, y + 24 * s);
                    path.close();
                }
                p.setStyle(Paint.Style.FILL);
                p.setColor(Color.argb(90, 0, 0, 0));
                c.save();
                c.translate(3 * s, 4 * s);
                c.drawPath(path, p);
                c.restore();
                p.setColor(style == STAR ? Color.rgb(255, 212, 70) : Color.rgb(255, 80, 110));
                c.drawPath(path, p);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(3 * s);
                p.setColor(style == STAR ? Color.rgb(225, 140, 20) : Color.rgb(170, 30, 60));
                c.drawPath(path, p);
                p.setStyle(Paint.Style.FILL);
                p.setColor(Color.argb(150, 255, 255, 255));
                c.drawCircle(x - 8 * s, y - 8 * s, 4 * s, p);
                break;
            }
            default: {                                                    // arrow, tip at (x, y)
                path.reset();
                path.moveTo(x, y);
                path.lineTo(x, y + 46 * s);
                path.lineTo(x + 12 * s, y + 35 * s);
                path.lineTo(x + 21 * s, y + 55 * s);
                path.lineTo(x + 29 * s, y + 51 * s);
                path.lineTo(x + 20 * s, y + 32 * s);
                path.lineTo(x + 35 * s, y + 32 * s);
                path.close();
                p.setStyle(Paint.Style.FILL);
                p.setColor(Color.argb(90, 0, 0, 0));
                c.save();
                c.translate(3 * s, 4 * s);
                c.drawPath(path, p);
                c.restore();
                p.setColor(Color.WHITE);
                c.drawPath(path, p);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(3 * s);
                p.setColor(Color.rgb(255, 140, 40));
                c.drawPath(path, p);
                break;
            }
        }
        p.setStyle(Paint.Style.FILL);
    }

    /** The pointer window: the chosen look with its click point at (hot, hot), and a ring that pops on a tap. */
    private static final class Pointer extends View {
        final int size, hot, style;
        final float s;
        double clickT = -10;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final RectF rect = new RectF();

        Pointer(Context c, float k, int style) {
            super(c);
            this.style = style;
            s = Math.max(0.6f, k);
            size = Math.round(110 * s);
            hot = style == ARROW ? Math.round(40 * s) : size / 2;
        }

        @Override protected void onDraw(Canvas c) {
            double t = Link.now() - clickT;
            if (t < 0.4) {                                            // tap ring
                float a = (float) (t / 0.4);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(5 * s);
                p.setColor(Color.argb((int) (230 * (1 - a)), 255, 210, 80));
                c.drawCircle(hot, hot, (8 + 40 * a) * s, p);
            }
            float pop = t < 0.15 ? (float) (1 - 0.18 * Math.sin(t / 0.15 * Math.PI)) : 1;   // squeeze on a tap
            c.save();
            c.scale(pop, pop, hot, hot);
            drawPointer(c, p, path, rect, style, hot, hot, s, t < 0.5);
            c.restore();
        }
    }
}
