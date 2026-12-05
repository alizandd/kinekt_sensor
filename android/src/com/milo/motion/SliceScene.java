package com.milo.motion;

import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.KeyEvent;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/**
 * Milo Slice: swing Milo X like a sword to cut the fruit that is thrown up; avoid the bombs.
 * The blade follows the air-mouse (gyro) motion; only a fast swing cuts (SliceMath). Cut fruit
 * splits into two spinning halves with juice; 3+ fruits in one swing is a combo. A fruit that
 * falls uncut or a cut bomb costs one of three lives. Remote arrows move the blade too.
 * All art is drawn in code and all sounds are synthesized (SoundFx).
 */
public final class SliceScene implements Scene {
    private static final int READY = 0, PLAY = 1, OVER = 2;
    private static final float G = 1500, TOP = 120;
    private static final int MAX_PARTS = 260, TRAIL = 14, MAX_STAINS = 16;
    // fruit kinds: skin, flesh, radius (our own simple designs)
    private static final int[] SKIN = {Color.rgb(245, 150, 40), Color.rgb(70, 165, 80), Color.rgb(215, 55, 65),
            Color.rgb(140, 200, 70), Color.rgb(120, 60, 150)};
    private static final int[] FLESH = {Color.rgb(255, 205, 110), Color.rgb(235, 80, 90), Color.rgb(250, 238, 200),
            Color.rgb(215, 240, 150), Color.rgb(235, 195, 100)};
    private static final float[] RADIUS = {54, 70, 50, 44, 46};

    private static final class Thing { float x, y, vx, vy, ang, spin, r; int kind; boolean bomb, start, rush; }
    private static final class Half { float x, y, vx, vy, ang, spin, r; int kind; double t0; }
    private static final class Stain { float x, y, r; int color; double t0; }
    private static final class Pop { String text; float x, y; int color; double t0; }

    private final SharedPreferences prefs;
    private final AirMouse air;
    private final SoundFx fx;
    private final Random rng = new Random();
    private final Paint pt = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF oval = new RectF();
    private final List<Thing> things = new ArrayList<>();
    private final List<Half> halves = new ArrayList<>();
    private final List<Stain> stains = new ArrayList<>();
    private final List<Pop> pops = new ArrayList<>();
    private final float[] px = new float[MAX_PARTS], py = new float[MAX_PARTS], pvx = new float[MAX_PARTS],
            pvy = new float[MAX_PARTS], plife = new float[MAX_PARTS], psize = new float[MAX_PARTS];
    private final int[] pcol = new int[MAX_PARTS];
    private int nParts = 0;
    private final float[] tx = new float[TRAIL], ty = new float[TRAIL];
    private final double[] tt = new double[TRAIL];
    private int tHead = 0;
    private final SliceMath.Combo combo = new SliceMath.Combo();

    private int state = READY, score = 0, best, lives = 3;
    private double stateT = 0, lastUpdate = -10, nextWave = 0, lastSwoosh = -10, shakeUntil = 0, elapsed = 0;
    private double rushUntil = -10, nextRush = 25;
    private float bx = Gfx.W / 2, by = Gfx.H / 2, keyVx = 0, keyVy = 0, speedNow = 0;
    private boolean newBest = false;

    public SliceScene(SharedPreferences prefs, AirMouse air) {
        this.prefs = prefs;
        this.air = air;
        this.fx = SoundFx.shared();
        best = prefs.getInt("sliceBest", 0);
    }

    // ---------------- game flow ----------------
    private void toReady(double now) {
        state = READY;
        stateT = now;
        things.clear();
        spawnStartMelon();
    }

    private void spawnStartMelon() {
        Thing s = new Thing();
        s.kind = 1;
        s.r = 95;
        s.x = Gfx.W / 2;
        s.y = Gfx.H / 2 + 80;
        s.start = true;
        things.add(s);
    }

    private void startGame(double now) {
        state = PLAY;
        stateT = now;
        score = 0;
        lives = 3;
        elapsed = 0;
        newBest = false;
        things.clear();
        queue.clear();
        rushUntil = -10;
        nextRush = 25;
        nextWave = now + 0.6;
        fx.play(SoundFx.START);
    }

    private void gameOver(double now) {
        state = OVER;
        queue.clear();
        rushUntil = -10;
        stateT = now;
        if (score > best) {
            best = score;
            newBest = true;
            prefs.edit().putInt("sliceBest", best).apply();
        }
    }

    private void loseLife(double now, float x, float y) {
        if (state != PLAY) return;
        lives--;
        pop("−1", x, Math.min(y, Gfx.H - 120), Gfx.RED, now);
        fx.play(SoundFx.LOSE);
        if (lives <= 0) gameOver(now);
    }

    /** One throw waiting in the queue: waves launch their fruit one after another, not all at once. */
    private static final class Launch { double t; float x, vx, vy; boolean bomb, rush; }
    private final List<Launch> queue = new ArrayList<>();
    private static final double RUSH_LEN = 5.0;

    private void queue(double t, float x, float vx, float vy, boolean bomb, boolean rush) {
        Launch l = new Launch();
        l.t = t; l.x = x; l.vx = vx; l.vy = vy; l.bomb = bomb; l.rush = rush;
        queue.add(l);
    }

    private float upSpeed(double level) { return -(1350 + rng.nextFloat() * 380 + (float) level * 120); }

    private float towardCenter(float x) { return (Gfx.W / 2 - x) / Gfx.W * 700 + (rng.nextFloat() - 0.5f) * 220; }

    /** A volley of n fruit from random spots, a little apart in time; at most maxBombs bombs mixed in. */
    private double volley(double t0, int n, double level, int maxBombs) {
        double t = t0;
        int bombs = 0;
        for (int i = 0; i < n; i++) {
            boolean bomb = elapsed > 8 && bombs < maxBombs && i > 0 && rng.nextDouble() < 0.14 + 0.12 * level;
            if (bomb) bombs++;
            float x = 220 + rng.nextFloat() * (Gfx.W - 440);
            queue(t, x, towardCenter(x), upSpeed(level), bomb, false);
            t += 0.05 + rng.nextDouble() * 0.16;
        }
        return t - t0;
    }

    /**
     * Picks the next wave. Waves get bigger and closer together over the first 90 s:
     * volleys (2..8 fruit), a fan sweeping across the screen, a fountain from the middle, double
     * volleys, and every ~30 s a FRUIT RUSH: 5 s of non-stop fruit from both corners, no bombs.
     */
    private void spawnWave(double now) {
        double level = Math.min(1, elapsed / 90.0);
        int cap = 2 + (int) (elapsed / 4);                            // gentle start, then lots of fruit
        int maxBombs = level > 0.6 ? 2 : 1;
        double len;
        if (elapsed >= nextRush) {
            nextRush = elapsed + 30;
            rushUntil = now + RUSH_LEN;
            pop("FRUIT RUSH!", Gfx.W / 2, Gfx.H / 2 - 60, Gfx.GREEN, now);
            fx.play(SoundFx.COMBO);
            int n = 20 + (int) (level * 10);
            for (int i = 0; i < n; i++) {
                boolean left = i % 2 == 0;
                float x = left ? 120 + rng.nextFloat() * 260 : Gfx.W - 120 - rng.nextFloat() * 260;
                float vx = (left ? 1 : -1) * (380 + rng.nextFloat() * 320);
                queue(now + 0.4 + (RUSH_LEN - 0.8) * i / n, x, vx, -(1300 + rng.nextFloat() * 350), false, true);
            }
            nextWave = now + RUSH_LEN + 1.2;
            return;
        }
        int pick = rng.nextInt(100);
        if (pick < 45 || elapsed < 10) {                              // volley
            len = volley(now, Math.min(cap, 2 + rng.nextInt(3 + (int) (level * 4))), level, maxBombs);
        } else if (pick < 65) {                                       // fan: left to right (or back)
            int n = Math.min(cap, 4 + rng.nextInt(2 + (int) (level * 3)));
            boolean ltr = rng.nextBoolean();
            int bombAt = elapsed > 8 && rng.nextDouble() < 0.4 ? 1 + rng.nextInt(n - 1) : -1;
            for (int i = 0; i < n; i++) {
                float x = 260 + (Gfx.W - 520) * (ltr ? i : n - 1 - i) / (float) (n - 1);
                queue(now + i * 0.13, x, towardCenter(x) * 0.5f, upSpeed(level), i == bombAt, false);
            }
            len = n * 0.13;
        } else if (pick < 82) {                                       // fountain from the middle
            int n = Math.min(cap, 3 + rng.nextInt(2 + (int) (level * 3)));
            for (int i = 0; i < n; i++) {
                float x = Gfx.W / 2 + (rng.nextFloat() - 0.5f) * 160;
                float vx = (i - (n - 1) / 2f) / Math.max(1, n - 1) * 900 + (rng.nextFloat() - 0.5f) * 80;
                queue(now + rng.nextDouble() * 0.15, x, vx, upSpeed(level) - 80, false, false);
            }
            if (elapsed > 8 && rng.nextDouble() < 0.5)               // a bomb in the middle of it
                queue(now + 0.08, Gfx.W / 2, (rng.nextFloat() - 0.5f) * 200, upSpeed(level), true, false);
            len = 0.3;
        } else {                                                      // double volley
            len = volley(now, Math.min(cap, 2 + rng.nextInt(3)), level, 1) + 0.6;
            len += volley(now + len, Math.min(cap, 2 + rng.nextInt(3 + (int) (level * 2))), level, maxBombs);
        }
        nextWave = now + len + 1.5 - 0.6 * level + rng.nextDouble() * 0.5;
    }

    private void launch(Launch l) {
        Thing t = new Thing();
        t.bomb = l.bomb;
        t.rush = l.rush;
        t.kind = rng.nextInt(SKIN.length);
        t.r = t.bomb ? 44 : RADIUS[t.kind];
        t.x = l.x;
        t.y = Gfx.H + t.r;
        t.vx = l.vx;
        t.vy = l.vy;
        t.spin = (rng.nextFloat() - 0.5f) * 6;
        things.add(t);
    }

    // ---------------- input ----------------
    @Override public void onSample(Packet p, double t, AccelTools.LinearAccel la) { }

    @Override public void onOk(double now) {
        if (state == READY || (state == OVER && now - stateT > 1.0)) startGame(now);
    }

    @Override public boolean onKey(int code, boolean down) {
        float v = down ? 1600 : 0;
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_LEFT: keyVx = -v; return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT: keyVx = v; return true;
            case KeyEvent.KEYCODE_DPAD_UP: keyVy = -v; return true;
            case KeyEvent.KEYCODE_DPAD_DOWN: keyVy = v; return true;
            default: return false;
        }
    }

    // ---------------- simulation ----------------
    @Override public void update(double now, double dt) {
        if (now - lastUpdate > 0.5) {                                 // (re)opened from the game list
            bx = Gfx.W / 2;
            by = Gfx.H / 2;
            nParts = 0;
            halves.clear();
            stains.clear();
            pops.clear();
            keyVx = keyVy = 0;
            toReady(now);
        }
        lastUpdate = now;
        dt = Math.min(dt, 0.05);
        if (state == PLAY) elapsed += dt;

        // blade: air-mouse velocity (px/s) + remote arrows
        double[] v = air.compute(now);
        float ox = bx, oy = by;
        bx = clamp(bx + (float) ((v[0] + keyVx) * dt), 20, Gfx.W - 20);
        by = clamp(by + (float) ((v[1] + keyVy) * dt), TOP, Gfx.H - 20);
        speedNow = (float) SliceMath.speed(ox, oy, bx, by, dt);
        tHead = (tHead + 1) % TRAIL;
        tx[tHead] = bx;
        ty[tHead] = by;
        tt[tHead] = now;
        boolean swinging = speedNow > SliceMath.MIN_SWING_PX_S;
        if (swinging && now - lastSwoosh > 0.28) {
            fx.play(SoundFx.SWOOSH);
            lastSwoosh = now;
        }

        // things: move, cut, fall out
        for (Iterator<Thing> it = things.iterator(); it.hasNext(); ) {
            Thing t = it.next();
            if (t.start) {
                t.y = Gfx.H / 2 + 80 + (float) Math.sin(now * 2) * 12;  // the start melon floats
                t.ang += (float) dt * 0.6f;
                boolean canStart = state == READY || (state == OVER && now - stateT > 1.2);
                if (canStart && swinging && SliceMath.segmentHitsCircle(ox, oy, bx, by, t.x, t.y, t.r)) {
                    cutFruit(t, ox, oy, now, false);
                    it.remove();
                    startGame(now);
                    break;
                }
                continue;
            }
            t.vy += G * dt;
            t.x += t.vx * dt;
            t.y += t.vy * dt;
            t.ang += t.spin * dt;
            if (swinging && SliceMath.segmentHitsCircle(ox, oy, bx, by, t.x, t.y, t.r * 1.05f)) {
                it.remove();
                if (t.bomb) explode(t, now);
                else cutFruit(t, ox, oy, now, true);
                continue;
            }
            if (t.vy > 0 && t.y > Gfx.H + t.r + 10) {
                it.remove();
                if (!t.bomb && !t.rush) loseLife(now, t.x, Gfx.H - 80);   // a missed rush fruit is free
            }
        }
        int ended = combo.endedSwing(now);
        if (ended >= 3 && state == PLAY) {
            int bonus = SliceMath.swingBonus(ended);
            score += bonus;
            pop("COMBO ×" + ended + "  +" + bonus, bx, by - 60, Gfx.YELLOW, now);
            fx.play(SoundFx.COMBO);
        }
        if (state == PLAY && now >= nextWave) spawnWave(now);
        if (state == PLAY) {
            for (Iterator<Launch> it = queue.iterator(); it.hasNext(); ) {
                Launch l = it.next();
                if (now >= l.t) { launch(l); it.remove(); }
            }
        }
        if (state == OVER && now - stateT > 1.2 && things.isEmpty()) spawnStartMelon();

        // halves, particles, stains, popups
        for (Iterator<Half> it = halves.iterator(); it.hasNext(); ) {
            Half h = it.next();
            h.vy += G * dt;
            h.x += h.vx * dt;
            h.y += h.vy * dt;
            h.ang += h.spin * dt;
            if (h.y > Gfx.H + 120) it.remove();
        }
        for (int i = 0; i < nParts; ) {
            plife[i] -= dt;
            if (plife[i] <= 0) {                                      // swap-remove
                nParts--;
                px[i] = px[nParts]; py[i] = py[nParts]; pvx[i] = pvx[nParts]; pvy[i] = pvy[nParts];
                plife[i] = plife[nParts]; psize[i] = psize[nParts]; pcol[i] = pcol[nParts];
                continue;
            }
            pvy[i] += G * 0.6f * dt;
            px[i] += pvx[i] * dt;
            py[i] += pvy[i] * dt;
            i++;
        }
        stains.removeIf(s -> now - s.t0 > 4.0);
        pops.removeIf(p -> now - p.t0 > 1.0);
    }

    private void cutFruit(Thing t, float ox, float oy, double now, boolean scores) {
        float cut = (float) Math.atan2(by - oy, bx - ox);             // the blade's direction
        float nx = (float) -Math.sin(cut), ny = (float) Math.cos(cut); // pushes the halves apart
        for (int s = -1; s <= 1; s += 2) {
            Half h = new Half();
            h.x = t.x + s * nx * t.r * 0.3f;
            h.y = t.y + s * ny * t.r * 0.3f;
            h.vx = t.vx * 0.5f + s * nx * 260;
            h.vy = Math.min(t.vy, 0) * 0.4f + s * ny * 260 - 200;
            h.ang = (float) Math.toDegrees(cut) + (s < 0 ? 180 : 0);
            h.spin = s * (120 + rng.nextFloat() * 160);
            h.r = t.r;
            h.kind = t.kind;
            h.t0 = now;
            halves.add(h);
        }
        int juice = FLESH[t.kind];
        for (int i = 0; i < 22; i++) {
            float a = rng.nextFloat() * 6.283f, sp = 180 + rng.nextFloat() * 620;
            addPart(t.x, t.y, (float) Math.cos(a) * sp + t.vx * 0.3f, (float) Math.sin(a) * sp - 150,
                    0.5f + rng.nextFloat() * 0.5f, 4 + rng.nextFloat() * 8, juice);
        }
        if (stains.size() >= MAX_STAINS) stains.remove(0);
        Stain st = new Stain();
        st.x = t.x;
        st.y = t.y;
        st.r = t.r * 1.5f;
        st.color = juice;
        st.t0 = now;
        stains.add(st);
        fx.play(SoundFx.SLICE);
        if (scores && state == PLAY) {
            score++;
            combo.cut(now);
        }
    }

    private void explode(Thing t, double now) {
        fx.play(SoundFx.BOMB);
        shakeUntil = now + 0.35;
        for (int i = 0; i < 40; i++) {
            float a = rng.nextFloat() * 6.283f, sp = 250 + rng.nextFloat() * 900;
            int c = i % 3 == 0 ? Color.rgb(255, 230, 120) : (i % 3 == 1 ? Color.rgb(255, 140, 50) : Color.rgb(90, 90, 100));
            addPart(t.x, t.y, (float) Math.cos(a) * sp, (float) Math.sin(a) * sp, 0.4f + rng.nextFloat() * 0.5f,
                    5 + rng.nextFloat() * 10, c);
        }
        pop("BOOM", t.x, t.y - 40, Gfx.RED, now);
        loseLife(now, t.x, t.y);
    }

    private void addPart(float x, float y, float vx, float vy, float life, float size, int color) {
        if (nParts >= MAX_PARTS) return;                              // capped: stays smooth on the TV
        px[nParts] = x; py[nParts] = y; pvx[nParts] = vx; pvy[nParts] = vy;
        plife[nParts] = life; psize[nParts] = size; pcol[nParts] = color;
        nParts++;
    }

    private void pop(String s, float x, float y, int color, double now) {
        Pop p = new Pop();
        p.text = s;
        p.x = x;
        p.y = y;
        p.color = color;
        p.t0 = now;
        pops.add(p);
    }

    private static float clamp(float v, float lo, float hi) { return v < lo ? lo : (v > hi ? hi : v); }

    // ---------------- drawing ----------------
    @Override public void draw(Canvas c, double now, Gfx g) {
        c.save();
        if (now < shakeUntil) c.translate((rng.nextFloat() - 0.5f) * 24, (rng.nextFloat() - 0.5f) * 24);

        for (Stain s : stains) {                                      // juice splashes on the "wall"
            float a = (float) Math.max(0, 1 - (now - s.t0) / 4.0);
            pt.setColor(withAlpha(s.color, (int) (70 * a)));
            c.drawCircle(s.x, s.y, s.r, pt);
            c.drawCircle(s.x + s.r * 0.6f, s.y + s.r * 0.3f, s.r * 0.45f, pt);
            c.drawCircle(s.x - s.r * 0.5f, s.y - s.r * 0.4f, s.r * 0.35f, pt);
        }
        for (Thing t : things) {
            if (t.bomb) drawBomb(c, t, now);
            else drawFruit(c, t.x, t.y, t.r, t.kind, t.ang);
        }
        for (Half h : halves) drawHalf(c, h);
        for (int i = 0; i < nParts; i++) {
            pt.setColor(withAlpha(pcol[i], (int) (255 * Math.min(1, plife[i] * 2))));
            c.drawCircle(px[i], py[i], psize[i], pt);
        }
        drawTrail(c, now);
        c.restore();

        // HUD
        g.text(c, "MILO SLICE", 40, 160, 46, Gfx.WHITE, Paint.Align.LEFT, true);
        g.text(c, String.valueOf(score), Gfx.W - 40, 160, 60, Gfx.YELLOW, Paint.Align.RIGHT, true);
        g.text(c, "best " + best, Gfx.W - 40, 205, 28, Gfx.MUTED, Paint.Align.RIGHT, false);
        if (state == PLAY && now < rushUntil) {                       // rush banner with a countdown bar
            float left = (float) ((rushUntil - now) / RUSH_LEN);
            g.text(c, "FRUIT RUSH!", Gfx.W / 2, 175, 54, ((int) (now * 6)) % 2 == 0 ? Gfx.GREEN : Gfx.YELLOW, Paint.Align.CENTER, true);
            g.panel(c, Gfx.W / 2 - 200, 195, Gfx.W / 2 + 200, 209, Color.argb(120, 0, 0, 0), 7);
            g.panel(c, Gfx.W / 2 - 200, 195, Gfx.W / 2 - 200 + 400 * left, 209, Gfx.GREEN, 7);
        }
        for (int i = 0; i < 3; i++) {                                 // lives: little oranges
            float lx = 70 + i * 62, ly = 220;
            if (i < lives) drawFruit(c, lx, ly, 22, 0, 0);
            else { pt.setColor(Color.argb(90, 255, 255, 255)); c.drawCircle(lx, ly, 22, pt); }
        }
        for (Pop p : pops) {
            float a = (float) (1 - (now - p.t0));
            g.text(c, p.text, p.x, p.y - (float) (now - p.t0) * 80, 52, withAlpha(p.color, (int) (255 * a)),
                    Paint.Align.CENTER, true);
        }
        if (state == READY) {
            g.text(c, "Swing Milo X like a sword!", Gfx.W / 2, 330, 64, Gfx.YELLOW, Paint.Align.CENTER, true);
            g.textFa(c, "Milo X را مثل شمشیر تکان بده و میوه‌ها را ببُر", Gfx.W / 2, 400, 42, Gfx.WHITE);
            g.text(c, "Slice the melon to start  •  avoid the bombs", Gfx.W / 2, 455, 32, Gfx.MUTED, Paint.Align.CENTER, false);
        } else if (state == OVER) {
            g.text(c, newBest ? "NEW BEST!" : "GAME OVER", Gfx.W / 2, 330, 80, newBest ? Gfx.GREEN : Gfx.RED,
                    Paint.Align.CENTER, true);
            g.text(c, String.format(Locale.US, "%d fruits", score), Gfx.W / 2, 400, 52, Gfx.WHITE, Paint.Align.CENTER, true);
            if (now - stateT > 1.2) g.textFa(c, "برای بازی دوباره، هندوانه را ببُر", Gfx.W / 2, 455, 38, Gfx.WHITE);
        }
        g.text(c, "Swing = slice   Arrows = move blade   OK = start   BACK = game list", Gfx.W / 2, Gfx.H - 24, 26,
                Gfx.MUTED, Paint.Align.CENTER, false);
    }

    private void drawFruit(Canvas c, float x, float y, float r, int k, float ang) {
        pt.setStyle(Paint.Style.FILL);
        pt.setColor(SKIN[k]);
        c.drawCircle(x, y, r, pt);
        if (k == 1) {                                                 // melon stripes
            pt.setColor(Color.rgb(40, 120, 50));
            pt.setStyle(Paint.Style.STROKE);
            pt.setStrokeWidth(r * 0.12f);
            for (int i = -1; i <= 1; i++) {
                oval.set(x - r * (0.35f + 0.3f * Math.abs(i)), y - r, x + r * (0.35f + 0.3f * Math.abs(i)), y + r);
                c.save();
                c.rotate((float) Math.toDegrees(ang), x, y);
                c.drawArc(oval, i < 0 ? 90 : -90, 180, false, pt);
                c.restore();
            }
            pt.setStyle(Paint.Style.FILL);
        }
        pt.setColor(Color.argb(90, 255, 255, 255));                   // shine
        c.drawCircle(x - r * 0.35f, y - r * 0.35f, r * 0.28f, pt);
        float sx = x + (float) Math.sin(ang) * r * 0.9f, sy = y - (float) Math.cos(ang) * r * 0.9f;
        pt.setColor(Color.rgb(90, 60, 40));                           // stem + leaf
        pt.setStrokeWidth(5);
        c.drawLine(sx, sy, sx + (float) Math.sin(ang) * 12, sy - (float) Math.cos(ang) * 12, pt);
        pt.setColor(Color.rgb(90, 180, 80));
        c.drawCircle(sx + 10, sy - 6, 7, pt);
    }

    private void drawHalf(Canvas c, Half h) {
        c.save();
        c.translate(h.x, h.y);
        c.rotate(h.ang);
        oval.set(-h.r, -h.r, h.r, h.r);
        pt.setStyle(Paint.Style.FILL);
        pt.setColor(SKIN[h.kind]);
        c.drawArc(oval, 0, 180, true, pt);                            // skin (rounded side)
        oval.set(-h.r * 0.86f, -h.r * 0.86f, h.r * 0.86f, h.r * 0.86f);
        pt.setColor(FLESH[h.kind]);
        c.drawArc(oval, 0, 180, true, pt);                            // flesh (cut face)
        pt.setColor(withAlpha(Color.WHITE, 120));
        c.drawRect(-h.r * 0.86f, -2, h.r * 0.86f, 3, pt);             // wet edge of the cut
        if (h.kind == 1 || h.kind == 4) {                             // seeds / stone
            pt.setColor(Color.rgb(40, 30, 30));
            for (int i = -2; i <= 2; i++) c.drawCircle(i * h.r * 0.22f, h.r * 0.35f, 3.5f, pt);
        }
        c.restore();
    }

    private void drawBomb(Canvas c, Thing t, double now) {
        pt.setStyle(Paint.Style.FILL);
        pt.setColor(Color.rgb(35, 38, 48));
        c.drawCircle(t.x, t.y, t.r, pt);
        pt.setColor(Color.rgb(200, 60, 60));                          // warning band
        pt.setStyle(Paint.Style.STROKE);
        pt.setStrokeWidth(6);
        c.drawCircle(t.x, t.y, t.r * 0.72f, pt);
        pt.setStyle(Paint.Style.FILL);
        for (int i = 0; i < 8; i++) {                                 // spikes
            double a = t.ang + i * Math.PI / 4;
            pt.setColor(Color.rgb(60, 64, 76));
            c.drawCircle(t.x + (float) Math.cos(a) * t.r, t.y + (float) Math.sin(a) * t.r, 8, pt);
        }
        float fx0 = t.x + t.r * 0.5f, fy0 = t.y - t.r * 0.85f;        // fuse + spark
        pt.setColor(Color.rgb(170, 140, 100));
        pt.setStrokeWidth(5);
        c.drawLine(t.x + t.r * 0.2f, t.y - t.r * 0.8f, fx0, fy0, pt);
        float flick = (float) (6 + 4 * Math.sin(now * 40));
        pt.setColor(Color.rgb(255, 220, 90));
        c.drawCircle(fx0, fy0, flick, pt);
        pt.setColor(Color.rgb(255, 120, 40));
        c.drawCircle(fx0, fy0, flick * 0.5f, pt);
    }

    /** Glowing blade trail: the last points, thick and bright at the tip, thin and fading behind. */
    private void drawTrail(Canvas c, double now) {
        pt.setStrokeCap(Paint.Cap.ROUND);
        pt.setStyle(Paint.Style.STROKE);
        for (int i = 0; i < TRAIL - 1; i++) {
            int a = (tHead - i + TRAIL) % TRAIL, b = (a - 1 + TRAIL) % TRAIL;
            double age = now - tt[b];
            if (age > 0.22 || tt[b] == 0) break;
            float k = 1 - (float) i / TRAIL;
            float w = 4 + 22 * k * (float) Math.min(1, speedNow / 2500 + 0.25);
            pt.setStrokeWidth(w * 1.8f);
            pt.setColor(Color.argb((int) (70 * k), 120, 200, 255));   // outer glow
            c.drawLine(tx[a], ty[a], tx[b], ty[b], pt);
            pt.setStrokeWidth(w * 0.6f);
            pt.setColor(Color.argb((int) (230 * k), 235, 248, 255));  // bright core
            c.drawLine(tx[a], ty[a], tx[b], ty[b], pt);
        }
        pt.setStyle(Paint.Style.FILL);
        pt.setStrokeCap(Paint.Cap.BUTT);
        pt.setColor(Color.argb(200, 220, 240, 255));
        c.drawCircle(bx, by, 9, pt);
    }

    private static int withAlpha(int color, int a) {
        return (Math.max(0, Math.min(255, a)) << 24) | (color & 0x00FFFFFF);
    }

    // ---- backdrop: a wooden dojo at night (moon, paper lanterns, bamboo), drawn once
    private android.graphics.Bitmap dojo;
    private final Paint bgP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bgBmp = new Paint(Paint.FILTER_BITMAP_FLAG);
    private static final android.graphics.RectF BG_FULL = new android.graphics.RectF(0, 0, Gfx.W, Gfx.H);

    private void buildDojo() {
        dojo = android.graphics.Bitmap.createBitmap(960, 540, android.graphics.Bitmap.Config.ARGB_8888);
        Canvas b = new Canvas(dojo);
        b.scale(0.5f, 0.5f);
        Paint q = bgP;
        q.setStyle(Paint.Style.FILL);
        q.setColor(Color.BLACK);
        q.setShader(new android.graphics.LinearGradient(0, 0, 0, Gfx.H, Color.rgb(20, 24, 54), Color.rgb(46, 30, 60), android.graphics.Shader.TileMode.CLAMP));
        b.drawRect(0, 0, Gfx.W, Gfx.H, q);
        q.setShader(new android.graphics.RadialGradient(1500, 260, 300, Color.argb(120, 255, 240, 210), Color.argb(0, 255, 240, 210), android.graphics.Shader.TileMode.CLAMP));
        b.drawCircle(1500, 260, 300, q);
        q.setShader(null);
        q.setColor(Color.rgb(250, 240, 215));
        b.drawCircle(1500, 260, 110, q);
        q.setColor(Color.argb(40, 120, 100, 80));
        b.drawCircle(1470, 230, 22, q);
        b.drawCircle(1540, 300, 16, q);
        java.util.Random r = new java.util.Random(8);
        for (int k = 0; k < 9; k++) {                                     // bamboo stalks
            float x = (k < 5 ? 40 + k * 70 : Gfx.W - 60 - (k - 5) * 80) + r.nextFloat() * 20;
            q.setColor(Color.rgb(40 + r.nextInt(20), 90 + r.nextInt(30), 60));
            b.drawRect(x, 0, x + 22, 820, q);
            q.setColor(Color.rgb(30, 70, 46));
            for (float y = 60 + r.nextFloat() * 60; y < 820; y += 140) b.drawRect(x - 2, y, x + 24, y + 6, q);
        }
        q.setShader(new android.graphics.LinearGradient(0, 820, 0, Gfx.H, Color.rgb(120, 80, 50), Color.rgb(70, 44, 28), android.graphics.Shader.TileMode.CLAMP));
        b.drawRect(0, 820, Gfx.W, Gfx.H, q);                              // wooden floor
        q.setShader(null);
        q.setColor(Color.argb(60, 0, 0, 0));
        for (int x = 0; x < Gfx.W; x += 160) b.drawRect(x, 820, x + 3, Gfx.H, q);
        q.setColor(Color.rgb(60, 36, 24));
        b.drawRect(0, 810, Gfx.W, 826, q);
    }

    @Override public void drawBackground(Canvas c, double now, Gfx g) {
        if (dojo == null) buildDojo();
        c.drawBitmap(dojo, null, BG_FULL, bgBmp);
        for (int i = 0; i < 4; i++) {                                     // paper lanterns, swaying + glowing
            float x = 360 + i * 400, y = 230 + (i % 2) * 40;
            float sw = (float) Math.sin(now * 1.3 + i) * 6;
            bgP.setStyle(Paint.Style.FILL);
            bgP.setColor(Color.argb(50, 255, 160, 80));
            c.drawCircle(x + sw, y, 90, bgP);
            bgP.setColor(Color.rgb(60, 40, 30));
            c.drawRect(x - 1, 0, x + 1, y - 50, bgP);
            bgP.setColor(Color.rgb(230, 80, 60));
            c.drawOval(x - 40 + sw, y - 50, x + 40 + sw, y + 50, bgP);
            bgP.setColor(Color.argb(160, 255, 210, 120));
            c.drawOval(x - 24 + sw, y - 40, x + 24 + sw, y + 40, bgP);
            bgP.setColor(Color.rgb(40, 30, 30));
            c.drawRect(x - 22 + sw, y - 54, x + 22 + sw, y - 44, bgP);
            c.drawRect(x - 22 + sw, y + 44, x + 22 + sw, y + 54, bgP);
        }
    }
}
