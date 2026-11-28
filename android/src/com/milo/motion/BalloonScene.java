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
 * Milo Balloon: a voice game for the Milo X microphone. Blow, sing or shout: the louder,
 * the faster Milo's hot-air balloon rises; quiet, it sinks. Fly through the gaps between
 * the clouds. The room's quiet level is learned while playing (VoiceLevel), so no setup.
 * Remote OK gives one puff of hot air (to try it without a microphone).
 */
public final class BalloonScene implements Scene {
    private static final float X = 430, TOP = 330, GROUND = 960, R = 62;   // TOP: below the HUD
    private static final float GRAVITY = 520, LIFT = 1500, MAX_V = 620;
    private static final int READY = 0, RUN = 1, OVER = 2;
    private final SharedPreferences prefs;
    private final VoiceLevel voice = new VoiceLevel();
    private final Random rng = new Random();
    private final List<float[]> walls = new ArrayList<>();   // {x, gapCenterY, gapHeight, passed(0/1)}
    private int state = READY, score = 0, best;
    private double stateT = 0, nextWall = 0, speed = 240, lastMicT = -10, peakLevel = 0, peakT = 0;
    private double push = 0;          // smoothed voice push 0..1.5
    private float y = (TOP + GROUND) / 2, vy = 0;
    private boolean newBest = false;

    public BalloonScene(SharedPreferences prefs) {
        this.prefs = prefs;
        best = prefs.getInt("balloonBest", 0);
    }

    private void restart(double t) {
        walls.clear();
        y = (TOP + GROUND) / 2;
        vy = 0;
        score = 0;
        speed = 240;
        nextWall = 1.0;
        newBest = false;
        stateT = t;
        state = RUN;
    }

    private int loudWindows = 0;    // consecutive 40 ms mic windows above the start level

    /** Starts on a real sound (~120 ms in a row), not on one spike from the room. OK starts at once. */
    private void maybeStart(double t, double strength) {
        loudWindows = strength > 0.45 ? loudWindows + 1 : 0;
        boolean go = strength >= 1.0 || loudWindows >= 3;   // 1.0 = the remote's OK
        if (!go) return;
        if (state == READY || (state == OVER && t - stateT > 1.6)) {
            loudWindows = 0;
            restart(t);
        }
    }

    @Override public void onSample(Packet p, double t, AccelTools.LinearAccel la) { }

    @Override public void onMic(double rmsMv, double ppMv, double hz, double aper, double t) {
        double dt = lastMicT < 0 || t - lastMicT > 0.5 ? 0.04 : t - lastMicT;
        lastMicT = t;
        double lv = voice.update(rmsMv, dt);
        if (lv > peakLevel || t - peakT > 1.0) { peakLevel = lv; peakT = t; }
        maybeStart(t, lv);
    }

    @Override public void onOk(double now) {
        if (state != RUN) { maybeStart(now, 1.0); return; }
        vy = Math.max(-MAX_V, vy - 420);   // one puff
    }

    @Override public void update(double now, double dt) {
        dt = Math.min(dt, 0.05);
        boolean micLive = now - lastMicT < 1.0;
        double target = micLive ? voice.level : 0;
        push += (target - push) * Math.min(1, dt * 12);   // ~80 ms smoothing: no jitter, still quick
        if (state != RUN) return;

        vy += (float) ((GRAVITY - LIFT * push) * dt);
        vy *= (float) Math.max(0, 1 - 1.2 * dt);          // air drag: it floats rather than falls
        vy = Math.max(-MAX_V, Math.min(MAX_V, vy));
        y += vy * (float) dt;
        if (y < TOP + R) { y = TOP + R; vy = Math.max(0, vy); }

        speed = Math.min(400, speed + 5 * dt);
        nextWall -= dt;
        if (nextWall <= 0) {
            float gap = (float) Math.max(300, 420 - score * 6);
            float c = TOP + gap / 2 + 40 + rng.nextFloat() * (GROUND - TOP - gap - 80);
            walls.add(new float[]{Gfx.W + 80, c, gap, 0});
            nextWall = 3.1;
        }
        boolean hit = y + R * 1.6f >= GROUND;               // basket touches the ground
        for (int i = walls.size() - 1; i >= 0; i--) {
            float[] w = walls.get(i);
            w[0] -= (float) (speed * dt);
            if (w[0] < -200) { walls.remove(i); continue; }
            if (w[3] == 0 && w[0] + 90 < X - R) { w[3] = 1; score++; }
            if (Math.abs(w[0] - X) < 90 + R * 0.8f) {         // cloud column overlaps the balloon
                float top = w[1] - w[2] / 2, bot = w[1] + w[2] / 2;
                if (y - R < top || y + R * 1.6f > bot) hit = true;
            }
        }
        if (hit) {
            state = OVER;
            stateT = now;
            if (score > best) {
                best = score;
                newBest = true;
                prefs.edit().putInt("balloonBest", best).apply();
            }
        }
    }

    private void cloud(Canvas c, Gfx g, float cx, float cy, float k, int color) {
        g.p.setColor(color);
        c.drawCircle(cx - 70 * k, cy + 10 * k, 52 * k, g.p);
        c.drawCircle(cx, cy - 20 * k, 70 * k, g.p);
        c.drawCircle(cx + 72 * k, cy + 8 * k, 55 * k, g.p);
        c.drawRect(cx - 70 * k, cy + 10 * k, cx + 72 * k, cy + 62 * k, g.p);
    }

    private void cloudColumn(Canvas c, Gfx g, float x, float from, float to) {
        int col = Color.rgb(226, 234, 246);
        g.p.setColor(col);
        c.drawRect(x - 90, from, x + 90, to, g.p);
        for (float cy = from + 40; cy < to; cy += 95) cloud(c, g, x, cy, 0.95f, col);
    }

    @Override public void draw(Canvas c, double now, Gfx g) {
        // sky, sun, distant hills
        g.p.setColor(Color.rgb(255, 214, 120));
        c.drawCircle(Gfx.W - 260, 420, 80, g.p);
        g.p.setColor(Color.rgb(54, 92, 78));
        c.drawRect(0, GROUND, Gfx.W, Gfx.H, g.p);
        g.p.setColor(Color.rgb(95, 150, 105));
        c.drawRect(0, GROUND, Gfx.W, GROUND + 12, g.p);

        for (float[] w : walls) {
            float top = w[1] - w[2] / 2, bot = w[1] + w[2] / 2;
            cloudColumn(c, g, w[0], TOP - 80, top);
            cloudColumn(c, g, w[0], bot, GROUND);
        }

        // balloon: envelope, stripes, ropes, basket, Milo
        float by = y;
        float sway = (float) Math.sin(now * 2.2) * 4;
        g.p.setColor(Color.rgb(236, 92, 84));
        c.drawCircle(X + sway, by, R, g.p);
        g.p.setColor(Color.rgb(250, 205, 92));
        c.drawRect(X + sway - 14, by - R + 6, X + sway + 14, by + R - 6, g.p);
        g.p.setColor(Color.rgb(120, 80, 60));
        g.p.setStrokeWidth(4);
        c.drawLine(X + sway - R * 0.7f, by + R * 0.7f, X - 34, by + R * 1.3f, g.p);
        c.drawLine(X + sway + R * 0.7f, by + R * 0.7f, X + 34, by + R * 1.3f, g.p);
        g.panel(c, X - 40, by + R * 1.25f, X + 40, by + R * 1.6f + 6, Color.rgb(150, 100, 60), 8);
        g.drawCat(c, X, by + R * 1.2f, 1.1f);
        if (push > 0.15 && state == RUN) {                // burner flame grows with the voice
            g.p.setColor(Color.rgb(255, 170, 60));
            float f = (float) (18 + 40 * Math.min(1.5, push));
            c.drawCircle(X, by + R * 0.95f, f * 0.45f, g.p);
        }

        // HUD
        g.text(c, "MILO BALLOON", 40, 160, 46, Gfx.WHITE, Paint.Align.LEFT, true);   // below the app's header, as in Milo Jump
        g.text(c, String.valueOf(score), Gfx.W - 40, 160, 54, Gfx.YELLOW, Paint.Align.RIGHT, true);
        g.text(c, "best " + best, Gfx.W - 40, 205, 28, Gfx.MUTED, Paint.Align.RIGHT, false);
        boolean micLive = now - lastMicT < 1.0;
        g.levelBar(c, "Voice", push, 1.5, peakLevel, "", 160, 230, 420, push > 0.4 ? Gfx.GREEN : Gfx.BLUE);
        if (!micLive) {
            g.text(c, "No microphone signal from Milo X", Gfx.W / 2, 340, 40, Gfx.RED, Paint.Align.CENTER, true);
            g.textFa(c, "صدای میکروفون از Milo X نمی‌رسد", Gfx.W / 2, 395, 34, Gfx.WHITE);
        } else if (state == READY) {
            g.text(c, String.format(Locale.US, "quiet room: %.0f mV", voice.floor), 160, 300, 24, Gfx.MUTED, Paint.Align.LEFT, false);
        }

        if (state == READY) {
            g.text(c, "Blow or sing to fly!", Gfx.W / 2, 440, 70, Gfx.YELLOW, Paint.Align.CENTER, true);
            g.textFa(c, "فوت کن یا آواز بخون تا بالن بالا بره", Gfx.W / 2, 515, 46, Gfx.WHITE);
            g.text(c, "Louder = higher, quiet = down", Gfx.W / 2, 580, 34, Gfx.MUTED, Paint.Align.CENTER, false);
        } else if (state == OVER) {
            g.text(c, newBest ? "NEW BEST!" : "BUMP!", Gfx.W / 2, 420, 84, newBest ? Gfx.GREEN : Gfx.RED, Paint.Align.CENTER, true);
            g.text(c, score + " clouds", Gfx.W / 2, 500, 60, Gfx.WHITE, Paint.Align.CENTER, true);
            if (now - stateT > 1.6) {
                g.text(c, "Make a sound to fly again", Gfx.W / 2, 570, 40, Gfx.YELLOW, Paint.Align.CENTER, true);
                g.textFa(c, "برای دوباره پرواز، صدا بده", Gfx.W / 2, 625, 36, Gfx.WHITE);
            }
        }
        g.text(c, "Voice = up   OK = puff   BACK = game list", Gfx.W / 2, Gfx.H - 24, 26, Gfx.MUTED, Paint.Align.CENTER, false);
    }
}
