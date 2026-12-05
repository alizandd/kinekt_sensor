package com.milo.motion;

import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/**
 * Milo Stars, the game layer: catch the stars, dodge the bombs (they explode on contact, 3 lives).
 * Movement and star pick-up stay in {@link World}; this class adds bombs, lives, effects, an animated
 * Milo and a smoothed on-screen position (the TV shows a filtered position, so hand jitter and
 * uneven sample timing do not make Milo shake). All art is drawn in code, all sounds synthesized.
 */
public final class StarsGame {
    private static final int PLAY = 0, OVER = 1;
    private static final float BOMB_R = 40;

    private static final class Bomb { double x, y, vx, vy, born, life; }
    private static final class Part { float x, y, vx, vy, life, max, size; int color; boolean spark; }
    private static final class Popup { float x, y; double t; String text; int color; float size; }
    private static final class Ring { float x, y; double t; int color; }

    private final World world;
    private final SharedPreferences prefs;
    private final Random rng = new Random();
    private final MusicSynth music = new MusicSynth();
    private double musicClock = 0;
    private int musicStep = 0;
    private static final double EIGHTH = 60.0 / 116 / 2;
    private static final int[] ROOTS = {48, 45, 41, 43};                      // C  Am  F  G
    private static final int[][] ARPS = {{72, 76, 79}, {69, 72, 76}, {65, 69, 72}, {67, 71, 74}};
    private static final int[] ARP_ORDER = {0, 1, 2, 1, 0, 1, 2, 1};
    private static final double MAX_SIZE = 1.8, GROW_STEP = 0.05, HIT_SHRINK = 0.15;
    private double size = 1, drawScale = 1, scaleVel = 0;                    // Milo's size (target) and spring
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final RectF rect = new RectF();
    // gradients made once at the origin (radius 100) and placed with translate/scale: no per-frame allocation
    private final Shader glowShader = new RadialGradient(0, 0, 100, Color.argb(130, 255, 215, 90), Color.argb(0, 255, 215, 90), Shader.TileMode.CLAMP);
    private final Shader bombShader = new RadialGradient(-35, -35, 150, Color.rgb(120, 126, 150), Color.rgb(30, 32, 44), Shader.TileMode.CLAMP);
    private final Shader nebulaA = new RadialGradient(0, 0, 100, Color.argb(40, 140, 90, 255), Color.argb(0, 140, 90, 255), Shader.TileMode.CLAMP);
    private final Shader nebulaB = new RadialGradient(0, 0, 100, Color.argb(34, 60, 170, 255), Color.argb(0, 60, 170, 255), Shader.TileMode.CLAMP);
    private final Shader warnShader = new RadialGradient(-35, -35, 150, Color.rgb(255, 110, 100), Color.rgb(140, 20, 20), Shader.TileMode.CLAMP);

    private final List<Bomb> bombs = new ArrayList<>();
    private final List<Part> parts = new ArrayList<>();
    private final List<Popup> popups = new ArrayList<>();
    private final List<Ring> rings = new ArrayList<>();
    private final float[][] sky = new float[140][4];        // x, y, size, phase

    private int state = PLAY, lives = 3, best, combo = 0;
    private double playT = 0, overAt = 0, lastStarT = -10, starBorn = 0, nextBomb = 3.0;
    private double hurtUntil = -1, happyUntil = -1, invulnUntil = -1, shakeUntil = -1, nextBlink = 2, blinkUntil = -1;
    private double knockX = 0, knockY = 0;
    private double dx, dy, svx = 0, svy = 0, lastWX, lastWY, facing = 1, walkPhase = 0;
    private double lastNow = -1;

    public StarsGame(World world, SharedPreferences prefs) {
        this.world = world;
        this.prefs = prefs;
        best = prefs.getInt("starsBest", 0);
        dx = lastWX = world.x;
        dy = lastWY = world.y;
        Random r = new Random(3);
        for (float[] s : sky) {
            s[0] = r.nextFloat() * Gfx.W;
            s[1] = r.nextFloat() * Gfx.H;
            s[2] = 1 + r.nextFloat() * 2.6f;
            s[3] = r.nextFloat() * 6.28f;
        }
    }

    private void sound(int k) { SoundFx.shared().play(k); }

    private void sound(int k, float gain) { SoundFx.shared().play(k, gain); }

    /** Background tune: C-Am-F-G arpeggio + bass; drums join as the score grows. Silent on game over. */
    private void playMusic(double dt) {
        music.ping();
        if (state == OVER) { musicClock = 0; return; }
        musicClock += dt;
        while (musicClock >= EIGHTH) {
            musicClock -= EIGHTH;
            int bar = (musicStep / 8) % 4, pos = musicStep % 8;
            musicStep++;
            if (pos == 0 || pos == 4) music.note(MusicSynth.BASS, ROOTS[bar], 0.45, pos == 0 ? 0.5 : 0.38);
            if (pos == 0) music.note(MusicSynth.PAD, ROOTS[bar] + 24, EIGHTH * 8, 0.12);
            music.note(MusicSynth.LEAD, ARPS[bar][ARP_ORDER[pos]], 0.18, 0.13);
            if (world.score >= 4) {
                if (pos == 0 || pos == 4) music.note(MusicSynth.KICK, 0, 0.2, 0.4);
                if ((pos & 1) == 1) music.note(MusicSynth.HAT, 0, 0.05, 0.14);
            }
            if (world.score >= 10 && (pos == 2 || pos == 6)) music.note(MusicSynth.SNARE, 0, 0.12, 0.28);
        }
    }

    public void release() { }

    /** Remote OK. Returns true if the game used it (restart after game over). */
    public boolean onOk(double now) {
        if (state == OVER && now - overAt > 0.8) { restart(now); return true; }
        return false;
    }

    /** Milo jumped back to the centre (recenter): move the drawn position with him, no slide. */
    public void snap() { dx = lastWX = world.x; dy = lastWY = world.y; }

    private void restart(double now) {
        state = PLAY;
        lives = 3;
        world.score = 0;
        combo = 0;
        bombs.clear();
        playT = 0;
        size = 1;
        world.catScale = 1;
        nextBomb = 3.0;
        invulnUntil = now + 1.5;
        world.x = Gfx.W / 2;
        world.y = Gfx.H / 2;
        world.newStar();
        starBorn = now;
        snap();
        sound(SoundFx.START);
    }

    private int targetBombs() { return Math.min(7, 1 + world.score / 4); }

    /**
     * One frame. vx, vy = Milo's velocity from the sensor/remote (px/s). active = false while
     * not connected, in the direction setup or in the menu: nothing can hurt Milo then.
     */
    public void update(double now, double dt, double vx, double vy, boolean active) {
        dt = Math.max(0, Math.min(dt, 0.05));
        lastNow = now;
        playMusic(dt);
        // Milo's size follows the target with a springy overshoot (boing!)
        scaleVel += (170 * (size - drawScale) - 13 * scaleVel) * dt;
        drawScale += scaleVel * dt;
        world.catScale = Math.max(1, drawScale);
        if (state == PLAY && active) {
            playT += dt;
            double kx = knockX, ky = knockY;
            double decay = Math.exp(-dt / 0.18);
            knockX *= decay;
            knockY *= decay;
            if (world.step(vx + kx, vy + ky, dt)) onStar(now);
            updateBombs(now, dt);
        } else if (state == OVER && now - overAt > 4.0) {
            restart(now);
        }

        // smoothed drawn position + velocity for the animation
        double a = 1 - Math.exp(-dt / 0.05);
        dx += (world.x - dx) * a;
        dy += (world.y - dy) * a;
        if (dt > 0) {
            double b = 1 - Math.exp(-dt / 0.12);
            svx += ((world.x - lastWX) / dt - svx) * b;
            svy += ((world.y - lastWY) / dt - svy) * b;
        }
        lastWX = world.x;
        lastWY = world.y;
        double sp = Math.hypot(svx, svy);
        if (Math.abs(svx) > 60) facing = Math.signum(svx);
        walkPhase += dt * (4 + Math.min(sp, 1400) / 60);
        if (sp > 650 && rng.nextDouble() < dt * 30) {             // sparkle trail when fast
            Part q = part(dx - svx * 0.03 + rng.nextGaussian() * 10, dy + 40 + rng.nextGaussian() * 10,
                    -svx * 0.1 + rng.nextGaussian() * 30, -svy * 0.1 + rng.nextGaussian() * 30, 0.5, 5, Color.rgb(255, 230, 140));
            q.spark = true;
        }
        if (now > nextBlink) { blinkUntil = now + 0.13; nextBlink = now + 2.2 + rng.nextDouble() * 3; }

        for (int i = parts.size() - 1; i >= 0; i--) {
            Part q = parts.get(i);
            q.life -= dt;
            if (q.life <= 0) { parts.remove(i); continue; }
            q.x += q.vx * dt;
            q.y += q.vy * dt;
            float drag = (float) Math.exp(-dt * 2.5);
            q.vx *= drag;
            q.vy = q.vy * drag + (q.spark ? 0 : (float) (500 * dt));
        }
        for (int i = popups.size() - 1; i >= 0; i--) if (now - popups.get(i).t > 1.0) popups.remove(i);
        for (int i = rings.size() - 1; i >= 0; i--) if (now - rings.get(i).t > 0.6) rings.remove(i);
    }

    private void onStar(double now) {
        combo = now - lastStarT < 2.5 ? combo + 1 : 1;
        lastStarT = now;
        happyUntil = now + 0.6;
        boolean bigStep = world.score % 5 == 0 && size < MAX_SIZE;
        size = Math.min(MAX_SIZE, size + GROW_STEP);
        scaleVel += bigStep ? 4.5 : 2.2;                           // a little "boing" every star
        float bx = (float) world.x, by = (float) world.y - 20;
        for (int i = 0; i < 26; i++) {
            double ang = rng.nextDouble() * Math.PI * 2, v = 200 + rng.nextDouble() * 420;
            Part q = part(bx, by, Math.cos(ang) * v, Math.sin(ang) * v - 150, 0.7 + rng.nextDouble() * 0.4,
                    4 + rng.nextFloat() * 6, i % 3 == 0 ? Color.WHITE : Color.rgb(255, 210, 80));
            q.spark = true;
        }
        rings.add(ring(bx, by, now, Color.rgb(255, 220, 110)));
        float head = (float) (70 * drawScale);
        popup(bx, by - head, now, combo >= 3 ? "+1  COMBO x" + combo + "!" : "+1", combo >= 3 ? Gfx.GREEN : Gfx.YELLOW, combo >= 3 ? 46 : 52);
        starBorn = now;
        sound(combo >= 3 ? SoundFx.COMBO : SoundFx.DING);
        sound(SoundFx.GROW, 0.7f);
        if (bigStep) {
            sound(SoundFx.MEOW);
            popup(bx, by - head - 60, now + 0.15, "Milo grows!", Color.rgb(140, 220, 255), 44);
            rings.add(ring(bx, by, now + 0.05, Color.rgb(140, 220, 255)));
        }
        if (world.score > best) { best = world.score; prefs.edit().putInt("starsBest", best).apply(); }
    }

    private void updateBombs(double now, double dt) {
        nextBomb -= dt;
        if (nextBomb <= 0 && bombs.size() < targetBombs()) {
            spawnBomb(now);
            nextBomb = 1.4 + rng.nextDouble() * 1.2;
        }
        double speedCap = Math.min(240, 70 + world.score * 9);
        for (int i = bombs.size() - 1; i >= 0; i--) {
            Bomb b = bombs.get(i);
            double age = now - b.born;
            if (age > b.life) {                                    // fuse burnt out: harmless puff
                for (int k = 0; k < 14; k++) {
                    double ang = rng.nextDouble() * Math.PI * 2, v = 60 + rng.nextDouble() * 140;
                    part(b.x, b.y, Math.cos(ang) * v, Math.sin(ang) * v - 60, 0.8, 10 + rng.nextFloat() * 10, Color.argb(200, 150, 160, 175));
                }
                bombs.remove(i);
                continue;
            }
            double sp = Math.hypot(b.vx, b.vy);
            if (sp > speedCap) { b.vx *= speedCap / sp; b.vy *= speedCap / sp; }
            b.x += b.vx * dt;
            b.y += b.vy * dt;
            if (b.x < BOMB_R) { b.x = BOMB_R; b.vx = Math.abs(b.vx); }
            if (b.x > Gfx.W - BOMB_R) { b.x = Gfx.W - BOMB_R; b.vx = -Math.abs(b.vx); }
            if (b.y < World.HUD_TOP + BOMB_R) { b.y = World.HUD_TOP + BOMB_R; b.vy = Math.abs(b.vy); }
            if (b.y > Gfx.H - BOMB_R - 50) { b.y = Gfx.H - BOMB_R - 50; b.vy = -Math.abs(b.vy); }
            boolean armed = age > 0.9;
            if (armed && now > invulnUntil && Math.hypot(b.x - world.x, b.y - world.y) < World.CAT_R * drawScale + BOMB_R - 8) {
                bombs.remove(i);
                explode(b, now);
                if (state == OVER) return;
            }
        }
    }

    private void spawnBomb(double now) {
        for (int tries = 0; tries < 60; tries++) {
            double x = 90 + rng.nextDouble() * (Gfx.W - 180);
            double y = World.HUD_TOP + 80 + rng.nextDouble() * (Gfx.H - World.HUD_TOP - 220);
            if (Math.hypot(x - world.x, y - world.y) < 380) continue;
            if (Math.hypot(x - world.starX, y - world.starY) < 170) continue;
            boolean clash = false;
            for (Bomb o : bombs) if (Math.hypot(x - o.x, y - o.y) < 150) clash = true;
            if (clash) continue;
            Bomb b = new Bomb();
            b.x = x;
            b.y = y;
            double ang = rng.nextDouble() * Math.PI * 2, v = 50 + rng.nextDouble() * 60 + world.score * 6;
            b.vx = Math.cos(ang) * v;
            b.vy = Math.sin(ang) * v;
            b.born = now;
            b.life = 9 + rng.nextDouble() * 6;
            bombs.add(b);
            sound(SoundFx.WARN, 0.6f);
            return;
        }
    }

    private void explode(Bomb b, double now) {
        sound(SoundFx.BOMB);
        sound(SoundFx.SAD, 0.9f);
        size = Math.max(1, size - HIT_SHRINK);                     // a hit shrinks Milo a little
        scaleVel -= 3;
        shakeUntil = now + 0.45;
        rings.add(ring((float) b.x, (float) b.y, now, Color.rgb(255, 170, 60)));
        rings.add(ring((float) b.x, (float) b.y, now - 0.12, Color.WHITE));
        for (int i = 0; i < 46; i++) {
            double ang = rng.nextDouble() * Math.PI * 2, v = 150 + rng.nextDouble() * 650;
            int col = i % 4 == 0 ? Color.rgb(255, 245, 200) : i % 4 == 1 ? Color.rgb(255, 150, 40)
                    : i % 4 == 2 ? Color.rgb(240, 80, 50) : Color.argb(220, 90, 95, 110);
            Part q = part(b.x, b.y, Math.cos(ang) * v, Math.sin(ang) * v - 120, 0.5 + rng.nextDouble() * 0.6, 6 + rng.nextFloat() * 12, col);
            q.spark = i % 4 != 3;
        }
        double ax = world.x - b.x, ay = world.y - b.y, n = Math.max(1, Math.hypot(ax, ay));
        knockX = ax / n * 1100;
        knockY = ay / n * 1100;
        lives--;
        android.util.Log.i("MiloBle", "stars: bomb hit, lives=" + lives + " score=" + world.score);
        hurtUntil = now + 0.9;
        invulnUntil = now + 2.0;
        combo = 0;
        popup((float) world.x, (float) (world.y - 90 * drawScale), now, lives > 0 ? "OUCH!" : "BOOM!", Gfx.RED, 56);
        if (lives <= 0) {
            state = OVER;
            overAt = now;
            sound(SoundFx.LOSE);
            if (world.score > best) { best = world.score; prefs.edit().putInt("starsBest", best).apply(); }
        }
    }

    private Part part(double x, double y, double vx, double vy, double life, float size, int color) {
        Part q = new Part();
        q.x = (float) x; q.y = (float) y; q.vx = (float) vx; q.vy = (float) vy;
        q.life = q.max = (float) life; q.size = size; q.color = color;
        if (parts.size() < 500) parts.add(q);
        return q;
    }

    private Ring ring(float x, float y, double t, int color) { Ring r = new Ring(); r.x = x; r.y = y; r.t = t; r.color = color; return r; }

    private void popup(float x, float y, double t, String s, int color, float size) {
        Popup q = new Popup(); q.x = x; q.y = y; q.t = t; q.text = s; q.color = color; q.size = size;
        popups.add(q);
    }

    // ------------------------------------------------------------------ drawing

    private android.graphics.Bitmap skyBmp;
    private final Paint bmpPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final RectF full = new RectF(0, 0, Gfx.W, Gfx.H);

    /** Sky gradient, soft glows and the dim star field, rendered once at half size. */
    private void buildSky() {
        skyBmp = android.graphics.Bitmap.createBitmap(960, 540, android.graphics.Bitmap.Config.ARGB_8888);
        Canvas b = new Canvas(skyBmp);
        b.scale(0.5f, 0.5f);
        p.setStyle(Paint.Style.FILL);
        p.setShader(new LinearGradient(0, 0, 0, Gfx.H, new int[]{Color.rgb(12, 18, 46), Color.rgb(28, 30, 78), Color.rgb(54, 36, 92)},
                null, Shader.TileMode.CLAMP));
        b.drawRect(0, 0, Gfx.W, Gfx.H, p);
        float[][] glows = {{380, 330, 1}, {1500, 380, 0}, {980, 760, 1}};
        for (float[] gl : glows) {
            b.save();
            b.translate(gl[0], gl[1]);
            b.scale(4f, 4f);
            p.setShader(gl[2] == 1 ? nebulaA : nebulaB);
            b.drawCircle(0, 0, 100, p);
            b.restore();
        }
        p.setShader(null);
        Random r = new Random(11);
        for (int i = 0; i < 220; i++) {
            p.setColor(Color.argb(40 + r.nextInt(90), 220, 225, 255));
            b.drawCircle(r.nextFloat() * Gfx.W, r.nextFloat() * Gfx.H, 1 + r.nextFloat() * 1.5f, p);
        }
    }

    /** Night sky behind everything (drawn before the top bar): one bitmap + a few twinkling stars. */
    public void drawBackground(Canvas c, double now) {
        if (skyBmp == null) buildSky();
        c.drawBitmap(skyBmp, null, full, bmpPaint);
        p.setStyle(Paint.Style.FILL);
        for (int i = 0; i < 45; i++) {
            float[] s = sky[i];
            float tw = (float) (0.45 + 0.55 * Math.sin(now * (1.2 + s[2] * 0.6) + s[3]));
            p.setColor(Color.argb((int) (60 + 190 * tw), 235, 240, 255));
            c.drawCircle(s[0], s[1], s[2] * (0.7f + 0.4f * tw), p);
        }
    }

    public void draw(Canvas c, double now, Gfx g) {
        c.save();
        if (now < shakeUntil) {
            float k = (float) ((shakeUntil - now) / 0.45) * 26;
            c.translate((rng.nextFloat() - 0.5f) * k, (rng.nextFloat() - 0.5f) * k);
        }
        drawStar(c, now, (float) world.starX, (float) world.starY);
        for (Bomb b : bombs) drawBomb(c, now, b);
        for (Ring r : rings) {
            double t = now - r.t;
            if (t < 0) continue;
            float f = (float) (t / 0.6);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(18 * (1 - f) + 2);
            p.setColor(withAlpha(r.color, (int) (230 * (1 - f))));
            c.drawCircle(r.x, r.y, 30 + 230 * f, p);
        }
        p.setStyle(Paint.Style.FILL);
        for (Part q : parts) {
            float f = q.life / q.max;
            p.setColor(withAlpha(q.color, (int) (Color.alpha(q.color) * Math.min(1, f * 1.5f))));
            c.drawCircle(q.x, q.y, q.size * (q.spark ? f : 0.6f + 0.6f * (1 - f)), p);
        }
        boolean blinkOut = now < invulnUntil && state == PLAY && ((int) (now * 10)) % 2 == 0;
        if (!blinkOut) {
            float ds = (float) drawScale;
            c.save();
            c.scale(ds, ds, (float) dx, (float) dy);
            drawMilo(c, now, (float) dx, (float) dy);
            c.restore();
        }
        for (Popup q : popups) {
            double t = now - q.t;
            float a = (float) Math.max(0, 1 - t);
            float s = (float) (t < 0.15 ? 0.6 + t / 0.15 * 0.5 : 1.1 - Math.min(0.1, (t - 0.15)));
            g.text(c, q.text, q.x, q.y - (float) (t * 70), q.size * s, withAlpha(q.color, (int) (255 * a)), Paint.Align.CENTER, true);
        }
        c.restore();
        drawTopHud(c, now, g);
        if (state == OVER) drawOver(c, now, g);
    }

    private void drawTopHud(Canvas c, double now, Gfx g) {
        final float cx = 1080;                                      // right of the "STREAMING ... AIR MOUSE" label
        g.panel(c, cx - 250, 22, cx + 250, 100, Color.argb(150, 10, 14, 40), 39);
        for (int i = 0; i < 3; i++) {
            float hx = cx - 200 + i * 62, hy = 61;
            boolean full = i < lives;
            float pulse = full && lives == 1 ? (float) (1 + 0.12 * Math.sin(now * 10)) : 1;
            drawHeart(c, hx, hy, 24 * pulse, full ? Color.rgb(255, 92, 110) : Color.argb(90, 200, 200, 220));
        }
        float sc = (float) (1 + 0.25 * Math.max(0, 1 - (now - lastStarT) / 0.3));
        g.text(c, "★ " + world.score, cx + 70, 79, 50 * sc, Gfx.YELLOW, Paint.Align.CENTER, true);
        g.text(c, "best " + best, cx + 230, 74, 24, Gfx.MUTED, Paint.Align.RIGHT, false);
    }

    private void drawOver(Canvas c, double now, Gfx g) {
        float t = (float) Math.min(1, (now - overAt) / 0.35);
        g.panel(c, 0, 0, Gfx.W, Gfx.H, Color.argb((int) (120 * t), 0, 0, 10), 0);
        float y = 300 + (1 - t) * 80;
        g.panel(c, Gfx.W / 2 - 420, y, Gfx.W / 2 + 420, y + 420, Color.argb(230, 16, 20, 52), 36);
        boolean nb = world.score > 0 && world.score >= best;
        g.text(c, nb ? "NEW BEST!" : "GAME OVER", Gfx.W / 2, y + 110, 76, nb ? Gfx.GREEN : Gfx.RED, Paint.Align.CENTER, true);
        g.textFa(c, nb ? "رکورد جدید!" : "بازی تمام شد", Gfx.W / 2, y + 180, 44, Gfx.WHITE);
        g.text(c, "★ " + world.score, Gfx.W / 2, y + 280, 84, Gfx.YELLOW, Paint.Align.CENTER, true);
        double left = Math.max(0, 4.0 - (now - overAt));
        g.text(c, String.format(Locale.US, "New game in %.0f...   (OK = now)", Math.ceil(left)), Gfx.W / 2, y + 370, 32, Gfx.MUTED, Paint.Align.CENTER, false);
    }

    private void drawStar(Canvas c, double now, float x, float y) {
        double age = now - starBorn;
        float pop = (float) (age < 0.35 ? easeOutBack(age / 0.35) : 1);
        float bob = (float) Math.sin(now * 3) * 6;
        float r = (float) World.STAR_R * 1.35f * pop * (float) (1 + 0.06 * Math.sin(now * 6));
        y += bob;
        p.setStyle(Paint.Style.FILL);
        c.save();
        c.translate(x, y);
        c.scale((r * 2.6f + 1) / 100, (r * 2.6f + 1) / 100);
        p.setShader(glowShader);
        c.drawCircle(0, 0, 100, p);
        p.setShader(null);
        c.restore();
        starPath(x, y, r, r * 0.48f, now * 0.8);
        p.setColor(Color.rgb(255, 212, 70));
        c.drawPath(path, p);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(5);
        p.setStrokeJoin(Paint.Join.ROUND);
        p.setColor(Color.rgb(240, 150, 30));
        c.drawPath(path, p);
        p.setStyle(Paint.Style.FILL);
        p.setColor(Color.argb(200, 255, 255, 230));                // shine
        c.drawCircle(x - r * 0.22f, y - r * 0.22f, r * 0.16f, p);
        for (int i = 0; i < 3; i++) {                               // orbiting glints
            double a = now * 2 + i * 2.1;
            float tw = (float) (0.5 + 0.5 * Math.sin(now * 7 + i));
            p.setColor(Color.argb((int) (220 * tw), 255, 255, 255));
            c.drawCircle(x + (float) Math.cos(a) * r * 1.6f, y + (float) Math.sin(a) * r * 1.6f, 3 + 3 * tw, p);
        }
    }

    private void starPath(float x, float y, float ro, float ri, double rot) {
        path.reset();
        for (int i = 0; i < 10; i++) {
            double a = rot + i * Math.PI / 5 - Math.PI / 2;
            float rr = i % 2 == 0 ? ro : ri;
            float px = x + (float) Math.cos(a) * rr, py = y + (float) Math.sin(a) * rr;
            if (i == 0) path.moveTo(px, py); else path.lineTo(px, py);
        }
        path.close();
    }

    private void drawBomb(Canvas c, double now, Bomb b) {
        double age = now - b.born, left = b.life - age;
        float s = (float) (age < 0.5 ? easeOutBack(age / 0.5) : 1);
        float x = (float) b.x, y = (float) b.y + (float) Math.sin(now * 2.5 + b.born) * 4, r = BOMB_R * s;
        if (age < 0.9) {                                            // spawning: warning ring, not armed yet
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(4);
            p.setColor(Color.argb((int) (160 * (1 - age / 0.9)), 255, 90, 80));
            c.drawCircle(x, y, BOMB_R * 1.9f - (float) age * 30, p);
        }
        boolean warn = left < 2.0 && ((int) (now * 8)) % 2 == 0;
        p.setStyle(Paint.Style.FILL);
        p.setColor(Color.argb(70, 0, 0, 0));                         // shadow
        rect.set(x - r * 0.9f, y + r * 0.85f, x + r * 0.9f, y + r * 1.15f);
        c.drawOval(rect, p);
        if (r > 1) {
            c.save();
            c.translate(x, y);
            c.scale(r / 100, r / 100);
            p.setShader(warn ? warnShader : bombShader);
            c.drawCircle(0, 0, 100, p);
            p.setShader(null);
            c.restore();
        }
        p.setStyle(Paint.Style.STROKE);                              // red danger band + glow
        p.setStrokeWidth(5);
        p.setColor(Color.rgb(230, 70, 70));
        c.drawCircle(x, y, r * 0.7f, p);
        p.setStrokeWidth(4);
        p.setColor(Color.argb((int) (90 + 60 * Math.sin(now * 6 + b.born)), 255, 80, 70));
        c.drawCircle(x, y, r + 6, p);
        p.setStyle(Paint.Style.FILL);
        p.setColor(Color.argb(150, 255, 255, 255));                  // highlight
        c.drawCircle(x - r * 0.38f, y - r * 0.38f, r * 0.16f, p);
        p.setColor(Color.rgb(70, 74, 90));                          // cap
        rect.set(x - r * 0.28f, y - r * 1.12f, x + r * 0.28f, y - r * 0.82f);
        c.drawRoundRect(rect, 6, 6, p);
        float fx0 = x + r * 0.5f, fy0 = y - r * 1.38f;               // fuse (shortens as it burns)
        float burn = (float) Math.max(0.25, left / b.life);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(5);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setColor(Color.rgb(190, 160, 110));
        path.reset();
        path.moveTo(x, y - r * 1.1f);
        float ex = x + (fx0 - x) * burn, ey = y - r * 1.1f + (fy0 - (y - r * 1.1f)) * burn;
        path.quadTo(x + r * 0.05f, y - r * 1.45f, ex, ey);
        c.drawPath(path, p);
        p.setStyle(Paint.Style.FILL);
        float fl = (float) (7 + 4 * Math.sin(now * 45 + b.born));
        p.setColor(Color.argb(120, 255, 200, 80));
        c.drawCircle(ex, ey, fl * 1.9f, p);
        p.setColor(Color.rgb(255, 230, 120));
        c.drawCircle(ex, ey, fl, p);
        p.setColor(Color.rgb(255, 110, 40));
        c.drawCircle(ex, ey, fl * 0.5f, p);
        if (rng.nextDouble() < 0.35) {
            Part q = part(ex, ey, rng.nextGaussian() * 80, -60 - rng.nextDouble() * 90, 0.35, 3, Color.rgb(255, 210, 90));
            q.spark = true;
        }
    }

    private void drawHeart(Canvas c, float x, float y, float s, int color) {
        path.reset();
        path.moveTo(x, y + s * 0.9f);
        path.cubicTo(x - s * 1.6f, y - s * 0.1f, x - s * 0.7f, y - s * 1.3f, x, y - s * 0.4f);
        path.cubicTo(x + s * 0.7f, y - s * 1.3f, x + s * 1.6f, y - s * 0.1f, x, y + s * 0.9f);
        path.close();
        p.setStyle(Paint.Style.FILL);
        p.setColor(color);
        c.drawPath(path, p);
    }

    /** Milo, animated: hops while moving, leans into turns, tail wags, blinks, looks where he goes. */
    private void drawMilo(Canvas c, double now, float x, float y) {
        final float k = 1.9f;
        double sp = Math.hypot(svx, svy);
        float move = (float) Math.min(1, sp / 500);
        boolean hurt = now < hurtUntil, happy = now < happyUntil && !hurt;
        float hop = (float) -Math.abs(Math.sin(walkPhase)) * 10 * move;
        float breathe = (float) Math.sin(now * 2.6) * 0.03f * (1 - move);
        float lean = (float) Math.max(-1, Math.min(1, svx / 1000)) * 13;
        float stretch = (float) Math.min(0.12, sp / 9000);
        if (hurt) lean += (float) Math.sin(now * 40) * 8;
        if (happy) hop -= (float) Math.sin((happyUntil - now) / 0.6 * Math.PI) * 18;

        int fur = hurt ? Color.rgb(240, 140, 120) : Color.rgb(232, 168, 124);
        int furDark = Color.rgb(190, 120, 86), line = Color.rgb(150, 92, 66), belly = Color.rgb(250, 222, 196);

        p.setStyle(Paint.Style.FILL);                               // shadow stays on the ground
        p.setColor(Color.argb(60, 0, 0, 0));
        float sh = 1 + hop / 60;
        rect.set(x - 34 * k * sh, y + 40 * k, x + 34 * k * sh, y + 48 * k);
        c.drawOval(rect, p);

        c.save();
        c.translate(x, y + hop);
        c.rotate(lean);
        c.scale(1 - stretch * 0.5f + breathe, 1 + stretch + breathe);

        // tail (behind the body), wags faster when moving
        float wag = (float) Math.sin(now * (5 + 9 * move)) * (0.5f + 0.3f * move);
        float tside = (float) -facing;
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeWidth(9 * k);
        p.setColor(furDark);
        path.reset();
        path.moveTo(tside * 14 * k, 30 * k);
        path.quadTo(tside * 38 * k, 26 * k, tside * (34 + 8 * wag) * k, (6 - 14 * Math.abs(wag)) * k);
        c.drawPath(path, p);
        p.setStrokeWidth(6 * k);
        p.setColor(fur);
        c.drawPath(path, p);

        // feet (walk cycle)
        p.setStyle(Paint.Style.FILL);
        for (int side = -1; side <= 1; side += 2) {
            float lift = (float) Math.max(0, Math.sin(walkPhase + (side > 0 ? 0 : Math.PI))) * 6 * move;
            p.setColor(furDark);
            rect.set((side * 11 - 7) * k, (38 - lift) * k, (side * 11 + 7) * k, (45 - lift) * k);
            c.drawOval(rect, p);
        }
        // body
        p.setColor(fur);
        rect.set(-19 * k, 12 * k, 19 * k, 42 * k);
        c.drawOval(rect, p);
        p.setColor(belly);
        rect.set(-10 * k, 20 * k, 10 * k, 40 * k);
        c.drawOval(rect, p);

        // head
        float ear = (float) (Math.sin(now * 1.7) > 0.97 ? 3 : 0);
        for (int side = -1; side <= 1; side += 2) {
            path.reset();
            path.moveTo(side * 17 * k, -6 * k);
            path.lineTo(side * (18 + (side < 0 ? ear : 0)) * k, -30 * k);
            path.lineTo(side * 2 * k, -16 * k);
            path.close();
            p.setStyle(Paint.Style.FILL);
            p.setColor(fur);
            c.drawPath(path, p);
            p.setColor(Color.rgb(245, 170, 170));
            path.reset();
            path.moveTo(side * 14 * k, -10 * k);
            path.lineTo(side * 15 * k, -23 * k);
            path.lineTo(side * 6 * k, -16 * k);
            path.close();
            c.drawPath(path, p);
        }
        rect.set(-23 * k, -18 * k, 23 * k, 18 * k);
        p.setColor(fur);
        c.drawOval(rect, p);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(3.5f);
        p.setColor(line);
        c.drawOval(rect, p);
        p.setStyle(Paint.Style.FILL);
        p.setColor(Color.argb(110, 255, 120, 130));                 // cheeks
        c.drawCircle(-13 * k, 6 * k, 4.5f * k, p);
        c.drawCircle(13 * k, 6 * k, 4.5f * k, p);

        // eyes: look where Milo goes; blink; happy ^ ^; hurt x x
        float lx = (float) Math.max(-1, Math.min(1, svx / 700)) * 2.2f * k;
        float ly = (float) Math.max(-1, Math.min(1, svy / 700)) * 1.8f * k;
        int ink = Color.rgb(33, 40, 58);
        boolean blink = now < blinkUntil;
        for (int side = -1; side <= 1; side += 2) {
            float ex = side * 8.5f * k, ey = -3 * k;
            if (hurt) {
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(3.2f);
                p.setColor(ink);
                float e = 3.2f * k;
                c.drawLine(ex - e, ey - e, ex + e, ey + e, p);
                c.drawLine(ex - e, ey + e, ex + e, ey - e, p);
            } else if (happy || blink) {
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(3.5f);
                p.setColor(ink);
                rect.set(ex - 4 * k, ey - (happy ? 3 : 1) * k, ex + 4 * k, ey + (happy ? 4 : 2) * k);
                c.drawArc(rect, happy ? 200 : 0, happy ? 140 : 180, false, p);
            } else {
                p.setStyle(Paint.Style.FILL);
                p.setColor(Color.WHITE);
                rect.set(ex - 5 * k, ey - 5.5f * k, ex + 5 * k, ey + 5.5f * k);
                c.drawOval(rect, p);
                p.setColor(ink);
                c.drawCircle(ex + lx, ey + ly, 3.2f * k, p);
                p.setColor(Color.WHITE);
                c.drawCircle(ex + lx - 1.1f * k, ey + ly - 1.3f * k, 1.1f * k, p);
            }
        }
        // nose + mouth
        p.setStyle(Paint.Style.FILL);
        p.setColor(Color.rgb(200, 95, 100));
        path.reset();
        path.moveTo(-3 * k, 4 * k);
        path.lineTo(3 * k, 4 * k);
        path.lineTo(0, 7.5f * k);
        path.close();
        c.drawPath(path, p);
        if (happy || hurt) {
            p.setColor(Color.rgb(120, 40, 50));
            rect.set(-4 * k, 8 * k, 4 * k, (hurt ? 13 : 14) * k);
            c.drawOval(rect, p);
        } else {
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(2.5f);
            p.setColor(line);
            rect.set(-5 * k, 5 * k, 0, 10 * k);
            c.drawArc(rect, 0, 160, false, p);
            rect.set(0, 5 * k, 5 * k, 10 * k);
            c.drawArc(rect, 20, 160, false, p);
        }
        p.setStrokeWidth(2);                                        // whiskers
        p.setColor(Color.rgb(120, 85, 66));
        for (int side = -1; side <= 1; side += 2) {
            float wv = (float) Math.sin(now * 3 + side) * k;
            c.drawLine(side * 9 * k, 6 * k, side * 27 * k, 3 * k + wv, p);
            c.drawLine(side * 9 * k, 8 * k, side * 27 * k, 10 * k + wv, p);
        }
        c.restore();
        if (hurt) {                                                 // dizzy stars
            for (int i = 0; i < 3; i++) {
                double a = now * 6 + i * 2.09;
                float sx = x + (float) Math.cos(a) * 46, sy = y - 62 + hop + (float) Math.sin(a) * 12;
                starPath(sx, sy, 11, 5, a);
                p.setStyle(Paint.Style.FILL);
                p.setColor(Gfx.YELLOW);
                c.drawPath(path, p);
            }
        }
    }

    private static double easeOutBack(double t) {
        double c1 = 1.70158, c3 = c1 + 1;
        return 1 + c3 * Math.pow(t - 1, 3) + c1 * Math.pow(t - 1, 2);
    }

    private static int withAlpha(int color, int a) {
        return Color.argb(Math.max(0, Math.min(255, a)), Color.red(color), Color.green(color), Color.blue(color));
    }
}
