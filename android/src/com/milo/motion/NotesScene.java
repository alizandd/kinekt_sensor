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

import java.util.Locale;
import java.util.Random;

/**
 * Milo Notes: an ear-training / singing game for the Milo X microphone.
 * The TV plays a note of the C major scale (Do Re Mi...), the player sings or hums it back.
 * A tuner shows "a bit higher / lower"; holding the note in tune earns a star. Any octave
 * counts. The mic is ignored while the TV plays the note, so the speaker cannot answer.
 * The note set grows: Do Re Mi, then Fa Sol, then La Si. OK = start / hear the note again.
 */
public final class NotesScene implements Scene {
    private static final int READY = 0, LISTEN = 1, SING = 2, GOOD = 3;
    private static final double TONE_S = 1.3, ECHO_S = 0.35, HOLD_S = 0.8, REPLAY_S = 10;
    private static final int[] BLACK_CLASS = {1, 3, 6, 8, 10};
    private static final int[] BLACK_AFTER = {0, 1, 3, 4, 5};     // white key index each black key follows

    private final SharedPreferences prefs;
    private final TonePlayer tone = new TonePlayer();
    private final VoiceLevel voice = new VoiceLevel();
    private final PitchTracker tracker = new PitchTracker();
    private final Random rng = new Random();
    private int state = READY, target = 0, stars = 0, best;
    private double stateT = 0, lastUpdate = -10, lastMicT = -10, hold = 0, cents = Double.NaN;
    private double heardHz = 0, replayAt = 0, listenFrom = 0;
    private boolean replayedOnce = false;
    private final GameFx fx = new GameFx();
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bmpPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Path path = new Path();
    private final RectF rr = new RectF();
    private static final RectF FULL = new RectF(0, 0, Gfx.W, Gfx.H);
    private Bitmap stage;
    private double voiceLv = 0, goodT = -10, lastNoteFx = 0;

    public NotesScene(SharedPreferences prefs) {
        this.prefs = prefs;
        best = prefs.getInt("notesBest", 0);
    }

    private int poolSize() { return stars < 4 ? 3 : stars < 9 ? 5 : 7; }
    private double tolerance() { return stars < 4 ? 50 : 40; }     // cents

    private void playTarget(double now) {
        tone.play(Notes.hz(60 + Notes.SCALE[target]), TONE_S);      // C4 octave
        listenFrom = now + TONE_S + ECHO_S;                          // no listening during the note + echo
        state = LISTEN;
        stateT = now;
        hold = 0;
        cents = Double.NaN;
    }

    private void nextNote(double now) {
        int n = poolSize(), prev = target;
        do { target = rng.nextInt(n); } while (n > 1 && target == prev && state != READY);
        replayedOnce = false;
        playTarget(now);
    }

    @Override public void onSample(Packet p, double t, AccelTools.LinearAccel la) { }

    @Override public void onMic(double rmsMv, double ppMv, double hz, double aper, double t) {
        double dt = lastMicT < 0 || t - lastMicT > 0.5 ? 0.04 : t - lastMicT;
        lastMicT = t;
        double lv = voice.update(rmsMv, dt);
        voiceLv = lv;
        if (state != SING || t < listenFrom) { tracker.reset(); heardHz = 0; return; }   // not while the TV plays
        heardHz = tracker.update(hz, aper, lv > 0.3);               // steady pitch, clearly louder than the room
        if (heardHz > 0) {
            double c = Notes.centsFromClass(heardHz, Notes.SCALE[target]);
            cents = Double.isNaN(cents) ? c : cents + (c - cents) * 0.4;  // steadier needle
            if (Math.abs(cents) <= tolerance()) hold += dt;
            else hold = Math.max(0, hold - dt * 0.5);
        } else {
            hold = Math.max(0, hold - dt * 0.25);                    // a breath does not reset it
        }
        if (hold >= HOLD_S) {
            state = GOOD;
            stateT = t;
            stars++;
            if (stars > best) { best = stars; prefs.edit().putInt("notesBest", best).apply(); }
            tone.play(Notes.hz(72 + Notes.SCALE[target]), 0.35);    // short "ding" an octave up
            goodT = t;
            SoundFx.shared().play(SoundFx.COMBO, 0.6f);              // (the mic is ignored outside SING)
            for (int i = 0; i < 3; i++)
                fx.burst(600 + i * 360, 300, 26, 200, 600, 1.5, 9, new int[]{Color.rgb(255, 92, 110), Color.rgb(255, 212, 70),
                        Color.rgb(95, 211, 141), Color.rgb(110, 170, 255)}, false, 500, 220);
            fx.popup(Gfx.W / 2, 250, t, "+1 ★", Gfx.YELLOW, 64);
        }
    }

    @Override public void onOk(double now) {
        if (state == READY) { stars = 0; nextNote(now); }
        else if (state == SING || state == LISTEN) { playTarget(now); }
        else if (state == GOOD) { nextNote(now); }
    }

    @Override public void update(double now, double dt) {
        fx.update(now, Math.min(dt, 0.05));
        if (state == SING && heardHz > 0 && Math.abs(cents) <= tolerance() && now - lastNoteFx > 0.18) {
            lastNoteFx = now;                                        // music notes float up while in tune
            fx.particle(330 + fx.rng.nextGaussian() * 10, 560, 40 + fx.rng.nextGaussian() * 40, -160 - fx.rng.nextDouble() * 80,
                    1.4, 14, Color.rgb(255, 220, 110), true, -20);
        }
        if (now - lastUpdate > 0.5) {                                // (re)opened from the game list
            tone.stop();
            state = READY;
            stateT = now;
        }
        lastUpdate = now;
        if (state == LISTEN && now >= listenFrom) {
            state = SING;
            stateT = now;
            replayAt = now + REPLAY_S;
        }
        if (state == SING && !replayedOnce && now >= replayAt && hold < 0.2) {
            replayedOnce = true;                                     // stuck: hear it once more
            playTarget(now);
        }
        if (state == GOOD && now - stateT > 1.3) nextNote(now);
    }

    // ---------------- drawing ----------------
    private void buildStage() {
        stage = Bitmap.createBitmap(960, 540, Bitmap.Config.ARGB_8888);
        Canvas b = new Canvas(stage);
        b.scale(0.5f, 0.5f);
        p.setStyle(Paint.Style.FILL);
        p.setColor(Color.BLACK);
        p.setShader(new LinearGradient(0, 0, 0, Gfx.H, Color.rgb(30, 14, 40), Color.rgb(14, 8, 22), Shader.TileMode.CLAMP));
        b.drawRect(0, 0, Gfx.W, Gfx.H, p);
        p.setShader(new LinearGradient(0, 640, 0, Gfx.H, Color.rgb(120, 70, 40), Color.rgb(60, 32, 20), Shader.TileMode.CLAMP));
        b.drawRect(0, 640, Gfx.W, Gfx.H, p);                                 // wooden stage
        p.setShader(null);
        p.setColor(Color.argb(50, 0, 0, 0));
        for (int x = 0; x < Gfx.W; x += 120) b.drawRect(x, 640, x + 3, Gfx.H, p);
        p.setShader(new RadialGradient(Gfx.W / 2, 700, 760, Color.argb(110, 255, 240, 200), Color.argb(0, 255, 240, 200), Shader.TileMode.CLAMP));
        b.drawRect(0, 0, Gfx.W, Gfx.H, p);                                   // spotlight pool
        p.setShader(null);
        for (int side = 0; side < 2; side++) {                              // red velvet curtains with folds
            for (int k = 0; k < 6; k++) {
                float x = side == 0 ? k * 46 : Gfx.W - (k + 1) * 46;
                p.setShader(new LinearGradient(x, 0, x + 46, 0, Color.rgb(120, 10, 30), Color.rgb(200, 30, 50), Shader.TileMode.MIRROR));
                path.reset();
                path.moveTo(x, 0);
                path.lineTo(x + 46, 0);
                path.lineTo(x + 46 + (side == 0 ? -k * 6 : k * 6), Gfx.H);
                path.lineTo(x + (side == 0 ? -k * 6 : k * 6), Gfx.H);
                path.close();
                b.drawPath(path, p);
            }
        }
        p.setShader(new LinearGradient(0, 0, 0, 110, Color.rgb(200, 30, 50), Color.rgb(110, 8, 26), Shader.TileMode.CLAMP));
        for (int k = 0; k < 16; k++) {                                       // top valance (scallops)
            b.drawCircle(k * 128 + 64, 40, 80, p);
        }
        p.setShader(null);
        p.setColor(Color.rgb(230, 180, 60));
        b.drawRect(0, 0, Gfx.W, 12, p);
    }

    @Override public void drawBackground(Canvas c, double now, Gfx g) {
        if (stage == null) buildStage();
        c.drawBitmap(stage, null, FULL, bmpPaint);
    }

    @Override public void draw(Canvas c, double now, Gfx g) {
        boolean micLive = now - lastMicT < 1.0;
        g.text(c, "MILO NOTES", 42, 162, 46, Color.argb(150, 0, 0, 0), Paint.Align.LEFT, true);
        g.text(c, "MILO NOTES", 40, 160, 46, Gfx.WHITE, Paint.Align.LEFT, true);
        float bump = (float) Math.max(0, 1 - (now - goodT) / 0.4);
        fx.topBar(c, g, now, -1, 0, "★ " + stars, "best " + best, bump);
        drawSinger(c, now);

        if (state == READY) {
            g.panel(c, 520, 260, Gfx.W - 420, 650, Color.argb(200, 30, 14, 40), 32);
            g.text(c, "Listen, then sing it back", Gfx.W / 2 + 50, 350, 54, Gfx.YELLOW, Paint.Align.CENTER, true);
            g.textFa(c, "به نت گوش کن، بعد همان را با صدایت بخوان", Gfx.W / 2 + 50, 420, 40, Gfx.WHITE);
            g.text(c, "Do Re Mi first, more notes as you get stars. Any octave is fine.",
                    Gfx.W / 2 + 50, 480, 26, Gfx.MUTED, Paint.Align.CENTER, false);
            float pulse = (float) (1 + 0.05 * Math.sin(now * 5));
            g.text(c, "Press OK to start", Gfx.W / 2 + 50, 570, 46 * pulse, Gfx.GREEN, Paint.Align.CENTER, true);
            g.textFa(c, "برای شروع OK بزن", Gfx.W / 2 + 50, 625, 34, Gfx.WHITE);
        } else {
            // the note to sing, big, in a glowing bubble
            int col = state == GOOD ? Gfx.GREEN : Gfx.YELLOW;
            float pop = state == GOOD ? (float) GameFx.easeOutBack(Math.min(1, (now - goodT) / 0.35)) * 0.15f + 1 : 1;
            p.setStyle(Paint.Style.FILL);
            p.setColor(GameFx.withAlpha(col, 50));
            c.drawCircle(Gfx.W / 2 + 50, 300, 120 * pop, p);
            p.setColor(Color.argb(170, 20, 10, 30));
            c.drawCircle(Gfx.W / 2 + 50, 300, 100 * pop, p);
            g.textFa(c, Notes.SOLFEGE_FA[target], Gfx.W / 2 + 50, 335, 110 * pop, col);
            g.text(c, Notes.SOLFEGE[target] + "  (" + Notes.LETTER[target] + ")", Gfx.W / 2 + 50, 450, 38, Gfx.WHITE,
                    Paint.Align.CENTER, true);
            drawStatus(c, g, now);
            drawTuner(c, g);
        }
        drawKeyboard(c, g);
        fx.draw(c, now);
        fx.drawPopups(c, now, g);
        if (!micLive) {
            g.text(c, "No microphone signal from Milo X", Gfx.W / 2, 230, 34, Gfx.RED, Paint.Align.CENTER, true);
        }
        g.text(c, "Sing = answer   OK = hear the note again   BACK = game list", Gfx.W / 2, Gfx.H - 24, 26,
                Color.rgb(230, 210, 200), Paint.Align.CENTER, false);
    }

    /** Milo on the stage with a microphone; his mouth opens with the voice. */
    private void drawSinger(Canvas c, double now) {
        float x = 300, y = 520 + (float) Math.sin(now * 2) * 4;
        boolean happy = state == GOOD;
        p.setStyle(Paint.Style.FILL);
        p.setColor(Color.argb(80, 0, 0, 0));
        rr.set(x - 90, 690, x + 90, 720);
        c.drawOval(rr, p);
        p.setColor(Color.rgb(196, 124, 88));                                 // body
        rr.set(x - 60, y + 40, x + 60, y + 190);
        c.drawOval(rr, p);
        p.setColor(Color.rgb(250, 222, 196));
        rr.set(x - 32, y + 70, x + 32, y + 175);
        c.drawOval(rr, p);
        p.setColor(Color.rgb(230, 60, 80));                                  // bow tie
        path.reset();
        path.moveTo(x, y + 52);
        path.lineTo(x - 26, y + 38);
        path.lineTo(x - 26, y + 66);
        path.close();
        path.moveTo(x, y + 52);
        path.lineTo(x + 26, y + 38);
        path.lineTo(x + 26, y + 66);
        path.close();
        c.drawPath(path, p);
        Gfx.drawCatStatic(c, p, path, rr, x, y - 10, 3.6f, happy, false);
        float open = (float) Math.min(1, voiceLv / 1.2) * (state == SING ? 1 : 0.2f);
        if (open > 0.1f && !happy) {
            p.setColor(Color.rgb(120, 40, 50));
            rr.set(x - 9 * open - 4, y + 22, x + 9 * open + 4, y + 26 + 20 * open);
            c.drawOval(rr, p);
        }
        // microphone on a stand
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(8);
        p.setColor(Color.rgb(150, 155, 170));
        c.drawLine(x + 110, y + 60, x + 110, 700, p);
        c.drawLine(x + 110, y + 60, x + 60, y + 30, p);
        p.setStyle(Paint.Style.FILL);
        p.setColor(Color.rgb(60, 62, 75));
        rr.set(x + 36, y + 2, x + 76, y + 46);
        c.drawOval(rr, p);
        p.setColor(Color.argb(90, 255, 255, 255));
        c.drawCircle(x + 50, y + 16, 8, p);
    }

    private void drawStatus(Canvas c, Gfx g, double now) {
        String en, fa;
        int col = Gfx.WHITE;
        if (state == LISTEN) { en = "Listen..."; fa = "گوش کن..."; col = Gfx.BLUE; }
        else if (state == GOOD) { en = "Well done!"; fa = "آفرین!"; col = Gfx.GREEN; }
        else if (heardHz <= 0) { en = "Now sing it, close to Milo X"; fa = "حالا بخوان، Milo X را نزدیک دهانت بگیر"; }
        else if (cents < -tolerance()) { en = "A bit higher  ↑"; fa = "کمی بالاتر"; col = Gfx.YELLOW; }
        else if (cents > tolerance()) { en = "A bit lower  ↓"; fa = "کمی پایین‌تر"; col = Gfx.YELLOW; }
        else { en = "Yes! Hold it..."; fa = "همین! نگهش دار..."; col = Gfx.GREEN; }
        g.text(c, en, Gfx.W / 2 + 50, 520, 44, col, Paint.Align.CENTER, true);
        g.textFa(c, fa, Gfx.W / 2 + 50, 568, 34, Gfx.WHITE);
    }

    /** -200..+200 cents gauge, green band = in tune, needle = what you sing, bar = hold progress. */
    private void drawTuner(Canvas c, Gfx g) {
        float x0 = Gfx.W / 2 - 380, x1 = Gfx.W / 2 + 480, y = 600;
        float span = x1 - x0;
        g.panel(c, x0, y, x1, y + 40, Color.argb(140, 40, 60, 80), 12);
        float tol = (float) (tolerance() / 400 * span);
        float mid = (x0 + x1) / 2;
        g.panel(c, mid - tol, y, mid + tol, y + 40, Color.argb(200, 60, 150, 90), 10);
        if (state == SING && heardHz > 0 && !Double.isNaN(cents)) {
            float k = (float) Math.max(-200, Math.min(200, cents));
            float x = mid + k / 400 * span;
            g.p.setColor(Color.WHITE);
            c.drawRect(x - 5, y - 12, x + 5, y + 52, g.p);
        }
        float hp = (float) Math.min(1, hold / HOLD_S);
        g.panel(c, x0, y + 50, x0 + span * hp, y + 62, Gfx.GREEN, 6);
        g.text(c, "low", x0 - 14, y + 30, 26, Gfx.MUTED, Paint.Align.RIGHT, false);
        g.text(c, "high", x1 + 14, y + 30, 26, Gfx.MUTED, Paint.Align.LEFT, false);
    }

    private void drawKeyboard(Canvas c, Gfx g) {
        float kw = 150, kh = 250, x0 = (Gfx.W - 7 * kw) / 2 + 50, y0 = 720;
        int heardClass = heardHz > 0 && state != READY ? Notes.nearestClass(heardHz) : -1;
        boolean showTarget = state != READY;
        g.panel(c, x0 - 24, y0 - 30, x0 + 7 * kw + 24, y0 + kh + 24, Color.rgb(28, 18, 30), 20);   // piano body
        g.panel(c, x0 - 24, y0 - 30, x0 + 7 * kw + 24, y0 - 8, Color.rgb(170, 40, 60), 12);
        for (int i = 0; i < 7; i++) {
            float x = x0 + i * kw;
            int top = Color.WHITE, bottom = Color.rgb(214, 220, 232);
            if (showTarget && i == target) { top = state == GOOD ? Color.rgb(150, 240, 180) : Color.rgb(255, 230, 140); bottom = state == GOOD ? Gfx.GREEN : Gfx.YELLOW; }
            else if (heardClass == Notes.SCALE[i]) { top = Color.rgb(170, 210, 255); bottom = Gfx.BLUE; }
            boolean down = (showTarget && i == target && state == LISTEN) || heardClass == Notes.SCALE[i];
            float dy = down ? 6 : 0;
            rr.set(x + 4, y0 + dy, x + kw - 4, y0 + kh + dy);
            p.setStyle(Paint.Style.FILL);
            p.setColor(Color.BLACK);
            p.setShader(new LinearGradient(0, y0, 0, y0 + kh, top, bottom, Shader.TileMode.CLAMP));
            c.drawRoundRect(rr, 10, 10, p);
            p.setShader(null);
            p.setColor(Color.argb(40, 0, 0, 0));
            c.drawRect(x + 4, y0 + kh - 16 + dy, x + kw - 4, y0 + kh + dy, p);
            g.textFa(c, Notes.SOLFEGE_FA[i], x + kw / 2, y0 + kh - 62 + dy, 40, Color.rgb(30, 40, 60));
            g.text(c, Notes.SOLFEGE[i], x + kw / 2, y0 + kh - 22 + dy, 26, Color.rgb(70, 85, 110), Paint.Align.CENTER, true);
        }
        for (int b = 0; b < 5; b++) {
            float x = x0 + (BLACK_AFTER[b] + 1) * kw - 45;
            boolean on = heardClass == BLACK_CLASS[b];
            rr.set(x, y0, x + 90, y0 + kh * 0.58f);
            p.setColor(Color.BLACK);
            p.setShader(new LinearGradient(0, y0, 0, y0 + kh * 0.58f, on ? Color.rgb(140, 190, 255) : Color.rgb(70, 74, 90),
                    on ? Gfx.BLUE : Color.rgb(16, 18, 26), Shader.TileMode.CLAMP));
            c.drawRoundRect(rr, 8, 8, p);
            p.setShader(null);
            p.setColor(Color.argb(60, 255, 255, 255));
            c.drawRect(x + 12, y0 + 6, x + 20, y0 + kh * 0.5f, p);
        }
        if (heardClass >= 0) {
            g.text(c, String.format(Locale.US, "you: %s  %.0f Hz", Notes.nearestName(heardHz), heardHz),
                    x0 + 7 * kw, y0 - 44, 26, Gfx.MUTED, Paint.Align.RIGHT, false);
        }
    }
}
