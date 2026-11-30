package com.milo.motion;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

/**
 * Songs and rules for Milo Melody (plain Java, unit-tested in MotionTest).
 * Notes fall in 4 lanes (low pitches left, high right). Hitting a note on time plays it;
 * a run of good hits brings in the band one layer at a time (bass, chords, drums) and a
 * miss sends one layer home. Songs are public-domain tunes or our own.
 */
public final class Melody {
    public static final int LANES = 4;
    public static final int MISS = 0, GOOD = 1, PERFECT = 2;
    public static final double PERFECT_S = 0.09, GOOD_S = 0.18, LATE_S = 0.22;
    public static final double LEAD_S = 3.0;            // from "play" to the first note (count-in)
    public static final int[] LAYER_AT = {0, 4, 8, 14}; // streak that brings in bass, chords, drums

    private Melody() { }

    public static final class Song {
        public final String name, nameFa, credit;
        public final double bpm;
        public final int[] midi;
        public final double[] beat, len;     // start and length in beats
        public final int[] chordRoot;        // one chord per 2 beats (MIDI root, octave 3)
        public final boolean[] chordMinor;
        public final int[] lane;
        public final double lengthBeats;

        Song(String name, String nameFa, String credit, double bpm, String notes, String chords) {
            this.name = name;
            this.nameFa = nameFa;
            this.credit = credit;
            this.bpm = bpm;
            String[] tok = notes.trim().split("\\s+");
            midi = new int[tok.length];
            beat = new double[tok.length];
            len = new double[tok.length];
            double b = 0;
            for (int i = 0; i < tok.length; i++) {
                String[] p = tok[i].split("/");
                midi[i] = parseNote(p[0]);
                len[i] = p.length > 1 ? Double.parseDouble(p[1]) : 1;
                beat[i] = b;
                b += len[i];
            }
            lengthBeats = b;
            String[] ch = chords.trim().split("\\s+");
            chordRoot = new int[ch.length];
            chordMinor = new boolean[ch.length];
            for (int i = 0; i < ch.length; i++) {
                chordMinor[i] = ch[i].endsWith("m");
                chordRoot[i] = parseNote(ch[i].replace("m", "") + "3");
            }
            lane = lanesFor(midi);
        }

        public double beatS() { return 60.0 / bpm; }

        /** Seconds from the song's start (count-in included) to note i. */
        public double time(int i) { return LEAD_S + beat[i] * beatS(); }

        public double endTime() { return LEAD_S + lengthBeats * beatS(); }
    }

    /** "C4" -> 60, "A3" -> 57, "F#4" -> 66. */
    public static int parseNote(String s) {
        int pc = "C D EF G A B".indexOf(s.charAt(0));
        if (pc < 0) throw new IllegalArgumentException(s);
        int i = 1;
        if (s.charAt(i) == '#') { pc++; i++; }
        return 12 * (Integer.parseInt(s.substring(i)) + 1) + pc;
    }

    /** Lane of each note: distinct pitches ranked low to high and spread over the 4 lanes. */
    public static int[] lanesFor(int[] midi) {
        TreeSet<Integer> set = new TreeSet<>();
        for (int m : midi) set.add(m);
        List<Integer> sorted = new ArrayList<>(set);
        int[] out = new int[midi.length];
        for (int i = 0; i < midi.length; i++) {
            int rank = sorted.indexOf(midi[i]);
            out[i] = Math.min(LANES - 1, rank * LANES / sorted.size());
        }
        return out;
    }

    /** Timing of a hit, dt = press time - note time (s). */
    public static int judge(double dt) {
        double a = Math.abs(dt);
        return a <= PERFECT_S ? PERFECT : a <= GOOD_S ? GOOD : MISS;
    }

    /** Solfege index 0..6 (Do..Si) of a C-major MIDI note, -1 if not in the scale. */
    public static int solfege(int midi) {
        int pc = ((midi % 12) + 12) % 12;
        for (int i = 0; i < Notes.SCALE.length; i++) if (Notes.SCALE[i] == pc) return i;
        return -1;
    }

    /** The band: streak of good hits and how many layers play (0 melody .. 3 + drums). */
    public static final class Band {
        public int streak = 0, layer = 0, bestStreak = 0;

        public void hit() {
            streak++;
            bestStreak = Math.max(bestStreak, streak);
            while (layer < 3 && streak >= LAYER_AT[layer + 1]) layer++;
        }

        public void miss() {
            streak = 0;
            layer = Math.max(0, layer - 1);
        }

        /** Hits still needed for the next layer (0 when the whole band plays). */
        public int toNext() { return layer >= 3 ? 0 : Math.max(0, LAYER_AT[layer + 1] - streak); }

        public void reset() { streak = 0; layer = 0; bestStreak = 0; }
    }

    /** Stars for a finished song from the share of notes hit. */
    public static int stars(int hits, int total) {
        if (total <= 0) return 0;
        double f = (double) hits / total;
        return f >= 0.95 ? 3 : f >= 0.8 ? 2 : f >= 0.5 ? 1 : 0;
    }

    /**
     * A flick of Milo X as a lane press: a fast air-mouse move in one main direction.
     * Lanes: 0 = left, 1 = down, 2 = up, 3 = right (same as the remote arrows).
     * After a flick the hand comes back; that return (opposite direction) is ignored for a moment.
     */
    public static final class Flick {
        public static final double FIRE = 1500, REARM = 500, BACK_S = 0.35;
        private boolean armed = true;
        private double firedT = -10;
        private int lastDir = -1;

        /** vx, vy in px/s (y down); returns the lane flicked, or -1. */
        public int update(double vx, double vy, double t) {
            double sp = Math.hypot(vx, vy);
            if (!armed && (sp < REARM || t - firedT > 0.4) && t - firedT > 0.1) armed = true;
            if (!armed || sp < FIRE) return -1;
            int dir = Math.abs(vx) >= Math.abs(vy) ? (vx < 0 ? 0 : 3) : (vy > 0 ? 1 : 2);
            if (t - firedT < BACK_S && dir == 3 - lastDir) return -1;   // the hand coming back
            armed = false;
            firedT = t;
            lastDir = dir;
            return dir;
        }
    }

    // ---------------- songs ----------------
    public static final Song[] SONGS = {
            new Song("Twinkle Little Star", "چشمک بزن ستاره کوچولو", "folk tune", 92,
                    "C4 C4 G4 G4 A4 A4 G4/2 F4 F4 E4 E4 D4 D4 C4/2 "
                            + "G4 G4 F4 F4 E4 E4 D4/2 G4 G4 F4 F4 E4 E4 D4/2 "
                            + "C4 C4 G4 G4 A4 A4 G4/2 F4 F4 E4 E4 D4 D4 C4/2",
                    "C C F C F C G C  C F C G C F C G  C C F C F C G C"),
            new Song("Milo Walk", "قدم‌زدن میلو", "our own tune", 100,
                    "C4 E4 G4 E4 F4 A4 G4/2 E4 G4 C5 G4 D4 F4 E4/2 "
                            + "C4 E4 G4 E4 F4 A4 C5 A4 G4 F4 E4 D4 C4/4",
                    "C C F C C C G C  C C F F C G C C"),
            new Song("Ode to Joy", "سرود شادی (بتهوون)", "Beethoven", 104,
                    "E4 E4 F4 G4 G4 F4 E4 D4 C4 C4 D4 E4 E4/1.5 D4/0.5 D4/2 "
                            + "E4 E4 F4 G4 G4 F4 E4 D4 C4 C4 D4 E4 D4/1.5 C4/0.5 C4/2 "
                            + "D4 D4 E4 C4 D4 E4/0.5 F4/0.5 E4 C4 D4 E4/0.5 F4/0.5 E4 D4 C4 D4 G3/2 "
                            + "E4 E4 F4 G4 G4 F4 E4 D4 C4 C4 D4 E4 D4/1.5 C4/0.5 C4/2",
                    "C C G G C C G G  C C G G C C G C  G G G C G C C G  C C G G C C G C"),
    };
}
