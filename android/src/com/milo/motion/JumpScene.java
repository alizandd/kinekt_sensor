package com.milo.motion;

import android.content.SharedPreferences;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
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
 * Milo Jump: Milo runs through a sunny meadow. Flick the sensor UP to jump over the rocks
 * (stronger flick = higher jump). Sometimes a bird dives from the sky: stay on the ground while it
 * swoops past, jumping into it costs a life. Stars float in the air for bonus metres. 3 lives.
 * Remote OK also jumps. Restarts by itself (the sensor has no button). All art drawn in code, all
 * sounds synthesized (SoundFx, MusicSynth).
 */
public final class JumpScene implements Scene {
    private static final float GROUND = 860, CAT_X = 400, GRAVITY = 3400, CAT_R = 36;
    private static final int READY = 0, RUN = 1, OVER = 2;
    private static final float BIRD_LOW = GROUND - 255;        // bird's lowest point (above a standing Milo)

    private static final class Rock { float x, w, h; int kind; }
    private static final int ROCKS = 0, ARCH = 1, CRATE = 2, BENCH = 3, TREE = 4, BARREL = 5, CHEST = 6;
    private static final int[] KIND_H = {95, 295, 80, 145, 165, 90, 85}, KIND_HR = {50, 25, 50, 20, 40, 40, 20};
    // Bench: Milo lands on the woven seat (at BENCH_SEAT of its height, middle depth) and bounces up high.
    private static final float BENCH_SEAT = 0.53f, BOUNCE_V = 2050;
    private static final double BOUNCE_AIR = 1.3;                 // seconds in the air after a bounce
    // The arch sprite is in 3/4 view: far foot ends at 77% of its height, near foot at the bottom.
    // Milo's lane (GROUND) runs between the two feet, so the sprite's bottom sits ARCH_SINK*h below it.
    private static final float ARCH_SINK = 0.12f, ARCH_FAR_FOOT = 0.234f;
    private static final float ARCH_OPEN = 0.58f;                // lintel bottom above the lane / arch height
    // 2.5D road: seen slightly from above. Milo's lane is GROUND; the road spans ROAD_TOP (far) .. ROAD_BOT (near).
    private static final float ROAD_TOP = GROUND - 66, ROAD_BOT = GROUND + 62, VPX = 960, FAR_K = 0.9f, NEAR_K = 1.08f;
    private static final class Bird { float x, y; double born, flap; boolean hit; }
    private static final class Star { float x, y; boolean got; }

    private final SharedPreferences prefs;
    private final AccelTools.JumpDetector detector = new AccelTools.JumpDetector();
    private final Random rng = new Random();
    private final GameFx fx = new GameFx();
    private final MusicSynth music = new MusicSynth();
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bmpPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Path path = new Path();
    private final RectF rect = new RectF();
    private Bitmap skyBmp, farBmp, nearBmp;
    private static final RectF FULL = new RectF(0, 0, Gfx.W, Gfx.H);

    private final List<Rock> rocks = new ArrayList<>();
    private final List<Bird> birds = new ArrayList<>();
    private final List<Star> stars = new ArrayList<>();
    private int state = READY, lives = 3, jumps = 0;
    private double stateT = 0, lastNow = 0;
    private float catY = GROUND, vy = 0;
    private double speed = 520, distance = 0, bonus = 0, nextRock = 1.5, nextBird = 9, nextStar = 4, best;
    private double lastFlick = 0, lastFlickT = -10, liveUp = 0;
    private double runPhase = 0, landT = -10, hurtUntil = -10, invulnUntil = -10, nextBlink = 2, blinkUntil = -1, scoreBumpT = -10;
    private double nextDust = 0, warnUntil = -10;
    private boolean newBest = false, wasGround = true;
    // music
    private double musicClock = 0;
    private int musicStep = 0;
    private static final double EIGHTH = 60.0 / 132 / 2;
    private static final int[] ROOTS = {43, 40, 36, 38};                          // G  Em  C  D
    private static final int[][] TUNE = {{79, 83, 86, 83}, {76, 79, 83, 79}, {76, 79, 84, 79}, {74, 78, 81, 78}};

    /** Obstacle sprites on the road: rock pile, stone arch, skull crate (res/drawable-nodpi). */
    private final Bitmap[] obstacleBmp = new Bitmap[7];
    private final RectF dst = new RectF();

    public JumpScene(SharedPreferences prefs, Resources res) {
        this.prefs = prefs;
        best = prefs.getFloat("jumpBest", 0);
        int[] ids = {R.drawable.jump_rocks, R.drawable.jump_arch, R.drawable.jump_crate, R.drawable.jump_bench,
                R.drawable.jump_tree, R.drawable.jump_barrel, R.drawable.jump_chest};
        for (int i = 0; i < ids.length; i++) obstacleBmp[i] = BitmapFactory.decodeResource(res, ids[i]);
    }

    private double score() { return distance / 100.0 + bonus; }

    private boolean onGround() { return catY >= GROUND - 0.5f; }

    private void jump(double strength, double t) {
        lastFlick = strength;
        lastFlickT = t;
        if (state == READY || (state == OVER && t - stateT > 1.2)) {
            restart(t);
            state = RUN;
            SoundFx.shared().play(SoundFx.START);
            return;
        }
        if (state == RUN && onGround()) {
            double k = Math.max(0, Math.min(1, (strength - 0.7) / 2.3));   // 0.7 g .. 3 g
            vy = -(float) (1150 + 600 * k);                                   // ~195 .. ~455 px high
            jumps++;
            SoundFx.shared().play(SoundFx.JUMP, 0.8f);
            fx.burst(CAT_X - 10, GROUND - 4, 8, 60, 200, 0.45, 10, DUST, false, -40, 40);
        }
    }

    private void restart(double t) {
        rocks.clear();
        birds.clear();
        stars.clear();
        fx.clear();
        catY = GROUND;
        vy = 0;
        speed = 520;
        distance = 0;
        bonus = 0;
        nextRock = 1.2;
        nextBird = 8 + rng.nextDouble() * 4;
        nextStar = 3;
        jumps = 0;
        lives = 3;
        newBest = false;
        stateT = t;
        invulnUntil = t + 1.0;
    }

    @Override public void onSample(Packet p, double t, AccelTools.LinearAccel la) {
        if (!p.hasAccelAxes) return;
        liveUp = la.vertical;
        double s = detector.feed(la.vertical, t);
        if (s > 0) jump(s, t);
    }

    @Override public void onOk(double now) { jump(1.6, now); }

    private static final int[] DUST = {Color.argb(200, 220, 200, 160), Color.argb(170, 200, 180, 140)};

    @Override public void update(double now, double dt) {
        dt = Math.min(dt, 0.05);
        lastNow = now;
        playMusic(dt);
        fx.update(now, dt);
        if (now > nextBlink) { blinkUntil = now + 0.13; nextBlink = now + 2.2 + rng.nextDouble() * 3; }
        if (state != RUN) { runPhase += dt * 3; return; }

        vy += GRAVITY * dt;
        float prevY = catY;
        catY = Math.min(GROUND, catY + vy * (float) dt);
        boolean ground = onGround();
        if (ground) {
            if (!wasGround && vy > 400) {                            // landing: squash + dust
                landT = now;
                fx.burst(CAT_X, GROUND - 2, 12, 80, 260, 0.5, 12, DUST, false, -60, 30);
                SoundFx.shared().play(SoundFx.LAND, 0.6f);
            }
            vy = 0;
        }
        wasGround = ground;
        speed = Math.min(1150, speed + 14 * dt);
        distance += speed * dt;
        runPhase += dt * speed / 38;
        if (ground && now > nextDust) {                               // little dust behind the feet
            nextDust = now + 0.07;
            fx.particle(CAT_X - 40, GROUND - 6, -speed * 0.3 - rng.nextDouble() * 80, -30 - rng.nextDouble() * 60,
                    0.4, 7 + rng.nextFloat() * 5, DUST[0], false, 0);
        }

        // rocks
        nextRock -= dt;
        if (nextRock <= 0 && !birdNear(Gfx.W + 40, 1.0)) {
            Rock r = new Rock();
            int roll = rng.nextInt(100);
            r.kind = roll < 18 ? ROCKS : roll < 29 ? ARCH : roll < 45 ? CRATE : roll < 56 ? BENCH : roll < 70 ? TREE : roll < 87 ? BARREL : CHEST;
            Rock last = rocks.isEmpty() ? null : rocks.get(rocks.size() - 1);
            // arch and bench need Milo back on the ground first (run under / jump onto): only after he has landed
            if ((r.kind == ARCH || r.kind == BENCH)
                    && (score() < 8 || (last != null && Gfx.W + 40 - (last.x + last.w) < speed * 1.05 + 120)))
                r.kind = rng.nextBoolean() ? BARREL : CRATE;
            r.h = KIND_H[r.kind] + rng.nextInt(KIND_HR[r.kind]);
            Bitmap bm = obstacleBmp[r.kind];
            r.w = r.h * bm.getWidth() / (float) bm.getHeight();
            r.x = Gfx.W + 40;
            rocks.add(r);
            nextRock = (0.9 + rng.nextDouble() * 1.3) * 520 / speed + 0.35;
            if (r.kind == ARCH) nextRock = Math.max(nextRock, (r.w + 120) / speed + 0.75);   // land room after it
            if (r.kind == BENCH) {
                nextRock = Math.max(nextRock, r.w / speed + BOUNCE_AIR + 0.35);           // clear road under the big hop
                float seat = spriteBottom(r) - r.h * BENCH_SEAT;
                for (int k = 1; k <= 3; k++) {                        // stars along the bounce arc: the reward
                    double t = k * 0.27;
                    Star s = new Star();
                    s.x = (float) (r.x + r.w * 0.5 + speed * t);
                    s.y = (float) (seat - (BOUNCE_V * t - GRAVITY / 2 * t * t)) - 44;
                    stars.add(s);
                }
            }
        }
        for (int i = rocks.size() - 1; i >= 0; i--) {
            Rock r = rocks.get(i);
            r.x -= (float) (speed * dt);
            if (r.x + r.w < -60) { rocks.remove(i); continue; }
            if (r.kind == ARCH) {                                     // run under it; jumping bumps the head on the top
                float hx = CAT_X + 42, hy = catY - 90;
                float nx = Math.max(r.x + r.w * 0.08f, Math.min(hx, r.x + r.w * 0.92f));
                float ny = Math.max(GROUND - r.h * (1 - ARCH_SINK), Math.min(hy, GROUND - r.h * ARCH_OPEN));
                if (now > invulnUntil && Math.hypot(hx - nx, hy - ny) < 34) {
                    hurt(now, false, nx, ny);
                    if (state != RUN) return;
                }
                continue;
            }
            if (r.kind == BENCH) {                                    // land on the seat: bounce up high
                float seat = spriteBottom(r) - r.h * BENCH_SEAT;
                if (vy > 0 && prevY <= seat + 2 && catY >= seat && CAT_X > r.x + r.w * 0.06f && CAT_X < r.x + r.w * 0.94f) {
                    catY = seat;
                    vy = -BOUNCE_V;
                    wasGround = false;
                    SoundFx.shared().play(SoundFx.JUMP, 1f);
                    SoundFx.shared().play(SoundFx.DING, 0.5f);
                    fx.burst(CAT_X, seat, 14, 120, 360, 0.6, 9, new int[]{Color.rgb(235, 210, 160), Color.WHITE}, true, 400, 160);
                    fx.ring(CAT_X, seat, now, Color.rgb(255, 230, 150), 150, 0.4);
                    fx.popup(CAT_X + 40, seat - 150, now, "BOING!", Gfx.GREEN, 54);
                }
                continue;                                             // walking through it on the ground is harmless
            }
            if (r.kind == CHEST) {                                    // treasure: touch it for bonus metres
                float nx = Math.max(r.x, Math.min(CAT_X, r.x + r.w));
                float ny = Math.max(GROUND - r.h * 0.8f, Math.min(catY - 40, GROUND));
                if (Math.hypot(CAT_X - nx, catY - 40 - ny) < CAT_R + 16) {
                    rocks.remove(i);
                    bonus += 10;
                    scoreBumpT = now;
                    float gx = r.x + r.w / 2, gy = GROUND - r.h * 0.6f;
                    SoundFx.shared().play(SoundFx.DING);
                    fx.burst(gx, gy, 30, 220, 620, 1.0, 9, new int[]{Color.rgb(255, 200, 40), Color.rgb(255, 240, 150)}, true, 900, 160);
                    fx.ring(gx, gy, now, Color.rgb(255, 210, 80), 220, 0.5);
                    fx.popup(gx, gy - 90, now, "+10 m", Gfx.YELLOW, 56);
                }
                continue;
            }
            float cx = CAT_X, cy = catY - 40;
            float inset = r.w * (r.kind == TREE ? 0.17f : 0.1f);      // sprites have rounded edges
            float nx = Math.max(r.x + inset, Math.min(cx, r.x + r.w - inset));
            float ny = Math.max(GROUND - r.h * 0.92f, Math.min(cy, GROUND));
            if (now > invulnUntil && Math.hypot(cx - nx, cy - ny) < CAT_R - 8) {
                hurt(now, false, nx, ny);
                if (state != RUN) return;
            }
        }

        // birds: a warning, then a dive past Milo (lowest point right above his head)
        nextBird -= dt;
        if (nextBird <= 0 && score() > 15) {
            double arrive = (Gfx.W + 120 - CAT_X) / (speed + 330);
            if (!rockArrivesNear(arrive, 0.9)) {
                Bird b = new Bird();
                b.x = Gfx.W + 120;
                b.y = 120;
                b.born = now;
                b.flap = rng.nextDouble() * 6;
                birds.add(b);
                warnUntil = now + 1.0;
                SoundFx.shared().play(SoundFx.CAW);
                nextBird = Math.max(3.5, 9 - score() / 40) + rng.nextDouble() * 5;
                nextRock = Math.max(nextRock, arrive + 0.6);          // keep the ground clear meanwhile
            } else {
                nextBird = 0.3;
            }
        }
        for (int i = birds.size() - 1; i >= 0; i--) {
            Bird b = birds.get(i);
            b.x -= (float) ((speed + 330) * dt);
            float dx = (b.x - CAT_X) / 650f;
            b.y = BIRD_LOW - (BIRD_LOW - 110) * Math.min(1, dx * dx);   // parabolic swoop, lowest at Milo
            if (b.x < -150) { birds.remove(i); continue; }
            if (!b.hit && now > invulnUntil && Math.hypot(b.x - CAT_X, b.y - (catY - 44)) < CAT_R + 30) {
                b.hit = true;
                hurt(now, true, b.x, b.y);
                if (state != RUN) return;
            }
        }

        // bonus stars in the air
        nextStar -= dt;
        if (nextStar <= 0) {
            if (birds.isEmpty()) {
                Star s = new Star();
                s.x = Gfx.W + 60;
                s.y = GROUND - 230 - rng.nextInt(170);
                stars.add(s);
            }
            nextStar = 3.5 + rng.nextDouble() * 3;
        }
        for (int i = stars.size() - 1; i >= 0; i--) {
            Star s = stars.get(i);
            s.x -= (float) (speed * dt);
            if (s.x < -80) { stars.remove(i); continue; }
            if (Math.hypot(s.x - CAT_X, s.y - (catY - 44)) < CAT_R + 34) {
                stars.remove(i);
                bonus += 5;
                scoreBumpT = now;
                SoundFx.shared().play(SoundFx.DING);
                fx.burst(s.x, s.y, 22, 180, 480, 0.8, 7, new int[]{Color.rgb(255, 210, 80), Color.WHITE}, true, 0, 120);
                fx.ring(s.x, s.y, now, Color.rgb(255, 220, 110), 200, 0.5);
                fx.popup(s.x, s.y - 50, now, "+5 m", Gfx.YELLOW, 50);
            }
        }
    }

    private boolean birdNear(float x, double sec) {
        for (Bird b : birds) {
            double tb = (b.x - CAT_X) / (speed + 330), tr = (x - CAT_X) / speed;
            if (Math.abs(tb - tr) < sec) return true;
        }
        return false;
    }

    private boolean rockArrivesNear(double t, double win) {
        for (Rock r : rocks) if (Math.abs((r.x + r.w / 2 - CAT_X) / speed - t) < win) return true;
        return false;
    }

    private void hurt(double now, boolean bird, float hx, float hy) {
        lives--;
        hurtUntil = now + 0.8;
        invulnUntil = now + 1.8;
        fx.shake(now, 0.4, 22);
        SoundFx.shared().play(SoundFx.HIT);
        if (bird) {
            SoundFx.shared().play(SoundFx.CAW, 0.7f);
            fx.burst(hx, hy, 18, 80, 320, 1.2, 9, new int[]{Color.rgb(60, 70, 110), Color.rgb(230, 230, 240)}, false, 220, 80);
        } else {
            fx.burst(hx, hy, 16, 120, 380, 0.6, 9, new int[]{Color.rgb(160, 150, 140), Color.rgb(255, 230, 120)}, true, 900, 220);
        }
        fx.ring(CAT_X, catY - 44, now, Color.rgb(255, 120, 110), 160, 0.45);
        fx.popup(CAT_X, catY - 140, now, lives > 0 ? "OUCH!" : "OH NO!", Gfx.RED, 56);
        if (vy < 0) vy = 0;
        if (lives <= 0) {
            state = OVER;
            stateT = now;
            SoundFx.shared().play(SoundFx.LOSE);
            double sc = score();
            if (sc > best) {
                best = sc;
                newBest = true;
                prefs.edit().putFloat("jumpBest", (float) best).apply();
            }
        }
    }

    private void playMusic(double dt) {
        music.ping();
        if (state != RUN) { musicClock = 0; return; }
        musicClock += dt;
        while (musicClock >= EIGHTH) {
            musicClock -= EIGHTH;
            int bar = (musicStep / 8) % 4, pos = musicStep % 8;
            musicStep++;
            music.note(MusicSynth.BASS, ROOTS[bar] + ((pos & 2) != 0 ? 12 : 0), 0.2, 0.42);
            if (pos % 2 == 0) music.note(MusicSynth.LEAD, TUNE[bar][pos / 2], 0.16, 0.12);
            if (pos == 0 || pos == 4) music.note(MusicSynth.KICK, 0, 0.2, 0.38);
            if (pos == 2 || pos == 6) music.note(MusicSynth.SNARE, 0, 0.1, 0.22);
            music.note(MusicSynth.HAT, 0, 0.04, (pos & 1) == 1 ? 0.14 : 0.07);
        }
    }

    // ------------------------------------------------------------------ drawing

    private void buildArt() {
        skyBmp = Bitmap.createBitmap(960, 540, Bitmap.Config.ARGB_8888);
        Canvas b = new Canvas(skyBmp);
        b.scale(0.5f, 0.5f);
        p.setStyle(Paint.Style.FILL);
        p.setShader(new LinearGradient(0, 0, 0, GROUND, new int[]{Color.rgb(70, 150, 230), Color.rgb(140, 200, 245), Color.rgb(255, 214, 170)},
                new float[]{0, 0.6f, 1}, Shader.TileMode.CLAMP));
        b.drawRect(0, 0, Gfx.W, Gfx.H, p);
        p.setShader(new RadialGradient(1500, 260, 260, Color.argb(160, 255, 245, 200), Color.argb(0, 255, 245, 200), Shader.TileMode.CLAMP));
        b.drawCircle(1500, 260, 260, p);
        p.setShader(null);
        p.setColor(Color.rgb(255, 236, 160));
        b.drawCircle(1500, 260, 80, p);
        farBmp = hills(Color.rgb(120, 170, 200), 260, new double[]{0.9, 2, 3}, 60);
        nearBmp = hills(Color.rgb(80, 160, 90), 200, new double[]{1, 3, 5}, 45);
    }

    /** A 1920-wide strip of rolling hills that tiles horizontally (all sine periods divide 1920). */
    private Bitmap hills(int color, float height, double[] waves, float amp) {
        int h = (int) (height + amp * 4);
        Bitmap bm = Bitmap.createBitmap(1920, h, Bitmap.Config.ARGB_8888);
        Canvas b = new Canvas(bm);
        path.reset();
        path.moveTo(0, h);
        for (int x = 0; x <= 1920; x += 16) {
            double y = amp * 2.1;
            for (int i = 0; i < waves.length; i++) y += amp / (i + 1) * Math.sin(2 * Math.PI * Math.round(waves[i] * 2) / 2.0 * x / 1920 * 2 + i);
            path.lineTo(x, (float) y);
        }
        path.lineTo(1920, h);
        path.close();
        p.setStyle(Paint.Style.FILL);
        p.setColor(Color.BLACK);
        p.setShader(new LinearGradient(0, 0, 0, h, color, darker(color, 0.75f), Shader.TileMode.CLAMP));
        b.drawPath(path, p);
        p.setShader(null);
        return bm;
    }

    private static int darker(int c, float k) {
        return Color.rgb((int) (Color.red(c) * k), (int) (Color.green(c) * k), (int) (Color.blue(c) * k));
    }

    private void drawStrip(Canvas c, Bitmap bm, double scroll, float bottom) {
        float off = (float) (scroll % 1920);
        float top = bottom - bm.getHeight();
        c.drawBitmap(bm, -off, top, bmpPaint);
        c.drawBitmap(bm, 1920 - off, top, bmpPaint);
    }

    @Override public void drawBackground(Canvas c, double now, Gfx g) {
        if (skyBmp == null) buildArt();
        c.drawBitmap(skyBmp, null, FULL, bmpPaint);
        // clouds
        p.setStyle(Paint.Style.FILL);
        for (int i = 0; i < 5; i++) {
            double cx = (i * 470 - (distance * 0.06 + now * 12)) % 2350;
            if (cx < -200) cx += 2350;
            float x = (float) cx, y = 150 + (i * 73) % 220;
            p.setColor(Color.argb(220, 255, 255, 255));
            c.drawCircle(x, y, 46, p);
            c.drawCircle(x + 50, y - 18, 58, p);
            c.drawCircle(x + 110, y, 44, p);
            rect.set(x - 40, y, x + 150, y + 40);
            c.drawRoundRect(rect, 20, 20, p);
        }
        drawStrip(c, farBmp, distance * 0.12, ROAD_TOP - 40);
        drawStrip(c, nearBmp, distance * 0.35, ROAD_TOP + 6);
    }

    @Override public void draw(Canvas c, double now, Gfx g) {
        c.save();
        fx.applyShake(c, now);
        drawGround(c);
        for (Rock r : rocks) drawRock(c, r);
        for (Star s : stars) drawStar(c, now, s);
        for (Bird b : birds) drawBird(c, now, b);
        fx.draw(c, now);
        boolean blinkOut = now < invulnUntil && state == RUN && ((int) (now * 10)) % 2 == 0;
        if (!blinkOut) drawMilo(c, now);
        for (Rock r : rocks) if (r.kind == ARCH) drawArchFront(c, r);   // the near pillar covers Milo: he runs through
        fx.drawPopups(c, now, g);
        c.restore();

        if (now < warnUntil && ((int) (now * 6)) % 2 == 0) {        // "a bird is coming" sign
            g.panel(c, Gfx.W - 330, 140, Gfx.W - 40, 220, Color.argb(220, 200, 50, 50), 40);
            g.text(c, "! BIRD !", Gfx.W - 185, 196, 46, Color.WHITE, Paint.Align.CENTER, true);
        }

        // HUD
        g.text(c, "MILO JUMP", 42, 162, 46, Color.argb(120, 0, 0, 0), Paint.Align.LEFT, true);
        g.text(c, "MILO JUMP", 40, 160, 46, Gfx.WHITE, Paint.Align.LEFT, true);
        float bump = (float) Math.max(0, 1 - (now - scoreBumpT) / 0.3);
        fx.topBar(c, g, now, state == READY ? 3 : lives, 3, String.format(Locale.US, "%.0f m", score()),
                String.format(Locale.US, "best %.0f", best), bump);
        // jump power meter (small, bottom left)
        float mx = 40, my = Gfx.H - 140;
        g.panel(c, mx, my, mx + 40, my + 100, Color.argb(130, 10, 20, 40), 14);
        float lv = (float) Math.min(1, Math.max(0, liveUp) / 3);
        g.panel(c, mx + 6, my + 94 - 88 * lv, mx + 34, my + 94, liveUp > detector.threshold ? Gfx.GREEN : Gfx.BLUE, 10);
        if (now - lastFlickT < 1.0) {
            float pk = (float) Math.min(1, lastFlick / 3);
            p.setColor(Color.WHITE);
            c.drawRect(mx + 2, my + 94 - 88 * pk - 2, mx + 38, my + 94 - 88 * pk + 2, p);
        }
        g.text(c, "UP", mx + 20, my + 128, 22, Color.WHITE, Paint.Align.CENTER, true);

        if (state == READY) {
            g.panel(c, 400, 330, Gfx.W - 400, 640, Color.argb(200, 20, 40, 70), 32);
            g.text(c, "Flick Milo X UP to jump!", Gfx.W / 2, 420, 64, Gfx.YELLOW, Paint.Align.CENTER, true);
            g.textFa(c, "برای پرش، سنسور را سریع به بالا تکان بده", Gfx.W / 2, 495, 44, Gfx.WHITE);
            g.text(c, "Jump over things  •  run under arches  •  stay down for birds", Gfx.W / 2, 560, 30, Gfx.MUTED, Paint.Align.CENTER, false);
            g.text(c, "Land on the bench to fly high  •  grab stars & treasure", Gfx.W / 2, 605, 30, Gfx.MUTED, Paint.Align.CENTER, false);
        } else if (state == OVER) {
            float t = (float) Math.min(1, (now - stateT) / 0.35);
            g.panel(c, 0, 0, Gfx.W, Gfx.H, Color.argb((int) (110 * t), 0, 0, 10), 0);
            float y = 300 + (1 - t) * 80;
            g.panel(c, Gfx.W / 2 - 420, y, Gfx.W / 2 + 420, y + 400, Color.argb(230, 20, 34, 60), 36);
            g.text(c, newBest ? "NEW BEST!" : "GAME OVER", Gfx.W / 2, y + 110, 80, newBest ? Gfx.GREEN : Gfx.RED, Paint.Align.CENTER, true);
            g.textFa(c, newBest ? "رکورد جدید!" : "بازی تمام شد", Gfx.W / 2, y + 180, 44, Gfx.WHITE);
            g.text(c, String.format(Locale.US, "%.0f m", score()), Gfx.W / 2, y + 275, 80, Gfx.YELLOW, Paint.Align.CENTER, true);
            if (now - stateT > 1.2)
                g.text(c, "Flick up to play again", Gfx.W / 2, y + 355, 36, Gfx.WHITE, Paint.Align.CENTER, true);
        }
        g.text(c, "Flick UP = jump   OK = jump   BACK = game list", Gfx.W / 2, Gfx.H - 24, 26, Color.rgb(230, 240, 220), Paint.Align.CENTER, false);
    }

    /** Screen x of a world column at road depth d (0 = far edge, 1 = near edge): perspective around VPX. */
    private static float depthX(float x, float d) {
        float k = FAR_K + (NEAR_K - FAR_K) * d;
        return VPX + (x - VPX) * k;
    }

    private static float depthY(float d) { return ROAD_TOP + (ROAD_BOT - ROAD_TOP) * d; }

    private static int hash(long seed) { return (int) ((seed * 2654435761L >>> 8) & 0xFFFF); }

    /** A 2.5D dirt road seen slightly from above: far grass verge, road surface with perspective seams
     *  and pebbles, near grass verge, and the cut-away soil face of the ground slab below it. */
    private void drawGround(Canvas c) {
        float dist = (float) distance;
        p.setStyle(Paint.Style.FILL);
        // road surface: lighter far away, darker up close
        p.setColor(Color.BLACK);
        p.setShader(new LinearGradient(0, ROAD_TOP, 0, ROAD_BOT, Color.rgb(226, 196, 146), Color.rgb(192, 150, 98), Shader.TileMode.CLAMP));
        c.drawRect(0, ROAD_TOP, Gfx.W, ROAD_BOT, p);
        p.setShader(null);
        // wheel ruts along the road (darker bands) give the depth
        p.setColor(Color.argb(28, 90, 50, 20));
        c.drawRect(0, depthY(0.22f), Gfx.W, depthY(0.30f), p);
        c.drawRect(0, depthY(0.70f), Gfx.W, depthY(0.80f), p);
        // perspective seams: each one is a straight line from the far edge to the near edge
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(3);
        p.setColor(Color.argb(45, 110, 70, 30));
        float seam = 150, off = dist % seam;
        for (int i = -2; i < 16; i++) {
            float x = i * seam - off;
            c.drawLine(depthX(x, 0), ROAD_TOP, depthX(x, 1), ROAD_BOT, p);
        }
        p.setStyle(Paint.Style.FILL);
        // pebbles at random depths: size and scroll follow the depth
        float cell = 90, coff = dist % cell;
        long base = (long) Math.floor(dist / cell);
        for (int i = -2; i < 25; i++) {
            int k = hash(base + i);
            if ((k & 3) == 0) continue;
            float d = (k >> 2 & 63) / 63f;
            float x = depthX(i * cell - coff + (k >> 8 & 63), d), y = depthY(d);
            float rad = 3 + 4 * d;
            p.setColor(Color.argb(70, 80, 50, 20));
            rect.set(x - rad, y - rad * 0.2f, x + rad * 1.3f, y + rad * 0.7f);
            c.drawOval(rect, p);
            p.setColor((k & 4) == 0 ? Color.rgb(170, 140, 110) : Color.rgb(205, 180, 150));
            rect.set(x - rad, y - rad * 0.7f, x + rad, y + rad * 0.3f);
            c.drawOval(rect, p);
        }
        // far verge: grass edge where the road meets the meadow
        p.setColor(Color.rgb(84, 156, 72));
        c.drawRect(0, ROAD_TOP - 4, Gfx.W, ROAD_TOP + 5, p);
        drawTufts(c, dist, 0, ROAD_TOP + 5, 0.75f, false);
        // near verge and the soil face of the ground slab
        float vb = ROAD_BOT + 20;
        p.setColor(Color.rgb(96, 170, 80));
        c.drawRect(0, ROAD_BOT, Gfx.W, vb, p);
        p.setColor(Color.BLACK);
        p.setShader(new LinearGradient(0, vb, 0, Gfx.H, Color.rgb(140, 100, 64), Color.rgb(96, 66, 42), Shader.TileMode.CLAMP));
        c.drawRect(0, vb, Gfx.W, Gfx.H, p);
        p.setShader(null);
        p.setColor(Color.argb(90, 40, 25, 10));                      // shade right under the grass lip
        c.drawRect(0, vb, Gfx.W, vb + 10, p);
        float soff = (dist * NEAR_K) % 220;
        long sb = (long) Math.floor(dist * NEAR_K / 220);
        for (int i = -1; i < 11; i++) {                              // stones in the soil face
            int k = hash(sb + i + 7777);
            float x = i * 220 - soff + (k & 127), y = vb + 40 + (k >> 7 & 63) * 1.4f;
            p.setColor(Color.rgb(120, 86, 56));
            rect.set(x - 14, y - 8, x + 14, y + 8);
            c.drawOval(rect, p);
        }
        drawTufts(c, dist * NEAR_K, 1, ROAD_BOT + 4, 1.15f, true);
    }

    /** Grass tufts (and some flowers) along a verge, scrolled at that depth. */
    private void drawTufts(Canvas c, float dist, int salt, float y, float s, boolean flowers) {
        float step = 160, off = dist % step;
        long base = (long) Math.floor(dist / step);
        for (int i = -1; i < 14; i++) {
            float x = i * step - off;
            int k = hash(base + i + salt * 99991L) & 7;
            p.setColor(Color.rgb(70, 140, 60));
            path.reset();
            path.moveTo(x, y + 4);
            path.lineTo(x + 6 * s, y - 16 * s);
            path.lineTo(x + 12 * s, y + 4);
            path.lineTo(x + 18 * s, y - 12 * s);
            path.lineTo(x + 24 * s, y + 4);
            path.close();
            c.drawPath(path, p);
            if (flowers && k < 3) {
                p.setColor(k == 0 ? Color.rgb(255, 120, 150) : k == 1 ? Color.rgb(255, 230, 90) : Color.WHITE);
                c.drawCircle(x + 70, y + 6, 7, p);
                p.setColor(Color.rgb(255, 200, 60));
                c.drawCircle(x + 70, y + 6, 3, p);
            }
        }
    }

    /** Where an obstacle sprite's bottom edge sits: the arch straddles the lane, others sit just in front. */
    private static float spriteBottom(Rock r) { return r.kind == ARCH ? GROUND + r.h * ARCH_SINK : GROUND + 14; }

    private void drawRock(Canvas c, Rock r) {
        float l = r.x, t = GROUND - r.h, rr = r.x + r.w;
        p.setStyle(Paint.Style.FILL);
        p.setColor(Color.argb(60, 0, 0, 0));
        float sb = spriteBottom(r);
        if (r.kind == ARCH) {                                        // a shadow under each foot, at its own depth
            float farY = sb - r.h * ARCH_FAR_FOOT;
            rect.set(l - 4, farY - 16, l + r.w * 0.46f, farY + 6);
            c.drawOval(rect, p);
            rect.set(l + r.w * 0.6f, sb - 26, rr + 10, sb + 4);
        } else {                                                     // the base covers some road depth
            rect.set(l - 4, sb - 40, rr + 14, sb + 4);
        }
        c.drawOval(rect, p);
        Bitmap bm = obstacleBmp[r.kind];
        if (r.kind == CHEST) {                                       // golden glow so it reads as a prize
            float pulse = (float) (0.8 + 0.2 * Math.sin(lastNow * 6));
            p.setColor(Color.argb((int) (90 * pulse), 255, 220, 90));
            c.drawCircle(l + r.w / 2, sb - r.h * 0.5f, r.h * 0.75f * pulse, p);
        }
        if (bm != null) {
            dst.set(l, sb - r.h, rr, sb);
            c.drawBitmap(bm, null, dst, bmpPaint);
            return;
        }
        if (r.kind == 2) {                                           // bush with thorns
            p.setColor(Color.rgb(50, 120, 60));
            c.drawCircle(l + r.w * 0.3f, GROUND - r.h * 0.45f, r.h * 0.45f, p);
            c.drawCircle(l + r.w * 0.7f, GROUND - r.h * 0.5f, r.h * 0.5f, p);
            p.setColor(Color.rgb(70, 150, 75));
            c.drawCircle(l + r.w * 0.55f, GROUND - r.h * 0.7f, r.h * 0.32f, p);
            p.setColor(Color.rgb(220, 60, 70));
            c.drawCircle(l + r.w * 0.35f, GROUND - r.h * 0.55f, 6, p);
            c.drawCircle(l + r.w * 0.72f, GROUND - r.h * 0.35f, 6, p);
            return;
        }
        int base = r.kind == 0 ? Color.rgb(140, 132, 125) : Color.rgb(160, 120, 95);
        path.reset();
        path.moveTo(l, GROUND + 2);
        path.quadTo(l - 4, t + r.h * 0.3f, l + r.w * 0.3f, t);
        path.quadTo(l + r.w * 0.6f, t - 12, rr - 6, t + r.h * 0.25f);
        path.quadTo(rr + 6, t + r.h * 0.6f, rr, GROUND + 2);
        path.close();
        p.setColor(Color.BLACK);                                     // opaque: the shader takes the paint's alpha
        p.setShader(new LinearGradient(l, t, rr, GROUND, base, darker(base, 0.6f), Shader.TileMode.CLAMP));
        c.drawPath(path, p);
        p.setShader(null);
        p.setColor(Color.argb(90, 255, 255, 255));
        c.drawCircle(l + r.w * 0.35f, t + r.h * 0.25f, r.w * 0.12f, p);
        if (r.kind == 0) {
            p.setColor(Color.rgb(110, 160, 80));                     // moss
            rect.set(l + r.w * 0.2f, t - 2, l + r.w * 0.7f, t + 12);
            c.drawOval(rect, p);
        }
    }

    private final android.graphics.Rect srcR = new android.graphics.Rect();

    /** Redraws the arch's right (nearer) pillar on top of Milo. */
    private void drawArchFront(Canvas c, Rock r) {
        Bitmap bm = obstacleBmp[ARCH];
        if (bm == null) return;
        float fx0 = 0.575f, fy0 = 0.4f;
        srcR.set((int) (bm.getWidth() * fx0), (int) (bm.getHeight() * fy0), bm.getWidth(), bm.getHeight());
        float sb = spriteBottom(r), t = sb - r.h;
        dst.set(r.x + r.w * fx0, t + r.h * fy0, r.x + r.w, sb);
        c.drawBitmap(bm, srcR, dst, bmpPaint);
    }

    private void drawStar(Canvas c, double now, Star s) {
        float y = s.y + (float) Math.sin(now * 4 + s.x * 0.01) * 10;
        float r = 34 * (float) (1 + 0.08 * Math.sin(now * 7));
        p.setStyle(Paint.Style.FILL);
        p.setColor(Color.argb(70, 255, 230, 120));
        c.drawCircle(s.x, y, r * 1.9f, p);
        path.reset();
        for (int i = 0; i < 10; i++) {
            double a = now * 1.5 + i * Math.PI / 5 - Math.PI / 2;
            float rad = i % 2 == 0 ? r : r * 0.48f;
            float px = s.x + (float) Math.cos(a) * rad, py = y + (float) Math.sin(a) * rad;
            if (i == 0) path.moveTo(px, py); else path.lineTo(px, py);
        }
        path.close();
        p.setColor(Color.rgb(255, 212, 70));
        c.drawPath(path, p);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(4);
        p.setColor(Color.rgb(235, 150, 30));
        c.drawPath(path, p);
    }

    /** A grumpy blue bird with flapping wings, diving from the sky. */
    private void drawBird(Canvas c, double now, Bird b) {
        float x = b.x, y = b.y;
        double flap = Math.sin(now * 18 + b.flap);
        p.setStyle(Paint.Style.FILL);
        p.setColor(Color.argb(50, 0, 0, 0));                         // shadow on the ground
        float sh = Math.max(0.3f, 1 - (GROUND - y) / 900);
        rect.set(x - 40 * sh, GROUND - 5, x + 40 * sh, GROUND + 7);
        c.drawOval(rect, p);
        c.save();
        float dive = (b.x > CAT_X ? 1 : -1) * 18;                    // head down while diving, up after
        c.rotate(dive, x, y);
        int body = Color.rgb(70, 90, 160), dark = Color.rgb(45, 58, 110);
        p.setColor(dark);                                            // back wing
        path.reset();
        path.moveTo(x + 4, y - 6);
        path.quadTo(x + 30, y - 40 - (float) flap * 34, x + 56, y - 10 - (float) flap * 40);
        path.quadTo(x + 30, y - 4, x + 4, y + 4);
        c.drawPath(path, p);
        p.setColor(body);
        rect.set(x - 40, y - 24, x + 36, y + 24);
        c.drawOval(rect, p);
        path.reset();                                                // tail
        path.moveTo(x + 30, y - 6);
        path.lineTo(x + 62, y - 18);
        path.lineTo(x + 60, y + 10);
        path.close();
        c.drawPath(path, p);
        p.setColor(Color.rgb(200, 215, 240));                        // belly
        rect.set(x - 30, y, x + 20, y + 22);
        c.drawOval(rect, p);
        p.setColor(Color.rgb(255, 170, 40));                         // beak
        path.reset();
        path.moveTo(x - 36, y - 6);
        path.lineTo(x - 62, y + 2);
        path.lineTo(x - 36, y + 8);
        path.close();
        c.drawPath(path, p);
        p.setColor(Color.WHITE);                                     // angry eye
        c.drawCircle(x - 20, y - 8, 9, p);
        p.setColor(Color.rgb(20, 20, 30));
        c.drawCircle(x - 23, y - 7, 4.5f, p);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(4);
        c.drawLine(x - 32, y - 20, x - 10, y - 14, p);
        p.setStyle(Paint.Style.FILL);
        p.setColor(body);                                            // front wing
        path.reset();
        path.moveTo(x - 6, y - 4);
        path.quadTo(x + 14, y - 46 - (float) flap * 40, x + 40, y - 20 - (float) flap * 46);
        path.quadTo(x + 18, y + 2, x - 6, y + 6);
        c.drawPath(path, p);
        c.restore();
    }

    /** Milo seen from the side, running right: legs cycle, body bobs, tail streams, squash on landing. */
    private void drawMilo(Canvas c, double now) {
        float x = CAT_X, y = catY;
        boolean ground = onGround(), running = state == RUN && ground;
        boolean hurt = now < hurtUntil, sad = state == OVER;
        int fur = hurt ? Color.rgb(245, 140, 120) : Color.rgb(232, 168, 124);
        int furDark = Color.rgb(196, 124, 88), belly = Color.rgb(250, 222, 196), line = Color.rgb(150, 92, 66), ink = Color.rgb(33, 40, 58);

        float h = GROUND - y;                                        // shadow shrinks while in the air
        float sh = Math.max(0.35f, 1 - h / 600);
        p.setStyle(Paint.Style.FILL);
        p.setColor(Color.argb(70, 0, 0, 0));
        rect.set(x - 48 * sh, GROUND - 6, x + 48 * sh, GROUND + 8);
        c.drawOval(rect, p);

        float bob = running ? (float) -Math.abs(Math.sin(runPhase)) * 7 : (state == READY ? (float) Math.sin(now * 2.5) * 2 : 0);
        float tilt = ground ? 0 : Math.max(-14, Math.min(12, vy / 90));
        double sq = now - landT;
        float squash = sq < 0.25 ? (float) (Math.sin(sq / 0.25 * Math.PI) * 0.22) : 0;
        if (!ground && vy < 0) squash = -0.12f;                      // stretched on the way up

        c.save();
        c.translate(x, y + bob);
        c.rotate(tilt);
        c.scale(1 + squash * 0.6f, 1 - squash);

        // tail
        float wave = (float) Math.sin(now * (running ? 14 : 4));
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeWidth(15);
        p.setColor(furDark);
        path.reset();
        path.moveTo(-36, -48);
        if (running || !ground) path.quadTo(-70, -60 + wave * 8, -92, -74 + wave * 14);
        else path.quadTo(-72, -40, -70, -86 + wave * 6);
        c.drawPath(path, p);
        p.setStrokeWidth(10);
        p.setColor(fur);
        c.drawPath(path, p);

        // legs (back pair first, front pair on top)
        p.setStrokeWidth(14);
        for (int pass = 0; pass < 2; pass++) {
            p.setColor(pass == 0 ? furDark : fur);
            for (int leg = 0; leg < 2; leg++) {
                float hx = leg == 0 ? -24 : 22;
                double ph = runPhase + (leg == 0 ? 0 : Math.PI) + (pass == 0 ? 0.6 : 0);
                float fx2, fy2;
                if (!ground && state == RUN) { fx2 = hx + (leg == 0 ? -18 : 18); fy2 = -16; }      // tucked jump
                else if (running) { fx2 = hx + (float) Math.sin(ph) * 22; fy2 = -2 - (float) Math.max(0, Math.cos(ph)) * 14; }
                else { fx2 = hx + (pass == 0 ? -4 : 4); fy2 = -2; }
                c.drawLine(hx, -30, fx2, fy2, p);
            }
        }
        p.setStrokeCap(Paint.Cap.BUTT);

        // body
        p.setStyle(Paint.Style.FILL);
        p.setColor(fur);
        rect.set(-48, -70, 40, -24);
        c.drawOval(rect, p);
        p.setColor(belly);
        rect.set(-28, -46, 30, -24);
        c.drawOval(rect, p);
        p.setColor(furDark);                                         // stripes
        for (int i = 0; i < 3; i++) {
            rect.set(-30 + i * 16, -70, -22 + i * 16, -56);
            c.drawOval(rect, p);
        }

        // head
        float hx = 42, hy = -84;
        for (int side = 0; side < 2; side++) {                       // ears
            float ex = hx + (side == 0 ? -14 : 10);
            p.setColor(fur);
            path.reset();
            path.moveTo(ex - 12, hy - 18);
            path.lineTo(ex - 2 + (side == 0 && running ? -6 : 0), hy - 50);
            path.lineTo(ex + 12, hy - 20);
            path.close();
            c.drawPath(path, p);
            p.setColor(Color.rgb(245, 170, 170));
            path.reset();
            path.moveTo(ex - 6, hy - 22);
            path.lineTo(ex - 2, hy - 40);
            path.lineTo(ex + 6, hy - 23);
            path.close();
            c.drawPath(path, p);
        }
        p.setColor(fur);
        c.drawCircle(hx, hy, 32, p);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(3);
        p.setColor(line);
        c.drawCircle(hx, hy, 32, p);
        p.setStyle(Paint.Style.FILL);
        p.setColor(belly);                                           // muzzle
        rect.set(hx + 6, hy + 2, hx + 34, hy + 22);
        c.drawOval(rect, p);
        p.setColor(Color.argb(110, 255, 120, 130));
        c.drawCircle(hx + 4, hy + 12, 7, p);
        p.setColor(Color.rgb(200, 95, 100));                         // nose
        c.drawCircle(hx + 31, hy + 6, 5, p);
        // eye
        float ex = hx + 14, ey = hy - 8;
        if (hurt || sad) {
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(4);
            p.setColor(ink);
            c.drawLine(ex - 6, ey - 6, ex + 6, ey + 6, p);
            c.drawLine(ex - 6, ey + 6, ex + 6, ey - 6, p);
        } else if (now < blinkUntil) {
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(4);
            p.setColor(ink);
            c.drawLine(ex - 7, ey, ex + 7, ey, p);
        } else {
            p.setStyle(Paint.Style.FILL);
            p.setColor(Color.WHITE);
            rect.set(ex - 8, ey - 10, ex + 8, ey + 10);
            c.drawOval(rect, p);
            p.setColor(ink);
            float look = !ground && vy < 0 ? -3 : 0;
            c.drawCircle(ex + 3, ey + look, 5.5f, p);
            p.setColor(Color.WHITE);
            c.drawCircle(ex + 1.5f, ey - 2.5f + look, 2, p);
        }
        // mouth: open when jumping or hurt, smile otherwise
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(3);
        p.setColor(line);
        if (!ground || hurt) {
            p.setStyle(Paint.Style.FILL);
            p.setColor(Color.rgb(120, 40, 50));
            c.drawCircle(hx + 22, hy + 17, 5, p);
        } else {
            rect.set(hx + 16, hy + 8, hx + 30, hy + 18);
            c.drawArc(rect, 20, 140, false, p);
        }
        p.setStrokeWidth(2);                                         // whiskers
        p.setColor(Color.rgb(120, 85, 66));
        c.drawLine(hx + 24, hy + 10, hx + 50, hy + 4, p);
        c.drawLine(hx + 24, hy + 13, hx + 50, hy + 16, p);
        c.restore();

        if (hurt) {                                                  // dizzy stars
            for (int i = 0; i < 3; i++) {
                double a = now * 6 + i * 2.09;
                float sx = x + 40 + (float) Math.cos(a) * 44, sy = y - 150 + (float) Math.sin(a) * 12;
                path.reset();
                for (int k = 0; k < 10; k++) {
                    double aa = a + k * Math.PI / 5;
                    float rad = k % 2 == 0 ? 11 : 5;
                    if (k == 0) path.moveTo(sx + (float) Math.cos(aa) * rad, sy + (float) Math.sin(aa) * rad);
                    else path.lineTo(sx + (float) Math.cos(aa) * rad, sy + (float) Math.sin(aa) * rad);
                }
                path.close();
                p.setStyle(Paint.Style.FILL);
                p.setColor(Gfx.YELLOW);
                c.drawPath(path, p);
            }
        }
    }
}
