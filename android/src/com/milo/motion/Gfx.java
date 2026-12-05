package com.milo.motion;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;

/** Shared drawing helpers for all screens (1920x1080 logical canvas). */
public final class Gfx {
    public static final float W = 1920f, H = 1080f;
    public static final int WHITE = Color.rgb(233, 240, 253), YELLOW = Color.rgb(244, 201, 93),
            GREEN = Color.rgb(95, 211, 141), BLUE = Color.rgb(110, 170, 255), RED = Color.rgb(255, 123, 114),
            MUTED = Color.rgb(150, 175, 200), PANEL = Color.argb(170, 11, 21, 32);
    public final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    public final Path path = new Path();
    public final RectF rect = new RectF();

    public void text(Canvas c, String s, float x, float y, float size, int color, Paint.Align a, boolean bold) {
        p.setStyle(Paint.Style.FILL);
        p.setTextSize(size);
        p.setColor(color);
        p.setTextAlign(a);
        p.setTypeface(bold ? Typeface.DEFAULT_BOLD : Typeface.MONOSPACE);
        c.drawText(s, x, y, p);
    }

    /** Default font (needed for correct Persian shaping), centered. */
    public void textFa(Canvas c, String s, float x, float y, float size, int color) {
        p.setStyle(Paint.Style.FILL);
        p.setTypeface(Typeface.DEFAULT);
        p.setTextSize(size);
        p.setColor(color);
        p.setTextAlign(Paint.Align.CENTER);
        c.drawText(s, x, y, p);
    }

    public void panel(Canvas c, float l, float t, float r, float b, int color, float radius) {
        p.setStyle(Paint.Style.FILL);
        p.setColor(color);
        rect.set(l, t, r, b);
        c.drawRoundRect(rect, radius, radius, p);
    }

    /** Horizontal bar centered at cx: value in [-range, range]. */
    public void centerBar(Canvas c, String label, double v, double range, String unit, float x, float y, float w, int color) {
        panel(c, x, y, x + w, y + 34, Color.argb(120, 40, 60, 80), 8);
        float cx = x + w / 2;
        float len = (float) (Math.max(-1, Math.min(1, v / range)) * w / 2);
        panel(c, Math.min(cx, cx + len), y + 4, Math.max(cx, cx + len), y + 30, color, 6);
        p.setColor(Color.argb(160, 255, 255, 255));
        c.drawRect(cx - 1, y, cx + 1, y + 34, p);
        text(c, label, x - 14, y + 27, 28, WHITE, Paint.Align.RIGHT, true);
        text(c, String.format(java.util.Locale.US, "%+7.2f %s", v, unit), x + w + 14, y + 27, 26, WHITE, Paint.Align.LEFT, false);
    }

    /** Bar from 0 to value (value in [0, max]). */
    public void levelBar(Canvas c, String label, double v, double max, double peak, String unit, float x, float y, float w, int color) {
        panel(c, x, y, x + w, y + 34, Color.argb(120, 40, 60, 80), 8);
        float len = (float) (Math.max(0, Math.min(1, v / max)) * w);
        panel(c, x, y + 4, x + len, y + 30, color, 6);
        if (peak > 0) {
            float px = x + (float) (Math.min(1, peak / max) * w);
            p.setColor(Color.WHITE);
            c.drawRect(px - 2, y - 4, px + 2, y + 38, p);
        }
        text(c, label, x - 14, y + 27, 28, WHITE, Paint.Align.RIGHT, true);
        text(c, String.format(java.util.Locale.US, "%6.2f %s", v, unit) + (peak > 0 ? String.format(java.util.Locale.US, "  max %.2f", peak) : ""),
                x + w + 14, y + 27, 26, WHITE, Paint.Align.LEFT, false);
    }

    /** Milo's head (k = scale). */
    public void drawCat(Canvas c, float x, float y, float k) { drawCatStatic(c, p, path, rect, x, y, k, false, false); }

    /**
     * Milo's face, front view: shaded head, inner ears, shiny eyes, cheeks, whiskers. happy = ^ ^ eyes
     * and open smile; wince = squeezed eyes. Uses the given paint/path/rect (no allocation).
     */
    public static void drawCatStatic(Canvas c, Paint p, Path path, RectF rect, float x, float y, float k, boolean happy, boolean wince) {
        int fur = Color.rgb(232, 168, 124), line = Color.rgb(160, 100, 72), ink = Color.rgb(33, 40, 58);
        p.setShader(null);
        for (int side = -1; side <= 1; side += 2) {        // ears
            path.reset();
            path.moveTo(x + side * 17 * k, y - 6 * k);
            path.lineTo(x + side * 17 * k, y - 29 * k);
            path.lineTo(x + side * 2 * k, y - 15 * k);
            path.close();
            p.setStyle(Paint.Style.FILL);
            p.setColor(fur);
            c.drawPath(path, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(Math.max(1.5f, 1.4f * k));
            p.setColor(line);
            c.drawPath(path, p);
            path.reset();
            path.moveTo(x + side * 14 * k, y - 10 * k);
            path.lineTo(x + side * 14.5f * k, y - 23 * k);
            path.lineTo(x + side * 6 * k, y - 15 * k);
            path.close();
            p.setStyle(Paint.Style.FILL);
            p.setColor(Color.rgb(245, 170, 170));
            c.drawPath(path, p);
        }
        rect.set(x - 22 * k, y - 17 * k, x + 22 * k, y + 18 * k);  // head with a soft top light
        p.setStyle(Paint.Style.FILL);
        p.setColor(fur);
        c.drawOval(rect, p);
        p.setColor(Color.argb(60, 255, 255, 255));
        rect.set(x - 14 * k, y - 15 * k, x + 8 * k, y - 4 * k);
        c.drawOval(rect, p);
        rect.set(x - 22 * k, y - 17 * k, x + 22 * k, y + 18 * k);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(Math.max(1.5f, 1.6f * k));
        p.setColor(line);
        c.drawOval(rect, p);
        p.setStyle(Paint.Style.FILL);
        p.setColor(Color.rgb(250, 222, 196));                     // muzzle
        rect.set(x - 10 * k, y + 1 * k, x + 10 * k, y + 14 * k);
        c.drawOval(rect, p);
        p.setColor(Color.argb(110, 255, 120, 130));               // cheeks
        c.drawCircle(x - 13 * k, y + 5 * k, 4 * k, p);
        c.drawCircle(x + 13 * k, y + 5 * k, 4 * k, p);
        for (int side = -1; side <= 1; side += 2) {               // eyes
            float ex = x + side * 8 * k, ey = y - 4 * k;
            if (happy || wince) {
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(Math.max(2, 1.4f * k));
                p.setColor(ink);
                if (happy) {
                    rect.set(ex - 3.5f * k, ey - 2 * k, ex + 3.5f * k, ey + 4 * k);
                    c.drawArc(rect, 200, 140, false, p);
                } else {
                    c.drawLine(ex - 3.5f * k, ey - side * 1.5f * k, ex + 3.5f * k, ey + side * 1.5f * k, p);
                }
                p.setStyle(Paint.Style.FILL);
            } else {
                p.setColor(Color.WHITE);
                rect.set(ex - 4.2f * k, ey - 4.8f * k, ex + 4.2f * k, ey + 4.8f * k);
                c.drawOval(rect, p);
                p.setColor(ink);
                c.drawCircle(ex + 0.6f * k, ey + 0.6f * k, 2.9f * k, p);
                p.setColor(Color.WHITE);
                c.drawCircle(ex - 0.6f * k, ey - 0.8f * k, 1.0f * k, p);
            }
        }
        path.reset();                                             // nose
        path.moveTo(x - 2.8f * k, y + 3 * k);
        path.lineTo(x + 2.8f * k, y + 3 * k);
        path.lineTo(x, y + 6 * k);
        path.close();
        p.setColor(Color.rgb(200, 95, 100));
        c.drawPath(path, p);
        if (happy) {
            p.setColor(Color.rgb(120, 40, 50));
            rect.set(x - 3.5f * k, y + 7 * k, x + 3.5f * k, y + 12 * k);
            c.drawOval(rect, p);
        } else {
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(Math.max(1.2f, 0.9f * k));
            p.setColor(line);
            rect.set(x - 4 * k, y + 4.5f * k, x, y + 8.5f * k);
            c.drawArc(rect, 0, 160, false, p);
            rect.set(x, y + 4.5f * k, x + 4 * k, y + 8.5f * k);
            c.drawArc(rect, 20, 160, false, p);
        }
        p.setStyle(Paint.Style.STROKE);                           // whiskers
        p.setStrokeWidth(Math.max(1, 0.8f * k));
        p.setColor(Color.rgb(120, 85, 66));
        for (int side = -1; side <= 1; side += 2) {
            c.drawLine(x + side * 9 * k, y + 5 * k, x + side * 24 * k, y + 2 * k, p);
            c.drawLine(x + side * 9 * k, y + 7.5f * k, x + side * 24 * k, y + 9.5f * k, p);
        }
        p.setStyle(Paint.Style.FILL);
    }
}
