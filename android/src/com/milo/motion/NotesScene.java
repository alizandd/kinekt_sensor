package com.milo.motion;

import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;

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
        }
    }

    @Override public void onOk(double now) {
        if (state == READY) { stars = 0; nextNote(now); }
        else if (state == SING || state == LISTEN) { playTarget(now); }
        else if (state == GOOD) { nextNote(now); }
    }

    @Override public void update(double now, double dt) {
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
    @Override public void draw(Canvas c, double now, Gfx g) {
        boolean micLive = now - lastMicT < 1.0;
        g.text(c, "MILO NOTES", 40, 160, 46, Gfx.WHITE, Paint.Align.LEFT, true);
        g.text(c, "★ " + stars, Gfx.W - 40, 160, 54, Gfx.YELLOW, Paint.Align.RIGHT, true);
        g.text(c, "best " + best, Gfx.W - 40, 205, 28, Gfx.MUTED, Paint.Align.RIGHT, false);

        if (state == READY) {
            g.text(c, "Listen to the note, then sing it back", Gfx.W / 2, 330, 52, Gfx.YELLOW, Paint.Align.CENTER, true);
            g.textFa(c, "به نت گوش کن، بعد همان را با صدایت بخوان", Gfx.W / 2, 400, 42, Gfx.WHITE);
            g.text(c, "Do Re Mi first, more notes as you get stars. Any octave is fine.",
                    Gfx.W / 2, 460, 30, Gfx.MUTED, Paint.Align.CENTER, false);
            g.text(c, "Press OK to start", Gfx.W / 2, 560, 44, Gfx.GREEN, Paint.Align.CENTER, true);
            g.textFa(c, "برای شروع OK بزن", Gfx.W / 2, 615, 36, Gfx.WHITE);
        } else {
            // the note to sing, big
            int col = state == GOOD ? Gfx.GREEN : Gfx.YELLOW;
            g.textFa(c, Notes.SOLFEGE_FA[target], Gfx.W / 2, 330, 120, col);
            g.text(c, Notes.SOLFEGE[target] + "  (" + Notes.LETTER[target] + ")", Gfx.W / 2, 395, 40, Gfx.WHITE,
                    Paint.Align.CENTER, true);
            drawStatus(c, g, now);
            drawTuner(c, g);
        }
        drawKeyboard(c, g);
        if (!micLive) {
            g.text(c, "No microphone signal from Milo X", Gfx.W / 2, 255, 34, Gfx.RED, Paint.Align.CENTER, true);
        }
        g.text(c, "Sing = answer   OK = hear the note again   BACK = game list", Gfx.W / 2, Gfx.H - 24, 26,
                Gfx.MUTED, Paint.Align.CENTER, false);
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
        g.text(c, en, Gfx.W / 2, 470, 44, col, Paint.Align.CENTER, true);
        g.textFa(c, fa, Gfx.W / 2, 520, 36, Gfx.WHITE);
    }

    /** -200..+200 cents gauge, green band = in tune, needle = what you sing, bar = hold progress. */
    private void drawTuner(Canvas c, Gfx g) {
        float x0 = Gfx.W / 2 - 480, x1 = Gfx.W / 2 + 480, y = 560;
        float span = x1 - x0;
        g.panel(c, x0, y, x1, y + 40, Color.argb(140, 40, 60, 80), 12);
        float tol = (float) (tolerance() / 400 * span);
        g.panel(c, Gfx.W / 2 - tol, y, Gfx.W / 2 + tol, y + 40, Color.argb(200, 60, 150, 90), 10);
        if (state == SING && heardHz > 0 && !Double.isNaN(cents)) {
            float k = (float) Math.max(-200, Math.min(200, cents));
            float x = Gfx.W / 2 + k / 400 * span;
            g.p.setColor(Color.WHITE);
            c.drawRect(x - 5, y - 12, x + 5, y + 52, g.p);
        }
        float hp = (float) Math.min(1, hold / HOLD_S);
        g.panel(c, x0, y + 56, x0 + span * hp, y + 70, Gfx.GREEN, 6);
        g.text(c, "low", x0 - 14, y + 30, 26, Gfx.MUTED, Paint.Align.RIGHT, false);
        g.text(c, "high", x1 + 14, y + 30, 26, Gfx.MUTED, Paint.Align.LEFT, false);
    }

    private void drawKeyboard(Canvas c, Gfx g) {
        float kw = 150, kh = 250, x0 = (Gfx.W - 7 * kw) / 2, y0 = 700;
        int heardClass = heardHz > 0 && state != READY ? Notes.nearestClass(heardHz) : -1;
        boolean showTarget = state != READY;
        for (int i = 0; i < 7; i++) {
            float x = x0 + i * kw;
            int fill = Color.rgb(236, 240, 246);
            if (showTarget && i == target) fill = state == GOOD ? Gfx.GREEN : Gfx.YELLOW;
            else if (heardClass == Notes.SCALE[i]) fill = Gfx.BLUE;
            g.panel(c, x + 4, y0, x + kw - 4, y0 + kh, fill, 10);
            g.textFa(c, Notes.SOLFEGE_FA[i], x + kw / 2, y0 + kh - 60, 40, Color.rgb(30, 40, 60));
            g.text(c, Notes.SOLFEGE[i], x + kw / 2, y0 + kh - 18, 26, Color.rgb(70, 85, 110), Paint.Align.CENTER, true);
        }
        for (int b = 0; b < 5; b++) {
            float x = x0 + (BLACK_AFTER[b] + 1) * kw - 45;
            int fill = heardClass == BLACK_CLASS[b] ? Gfx.BLUE : Color.rgb(28, 34, 48);
            g.panel(c, x, y0, x + 90, y0 + kh * 0.58f, fill, 8);
        }
        if (heardClass >= 0) {
            g.text(c, String.format(Locale.US, "you: %s  %.0f Hz", Notes.nearestName(heardHz), heardHz),
                    x0 + 7 * kw, y0 - 14, 26, Gfx.MUTED, Paint.Align.RIGHT, false);
        }
    }
}
