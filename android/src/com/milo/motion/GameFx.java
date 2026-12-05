package com.milo.motion;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Shared juice for the games: particles (sparks, dust, debris), floating text popups, shockwave
 * rings, screen shake, hearts. Everything drawn in code; one instance per game screen.
 */
public final class GameFx {
    private static final class Part { float x, y, vx, vy, life, max, size, grav; int color; boolean spark; }
    private static final class Popup { float x, y, size; double t; String text; int color; }
    private static final class Ring { float x, y, grow; double t, dur; int color; }

    private final List<Part> parts = new ArrayList<>();
    private final List<Popup> popups = new ArrayList<>();
    private final List<Ring> rings = new ArrayList<>();
    public final Random rng = new Random();
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private double shakeUntil = -1, shakeDur = 1;
    private float shakeAmp = 0;

    public void clear() { parts.clear(); popups.clear(); rings.clear(); shakeUntil = -1; }

    /** One particle. spark = shrinks as it fades; otherwise it puffs up (smoke, dust). */
    public void particle(double x, double y, double vx, double vy, double life, float size, int color, boolean spark, float gravity) {
        if (parts.size() >= 600) return;
        Part q = new Part();
        q.x = (float) x; q.y = (float) y; q.vx = (float) vx; q.vy = (float) vy;
        q.life = q.max = (float) life; q.size = size; q.color = color; q.spark = spark; q.grav = gravity;
        parts.add(q);
    }

    /** n particles flying out from (x, y) at speed vMin..vMax, colors picked in turn. */
    public void burst(double x, double y, int n, double vMin, double vMax, double life, float size, int[] colors,
                      boolean spark, float gravity, double upBias) {
        for (int i = 0; i < n; i++) {
            double a = rng.nextDouble() * Math.PI * 2, v = vMin + rng.nextDouble() * (vMax - vMin);
            particle(x, y, Math.cos(a) * v, Math.sin(a) * v - upBias, life * (0.7 + 0.6 * rng.nextDouble()),
                    size * (0.6f + 0.8f * rng.nextFloat()), colors[i % colors.length], spark, gravity);
        }
    }

    public void popup(float x, float y, double t, String s, int color, float size) {
        Popup q = new Popup(); q.x = x; q.y = y; q.t = t; q.text = s; q.color = color; q.size = size;
        popups.add(q);
    }

    public void ring(float x, float y, double t, int color, float grow, double dur) {
        Ring r = new Ring(); r.x = x; r.y = y; r.t = t; r.color = color; r.grow = grow; r.dur = dur;
        rings.add(r);
    }

    public void shake(double now, double dur, float amp) { shakeUntil = now + dur; shakeDur = dur; shakeAmp = amp; }

    public void update(double now, double dt) {
        for (int i = parts.size() - 1; i >= 0; i--) {
            Part q = parts.get(i);
            q.life -= dt;
            if (q.life <= 0) { parts.remove(i); continue; }
            q.x += q.vx * dt;
            q.y += q.vy * dt;
            float drag = (float) Math.exp(-dt * 2.5);
            q.vx *= drag;
            q.vy = q.vy * drag + (float) (q.grav * dt);
        }
        for (int i = popups.size() - 1; i >= 0; i--) if (now - popups.get(i).t > 1.0) popups.remove(i);
        for (int i = rings.size() - 1; i >= 0; i--) if (now - rings.get(i).t > rings.get(i).dur) rings.remove(i);
    }

    /** Call after c.save(): moves the canvas while a shake is running. */
    public void applyShake(Canvas c, double now) {
        if (now >= shakeUntil) return;
        float k = (float) ((shakeUntil - now) / shakeDur) * shakeAmp;
        c.translate((rng.nextFloat() - 0.5f) * k, (rng.nextFloat() - 0.5f) * k);
    }

    /** Rings and particles. */
    public void draw(Canvas c, double now) {
        for (Ring r : rings) {
            double t = now - r.t;
            if (t < 0) continue;
            float f = (float) (t / r.dur);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(18 * (1 - f) + 2);
            p.setColor(withAlpha(r.color, (int) (230 * (1 - f))));
            c.drawCircle(r.x, r.y, 30 + r.grow * f, p);
        }
        p.setStyle(Paint.Style.FILL);
        for (Part q : parts) {
            float f = q.life / q.max;
            p.setColor(withAlpha(q.color, (int) (Color.alpha(q.color) * Math.min(1, f * 1.5f))));
            c.drawCircle(q.x, q.y, q.size * (q.spark ? f : 0.6f + 0.6f * (1 - f)), p);
        }
    }

    public void drawPopups(Canvas c, double now, Gfx g) {
        for (Popup q : popups) {
            double t = now - q.t;
            if (t < 0) continue;
            float a = (float) Math.max(0, 1 - t);
            float s = (float) (t < 0.15 ? 0.6 + t / 0.15 * 0.5 : 1.1 - Math.min(0.1, (t - 0.15)));
            g.text(c, q.text, q.x + 3, q.y - (float) (t * 70) + 3, q.size * s, Color.argb((int) (140 * a), 0, 0, 0), Paint.Align.CENTER, true);
            g.text(c, q.text, q.x, q.y - (float) (t * 70), q.size * s, withAlpha(q.color, (int) (255 * a)), Paint.Align.CENTER, true);
        }
    }

    public void heart(Canvas c, float x, float y, float s, int color) {
        path.reset();
        path.moveTo(x, y + s * 0.9f);
        path.cubicTo(x - s * 1.6f, y - s * 0.1f, x - s * 0.7f, y - s * 1.3f, x, y - s * 0.4f);
        path.cubicTo(x + s * 0.7f, y - s * 1.3f, x + s * 1.6f, y - s * 0.1f, x, y + s * 0.9f);
        path.close();
        p.setStyle(Paint.Style.FILL);
        p.setColor(color);
        c.drawPath(path, p);
    }

    /**
     * The common top bar of the games: a pill right of the connection label with lives (hearts),
     * the score and the best. lives < 0 = no hearts. bump = 0..1 (score just changed: pop it).
     */
    public void topBar(Canvas c, Gfx g, double now, int lives, int maxLives, String score, String best, float bump) {
        final float cx = 1080;
        g.panel(c, cx - 250, 22, cx + 290, 100, Color.argb(150, 10, 14, 40), 39);
        float sx = cx;
        if (lives >= 0) {
            for (int i = 0; i < maxLives; i++) {
                boolean full = i < lives;
                float pulse = full && lives == 1 ? (float) (1 + 0.12 * Math.sin(now * 10)) : 1;
                heart(c, cx - 200 + i * 62, 61, 24 * pulse, full ? Color.rgb(255, 92, 110) : Color.argb(90, 200, 200, 220));
            }
            sx = cx - 15;
        }
        g.text(c, score, sx, 79, 48 * (1 + 0.2f * bump), Gfx.YELLOW, lives >= 0 ? Paint.Align.LEFT : Paint.Align.CENTER, true);
        g.text(c, best, cx + 270, 74, 24, Gfx.MUTED, Paint.Align.RIGHT, false);
    }

    public static double easeOutBack(double t) {
        double c1 = 1.70158, c3 = c1 + 1;
        return 1 + c3 * Math.pow(t - 1, 3) + c1 * Math.pow(t - 1, 2);
    }

    public static int withAlpha(int color, int a) {
        return Color.argb(Math.max(0, Math.min(255, a)), Color.red(color), Color.green(color), Color.blue(color));
    }
}
