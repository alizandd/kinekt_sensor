package com.milo.motion;

import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;

import java.util.Locale;

/**
 * Power Punch: hold still -> 3-2-1 -> GO! (2 s) -> punch/shake as hard as you can.
 * Score = peak gravity-free acceleration (g). Best score is saved. Runs in a loop, no button needed.
 */
public final class PunchScene implements Scene {
    private static final int STILL = 0, COUNT = 1, GO = 2, RESULT = 3;
    private final SharedPreferences prefs;
    private final AccelTools.PunchMeter meter = new AccelTools.PunchMeter();
    private int state = STILL;
    private double stateT = 0, stillSince = -1, now = 0;
    private double live = 0, best;
    private boolean saturated = false, newBest = false, tooEarly = false;
    private final RectF arc = new RectF();

    public PunchScene(SharedPreferences prefs) {
        this.prefs = prefs;
        best = prefs.getFloat("punchBest", 0);
    }

    private void go(int s, double t) { state = s; stateT = t; }

    @Override public void onSample(Packet p, double t, AccelTools.LinearAccel la) {
        if (!p.hasAccelAxes) return;
        live = la.total;
        boolean quiet = la.total < 0.15 && p.gyro < 20;
        switch (state) {
            case STILL:
                if (quiet) {
                    if (stillSince < 0) stillSince = t;
                    if (t - stillSince > 0.6) { go(COUNT, t); tooEarly = false; }
                } else {
                    stillSince = -1;
                }
                break;
            case COUNT:
                if (la.total > 0.6) { tooEarly = true; stillSince = -1; go(STILL, t); }
                else if (t - stateT >= 3.0) { meter.reset(); saturated = false; go(GO, t); }
                break;
            case GO:
                meter.feed(la.total, t);
                if (Math.max(Math.abs(p.ax), Math.max(Math.abs(p.ay), Math.abs(p.az))) > 7.9) saturated = true;
                if (t - stateT >= 2.0) {
                    newBest = meter.peak > best;
                    if (newBest) {
                        best = meter.peak;
                        prefs.edit().putFloat("punchBest", (float) best).apply();
                    }
                    go(RESULT, t);
                }
                break;
            case RESULT:
                if (t - stateT >= 4.0) { stillSince = -1; go(STILL, t); }
                break;
            default: break;
        }
    }

    @Override public void update(double now, double dt) { this.now = now; }

    @Override public void onOk(double t) { stillSince = -1; tooEarly = false; go(STILL, t); }

    private static String rating(double g) {
        if (g < 1.5) return "Gentle";
        if (g < 3) return "Good!";
        if (g < 5) return "Strong!!";
        return "MONSTER PUNCH!!!";
    }

    @Override public void draw(Canvas c, double nowT, Gfx g) {
        g.text(c, "POWER PUNCH", Gfx.W / 2, 160, 60, Gfx.WHITE, Paint.Align.CENTER, true);
        g.text(c, String.format(Locale.US, "Best %.2f g", best), Gfx.W / 2, 215, 34, Gfx.YELLOW, Paint.Align.CENTER, true);

        double shown = state == GO ? Math.max(live, meter.peak) : (state == RESULT ? meter.peak : live);
        drawGauge(c, g, Gfx.W / 2, 950, 330, shown, state == GO || state == RESULT ? meter.peak : 0);

        String big, sub;
        int col = Gfx.WHITE;
        switch (state) {
            case STILL:
                big = tooEarly ? "Too early! Hold still" : "Hold the sensor still";
                sub = "سنسور را ثابت نگه دار";   // سنسور را ثابت نگه دار
                col = tooEarly ? Gfx.RED : Gfx.YELLOW;
                break;
            case COUNT:
                big = String.valueOf(3 - (int) Math.floor(nowT - stateT));
                sub = "Get ready...  آماده باش";   // آماده باش
                col = Gfx.YELLOW;
                break;
            case GO:
                big = "GO!  PUNCH!";
                sub = "محکم بزن!";   // محکم بزن!
                col = Gfx.GREEN;
                break;
            default:
                big = String.format(Locale.US, "%.2f g  %s", meter.peak, rating(meter.peak));
                sub = newBest ? "رکورد جدید!" : (saturated ? "Sensor limit reached (8 g)" : "Next round in a moment...");   // رکورد جدید!
                if (newBest) g.text(c, "NEW BEST!", Gfx.W / 2, 470, 44, Gfx.GREEN, Paint.Align.CENTER, true);
                col = newBest ? Gfx.GREEN : Gfx.YELLOW;
                break;
        }
        g.text(c, big, Gfx.W / 2, 340, state == COUNT ? 110 : 70, col, Paint.Align.CENTER, true);
        g.textFa(c, sub, Gfx.W / 2, 400, 40, Gfx.WHITE);
        g.text(c, "OK = restart round   BACK = game list", Gfx.W / 2, Gfx.H - 24, 26, Gfx.MUTED, Paint.Align.CENTER, false);
    }

    private void drawGauge(Canvas c, Gfx g, float cx, float cy, float r, double value, double peak) {
        final double max = 8;
        arc.set(cx - r, cy - r, cx + r, cy + r);
        g.p.setStyle(Paint.Style.STROKE);
        g.p.setStrokeWidth(46);
        g.p.setStrokeCap(Paint.Cap.ROUND);
        g.p.setColor(Color.argb(120, 40, 60, 80));
        c.drawArc(arc, 180, 180, false, g.p);
        double f = Math.max(0, Math.min(1, value / max));
        int col = value < 1.5 ? Gfx.BLUE : value < 3 ? Gfx.GREEN : value < 5 ? Gfx.YELLOW : Gfx.RED;
        g.p.setColor(col);
        c.drawArc(arc, 180, (float) (180 * f), false, g.p);
        g.p.setStrokeCap(Paint.Cap.BUTT);
        g.p.setStrokeWidth(3);
        for (int i = 0; i <= 8; i++) {
            double a = Math.PI * (1 - i / max);
            float x1 = cx + (float) (Math.cos(a) * (r - 40)), y1 = cy - (float) (Math.sin(a) * (r - 40));
            g.text(c, String.valueOf(i), cx + (float) (Math.cos(a) * (r - 75)), cy - (float) (Math.sin(a) * (r - 75)) + 10,
                    26, Gfx.MUTED, Paint.Align.CENTER, false);
            g.p.setColor(Gfx.MUTED);
            c.drawPoint(x1, y1, g.p);
        }
        if (peak > 0) {
            double a = Math.PI * (1 - Math.min(1, peak / max));
            g.p.setColor(Color.WHITE);
            g.p.setStrokeWidth(8);
            c.drawLine(cx + (float) (Math.cos(a) * (r - 30)), cy - (float) (Math.sin(a) * (r - 30)),
                    cx + (float) (Math.cos(a) * (r + 30)), cy - (float) (Math.sin(a) * (r + 30)), g.p);
        }
        g.p.setStyle(Paint.Style.FILL);
        g.text(c, String.format(Locale.US, "%.2f g", value), cx, cy - 60, 80, Gfx.WHITE, Paint.Align.CENTER, true);
    }
}
