package com.milo.motion;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;

import java.util.Locale;

/** Sensor Lab: live accelerometer / gravity-free acceleration / gyro / attitude + 5 s graph. */
public final class LabScene implements Scene {
    private static final int N = 250;                       // 5 s at 50 Hz
    private final float[] gTotal = new float[N], gLin = new float[N], gVert = new float[N];
    private int head = 0, count = 0;
    private Packet last;
    private AccelTools.LinearAccel la;
    private double peakAcc = 0, peakLin = 0, peakGyro = 0;

    @Override public void onSample(Packet p, double t, AccelTools.LinearAccel la) {
        last = p;
        this.la = la;
        if (!p.hasAccelAxes) return;
        gTotal[head] = (float) p.accel;
        gLin[head] = (float) la.total;
        gVert[head] = (float) la.vertical;
        head = (head + 1) % N;
        count = Math.min(count + 1, N);
        peakAcc = Math.max(peakAcc, p.accel);
        peakLin = Math.max(peakLin, la.total);
        peakGyro = Math.max(peakGyro, p.gyro);
    }

    @Override public void update(double now, double dt) { }

    @Override public void onOk(double now) { peakAcc = peakLin = peakGyro = 0; }

    @Override public void draw(Canvas c, double now, Gfx g) {
        g.text(c, "SENSOR LAB", Gfx.W / 2, 160, 54, Gfx.WHITE, Paint.Align.CENTER, true);
        g.textFa(c, "آزمایشگاه سنسور  •  OK = reset max", Gfx.W / 2, 210, 30, Gfx.MUTED);
        if (last == null) {
            g.text(c, "Waiting for sensor data...", Gfx.W / 2, 540, 44, Gfx.YELLOW, Paint.Align.CENTER, true);
            return;
        }
        if (!last.hasAccelAxes) {
            g.text(c, "Old firmware: upload firmware 1.3 (accel axes)", Gfx.W / 2, 540, 40, Gfx.RED, Paint.Align.CENTER, true);
            return;
        }
        // ---- left: accelerometer ----
        float x = 140, y = 280, w = 420;
        g.text(c, "Accelerometer (g)", x - 40, y - 20, 32, Gfx.YELLOW, Paint.Align.LEFT, true);
        g.centerBar(c, "X", last.ax, 4, "g", x, y, w, Gfx.RED);
        g.centerBar(c, "Y", last.ay, 4, "g", x, y + 50, w, Gfx.GREEN);
        g.centerBar(c, "Z", last.az, 4, "g", x, y + 100, w, Gfx.BLUE);
        g.levelBar(c, "|a|", last.accel, 8, peakAcc, "g", x, y + 150, w, Gfx.YELLOW);
        boolean sat = Math.max(Math.abs(last.ax), Math.max(Math.abs(last.ay), Math.abs(last.az))) > 7.9;
        if (sat) g.text(c, "SENSOR LIMIT 8 g", x + w / 2, y + 225, 28, Gfx.RED, Paint.Align.CENTER, true);

        y = 560;
        g.text(c, "Motion only (gravity removed)", x - 40, y - 20, 32, Gfx.YELLOW, Paint.Align.LEFT, true);
        g.centerBar(c, "Up", la.vertical, 4, "g", x, y, w, Color.rgb(120, 200, 255));
        g.levelBar(c, "Side", la.horizontal, 6, 0, "g", x, y + 50, w, Color.rgb(200, 150, 255));
        g.levelBar(c, "Total", la.total, 6, peakLin, "g", x, y + 100, w, Gfx.GREEN);
        g.text(c, String.format(Locale.US, "1 g of this sensor = %.3f (learned at rest)", la.gRest), x - 40, y + 175, 24, Gfx.MUTED, Paint.Align.LEFT, false);

        // ---- middle: attitude (artificial horizon) ----
        float cx = 1060, cy = 470, r = 170;
        g.p.setStyle(Paint.Style.FILL);
        g.p.setColor(Color.rgb(60, 110, 170));
        c.drawCircle(cx, cy, r, g.p);
        c.save();
        g.path.reset();
        g.path.addCircle(cx, cy, r, android.graphics.Path.Direction.CW);
        c.clipPath(g.path);
        c.rotate((float) -last.roll, cx, cy);
        float off = (float) (last.pitch / 90.0 * r);
        g.p.setColor(Color.rgb(140, 100, 60));
        c.drawRect(cx - 2 * r, cy + off, cx + 2 * r, cy + 2 * r + off, g.p);
        g.p.setColor(Color.WHITE);
        g.p.setStrokeWidth(4);
        c.drawLine(cx - r, cy + off, cx + r, cy + off, g.p);
        c.restore();
        g.p.setStyle(Paint.Style.STROKE);
        g.p.setStrokeWidth(5);
        g.p.setColor(Gfx.WHITE);
        c.drawCircle(cx, cy, r, g.p);
        c.drawLine(cx - 60, cy, cx - 20, cy, g.p);
        c.drawLine(cx + 20, cy, cx + 60, cy, g.p);
        g.text(c, String.format(Locale.US, "Roll %+6.1f°   Pitch %+5.1f°", last.roll, last.pitch), cx, cy - r - 25, 28, Gfx.WHITE, Paint.Align.CENTER, false);

        // ---- right: gyro ----
        x = 1400;
        y = 280;
        w = 300;
        g.text(c, "Gyroscope (°/s)", x - 40, y - 20, 32, Gfx.YELLOW, Paint.Align.LEFT, true);
        g.centerBar(c, "X", last.gx, 500, "", x, y, w, Gfx.RED);
        g.centerBar(c, "Y", last.gy, 500, "", x, y + 50, w, Gfx.GREEN);
        g.centerBar(c, "Z", last.gz, 500, "", x, y + 100, w, Gfx.BLUE);
        g.text(c, String.format(Locale.US, "|w| %5.0f °/s  max %4.0f", last.gyro, peakGyro), x - 40, y + 185, 26, Gfx.WHITE, Paint.Align.LEFT, false);

        // ---- bottom: graph ----
        float gl = 900, gr = 1840, gt = 700, gb = 960;
        g.panel(c, gl, gt, gr, gb, Gfx.PANEL, 12);
        float zero = gb - (gb - gt) * (2f / 6f);           // range -2 .. +4 g
        g.p.setColor(Color.argb(120, 255, 255, 255));
        g.p.setStrokeWidth(2);
        c.drawLine(gl, zero, gr, zero, g.p);
        float oneG = zero - (gb - gt) / 6f;
        g.p.setColor(Color.argb(60, 255, 255, 255));
        c.drawLine(gl, oneG, gr, oneG, g.p);
        g.text(c, "0", gl - 10, zero + 9, 22, Gfx.MUTED, Paint.Align.RIGHT, false);
        g.text(c, "1g", gl - 10, oneG + 9, 22, Gfx.MUTED, Paint.Align.RIGHT, false);
        plot(c, g, gTotal, Gfx.YELLOW, gl, gr, zero, (gb - gt) / 6f);
        plot(c, g, gLin, Gfx.GREEN, gl, gr, zero, (gb - gt) / 6f);
        plot(c, g, gVert, Color.rgb(120, 200, 255), gl, gr, zero, (gb - gt) / 6f);
        g.text(c, "|a|", gl + 20, gt + 34, 24, Gfx.YELLOW, Paint.Align.LEFT, true);
        g.text(c, "motion", gl + 90, gt + 34, 24, Gfx.GREEN, Paint.Align.LEFT, true);
        g.text(c, "up/down", gl + 210, gt + 34, 24, Color.rgb(120, 200, 255), Paint.Align.LEFT, true);
        g.text(c, "last 5 s", gr - 20, gt + 34, 22, Gfx.MUTED, Paint.Align.RIGHT, false);
    }

    private void plot(Canvas c, Gfx g, float[] data, int color, float l, float r, float zero, float perG) {
        if (count < 2) return;
        g.p.setColor(color);
        g.p.setStrokeWidth(3);
        g.p.setStyle(Paint.Style.STROKE);
        float dx = (r - l) / (N - 1);
        int start = (head - count + N) % N;
        float px = 0, py = 0;
        for (int i = 0; i < count; i++) {
            float v = Math.max(-2f, Math.min(4f, data[(start + i) % N]));
            float x = l + (N - count + i) * dx, y = zero - v * perG;
            if (i > 0) c.drawLine(px, py, x, y, g.p);
            px = x;
            py = y;
        }
        g.p.setStyle(Paint.Style.FILL);
    }
}
