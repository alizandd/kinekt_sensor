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
    public void drawCat(Canvas c, float x, float y, float k) {
        int fur = Color.rgb(228, 166, 126), line = Color.rgb(168, 106, 80);
        for (int side = -1; side <= 1; side += 2) {        // ears
            path.reset();
            path.moveTo(x + side * 15 * k, y - 7 * k);
            path.lineTo(x + side * 15 * k, y - 28 * k);
            path.lineTo(x + side * 1 * k, y - 15 * k);
            path.close();
            p.setStyle(Paint.Style.FILL);
            p.setColor(fur);
            c.drawPath(path, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(3);
            p.setColor(line);
            c.drawPath(path, p);
        }
        rect.set(x - 20 * k, y - 15 * k, x + 20 * k, y + 18 * k);  // head
        p.setStyle(Paint.Style.FILL);
        p.setColor(fur);
        c.drawOval(rect, p);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(4);
        p.setColor(line);
        c.drawOval(rect, p);
        p.setStyle(Paint.Style.FILL);
        p.setColor(Color.rgb(33, 51, 65));
        c.drawCircle(x - 7 * k, y - 3 * k, 2.5f * k, p);           // eyes
        c.drawCircle(x + 7 * k, y - 3 * k, 2.5f * k, p);
        path.reset();                                             // nose
        path.moveTo(x - 3 * k, y + 3 * k);
        path.lineTo(x + 3 * k, y + 3 * k);
        path.lineTo(x, y + 7 * k);
        path.close();
        p.setColor(Color.rgb(145, 80, 75));
        c.drawPath(path, p);
        p.setColor(Color.rgb(107, 74, 58));
        p.setStrokeWidth(2);
        for (int side = -1; side <= 1; side += 2) {               // whiskers
            c.drawLine(x + side * 6 * k, y + 5 * k, x + side * 22 * k, y + 2 * k, p);
            c.drawLine(x + side * 6 * k, y + 7 * k, x + side * 22 * k, y + 9 * k, p);
        }
    }
}
