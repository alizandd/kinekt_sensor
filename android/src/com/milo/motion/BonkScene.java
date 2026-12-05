package com.milo.motion;

import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.view.KeyEvent;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/**
 * Milo Bonk: moles pop out of nine holes in a garden. Point Milo X at a hole (air mouse moves the
 * hammer) and flick it DOWN like a little hammer to bonk the mole. Helmet moles need two bonks,
 * golden moles are rare and worth a lot, and the bunny must NOT be bonked. 60-second rounds,
 * streak bonus every 5 hits in a row. Remote: arrows move the hammer, OK bonks.
 * The flick is a fast downward rotation of the hand (gyro), so nothing has to be hit physically.
 * All art is drawn in code and all sounds are synthesized (SoundFx, MusicSynth).
 */
public final class BonkScene implements Scene {
    private static final int READY = 0, PLAY = 1, OVER = 2;
    private static final double ROUND = 60;
    private static final int NORMAL = 0, HELMET = 1, GOLD = 2, BUNNY = 3, START = 4;
    // 3 x 3 holes in perspective: back row smaller and higher
    private static final float[] HX = {650, 960, 1270, 565, 960, 1355, 470, 960, 1450};
    private static final float[] HY = {520, 520, 520, 705, 705, 705, 915, 915, 915};
    private static final float[] HS = {0.78f, 0.78f, 0.78f, 0.89f, 0.89f, 0.89f, 1f, 1f, 1f};

    private static final class Mole { int hole, kind, hits; double t0, hold, hitT = -1; boolean helmetOff; }

    private final SharedPreferences prefs;
    private final AirMouse air;
    private final SoundFx sfx = SoundFx.shared();
    private final MusicSynth music = new MusicSynth();
    private final GameFx fx = new GameFx();
    private final Random rng = new Random();
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bmpPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Path path = new Path();
    private final RectF rect = new RectF();
    private static final RectF FULL = new RectF(0, 0, Gfx.W, Gfx.H);
    private Bitmap bgBmp;

    private final List<Mole> moles = new ArrayList<>();
    private int state = READY, score = 0, best, streak = 0, hitsTotal = 0;
    private double stateT = 0, lastUpdate = -10, elapsed = 0, nextSpawn = 0, scoreBumpT = -10, lastTick = -1;
    private boolean newBest = false;
    // hammer
    private float bx = Gfx.W / 2, by = 640, keyVx = 0, keyVy = 0;
    private double swingT = -10, lastBonk = -10, lastSampleT = -10;
    private final FlickAim flick = new FlickAim();
    // music
    private double musicClock = 0;
    private int musicStep = 0;
    private static final double EIGHTH = 60.0 / 128 / 2;
    private static final int[] ROOTS = {36, 45, 41, 43};                          // C  Am  F  G
    private static final int[][] TUNE = {{72, 76, 79, 76}, {72, 76, 81, 76}, {72, 77, 81, 77}, {74, 79, 83, 79}};

    public BonkScene(SharedPreferences prefs, AirMouse air) {
        this.prefs = prefs;
        this.air = air;
        best = prefs.getInt("bonkBest", 0);
    }

    // ---------------- game flow ----------------
    private void toReady(double now) {
        state = READY;
        stateT = now;
        moles.clear();
        fx.clear();
    }

    private void startGame(double now) {
        state = PLAY;
        stateT = now;
        score = 0;
        streak = 0;
        hitsTotal = 0;
        elapsed = 0;
        newBest = false;
        lastTick = -1;
        nextSpawn = now + 0.7;
        sfx.play(SoundFx.START);
    }

    private void endGame(double now) {
        state = OVER;
        stateT = now;
        for (Mole m : moles) if (m.hitT < 0) m.hold = Math.min(m.hold, now - m.t0 - 0.16);   // everyone ducks
        if (score > best) {
            best = score;
            newBest = true;
            prefs.edit().putInt("bonkBest", best).apply();
            sfx.play(SoundFx.CHEER);
        } else {
            sfx.play(SoundFx.BELL);
        }
    }

    private boolean canStart(double now) { return state == READY || (state == OVER && now - stateT > 1.4); }

    private Mole moleAt(int hole) {
        for (Mole m : moles) if (m.hole == hole) return m;
        return null;
    }

    private void spawn(double now) {
        double level = Math.min(1, elapsed / 50);
        int up = 0;
        for (Mole m : moles) if (m.hitT < 0) up++;
        int maxUp = 1 + (int) (level * 2.5);
        if (up < maxUp) {
            int[] free = new int[9];
            int n = 0;
            for (int h = 0; h < 9; h++) if (moleAt(h) == null) free[n++] = h;
            if (n > 0) {
                Mole m = new Mole();
                m.hole = free[rng.nextInt(n)];
                double r = rng.nextDouble();
                m.kind = r < 0.06 ? GOLD : (r < 0.16 && elapsed > 5) ? BUNNY : (r < 0.36 && elapsed > 8) ? HELMET : NORMAL;
                m.t0 = now;
                m.hold = (1.45 - 0.65 * level) * (0.85 + 0.3 * rng.nextDouble());
                if (m.kind == GOLD) m.hold *= 0.6;
                if (m.kind == BUNNY) m.hold *= 1.3;
                if (m.kind == HELMET) m.hold *= 1.25;
                moles.add(m);
            }
        }
        nextSpawn = now + (0.95 - 0.5 * level) * (0.7 + 0.6 * rng.nextDouble());
    }

    /** 0 = in the hole .. 1 = fully up. */
    private static double rise(Mole m, double now) {
        final double up = 0.16;
        if (m.hitT >= 0) {
            double t = now - m.hitT;
            return t < 0.4 ? 1 : Math.max(0, 1 - (t - 0.4) / 0.18);
        }
        double t = now - m.t0;
        if (t < up) return t / up;
        if (t < up + m.hold) return 1;
        return Math.max(0, 1 - (t - up - m.hold) / up);
    }

    // ---------------- input ----------------
    @Override public void onSample(Packet pk, double t, AccelTools.LinearAccel la) { lastSampleT = t; }

    @Override public void onOk(double now) {
        if (canStart(now)) { startGame(now); return; }
        if (state == PLAY) bonk(now);
    }

    @Override public boolean onKey(int code, boolean down) {
        float v = down ? 1400 : 0;
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_LEFT: keyVx = -v; return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT: keyVx = v; return true;
            case KeyEvent.KEYCODE_DPAD_UP: keyVy = -v; return true;
            case KeyEvent.KEYCODE_DPAD_DOWN: keyVy = v; return true;
            default: return false;
        }
    }

    /** The hole the hammer is over (aimed at the mole's face), or -1. */
    private int targetHole(float x, float y) {
        int bestH = -1;
        double bestD = 1;
        for (int h = 0; h < 9; h++) {
            double d = holeDist(h, x, y);
            if (d < bestD) { bestD = d; bestH = h; }
        }
        return bestH;
    }

    /** Distance from (x, y) to hole h's mole face, in units of the hole's reach (1 = edge). */
    private static double holeDist(int h, float x, float y) {
        float s = HS[h];
        return Math.hypot((x - HX[h]) / (165 * s), (y - (HY[h] - 70 * s)) / (150 * s));
    }

    /** Aim help: the closest up mole (never the bunny) within reach 1.7 of the hammer, or -1. */
    private int assistHole(float x, float y, double now) {
        int bestH = -1;
        double bestD = 1.7;
        for (Mole m : moles) {
            if (m.kind == BUNNY || m.hitT >= 0 || rise(m, now) <= 0.4) continue;
            double d = holeDist(m.hole, x, y);
            if (d < bestD) { bestD = d; bestH = m.hole; }
        }
        return bestH;
    }

    private void bonk(double now) {
        if (now - lastBonk < 0.22) return;
        lastBonk = now;
        swingT = now;
        int h = targetHole(bx, by);
        Mole m = h >= 0 ? moleAt(h) : null;
        boolean hittable = m != null && m.hitT < 0 && rise(m, now) > 0.4;
        if (!hittable) {                                              // a near miss still counts (pointing is hard)
            int a = assistHole(bx, by, now);
            if (a >= 0) { h = a; m = moleAt(a); hittable = true; }
        }
        if (!hittable) {                                              // whiff: a puff of dust
            float gx = h >= 0 ? HX[h] : bx, gy = h >= 0 ? HY[h] : by;
            fx.burst(gx, gy, 10, 60, 220, 0.5, 12, new int[]{Color.argb(200, 170, 130, 90), Color.argb(170, 140, 105, 70)}, false, -60, 40);
            sfx.play(SoundFx.LAND, 0.6f);
            if (state == PLAY) streak = 0;
            return;
        }
        float s = HS[h], mx = HX[h], my = HY[h] - 90 * s;
        if (m.kind == START) {
            m.hitT = now;
            sfx.play(SoundFx.HIT);
            fx.burst(mx, my, 20, 160, 480, 0.7, 9, new int[]{Gfx.YELLOW, Color.WHITE}, true, 600, 160);
            startGame(now);
            return;
        }
        if (state != PLAY) return;
        if (m.kind == HELMET && !m.helmetOff) {                       // first bonk knocks the helmet off
            m.helmetOff = true;
            m.hold += 0.45;
            sfx.play(SoundFx.BELL, 0.8f);
            fx.burst(mx, my - 50 * s, 14, 200, 520, 0.6, 10, new int[]{Color.rgb(255, 205, 40), Color.rgb(255, 240, 160)}, true, 900, 300);
            fx.popup(mx, my - 140 * s, now, "CLANG! 1 more", Color.rgb(255, 210, 60), 44);
            return;
        }
        m.hitT = now;
        if (m.kind == BUNNY) {                                        // oops: the bunny
            score = Math.max(0, score - 20);
            streak = 0;
            scoreBumpT = now;
            sfx.play(SoundFx.SAD);
            fx.shake(now, 0.3, 14);
            fx.popup(mx, my - 130 * s, now, "Not the bunny!  -20", Gfx.RED, 46);
            fx.burst(mx, my, 12, 100, 300, 0.7, 10, new int[]{Color.rgb(255, 170, 200), Color.WHITE}, false, 300, 80);
            return;
        }
        int pts = m.kind == GOLD ? 50 : m.kind == HELMET ? 20 : 10;
        score += pts;
        streak++;
        hitsTotal++;
        scoreBumpT = now;
        sfx.play(SoundFx.HIT);
        if (m.kind == GOLD) sfx.play(SoundFx.DING);
        int[] cols = m.kind == GOLD ? new int[]{Color.rgb(255, 215, 60), Color.WHITE, Color.rgb(255, 245, 170)}
                : new int[]{Gfx.YELLOW, Color.WHITE, Color.rgb(255, 160, 80)};
        fx.burst(mx, my, m.kind == GOLD ? 34 : 18, 160, 520, 0.7, 9, cols, true, 700, 180);
        fx.ring(mx, my, now, m.kind == GOLD ? Color.rgb(255, 215, 60) : Color.WHITE, 170 * s, 0.35);
        fx.popup(mx, my - 130 * s, now, "+" + pts, m.kind == GOLD ? Color.rgb(255, 215, 60) : Gfx.YELLOW, m.kind == GOLD ? 64 : 52);
        if (streak > 0 && streak % 5 == 0) {
            score += 20;
            sfx.play(SoundFx.COMBO);
            fx.popup(Gfx.W / 2, 300, now, "STREAK x" + streak + "  +20", Gfx.GREEN, 58);
        }
    }

    // ---------------- simulation ----------------
    @Override public void update(double now, double dt) {
        if (now - lastUpdate > 0.5) {                                 // (re)opened from the game list
            bx = Gfx.W / 2;
            by = 640;
            keyVx = keyVy = 0;
            flick.reset();
            toReady(now);
        }
        lastUpdate = now;
        dt = Math.min(dt, 0.05);
        playMusic(dt);
        fx.update(now, dt);

        // hammer: air mouse + remote arrows; frozen for a moment after a bonk so the flick and the
        // hand coming back up don't drag it away from the hole
        double[] v = air.compute(now);
        double ry = air.isSetUp() ? air.rateY : Math.sqrt(sq(air.lastW[0]) + sq(air.lastW[1]) + sq(air.lastW[2]));
        boolean live = now - lastSampleT < 0.3;
        float ox = bx, oy = by;
        // the hammer follows the hand; a flick DOWN bonks where it was when the hand was last calm (FlickAim)
        boolean frozen = flick.beforeMove(now, ry, air.rateX, live, bx, by);
        if (!frozen) {
            bx = clamp(bx + (float) ((v[0] + keyVx) * dt), 200, Gfx.W - 200);
            by = clamp(by + (float) ((v[1] + keyVy) * dt), 330, Gfx.H - 90);
        }
        if (flick.afterMove(now, ry, live, ox, oy)) {
            bx = flick.aimX;
            by = flick.aimY;
            if (state == PLAY || canStart(now)) bonk(now);
        }

        // the START mole waits in the middle hole between rounds
        if (canStart(now) && moleAt(4) == null) {
            Mole m = new Mole();
            m.hole = 4;
            m.kind = START;
            m.t0 = now;
            m.hold = 1e9;
            moles.add(m);
        }

        if (state == PLAY) {
            elapsed += dt;
            if (now >= nextSpawn) spawn(now);
            double left = ROUND - elapsed;
            if (left < 5.5 && Math.ceil(left) != lastTick && left > 0) {   // tick-tock for the last seconds
                lastTick = Math.ceil(left);
                sfx.play(SoundFx.WARN, 0.6f);
            }
            if (left <= 0) endGame(now);
        }
        for (Iterator<Mole> it = moles.iterator(); it.hasNext(); ) {
            Mole m = it.next();
            if (m.kind == START && !canStart(now) && m.hitT < 0) m.hitT = now;   // round started by OK
            if (now - m.t0 > 0.2 && rise(m, now) <= 0) {
                if (state == PLAY && m.hitT < 0 && m.kind != BUNNY && m.kind != START) streak = 0;   // got away
                it.remove();
            }
        }
    }

    private void playMusic(double dt) {
        music.ping();
        if (state != PLAY) { musicClock = 0; return; }
        musicClock += dt;
        while (musicClock >= EIGHTH) {
            musicClock -= EIGHTH;
            int bar = (musicStep / 8) % 4, pos = musicStep % 8;
            musicStep++;
            music.note(MusicSynth.BASS, ROOTS[bar] + (pos % 4 == 2 ? 7 : 0), 0.18, 0.4);
            if (pos % 2 == 0) music.note(MusicSynth.LEAD, TUNE[bar][pos / 2], 0.14, 0.11);
            if (pos == 0 || pos == 4) music.note(MusicSynth.KICK, 0, 0.2, 0.36);
            if (pos == 2 || pos == 6) music.note(MusicSynth.SNARE, 0, 0.1, 0.2);
            music.note(MusicSynth.HAT, 0, 0.04, (pos & 1) == 1 ? 0.13 : 0.06);
        }
    }

    // ---------------- drawing ----------------
    private void buildArt() {
        bgBmp = Bitmap.createBitmap(960, 540, Bitmap.Config.ARGB_8888);
        Canvas b = new Canvas(bgBmp);
        b.scale(0.5f, 0.5f);
        p.setStyle(Paint.Style.FILL);
        p.setColor(Color.BLACK);
        p.setShader(new LinearGradient(0, 0, 0, 420, Color.rgb(90, 170, 240), Color.rgb(200, 232, 250), Shader.TileMode.CLAMP));
        b.drawRect(0, 0, Gfx.W, 430, p);
        p.setShader(new RadialGradient(1580, 200, 200, Color.argb(150, 255, 245, 200), Color.argb(0, 255, 245, 200), Shader.TileMode.CLAMP));
        b.drawCircle(1580, 200, 200, p);
        p.setShader(null);
        p.setColor(Color.rgb(255, 238, 160));
        b.drawCircle(1580, 200, 66, p);
        p.setColor(Color.argb(230, 255, 255, 255));                    // clouds
        float[][] cl = {{300, 170}, {820, 120}, {1250, 230}};
        for (float[] q : cl) {
            b.drawCircle(q[0], q[1], 44, p);
            b.drawCircle(q[0] + 48, q[1] - 18, 56, p);
            b.drawCircle(q[0] + 104, q[1], 42, p);
            rect.set(q[0] - 36, q[1], q[0] + 140, q[1] + 38);
            b.drawRoundRect(rect, 19, 19, p);
        }
        path.reset();                                                 // far hills
        path.moveTo(0, 430);
        for (int x = 0; x <= 1920; x += 40) path.lineTo(x, (float) (360 + 30 * Math.sin(x * 0.004) + 18 * Math.sin(x * 0.011 + 1)));
        path.lineTo(1920, 430);
        path.close();
        p.setColor(Color.rgb(120, 185, 120));
        b.drawPath(path, p);
        // lawn with mowing stripes that get wider toward the viewer
        p.setColor(Color.BLACK);
        p.setShader(new LinearGradient(0, 400, 0, Gfx.H, Color.rgb(130, 200, 95), Color.rgb(70, 150, 60), Shader.TileMode.CLAMP));
        b.drawRect(0, 400, Gfx.W, Gfx.H, p);
        p.setShader(null);
        float y = 410;
        for (int i = 0; y < Gfx.H; i++) {
            float hgt = 24 + i * 14;
            if (i % 2 == 1) {
                p.setColor(Color.argb(22, 255, 255, 255));
                b.drawRect(0, y, Gfx.W, y + hgt, p);
            }
            y += hgt;
        }
        // wooden fence at the back of the garden
        p.setColor(Color.rgb(190, 140, 90));
        b.drawRect(0, 392, Gfx.W, 402, p);
        b.drawRect(0, 418, Gfx.W, 428, p);
        for (int x = 20; x < Gfx.W; x += 70) {
            p.setColor(Color.rgb(205, 155, 100));
            path.reset();
            path.moveTo(x, 440);
            path.lineTo(x, 380);
            path.lineTo(x + 13, 368);
            path.lineTo(x + 26, 380);
            path.lineTo(x + 26, 440);
            path.close();
            b.drawPath(path, p);
            p.setColor(Color.argb(60, 90, 50, 20));
            b.drawRect(x + 20, 380, x + 26, 440, p);
        }
        // flowers in the grass
        Random r = new Random(7);
        int[] fc = {Color.rgb(255, 120, 150), Color.rgb(255, 230, 90), Color.WHITE, Color.rgb(170, 140, 255)};
        for (int i = 0; i < 60; i++) {
            float fy = 450 + r.nextFloat() * 600, fx2 = r.nextFloat() * Gfx.W, k = 0.5f + (fy - 450) / 600;
            p.setColor(fc[i % fc.length]);
            for (int a = 0; a < 5; a++) {
                double ang = a * Math.PI * 2 / 5;
                b.drawCircle(fx2 + (float) Math.cos(ang) * 6 * k, fy + (float) Math.sin(ang) * 6 * k, 5 * k, p);
            }
            p.setColor(Color.rgb(255, 200, 60));
            b.drawCircle(fx2, fy, 4 * k, p);
        }
    }

    @Override public void drawBackground(Canvas c, double now, Gfx g) {
        if (bgBmp == null) buildArt();
        c.drawBitmap(bgBmp, null, FULL, bmpPaint);
    }

    @Override public void draw(Canvas c, double now, Gfx g) {
        int aim = targetHole(bx, by);
        Mole am = aim >= 0 ? moleAt(aim) : null;
        if (am == null || am.hitT >= 0 || rise(am, now) <= 0.4) {     // show where the aim help will land
            int a = assistHole(bx, by, now);
            if (a >= 0) aim = a;
        }
        c.save();
        fx.applyShake(c, now);
        for (int h = 0; h < 9; h++) drawHole(c, now, h, h == aim);
        fx.draw(c, now);
        drawHammer(c, now);
        fx.drawPopups(c, now, g);
        c.restore();

        // HUD
        g.text(c, "MILO BONK", 42, 162, 46, Color.argb(120, 0, 0, 0), Paint.Align.LEFT, true);
        g.text(c, "MILO BONK", 40, 160, 46, Gfx.WHITE, Paint.Align.LEFT, true);
        float bump = (float) Math.max(0, 1 - (now - scoreBumpT) / 0.3);
        fx.topBar(c, g, now, -1, 0, String.valueOf(score), "best " + best, bump);
        if (state == PLAY) {                                          // time left
            double left = Math.max(0, ROUND - elapsed);
            boolean hurry = left < 10;
            float pulse = hurry ? (float) (1 + 0.1 * Math.sin(now * 12)) : 1;
            g.panel(c, 40, 190, 250, 270, Color.argb(150, 10, 14, 40), 30);
            g.panel(c, 52, 252, 52 + 186 * (float) (left / ROUND), 262, hurry ? Gfx.RED : Gfx.GREEN, 5);
            g.text(c, String.format(Locale.US, "%d s", (int) Math.ceil(left)), 145, 243, 44 * pulse, hurry ? Gfx.RED : Gfx.WHITE, Paint.Align.CENTER, true);
            if (streak >= 2)
                g.text(c, "streak " + streak, 145, 310, 30, Gfx.YELLOW, Paint.Align.CENTER, true);
        }
        if (state == READY) {
            g.panel(c, 300, 140, Gfx.W - 300, 330, Color.argb(205, 20, 40, 70), 32);
            g.text(c, "Point at a hole, flick Milo X DOWN to bonk!", Gfx.W / 2, 210, 54, Gfx.YELLOW, Paint.Align.CENTER, true);
            g.textFa(c, "به سوراخ نشانه بگیر و Milo X را مثل چکش پایین بزن", Gfx.W / 2, 265, 38, Gfx.WHITE);
            g.text(c, "Helmet = 2 bonks  •  gold = +50  •  never bonk the bunny  •  bonk START to play", Gfx.W / 2, 310, 24, Gfx.MUTED, Paint.Align.CENTER, false);
        } else if (state == OVER) {
            g.panel(c, Gfx.W / 2 - 400, 130, Gfx.W / 2 + 400, 340, Color.argb(225, 20, 34, 60), 32);
            g.text(c, newBest ? "NEW BEST!" : "TIME'S UP!", Gfx.W / 2, 205, 70, newBest ? Gfx.GREEN : Gfx.YELLOW, Paint.Align.CENTER, true);
            g.text(c, String.format(Locale.US, "%d points  •  %d moles", score, hitsTotal), Gfx.W / 2, 265, 44, Gfx.WHITE, Paint.Align.CENTER, true);
            if (now - stateT > 1.4) g.textFa(c, "برای بازی دوباره، START را بزن", Gfx.W / 2, 318, 34, Gfx.WHITE);
        }
        g.text(c, "Point = aim   Flick DOWN = bonk   Arrows + OK = remote   BACK = game list", Gfx.W / 2, Gfx.H - 24, 26,
                Color.rgb(230, 245, 225), Paint.Align.CENTER, false);
    }

    private void drawHole(Canvas c, double now, int h, boolean aimed) {
        float x = HX[h], y = HY[h], s = HS[h];
        float hw = 118 * s, hh = 40 * s;
        p.setStyle(Paint.Style.FILL);
        p.setColor(Color.argb(60, 0, 0, 0));                          // soft shadow ring
        rect.set(x - hw - 14 * s, y - hh - 4 * s, x + hw + 14 * s, y + hh + 16 * s);
        c.drawOval(rect, p);
        p.setColor(Color.rgb(70, 44, 28));                            // the hole
        rect.set(x - hw, y - hh, x + hw, y + hh);
        c.drawOval(rect, p);
        p.setColor(Color.rgb(38, 24, 16));
        rect.set(x - hw * 0.86f, y - hh * 0.8f, x + hw * 0.86f, y + hh * 0.7f);
        c.drawOval(rect, p);
        if (aimed) {                                                  // where the hammer will land
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(6 * s);
            p.setColor(Color.argb((int) (170 + 60 * Math.sin(now * 8)), 255, 230, 120));
            rect.set(x - hw - 8 * s, y - hh - 6 * s, x + hw + 8 * s, y + hh + 6 * s);
            c.drawOval(rect, p);
            p.setStyle(Paint.Style.FILL);
        }

        Mole m = moleAt(h);
        if (m != null) {
            double r = rise(m, now);
            if (r > 0) {
                c.save();
                path.reset();                                         // visible above the hole's middle and inside it
                path.addRect(0, 0, Gfx.W, y, Path.Direction.CW);
                rect.set(x - hw * 0.95f, y - hh, x + hw * 0.95f, y + hh * 0.85f);
                path.addOval(rect, Path.Direction.CW);
                c.clipPath(path);
                drawMole(c, now, m, x, y, s, (float) r);
                c.restore();
            }
        }
        // front lip of dirt over the mole's bottom
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeWidth(20 * s);
        p.setColor(Color.rgb(150, 104, 66));
        rect.set(x - hw, y - hh, x + hw, y + hh);
        c.drawArc(rect, 8, 164, false, p);
        p.setStrokeWidth(7 * s);
        p.setColor(Color.rgb(185, 138, 92));
        rect.set(x - hw + 4 * s, y - hh - 4 * s, x + hw - 4 * s, y + hh - 6 * s);
        c.drawArc(rect, 30, 120, false, p);
        p.setStrokeCap(Paint.Cap.BUTT);
        p.setStyle(Paint.Style.FILL);
    }

    private void drawMole(Canvas c, double now, Mole m, float x, float y, float s, float r) {
        boolean hit = m.hitT >= 0, bunny = m.kind == BUNNY, gold = m.kind == GOLD;
        float top = y + 34 * s - 180 * s * r;
        double ht = now - m.hitT;
        if (hit && ht < 0.15) top += (float) (Math.sin(ht / 0.15 * Math.PI) * 26 * s);   // squash from the bonk
        int fur = gold ? Color.rgb(245, 195, 50) : bunny ? Color.rgb(245, 245, 250) : Color.rgb(150, 100, 70);
        int furDark = gold ? Color.rgb(215, 160, 30) : bunny ? Color.rgb(215, 215, 228) : Color.rgb(115, 74, 50);
        int belly = gold ? Color.rgb(255, 230, 140) : bunny ? Color.WHITE : Color.rgb(215, 175, 140);
        p.setStyle(Paint.Style.FILL);
        if (bunny) {                                                  // long ears
            for (int e = -1; e <= 1; e += 2) {
                p.setColor(fur);
                rect.set(x + e * 32 * s - 20 * s, top - 105 * s, x + e * 32 * s + 20 * s, top + 30 * s);
                c.drawOval(rect, p);
                p.setColor(Color.rgb(255, 175, 200));
                rect.set(x + e * 32 * s - 10 * s, top - 90 * s, x + e * 32 * s + 10 * s, top + 16 * s);
                c.drawOval(rect, p);
            }
        }
        p.setColor(furDark);                                          // body
        rect.set(x - 72 * s, top + 4 * s, x + 72 * s, top + 280 * s);
        c.drawRoundRect(rect, 72 * s, 72 * s, p);
        p.setColor(fur);
        rect.set(x - 68 * s, top, x + 68 * s, top + 276 * s);
        c.drawRoundRect(rect, 68 * s, 68 * s, p);
        p.setColor(belly);
        rect.set(x - 44 * s, top + 108 * s, x + 44 * s, top + 240 * s);
        c.drawOval(rect, p);
        if (gold && !hit) {                                           // sparkles
            for (int k = 0; k < 3; k++) {
                double a = now * 3 + k * 2.1;
                float sx = x + (float) Math.cos(a) * 90 * s, sy = top + 60 * s + (float) Math.sin(a * 1.3) * 50 * s;
                p.setColor(Color.argb(220, 255, 255, 220));
                c.drawCircle(sx, sy, 6 * s, p);
            }
        }
        // face
        float ey = top + 58 * s;
        if (hit && !bunny) {                                          // dizzy X eyes
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(6 * s);
            p.setColor(Color.rgb(40, 30, 30));
            for (int e = -1; e <= 1; e += 2) {
                float ex = x + e * 26 * s;
                c.drawLine(ex - 11 * s, ey - 11 * s, ex + 11 * s, ey + 11 * s, p);
                c.drawLine(ex - 11 * s, ey + 11 * s, ex + 11 * s, ey - 11 * s, p);
            }
            p.setStyle(Paint.Style.FILL);
        } else {
            boolean blink = ((int) (now * 1.3 + m.hole)) % 4 == 0 && (now * 1.3 + m.hole) % 1 < 0.12;
            for (int e = -1; e <= 1; e += 2) {
                float ex = x + e * 26 * s;
                if (blink) {
                    p.setColor(Color.rgb(40, 30, 30));
                    c.drawRect(ex - 13 * s, ey - 2 * s, ex + 13 * s, ey + 2 * s, p);
                    continue;
                }
                p.setColor(Color.WHITE);
                c.drawCircle(ex, ey, 17 * s, p);
                p.setColor(Color.rgb(30, 25, 30));
                float look = (bx - x) / Gfx.W * 10 * s;               // eyes follow the hammer
                c.drawCircle(ex + look, ey + 2 * s, 8.5f * s, p);
                p.setColor(Color.WHITE);
                c.drawCircle(ex + look - 3 * s, ey - 2 * s, 3 * s, p);
            }
        }
        p.setColor(Color.argb(110, 255, 120, 140));                   // cheeks
        c.drawCircle(x - 48 * s, top + 92 * s, 11 * s, p);
        c.drawCircle(x + 48 * s, top + 92 * s, 11 * s, p);
        p.setColor(bunny ? Color.rgb(255, 140, 170) : Color.rgb(240, 120, 140));   // nose
        rect.set(x - 17 * s, top + 80 * s, x + 17 * s, top + 100 * s);
        c.drawOval(rect, p);
        p.setColor(Color.WHITE);                                      // teeth
        if (bunny) {
            rect.set(x - 9 * s, top + 104 * s, x + 9 * s, top + 122 * s);
            c.drawRoundRect(rect, 3 * s, 3 * s, p);
        } else {
            rect.set(x - 12 * s, top + 104 * s, x - 1 * s, top + 118 * s);
            c.drawRoundRect(rect, 3 * s, 3 * s, p);
            rect.set(x + 1 * s, top + 104 * s, x + 12 * s, top + 118 * s);
            c.drawRoundRect(rect, 3 * s, 3 * s, p);
        }
        p.setStyle(Paint.Style.STROKE);                               // whiskers
        p.setStrokeWidth(2.5f * s);
        p.setColor(Color.argb(160, 60, 40, 30));
        for (int e = -1; e <= 1; e += 2) {
            c.drawLine(x + e * 24 * s, top + 92 * s, x + e * 70 * s, top + 84 * s, p);
            c.drawLine(x + e * 24 * s, top + 98 * s, x + e * 70 * s, top + 102 * s, p);
        }
        p.setStyle(Paint.Style.FILL);
        if (m.kind == HELMET && !m.helmetOff) {                       // yellow hard hat
            p.setColor(Color.rgb(255, 200, 30));
            rect.set(x - 70 * s, top - 34 * s, x + 70 * s, top + 70 * s);
            c.drawArc(rect, 180, 180, true, p);
            rect.set(x - 86 * s, top + 12 * s, x + 86 * s, top + 28 * s);
            c.drawRoundRect(rect, 8 * s, 8 * s, p);
            p.setColor(Color.rgb(230, 165, 10));
            rect.set(x - 10 * s, top - 34 * s, x + 10 * s, top + 14 * s);
            c.drawRect(rect, p);
            p.setColor(Color.argb(120, 255, 255, 255));
            c.drawCircle(x - 34 * s, top - 6 * s, 8 * s, p);
        }
        if (m.kind == START && !hit) {                                // holding up a START sign
            p.setColor(Color.rgb(150, 105, 60));
            c.drawRect(x + 78 * s, top - 130 * s, x + 90 * s, top + 120 * s, p);
            float wob = (float) Math.sin(now * 3) * 4;
            rect.set(x - 20 * s, top - 200 * s + wob, x + 190 * s, top - 110 * s + wob);
            p.setColor(Color.rgb(250, 240, 210));
            c.drawRoundRect(rect, 14 * s, 14 * s, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(5 * s);
            p.setColor(Color.rgb(200, 70, 60));
            c.drawRoundRect(rect, 14 * s, 14 * s, p);
            p.setStyle(Paint.Style.FILL);
            p.setColor(Color.rgb(200, 70, 60));
            p.setTextAlign(Paint.Align.CENTER);
            p.setTextSize(52 * s);
            p.setFakeBoldText(true);
            c.drawText("START", x + 85 * s, top - 136 * s + wob, p);
            p.setFakeBoldText(false);
        }
        if (hit && !bunny && ht < 0.6) {                              // dizzy stars
            for (int k = 0; k < 3; k++) {
                double a = now * 7 + k * 2.09;
                float sx = x + (float) Math.cos(a) * 60 * s, sy = top - 10 * s + (float) Math.sin(a) * 14 * s;
                star(c, sx, sy, 12 * s, Gfx.YELLOW);
            }
        }
    }

    private void star(Canvas c, float x, float y, float r, int color) {
        path.reset();
        for (int k = 0; k < 10; k++) {
            double a = k * Math.PI / 5 - Math.PI / 2;
            float rad = k % 2 == 0 ? r : r * 0.45f;
            float px2 = x + (float) Math.cos(a) * rad, py2 = y + (float) Math.sin(a) * rad;
            if (k == 0) path.moveTo(px2, py2); else path.lineTo(px2, py2);
        }
        path.close();
        p.setColor(color);
        c.drawPath(path, p);
    }

    /** A wooden mallet: raised while aiming, swings down on a bonk. Its face lands on (bx, by). */
    private void drawHammer(Canvas c, double now) {
        double t = now - swingT;
        float ang;                                                    // degrees around the handle's end
        if (t < 0.08) ang = 38 - (float) (t / 0.08) * 46;             // down fast
        else if (t < 0.3) ang = -8 + (float) ((t - 0.08) / 0.22) * 46; // back up
        else ang = 38 + (float) Math.sin(now * 3) * 3;
        float ax = bx, ay = by;
        float pvx = ax + 210, pvy = ay - 40;                          // pivot: the end of the handle
        c.save();
        c.rotate(ang, pvx, pvy);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeWidth(22);
        p.setColor(Color.rgb(120, 78, 42));
        c.drawLine(ax + 30, ay - 58, pvx, pvy, p);
        p.setStrokeWidth(14);
        p.setColor(Color.rgb(175, 120, 70));
        c.drawLine(ax + 30, ay - 62, pvx, pvy - 4, p);
        p.setStrokeCap(Paint.Cap.BUTT);
        p.setStyle(Paint.Style.FILL);
        p.setColor(Color.rgb(160, 40, 40));                           // head
        rect.set(ax - 48, ay - 118, ax + 48, ay - 4);
        c.drawRoundRect(rect, 22, 22, p);
        p.setColor(Color.rgb(220, 70, 60));
        rect.set(ax - 42, ay - 114, ax + 34, ay - 10);
        c.drawRoundRect(rect, 18, 18, p);
        p.setColor(Color.rgb(250, 220, 160));                         // metal bands
        c.drawRect(ax - 48, ay - 100, ax + 48, ay - 90, p);
        c.drawRect(ax - 48, ay - 32, ax + 48, ay - 22, p);
        p.setColor(Color.argb(90, 255, 255, 255));
        rect.set(ax - 34, ay - 108, ax - 18, ay - 16);
        c.drawRoundRect(rect, 8, 8, p);
        c.restore();
        if (t < 0.12) {                                               // impact flash
            p.setColor(Color.argb((int) (200 * (1 - t / 0.12)), 255, 250, 220));
            c.drawCircle(ax, ay, 40 + (float) (t / 0.12) * 50, p);
        }
    }

    private static float clamp(float v, float lo, float hi) { return Math.max(lo, Math.min(hi, v)); }

    private static double sq(double v) { return v * v; }
}
