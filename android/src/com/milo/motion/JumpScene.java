package com.milo.motion;

import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/**
 * Milo Jump: Milo runs, rocks come. Flick the sensor UP to jump (stronger flick = higher jump).
 * Remote OK also jumps (for comparison). Restarts automatically, no button needed on the sensor.
 */
public final class JumpScene implements Scene {
    private static final float GROUND = 860, CAT_X = 380, GRAVITY = 3400;
    private static final int READY = 0, RUN = 1, OVER = 2;
    private final SharedPreferences prefs;
    private final AccelTools.JumpDetector detector = new AccelTools.JumpDetector();
    private final Random rng = new Random();
    private final List<float[]> rocks = new ArrayList<>();   // {x, width, height}
    private int state = READY;
    private double stateT = 0;
    private float catY = GROUND, vy = 0;
    private double speed = 520, distance = 0, nextRock = 1.5, best;
    private double lastFlick = 0, lastFlickT = -10, liveUp = 0;
    private int jumps = 0;
    private boolean newBest = false;

    public JumpScene(SharedPreferences prefs) {
        this.prefs = prefs;
        best = prefs.getFloat("jumpBest", 0);
    }

    private boolean onGround() { return catY >= GROUND - 0.5f; }

    private void jump(double strength, double t) {
        lastFlick = strength;
        lastFlickT = t;
        if (state == READY || (state == OVER && t - stateT > 1.2)) {
            restart(t);
            state = RUN;
        }
        if (state == RUN && onGround()) {
            double k = Math.max(0, Math.min(1, (strength - 0.7) / 2.3));   // 0.7 g .. 3 g
            vy = -(float) (1150 + 600 * k);                                   // ~195 .. ~455 px high
            jumps++;
        }
    }

    private void restart(double t) {
        rocks.clear();
        catY = GROUND;
        vy = 0;
        speed = 520;
        distance = 0;
        nextRock = 1.2;
        jumps = 0;
        newBest = false;
        stateT = t;
    }

    @Override public void onSample(Packet p, double t, AccelTools.LinearAccel la) {
        if (!p.hasAccelAxes) return;
        liveUp = la.vertical;
        double s = detector.feed(la.vertical, t);
        if (s > 0) jump(s, t);
    }

    @Override public void onOk(double now) { jump(1.6, now); }

    @Override public void update(double now, double dt) {
        dt = Math.min(dt, 0.05);
        if (state != RUN) return;
        vy += GRAVITY * dt;
        catY = Math.min(GROUND, catY + vy * (float) dt);
        if (onGround()) vy = 0;
        speed = Math.min(1150, speed + 14 * dt);
        distance += speed * dt;
        nextRock -= dt;
        if (nextRock <= 0) {
            float h = 60 + rng.nextInt(90), w = 50 + rng.nextInt(50);
            rocks.add(new float[]{Gfx.W + 40, w, h});
            nextRock = (0.9 + rng.nextDouble() * 1.3) * 520 / speed + 0.35;
        }
        for (int i = rocks.size() - 1; i >= 0; i--) {
            float[] r = rocks.get(i);
            r[0] -= (float) (speed * dt);
            if (r[0] + r[1] < -50) rocks.remove(i);
        }
        // collision: cat circle ~ 34 px vs rock box (a little forgiving)
        for (float[] r : rocks) {
            float cx = CAT_X, cy = catY - 34;
            float nx = Math.max(r[0], Math.min(cx, r[0] + r[1]));
            float ny = Math.max(GROUND - r[2], Math.min(cy, GROUND));
            if (Math.hypot(cx - nx, cy - ny) < 28) {
                state = OVER;
                stateT = now;
                double score = distance / 100.0;
                if (score > best) {
                    best = score;
                    newBest = true;
                    prefs.edit().putFloat("jumpBest", (float) best).apply();
                }
                break;
            }
        }
    }

    @Override public void draw(Canvas c, double now, Gfx g) {
        // sky + hills (parallax)
        g.p.setStyle(Paint.Style.FILL);
        g.p.setColor(Color.rgb(28, 48, 72));
        float hillOff = (float) ((distance * 0.2) % 600);
        for (int i = -1; i < 5; i++) {
            float hx = i * 600 - hillOff;
            c.drawCircle(hx + 300, GROUND + 220, 360, g.p);
        }
        g.p.setColor(Color.rgb(50, 80, 60));
        c.drawRect(0, GROUND, Gfx.W, Gfx.H, g.p);
        g.p.setColor(Color.rgb(90, 140, 90));
        c.drawRect(0, GROUND, Gfx.W, GROUND + 10, g.p);
        g.p.setColor(Color.rgb(70, 110, 75));
        float dash = (float) (distance % 120);
        for (float x = -dash; x < Gfx.W; x += 120) c.drawRect(x, GROUND + 40, x + 50, GROUND + 48, g.p);

        // rocks
        for (float[] r : rocks) {
            g.panel(c, r[0], GROUND - r[2], r[0] + r[1], GROUND + 4, Color.rgb(130, 120, 110), 14);
            g.panel(c, r[0] + 8, GROUND - r[2] + 8, r[0] + r[1] * 0.45f, GROUND - r[2] + 22, Color.rgb(165, 155, 145), 6);
        }
        // Milo (head + body + running legs)
        float bodyY = catY - 30;
        boolean run = state == RUN && onGround();
        float legSwing = run ? (float) Math.sin(now * 22) * 10 : 0;
        g.p.setColor(Color.rgb(200, 140, 105));
        g.p.setStrokeWidth(10);
        g.p.setStrokeCap(Paint.Cap.ROUND);
        c.drawLine(CAT_X - 14, bodyY + 10, CAT_X - 14 + legSwing, catY - 2, g.p);
        c.drawLine(CAT_X + 14, bodyY + 10, CAT_X + 14 - legSwing, catY - 2, g.p);
        g.p.setStrokeCap(Paint.Cap.BUTT);
        g.panel(c, CAT_X - 36, bodyY - 22, CAT_X + 30, bodyY + 18, Color.rgb(228, 166, 126), 20);
        g.drawCat(c, CAT_X + 22, bodyY - 40, 1.6f);

        // HUD
        g.text(c, "MILO JUMP", 40, 160, 46, Gfx.WHITE, Paint.Align.LEFT, true);
        g.text(c, String.format(Locale.US, "%.0f m", distance / 100.0), Gfx.W - 40, 160, 54, Gfx.YELLOW, Paint.Align.RIGHT, true);
        g.text(c, String.format(Locale.US, "best %.0f m   jumps %d", best, jumps), Gfx.W - 40, 205, 28, Gfx.MUTED, Paint.Align.RIGHT, false);
        // flick meter
        g.levelBar(c, "Up", Math.max(0, liveUp), 3, now - lastFlickT < 1.0 ? lastFlick : 0, "g", 160, 230, 360,
                liveUp > detector.threshold ? Gfx.GREEN : Gfx.BLUE);

        if (state == READY) {
            g.text(c, "Flick the sensor UP to jump", Gfx.W / 2, 440, 64, Gfx.YELLOW, Paint.Align.CENTER, true);
            g.textFa(c, "برای پرش، سنسور را سریع به بالا تکان بده",   // برای پرش، سنسور را سریع به بالا تکان بده
                    Gfx.W / 2, 510, 44, Gfx.WHITE);
        } else if (state == OVER) {
            g.text(c, newBest ? "NEW BEST!" : "OUCH!", Gfx.W / 2, 420, 84, newBest ? Gfx.GREEN : Gfx.RED, Paint.Align.CENTER, true);
            g.text(c, String.format(Locale.US, "%.0f m", distance / 100.0), Gfx.W / 2, 500, 60, Gfx.WHITE, Paint.Align.CENTER, true);
            if (now - stateT > 1.2)
                g.text(c, "Flick up to play again", Gfx.W / 2, 570, 40, Gfx.YELLOW, Paint.Align.CENTER, true);
        }
        g.text(c, "Flick UP = jump   OK = jump   BACK = game list", Gfx.W / 2, Gfx.H - 24, 26, Gfx.MUTED, Paint.Align.CENTER, false);
    }
}
