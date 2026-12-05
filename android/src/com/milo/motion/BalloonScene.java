package com.milo.motion;

import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;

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
    // look & sound
    private final GameFx fx = new GameFx();
    private final MusicSynth music = new MusicSynth();
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bmpPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Path path = new Path();
    private final RectF rr = new RectF();
    private final Rect src = new Rect();
    private static final RectF FULL = new RectF(0, 0, Gfx.W, Gfx.H);
    private Bitmap skyBmp, farClouds, column;
    private int lives = 3;
    private double invulnUntil = -10, hurtUntil = -10, scoreBumpT = -10, scroll = 0, musicClock = 0;
    private int musicStep = 0;
    private static final double BEAT = 60.0 / 96;
    private static final int[] CHORD = {60, 57, 53, 55};                  // C Am F G (waltz)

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
        lives = 3;
        invulnUntil = t + 1.5;
        fx.clear();
        SoundFx.shared().play(SoundFx.START);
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
        fx.update(now, dt);
        playMusic(dt);
        scroll += speed * dt * (state == RUN ? 1 : 0.3);
        if (state == RUN && push > 0.3 && fx.rng.nextDouble() < dt * 25)          // hot air puffs from the burner
            fx.particle(X + fx.rng.nextGaussian() * 6, y + R * 0.9, fx.rng.nextGaussian() * 20, -120 - push * 120,
                    0.5, 10, Color.argb(120, 255, 210, 150), false, 0);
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
            if (w[3] == 0 && w[0] + 90 < X - R) {
                w[3] = 1;
                score++;
                scoreBumpT = now;
                SoundFx.shared().play(SoundFx.DING);
                fx.popup(X, y - R - 40, now, "+1", Gfx.YELLOW, 52);
                fx.burst(X, y, 14, 120, 320, 0.6, 6, new int[]{Color.rgb(255, 230, 120), Color.WHITE}, true, 0, 60);
            }
            if (Math.abs(w[0] - X) < 90 + R * 0.8f) {         // cloud column overlaps the balloon
                float top = w[1] - w[2] / 2, bot = w[1] + w[2] / 2;
                if (y - R < top || y + R * 1.6f > bot) hit = true;
            }
        }
        if (hit && now > invulnUntil) {
            lives--;
            invulnUntil = now + 2.0;
            hurtUntil = now + 0.8;
            SoundFx.shared().play(SoundFx.HIT);
            SoundFx.shared().play(SoundFx.SAD, 0.8f);
            fx.shake(now, 0.35, 18);
            fx.burst(X, y, 20, 80, 300, 0.9, 16, new int[]{Color.argb(220, 235, 240, 250), Color.argb(200, 200, 210, 225)}, false, 0, 40);
            fx.popup(X, y - R - 50, now, lives > 0 ? "BUMP!" : "OH NO!", Gfx.RED, 54);
            if (y + R * 1.6f >= GROUND - 4) vy = -520;                       // bounce off the ground
        }
        if (hit && lives <= 0 && state == RUN) {
            state = OVER;
            stateT = now;
            SoundFx.shared().play(SoundFx.LOSE);
            if (score > best) {
                best = score;
                newBest = true;
                prefs.edit().putInt("balloonBest", best).apply();
            }
        }
    }

    /** No background music here: the TV speaker would reach the Milo X microphone and lift the balloon. */
    private void playMusic(double dt) {
        if (dt >= 0) return;
        music.ping();
        if (state != RUN) { musicClock = 0; return; }
        musicClock += dt;
        while (musicClock >= BEAT) {
            musicClock -= BEAT;
            int bar = (musicStep / 3) % 4, beat = musicStep % 3;
            musicStep++;
            if (beat == 0) {
                music.note(MusicSynth.BASS, CHORD[bar] - 24, BEAT * 1.5, 0.4);
                music.note(MusicSynth.PAD, CHORD[bar], BEAT * 3, 0.12);
            } else {
                music.note(MusicSynth.LEAD, CHORD[bar] + (beat == 1 ? 16 : 19), BEAT * 0.8, 0.09);
            }
        }
    }

    // ------------------------------------------------------------------ drawing

    private void buildArt() {
        skyBmp = Bitmap.createBitmap(960, 540, Bitmap.Config.ARGB_8888);
        Canvas b = new Canvas(skyBmp);
        b.scale(0.5f, 0.5f);
        p.setStyle(Paint.Style.FILL);
        p.setColor(Color.BLACK);
        p.setShader(new LinearGradient(0, 0, 0, GROUND, new int[]{Color.rgb(90, 150, 230), Color.rgb(170, 190, 240), Color.rgb(255, 196, 170), Color.rgb(255, 220, 160)},
                new float[]{0, 0.45f, 0.8f, 1}, Shader.TileMode.CLAMP));
        b.drawRect(0, 0, Gfx.W, Gfx.H, p);
        p.setShader(new RadialGradient(Gfx.W - 300, 520, 360, Color.argb(170, 255, 240, 200), Color.argb(0, 255, 240, 200), Shader.TileMode.CLAMP));
        b.drawCircle(Gfx.W - 300, 520, 360, p);
        p.setShader(null);
        p.setColor(Color.rgb(255, 230, 170));
        b.drawCircle(Gfx.W - 300, 520, 95, p);
        // far hills + a little village
        path.reset();
        path.moveTo(0, GROUND);
        for (int x = 0; x <= 1920; x += 20) path.lineTo(x, (float) (GROUND - 90 - 40 * Math.sin(x * 0.004) - 25 * Math.sin(x * 0.011 + 1)));
        path.lineTo(1920, GROUND);
        path.close();
        p.setColor(Color.rgb(120, 150, 170));
        b.drawPath(path, p);
        java.util.Random r = new java.util.Random(4);
        for (int i = 0; i < 9; i++) {
            float hx = 150 + i * 200 + r.nextFloat() * 60, hy = GROUND - 30 - r.nextFloat() * 20;
            p.setColor(Color.rgb(240, 230, 215));
            b.drawRect(hx, hy - 40, hx + 50, hy, p);
            p.setColor(Color.rgb(200, 90, 80));
            path.reset();
            path.moveTo(hx - 8, hy - 40);
            path.lineTo(hx + 25, hy - 70);
            path.lineTo(hx + 58, hy - 40);
            path.close();
            b.drawPath(path, p);
        }
        farClouds = Bitmap.createBitmap(1920, 420, Bitmap.Config.ARGB_8888);   // tiles horizontally
        Canvas fc = new Canvas(farClouds);
        for (int i = 0; i < 7; i++) {
            float cx = 140 + i * 274, cy = 120 + (i * 97) % 220;
            puff(fc, cx, cy, 0.8f + (i % 3) * 0.25f, Color.argb(150, 255, 255, 255), Color.argb(80, 255, 230, 220));
        }
        // a tall column of fluffy storm clouds, drawn once; walls show a slice of it
        column = Bitmap.createBitmap(240, 1300, Bitmap.Config.ARGB_8888);
        Canvas cc = new Canvas(column);
        for (float yy = 40; yy < 1300; yy += 80) {
            float jx = (float) Math.sin(yy * 0.05) * 14;
            puff(cc, 120 + jx, yy, 0.9f, Color.rgb(236, 240, 250), Color.rgb(170, 180, 205));
        }
    }

    /** One fluffy cloud: shaded base, bright top. */
    private void puff(Canvas c, float cx, float cy, float k, int light, int dark) {
        p.setStyle(Paint.Style.FILL);
        p.setShader(null);
        p.setColor(dark);
        c.drawCircle(cx - 62 * k, cy + 18 * k, 50 * k, p);
        c.drawCircle(cx + 6 * k, cy + 4 * k, 66 * k, p);
        c.drawCircle(cx + 66 * k, cy + 18 * k, 50 * k, p);
        p.setColor(light);
        c.drawCircle(cx - 62 * k, cy + 8 * k, 46 * k, p);
        c.drawCircle(cx + 2 * k, cy - 8 * k, 60 * k, p);
        c.drawCircle(cx + 62 * k, cy + 8 * k, 46 * k, p);
    }

    @Override public void drawBackground(Canvas c, double now, Gfx g) {
        if (skyBmp == null) buildArt();
        c.drawBitmap(skyBmp, null, FULL, bmpPaint);
        float off = (float) ((scroll * 0.2) % 1920);
        c.drawBitmap(farClouds, -off, 280, bmpPaint);
        c.drawBitmap(farClouds, 1920 - off, 280, bmpPaint);
        p.setStyle(Paint.Style.FILL);
        p.setColor(Color.rgb(96, 160, 90));                                       // meadow
        c.drawRect(0, GROUND, Gfx.W, Gfx.H, p);
        p.setColor(Color.rgb(120, 185, 105));
        c.drawRect(0, GROUND, Gfx.W, GROUND + 14, p);
    }

    private void cloudWall(Canvas c, float x, float from, float to, boolean top) {
        float h = to - from;
        if (h <= 0) return;
        int sh = (int) Math.min(column.getHeight(), h);
        if (top) src.set(0, column.getHeight() - sh, column.getWidth(), column.getHeight());
        else src.set(0, 0, column.getWidth(), sh);
        rr.set(x - 120, top ? to - sh : from, x + 120, top ? to : from + sh);
        c.drawBitmap(column, src, rr, bmpPaint);
    }

    @Override public void draw(Canvas c, double now, Gfx g) {
        c.save();
        fx.applyShake(c, now);
        for (float[] w : walls) {
            float top = w[1] - w[2] / 2, bot = w[1] + w[2] / 2;
            cloudWall(c, w[0], 0, top, true);
            cloudWall(c, w[0], bot, GROUND + 40, false);
        }
        fx.draw(c, now);
        boolean blinkOut = now < invulnUntil && state == RUN && ((int) (now * 10)) % 2 == 0;
        if (!blinkOut) drawBalloon(c, now, y);
        fx.drawPopups(c, now, g);
        c.restore();

        // HUD
        g.text(c, "MILO BALLOON", 42, 162, 46, Color.argb(120, 0, 0, 0), Paint.Align.LEFT, true);
        g.text(c, "MILO BALLOON", 40, 160, 46, Gfx.WHITE, Paint.Align.LEFT, true);
        float bump = (float) Math.max(0, 1 - (now - scoreBumpT) / 0.3);
        fx.topBar(c, g, now, state == READY ? 3 : lives, 3, "☁ " + score, "best " + best, bump);
        boolean micLive = now - lastMicT < 1.0;
        drawVoiceMeter(c, g, 60, 260, micLive);
        if (!micLive) {
            g.text(c, "No microphone signal from Milo X", Gfx.W / 2, 340, 40, Gfx.RED, Paint.Align.CENTER, true);
            g.textFa(c, "صدای میکروفون از Milo X نمی‌رسد", Gfx.W / 2, 395, 34, Gfx.WHITE);
        }
        if (state == READY) {
            g.panel(c, 460, 400, Gfx.W - 460, 640, Color.argb(200, 40, 50, 100), 32);
            g.text(c, "Blow or sing to fly!", Gfx.W / 2, 480, 70, Gfx.YELLOW, Paint.Align.CENTER, true);
            g.textFa(c, "فوت کن یا آواز بخون تا بالن بالا بره", Gfx.W / 2, 550, 46, Gfx.WHITE);
            g.text(c, "Louder = higher, quiet = down", Gfx.W / 2, 610, 32, Gfx.MUTED, Paint.Align.CENTER, false);
        } else if (state == OVER) {
            float t = (float) Math.min(1, (now - stateT) / 0.35);
            g.panel(c, 0, 0, Gfx.W, Gfx.H, Color.argb((int) (100 * t), 0, 0, 20), 0);
            float yy = 300 + (1 - t) * 80;
            g.panel(c, Gfx.W / 2 - 420, yy, Gfx.W / 2 + 420, yy + 420, Color.argb(230, 40, 50, 100), 36);
            g.text(c, newBest ? "NEW BEST!" : "GAME OVER", Gfx.W / 2, yy + 110, 80, newBest ? Gfx.GREEN : Gfx.RED, Paint.Align.CENTER, true);
            g.textFa(c, newBest ? "رکورد جدید!" : "بازی تمام شد", Gfx.W / 2, yy + 180, 44, Gfx.WHITE);
            g.text(c, score + " clouds", Gfx.W / 2, yy + 270, 70, Gfx.YELLOW, Paint.Align.CENTER, true);
            if (now - stateT > 1.6) {
                g.text(c, "Make a sound to fly again", Gfx.W / 2, yy + 340, 36, Gfx.WHITE, Paint.Align.CENTER, true);
                g.textFa(c, "برای دوباره پرواز، صدا بده", Gfx.W / 2, yy + 390, 32, Gfx.WHITE);
            }
        }
        g.text(c, "Voice = up   OK = puff   BACK = game list", Gfx.W / 2, Gfx.H - 24, 26, Color.rgb(235, 245, 230), Paint.Align.CENTER, false);
    }

    /** Vertical voice meter with a microphone icon. */
    private void drawVoiceMeter(Canvas c, Gfx g, float x, float y, boolean live) {
        g.panel(c, x, y, x + 70, y + 330, Color.argb(150, 20, 30, 70), 24);
        float lv = (float) Math.min(1, push / 1.5), pk = (float) Math.min(1, peakLevel / 1.5);
        float bt = y + 260, bh = 220;
        g.panel(c, x + 18, bt - bh, x + 52, bt, Color.argb(120, 0, 0, 0), 14);
        if (lv > 0.01f) g.panel(c, x + 18, bt - bh * lv, x + 52, bt, push > 0.4 ? Gfx.GREEN : Gfx.BLUE, 14);
        p.setColor(Color.WHITE);
        c.drawRect(x + 12, bt - bh * pk - 2, x + 58, bt - bh * pk + 2, p);
        float mx = x + 35, my = y + 296;                                // mic icon
        g.panel(c, mx - 9, my - 22, mx + 9, my + 4, live ? Color.WHITE : Gfx.RED, 9);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(3);
        p.setColor(live ? Color.WHITE : Gfx.RED);
        rr.set(mx - 14, my - 14, mx + 14, my + 12);
        c.drawArc(rr, 0, 180, false, p);
        c.drawLine(mx, my + 12, mx, my + 20, p);
        p.setStyle(Paint.Style.FILL);
    }

    /** Striped hot-air balloon (teardrop envelope, shading), wicker basket, Milo, burner flame. */
    private void drawBalloon(Canvas c, double now, float by) {
        float sway = (float) Math.sin(now * 2.2) * 4;
        float tilt = Math.max(-8, Math.min(8, -vy / 60));
        boolean hurt = now < hurtUntil;
        c.save();
        c.rotate(tilt * 0.4f, X, by + R * 1.4f);
        float cx = X + sway, top = by - R * 1.15f, bot = by + R * 0.9f;
        // envelope: teardrop clipped, filled with coloured gores
        path.reset();
        path.moveTo(cx, bot);
        path.cubicTo(cx - R * 1.6f, by + R * 0.1f, cx - R * 1.25f, top, cx, top);
        path.cubicTo(cx + R * 1.25f, top, cx + R * 1.6f, by + R * 0.1f, cx, bot);
        path.close();
        c.save();
        c.clipPath(path);
        int[] gores = {Color.rgb(236, 82, 84), Color.rgb(250, 205, 92), Color.rgb(90, 170, 240), Color.rgb(250, 205, 92)};
        float gw = R * 0.5f;
        for (int k = -4; k <= 3; k++) {
            p.setStyle(Paint.Style.FILL);
            p.setColor(gores[(k + 8) % 4]);
            c.drawRect(cx + k * gw, top, cx + (k + 1) * gw, bot, p);
        }
        p.setColor(Color.BLACK);
        p.setShader(new LinearGradient(cx - R * 1.3f, 0, cx + R * 1.3f, 0, new int[]{Color.argb(110, 0, 0, 0), Color.argb(0, 0, 0, 0), Color.argb(130, 0, 0, 0)},
                new float[]{0, 0.4f, 1}, Shader.TileMode.CLAMP));
        c.drawRect(cx - R * 1.4f, top, cx + R * 1.4f, bot, p);
        p.setShader(null);
        p.setColor(Color.argb(80, 255, 255, 255));
        c.drawCircle(cx - R * 0.45f, by - R * 0.55f, R * 0.28f, p);
        c.restore();
        // ropes + basket
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(4);
        p.setColor(Color.rgb(110, 75, 55));
        c.drawLine(cx - R * 0.35f, bot - 4, X - 36, by + R * 1.3f, p);
        c.drawLine(cx + R * 0.35f, bot - 4, X + 36, by + R * 1.3f, p);
        p.setStyle(Paint.Style.FILL);
        if (push > 0.12 && state == RUN) {                                     // burner flame
            float f = (float) (16 + 30 * Math.min(1.5, push)) * (float) (0.85 + 0.15 * Math.sin(now * 40));
            p.setColor(Color.argb(160, 255, 140, 40));
            rr.set(cx - f * 0.35f, bot - f * 1.2f, cx + f * 0.35f, bot + 6);
            c.drawOval(rr, p);
            p.setColor(Color.argb(230, 255, 230, 120));
            rr.set(cx - f * 0.18f, bot - f * 0.8f, cx + f * 0.18f, bot + 4);
            c.drawOval(rr, p);
        }
        float bl = X - 42, bt = by + R * 1.25f, br = X + 42, bb = by + R * 1.68f;
        rr.set(bl, bt, br, bb);
        p.setColor(Color.rgb(170, 115, 65));
        c.drawRoundRect(rr, 10, 10, p);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(2.5f);
        p.setColor(Color.rgb(120, 80, 45));                                    // wicker weave
        for (float yy = bt + 8; yy < bb; yy += 9) c.drawLine(bl + 4, yy, br - 4, yy, p);
        for (float xx = bl + 10; xx < br; xx += 14) c.drawLine(xx, bt + 2, xx, bb - 2, p);
        p.setStyle(Paint.Style.FILL);
        Gfx.drawCatStatic(c, p, path, rr, X, by + R * 1.12f, 1.3f, push > 0.6 && !hurt, hurt);
        p.setColor(Color.rgb(130, 85, 50));                                    // basket rim in front of Milo
        rr.set(bl - 4, bt - 4, br + 4, bt + 8);
        c.drawRoundRect(rr, 6, 6, p);
        c.restore();
    }
}
