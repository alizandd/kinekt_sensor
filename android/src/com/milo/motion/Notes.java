package com.milo.motion;

/**
 * Musical note maths for the singing game (equal temperament, A4 = 440 Hz).
 * Matching is by pitch class (any octave), so children, women and men sing the same game.
 * Plain Java, unit-tested in MotionTest.
 */
public final class Notes {
    /** The C major scale used by the game, as semitones from C. */
    public static final int[] SCALE = {0, 2, 4, 5, 7, 9, 11};
    public static final String[] SOLFEGE = {"Do", "Re", "Mi", "Fa", "Sol", "La", "Si"};
    public static final String[] SOLFEGE_FA = {"دو", "ر", "می", "فا", "سل", "لا", "سی"};
    public static final String[] LETTER = {"C", "D", "E", "F", "G", "A", "B"};
    private static final String[] CHROMATIC = {"C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B"};

    private Notes() { }

    /** MIDI note number (fractional) of a frequency; NaN for hz <= 0. */
    public static double midi(double hz) {
        if (!(hz > 0)) return Double.NaN;
        return 69 + 12 * Math.log(hz / 440.0) / Math.log(2);
    }

    /** Frequency of a (fractional) MIDI note. */
    public static double hz(double midi) {
        return 440.0 * Math.pow(2, (midi - 69) / 12.0);
    }

    /**
     * Cents from the nearest note of pitch class pc (0 = C .. 11 = B) in any octave:
     * negative = sing higher, positive = sing lower. Range [-600, 600). NaN without a pitch.
     */
    public static double centsFromClass(double hz, int pc) {
        double m = midi(hz);
        if (Double.isNaN(m)) return Double.NaN;
        double d = ((m - pc) % 12 + 12) % 12;      // 0..12 semitones above the class
        if (d >= 6) d -= 12;                        // nearest octave
        return d * 100;
    }

    /** Name of the nearest chromatic note, e.g. "A", "C#". Empty without a pitch. */
    public static String nearestName(double hz) {
        double m = midi(hz);
        if (Double.isNaN(m)) return "";
        int k = (int) Math.round(m);
        return CHROMATIC[((k % 12) + 12) % 12];
    }

    /** Pitch class of the nearest chromatic note (0..11), or -1 without a pitch. */
    public static int nearestClass(double hz) {
        double m = midi(hz);
        if (Double.isNaN(m)) return -1;
        return (int) ((Math.round(m) % 12 + 12) % 12);
    }
}
