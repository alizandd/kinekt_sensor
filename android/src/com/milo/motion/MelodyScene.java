package com.milo.motion;

import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.util.Log;
import android.view.KeyEvent;

import java.util.Locale;

/**
 * Milo Melody: the notes of a song fall in 4 lanes, in order. Hit each one as it reaches the
 * line (remote arrows, or a flick of Milo X in that direction) and it plays, so the player
 * builds the tune note by note. A run of good hits brings in the band: bass, then chords,
 * then drums; a miss sends one layer home. Songs: public-domain tunes and one of our own.
 * Sounds are synthesized live (MusicSynth); rules and songs are in Melody (unit-tested).
 */
public final class MelodyScene implements Scene {
    private static final int SELECT = 0, PLAY = 1, DONE = 2;
    private static final float LANE_W = 160, LANE_GAP = 20, TOP = 200, HIT_Y = 900;
    private static final float LX0 = (Gfx.W - (4 * LANE_W + 3 * LANE_GAP)) / 2;
    private static final double FALL_S = 2.0;
    private static final float SPEED = (float) ((HIT_Y - TOP) / FALL_S);
    private static final int[] LANE_COL = {Color.rgb(255, 123, 114), Color.rgb(244, 201, 93),
            Color.rgb(95, 211, 141), Color.rgb(110, 170, 255)};
    private static final String[] ARROW = {"←", "↓", "↑", "→"};
    private static final String[] LAYER_EN = {"Melody", "Bass", "Chords", "Drums"};
    private static final String[] LAYER_FA = {"ملودی", "بیس", "آکورد", "درام"};
    private static final int MAX_PARTS = 160;

    private final SharedPreferences prefs;
    private final AirMouse air;
    private final MusicSynth synth = new MusicSynth();
    private final Melody.Band band = new Melody.Band();
    private final Melody.Flick flick = new Melody.Flick();
    private final Paint pt = new Paint(Paint.ANTI_ALIAS_FLAG);

    private int state = SELECT, sel = 0, score = 0, hits = 0, perfects = 0, next = 0, lastStars = 0;
    private boolean newBest = false;
    private Melody.Song song;
    private int[] res = new int[0];                 // 0 waiting, 1 good, 2 perfect, -1 missed
    private double lastUpdate = -10, stateT = 0, st = Double.NaN;
    private final double[] laneFlash = new double[4];
    private final boolean[] laneWrong = new boolean[4];
    private String popText = "";
    private int popColor = Color.WHITE;
    private double popT = -10;
    private String noteText = "", noteFa = "";
    private int noteLane = 0;
    private double noteT = -10;

    private final float[] px = new float[MAX_PARTS], py = new float[MAX_PARTS], pvx = new float[MAX_PARTS],
            pvy = new float[MAX_PARTS], plife = new float[MAX_PARTS];
    private final int[] pcol = new int[MAX_PARTS];
    private int nParts = 0;

    public MelodyScene(SharedPreferences prefs, AirMouse air) {
        this.prefs = prefs;
        this.air = air;
    }

    private void startSong(double now) {
        song = Melody.SONGS[sel];
        res = new int[song.midi.length];
        band.reset();
        synth.layer = 0;
        score = hits = perfects = next = 0;
        nParts = 0;
        popT = noteT = -10;
        state = PLAY;
        stateT = now;
        st = Double.NaN;
        synth.startSong(song);
    }

    private void finish(double now) {
        state = DONE;
        stateT = now;
        lastStars = Melody.stars(hits, song.midi.length);
        newBest = score > prefs.getInt("melodyBest" + sel, 0);
        SharedPreferences.Editor e = prefs.edit();
        if (newBest) e.putInt("melodyBest" + sel, score);
        if (lastStars > prefs.getInt("melodyStars" + sel, 0)) e.putInt("melodyStars" + sel, lastStars);
        e.apply();
    }

    // ---------------- input ----------------
    @Override public void onSample(Packet p, double t, AccelTools.LinearAccel la) { }

    @Override public void onOk(double now) {
        if (state == SELECT || (state == DONE && now - stateT > 0.8)) startSong(now);
    }

    @Override public boolean onKey(int code, boolean down) {
        int lane;
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_LEFT: lane = 0; break;
            case KeyEvent.KEYCODE_DPAD_DOWN: lane = 1; break;
            case KeyEvent.KEYCODE_DPAD_UP: lane = 2; break;
            case KeyEvent.KEYCODE_DPAD_RIGHT: lane = 3; break;
            default: return false;
        }
        if (!down) return true;
        double now = BleClient.now();
        if (state == PLAY) press(lane, now);
        else if (lane == 0 || lane == 3) {                             // choose a song
            int n = Melody.SONGS.length;
            sel = (sel + (lane == 0 ? n - 1 : 1)) % n;
            if (state == DONE) state = SELECT;
        }
        return true;
    }

    /** A press in a lane: the nearest waiting note of that lane inside the window is hit. */
    private void press(int lane, double now) {
        laneFlash[lane] = now;
        double t = clock(now);
        if (Double.isNaN(t)) return;
        int best = -1;
        double bestD = Melody.LATE_S;
        for (int i = next; i < res.length && song.time(i) < t + Melody.LATE_S; i++) {
            if (res[i] != 0 || song.lane[i] != lane) continue;
            double d = Math.abs(t - song.time(i));
            if (d <= bestD) { bestD = d; best = i; }
        }
        if (best < 0) {
            laneWrong[lane] = true;
            double near = 99;
            for (int i = Math.max(0, next - 2); i < res.length && i < next + 6; i++)
                if (song.lane[i] == lane) near = Math.min(near, Math.abs(t - song.time(i)));
            Log.d("MiloBle", String.format(Locale.US, "melody press lane %d: no note (nearest %.2f s)", lane, near));
            return;
        }
        Log.d("MiloBle", String.format(Locale.US, "melody hit lane %d dt %+.3f s", lane, t - song.time(best)));
        laneWrong[lane] = false;
        int j = Melody.judge(t - song.time(best));
        if (j == Melody.MISS) j = Melody.GOOD;                         // inside LATE_S: still a hit
        res[best] = j;
        hits++;
        if (j == Melody.PERFECT) perfects++;
        int before = band.layer;
        band.hit();
        synth.layer = band.layer;
        synth.note(MusicSynth.LEAD, song.midi[best] + 12, Math.max(0.3, song.len[best] * song.beatS()), 0.7);
        score += (int) Math.round((j == Melody.PERFECT ? 100 : 60) * (1 + 0.25 * band.layer));
        int k = Melody.solfege(song.midi[best]);
        noteText = Notes.SOLFEGE[k];
        noteFa = Notes.SOLFEGE_FA[k];
        noteLane = lane;
        noteT = now;
        if (band.layer > before) pop("+ " + LAYER_EN[band.layer] + "!", LANE_COL[lane], now);
        else pop(j == Melody.PERFECT ? "Perfect" : "Good", j == Melody.PERFECT ? Gfx.YELLOW : Gfx.GREEN, now);
        burst(laneX(lane), HIT_Y, LANE_COL[lane], j == Melody.PERFECT ? 22 : 12);
    }

    /** Song time as heard; if the audio never started, the game still runs on the frame clock. */
    private double clock(double now) {
        double t = synth.songTime();
        if (Double.isNaN(t) && now - stateT > 1.5) t = now - stateT - 1.5;
        return t;
    }

    private void pop(String s, int color, double now) {
        popText = s;
        popColor = color;
        popT = now;
    }

    // ---------------- simulation ----------------
    @Override public void update(double now, double dt) {
        if (now - lastUpdate > 0.5) {                                 // (re)opened from the game list
            synth.stopSong();
            state = SELECT;
            nParts = 0;
        }
        lastUpdate = now;
        synth.ping();
        dt = Math.min(dt, 0.05);

        double[] v = air.compute(now);
        int f = flick.update(v[0], v[1], now);
        if (f >= 0 && state == PLAY) press(f, now);

        if (state == PLAY) {
            st = clock(now);
            if (!Double.isNaN(st)) {
                while (next < res.length && (res[next] != 0 || st > song.time(next) + Melody.LATE_S)) {
                    if (res[next] == 0) {                             // passed the line unplayed
                        res[next] = -1;
                        band.miss();
                        synth.layer = band.layer;
                        synth.note(MusicSynth.THUD, 0, 0.2, 0.5);
                        pop("Miss", Gfx.RED, now);
                    }
                    next++;
                }
                if (next >= res.length && st > song.endTime() + 1.2) finish(now);
            }
        }

        for (int i = 0; i < nParts; ) {
            plife[i] -= dt;
            if (plife[i] <= 0) {
                nParts--;
                px[i] = px[nParts]; py[i] = py[nParts]; pvx[i] = pvx[nParts]; pvy[i] = pvy[nParts];
                plife[i] = plife[nParts]; pcol[i] = pcol[nParts];
                continue;
            }
            pvy[i] += 900 * dt;
            px[i] += pvx[i] * dt;
            py[i] += pvy[i] * dt;
            i++;
        }
    }

    private void burst(float x, float y, int color, int n) {
        for (int k = 0; k < n && nParts < MAX_PARTS; k++, nParts++) {
            double a = Math.random() * Math.PI * 2, s = 200 + Math.random() * 500;
            px[nParts] = x;
            py[nParts] = y;
            pvx[nParts] = (float) (Math.cos(a) * s);
            pvy[nParts] = (float) (Math.sin(a) * s - 350);
            plife[nParts] = (float) (0.4 + Math.random() * 0.4);
            pcol[nParts] = color;
        }
    }

    private static float laneX(int lane) { return LX0 + lane * (LANE_W + LANE_GAP) + LANE_W / 2; }

    // ---------------- drawing ----------------
    @Override public void draw(Canvas c, double now, Gfx g) {
        g.text(c, "MILO MELODY", 40, 160, 46, Gfx.WHITE, Paint.Align.LEFT, true);
        if (state == SELECT) {
            drawSelect(c, g);
        } else {
            drawLanes(c, g, now);
            drawBand(c, g);
            drawSide(c, g, now);
            if (state == DONE) drawDone(c, g);
        }
        for (int i = 0; i < nParts; i++) {
            pt.setColor(pcol[i]);
            pt.setAlpha((int) (255 * Math.min(1, plife[i] * 2.5)));
            c.drawCircle(px[i], py[i], 7, pt);
        }
        String help = state == PLAY ? "← ↓ ↑ → or flick Milo X = play the note   BACK = game list"
                : "← → choose a song   OK = play   BACK = game list";
        g.text(c, help, Gfx.W / 2, Gfx.H - 24, 26, Gfx.MUTED, Paint.Align.CENTER, false);
    }

    private void drawSelect(Canvas c, Gfx g) {
        g.text(c, "Play the notes, build the song", Gfx.W / 2, 250, 52, Gfx.YELLOW, Paint.Align.CENTER, true);
        g.textFa(c, "نت‌ها را به‌ترتیب بزن تا آهنگ ساخته شود", Gfx.W / 2, 315, 40, Gfx.WHITE);
        float cw = 480, gap = 40, x0 = (Gfx.W - (3 * cw + 2 * gap)) / 2, y0 = 380, ch = 330;
        for (int i = 0; i < Melody.SONGS.length; i++) {
            Melody.Song s = Melody.SONGS[i];
            float x = x0 + i * (cw + gap), cx = x + cw / 2;
            boolean on = i == sel;
            g.panel(c, x, y0, x + cw, y0 + ch, on ? Color.rgb(36, 66, 100) : Color.argb(200, 18, 32, 48), 24);
            if (on) {
                g.p.setStyle(Paint.Style.STROKE);
                g.p.setStrokeWidth(7);
                g.p.setColor(LANE_COL[(i + 1) % 4]);
                g.rect.set(x, y0, x + cw, y0 + ch);
                c.drawRoundRect(g.rect, 24, 24, g.p);
                g.p.setStyle(Paint.Style.FILL);
            }
            // a few notes of the song as little coloured bars
            for (int k = 0; k < 12 && k < s.midi.length; k++) {
                float bx = cx - 6 * 30 + k * 30, h = 12 + (s.midi[k] - 52) * 4f;
                g.panel(c, bx, y0 + 120 - h, bx + 22, y0 + 120, LANE_COL[s.lane[k]], 6);
            }
            g.text(c, s.name, cx, y0 + 180, 40, on ? Gfx.YELLOW : Gfx.WHITE, Paint.Align.CENTER, true);
            g.textFa(c, s.nameFa, cx, y0 + 228, 32, Gfx.WHITE);
            g.text(c, String.format(Locale.US, "%s · %d notes · %.0f bpm", s.credit, s.midi.length, s.bpm),
                    cx, y0 + 270, 24, Gfx.MUTED, Paint.Align.CENTER, false);
            int stars = prefs.getInt("melodyStars" + i, 0);
            g.text(c, stars(stars) + "   best " + prefs.getInt("melodyBest" + i, 0), cx, y0 + 312, 28,
                    Gfx.YELLOW, Paint.Align.CENTER, false);
        }
        g.text(c, "Hit each note when it reaches the line: remote arrows or a flick of Milo X",
                Gfx.W / 2, 790, 32, Gfx.WHITE, Paint.Align.CENTER, false);
        g.textFa(c, "هر نت که به خط رسید بزن: با فلش‌های ریموت یا با تکان دادن Milo X به همان سمت", Gfx.W / 2, 840, 32, Gfx.MUTED);
        g.text(c, "Hit them in a row: bass, chords and drums join in!", Gfx.W / 2, 900, 32, Gfx.GREEN,
                Paint.Align.CENTER, true);
        g.text(c, "Press OK to play", Gfx.W / 2, 975, 42, Gfx.GREEN, Paint.Align.CENTER, true);
    }

    private static String stars(int n) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < 3; i++) b.append(i < n ? "★" : "☆");
        return b.toString();
    }

    private void drawLanes(Canvas c, Gfx g, double now) {
        double t = st;
        boolean timed = !Double.isNaN(t);
        double beatPhase = timed ? (t - Melody.LEAD_S) / song.beatS() : 0;
        float pulse = timed && beatPhase > -4 ? (float) Math.exp(-(beatPhase - Math.floor(beatPhase)) * 5) : 0;
        for (int l = 0; l < 4; l++) {
            float x = LX0 + l * (LANE_W + LANE_GAP);
            g.panel(c, x, TOP - 30, x + LANE_W, HIT_Y + 60, Color.argb(150, 14, 26, 40), 18);
            double fl = now - laneFlash[l];
            int col = LANE_COL[l];
            if (fl < 0.18) {                                          // the lane lights up when pressed
                int a = (int) (110 * (1 - fl / 0.18));
                int lit = laneWrong[l] ? Color.argb(a, 160, 170, 190) : Color.argb(a, Color.red(col), Color.green(col), Color.blue(col));
                g.panel(c, x, TOP - 30, x + LANE_W, HIT_Y + 60, lit, 18);
            }
            // hit pad
            int padA = 120 + (int) (100 * Math.max(pulse * (band.layer >= 3 ? 1 : 0.4f), fl < 0.15 ? 1 - fl / 0.15 : 0));
            g.panel(c, x + 6, HIT_Y - 34, x + LANE_W - 6, HIT_Y + 34,
                    Color.argb(Math.min(255, padA), Color.red(col), Color.green(col), Color.blue(col)), 16);
            g.text(c, ARROW[l], x + LANE_W / 2, HIT_Y + 16, 44, Color.rgb(20, 28, 40), Paint.Align.CENTER, true);
        }
        if (!timed) {
            g.text(c, "Get ready...", Gfx.W / 2, 520, 50, Gfx.WHITE, Paint.Align.CENTER, true);
            return;
        }
        if (t < Melody.LEAD_S) {                                      // count-in
            int beatsLeft = (int) Math.ceil((Melody.LEAD_S - t) / song.beatS());
            if (beatsLeft <= 4) g.text(c, String.valueOf(beatsLeft), Gfx.W / 2, 560, 120, Gfx.WHITE, Paint.Align.CENTER, true);
        }
        // notes, from the latest (top) down so earlier ones draw on top
        for (int i = res.length - 1; i >= Math.max(0, next - 6); i--) {
            if (res[i] > 0) continue;                                 // played: gone
            float y = (float) (HIT_Y - (song.time(i) - t) * SPEED);
            if (y < TOP - 120 || y > Gfx.H + 40) continue;
            int l = song.lane[i];
            float x = laneX(l);
            int col = LANE_COL[l];
            boolean missed = res[i] < 0;
            float tail = (float) (song.len[i] * song.beatS() * SPEED) - 110;
            if (song.len[i] >= 2 && !missed) {                       // long notes show how long they last
                float ty = Math.max(TOP - 30, y - tail);
                if (ty < y) g.panel(c, x - 12, ty, x + 12, y, Color.argb(120, Color.red(col), Color.green(col), Color.blue(col)), 10);
            }
            if (y < TOP - 30) continue;
            int fill = missed ? Color.argb(90, 120, 130, 150) : col;
            g.panel(c, x - 66, y - 32, x + 66, y + 32, fill, 18);
            int k = Melody.solfege(song.midi[i]);
            g.text(c, Notes.SOLFEGE[k], x, y + 12, 34, missed ? Gfx.MUTED : Color.rgb(20, 28, 40), Paint.Align.CENTER, true);
        }
        // the note just played, big, by its lane
        double nt = now - noteT;
        if (nt < 0.7) {
            float y = HIT_Y - 90 - (float) nt * 60;
            g.text(c, noteText, laneX(noteLane), y, 46, LANE_COL[noteLane], Paint.Align.CENTER, true);
            g.textFa(c, noteFa, laneX(noteLane), y - 52, 36, Gfx.WHITE);
        }
    }

    /** Left: which instruments play now, and how many hits bring the next one. */
    private void drawBand(Canvas c, Gfx g) {
        float x0 = 60, x1 = LX0 - 60, y = 260;
        g.text(c, "BAND", x0, y, 32, Gfx.MUTED, Paint.Align.LEFT, true);
        for (int i = 0; i < 4; i++) {
            float ry = y + 30 + i * 105;
            boolean on = band.layer >= i;
            g.panel(c, x0, ry, x1, ry + 88, on ? Color.argb(230, 36, 66, 100) : Color.argb(150, 18, 32, 48), 16);
            int col = on ? LANE_COL[(i + 1) % 4] : Color.rgb(70, 85, 105);
            g.panel(c, x0 + 16, ry + 16, x0 + 72, ry + 72, col, 12);
            g.text(c, LAYER_EN[i], x0 + 92, ry + 42, 34, on ? Gfx.WHITE : Gfx.MUTED, Paint.Align.LEFT, true);
            g.textFa(c, LAYER_FA[i], x1 - 70, ry + 75, 28, on ? Gfx.WHITE : Gfx.MUTED);
            if (i > 0) g.text(c, Melody.LAYER_AT[i] + " in a row", x0 + 92, ry + 76, 22, Gfx.MUTED, Paint.Align.LEFT, false);
        }
        float sy = y + 30 + 4 * 105 + 50;
        g.text(c, "streak " + band.streak, x0, sy, 44, band.streak > 0 ? Gfx.YELLOW : Gfx.MUTED, Paint.Align.LEFT, true);
        int need = band.toNext();
        if (need > 0) g.text(c, need + " more for " + LAYER_EN[band.layer + 1], x0, sy + 46, 28, Gfx.WHITE, Paint.Align.LEFT, false);
        else g.text(c, "Full band!", x0, sy + 46, 30, Gfx.GREEN, Paint.Align.LEFT, true);
    }

    private void drawSide(Canvas c, Gfx g, double now) {
        float x0 = LX0 + 4 * LANE_W + 3 * LANE_GAP + 60, x1 = Gfx.W - 60;
        g.text(c, String.valueOf(score), x1, 160, 60, Gfx.YELLOW, Paint.Align.RIGHT, true);
        g.text(c, "best " + prefs.getInt("melodyBest" + sel, 0), x1, 205, 28, Gfx.MUTED, Paint.Align.RIGHT, false);
        g.text(c, song.name, x0, 300, 34, Gfx.WHITE, Paint.Align.LEFT, true);
        g.textFa(c, song.nameFa, (x0 + x1) / 2, 350, 30, Gfx.MUTED);
        double prog = Double.isNaN(st) ? 0 : Math.max(0, Math.min(1, (st - Melody.LEAD_S) / (song.endTime() - Melody.LEAD_S)));
        g.panel(c, x0, 380, x1, 396, Color.argb(150, 40, 60, 80), 8);
        g.panel(c, x0, 380, x0 + (float) ((x1 - x0) * prog), 396, Gfx.BLUE, 8);
        g.text(c, hits + " / " + res.length + " notes", x0, 450, 30, Gfx.WHITE, Paint.Align.LEFT, false);
        double pt0 = now - popT;
        if (pt0 < 0.8) {
            float k = (float) Math.min(1, pt0 * 8);
            g.text(c, popText, (x0 + x1) / 2, 600 - (float) pt0 * 40, 40 + 20 * k, popColor, Paint.Align.CENTER, true);
        }
    }

    private void drawDone(Canvas c, Gfx g) {
        float l = Gfx.W / 2 - 420, r = Gfx.W / 2 + 420, t = 300, b = 760;
        g.panel(c, l, t, r, b, Color.argb(235, 12, 22, 36), 28);
        g.text(c, "Song complete!", Gfx.W / 2, t + 85, 60, Gfx.YELLOW, Paint.Align.CENTER, true);
        g.textFa(c, "آهنگ تمام شد!", Gfx.W / 2, t + 145, 38, Gfx.WHITE);
        g.text(c, stars(lastStars), Gfx.W / 2, t + 255, 100, Gfx.YELLOW, Paint.Align.CENTER, true);
        g.text(c, String.format(Locale.US, "%d / %d notes   ·   %d perfect   ·   best streak %d",
                hits, res.length, perfects, band.bestStreak), Gfx.W / 2, t + 320, 30, Gfx.WHITE, Paint.Align.CENTER, false);
        g.text(c, newBest ? "New best score: " + score + "!" : "score " + score, Gfx.W / 2, t + 370, 34,
                newBest ? Gfx.GREEN : Gfx.MUTED, Paint.Align.CENTER, true);
        g.text(c, "OK = play again    ← → = another song", Gfx.W / 2, t + 425, 30, Gfx.MUTED, Paint.Align.CENTER, false);
    }

    // ---- backdrop: a neon concert stage with moving light beams
    private android.graphics.Bitmap concert;
    private final Paint bgP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bgBmp = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final android.graphics.Path bgPath = new android.graphics.Path();
    private static final android.graphics.RectF BG_FULL = new android.graphics.RectF(0, 0, Gfx.W, Gfx.H);

    private void buildConcert() {
        concert = android.graphics.Bitmap.createBitmap(960, 540, android.graphics.Bitmap.Config.ARGB_8888);
        Canvas b = new Canvas(concert);
        b.scale(0.5f, 0.5f);
        bgP.setStyle(Paint.Style.FILL);
        bgP.setColor(Color.BLACK);
        bgP.setShader(new android.graphics.LinearGradient(0, 0, 0, Gfx.H, Color.rgb(16, 8, 40), Color.rgb(40, 10, 60), android.graphics.Shader.TileMode.CLAMP));
        b.drawRect(0, 0, Gfx.W, Gfx.H, bgP);
        bgP.setShader(null);
        for (int i = 0; i < 12; i++) {                                    // speaker stacks + truss
            bgP.setColor(Color.rgb(24, 20, 40));
            b.drawRect(i < 6 ? 20 : Gfx.W - 160, 300 + (i % 6) * 120, i < 6 ? 160 : Gfx.W - 20, 410 + (i % 6) * 120, bgP);
            bgP.setColor(Color.rgb(50, 44, 70));
            b.drawCircle(i < 6 ? 90 : Gfx.W - 90, 355 + (i % 6) * 120, 40, bgP);
        }
        bgP.setColor(Color.rgb(70, 70, 90));
        b.drawRect(0, 40, Gfx.W, 60, bgP);
        bgP.setShader(new android.graphics.LinearGradient(0, 960, 0, Gfx.H, Color.rgb(60, 30, 90), Color.rgb(20, 10, 30), android.graphics.Shader.TileMode.CLAMP));
        b.drawRect(0, 960, Gfx.W, Gfx.H, bgP);
        bgP.setShader(null);
    }

    @Override public void drawBackground(Canvas c, double now, Gfx g) {
        if (concert == null) buildConcert();
        c.drawBitmap(concert, null, BG_FULL, bgBmp);
        int[] cols = {Color.argb(46, 255, 80, 160), Color.argb(46, 80, 200, 255), Color.argb(46, 255, 220, 80), Color.argb(46, 120, 255, 160)};
        for (int i = 0; i < 4; i++) {                                     // sweeping light beams
            float sx = 300 + i * 440;
            double a = Math.sin(now * (0.6 + i * 0.13) + i * 1.7) * 0.5;
            float ex = sx + (float) Math.sin(a) * 900, ey = 50 + (float) Math.cos(a) * 1000;
            bgPath.reset();
            bgPath.moveTo(sx - 10, 50);
            bgPath.lineTo(sx + 10, 50);
            bgPath.lineTo(ex + 160, ey);
            bgPath.lineTo(ex - 160, ey);
            bgPath.close();
            bgP.setStyle(Paint.Style.FILL);
            bgP.setColor(cols[i]);
            c.drawPath(bgPath, bgP);
            bgP.setColor(Color.rgb(230, 230, 240));
            c.drawCircle(sx, 56, 12, bgP);
        }
    }
}
