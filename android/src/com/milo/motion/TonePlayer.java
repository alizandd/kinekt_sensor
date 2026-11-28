package com.milo.motion;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.util.Log;

/**
 * Plays one musical note through the TV: fundamental plus soft 2nd and 3rd harmonics,
 * 15 ms attack, gentle decay, so it sounds like an instrument rather than a test beep.
 * One note at a time; a new note stops the previous one. Thread-safe enough for the UI thread.
 */
public final class TonePlayer {
    private static final int RATE = 44100;
    private AudioTrack track;
    private volatile double playingUntil = 0;

    /** Plays hz for seconds; returns at once. */
    public synchronized void play(double hz, double seconds) {
        stop();
        int n = (int) (RATE * seconds);
        short[] pcm = new short[n];
        int attack = (int) (RATE * 0.015), release = (int) (RATE * 0.12);
        for (int i = 0; i < n; i++) {
            double t = (double) i / RATE;
            double env = Math.exp(-1.6 * t);                               // natural decay
            if (i < attack) env *= (double) i / attack;
            if (i > n - release) env *= (double) (n - i) / release;
            double w = 2 * Math.PI * hz * t;
            double v = Math.sin(w) + 0.35 * Math.sin(2 * w) + 0.15 * Math.sin(3 * w);
            pcm[i] = (short) (v / 1.5 * env * 0.6 * Short.MAX_VALUE);
        }
        try {
            track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_GAME)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .setBufferSizeInBytes(n * 2)
                    .build();
            track.write(pcm, 0, n);
            track.play();
            playingUntil = BleClient.now() + seconds;
        } catch (Exception e) {
            Log.w("MiloBle", "tone not played: " + e.getMessage());
            track = null;
            playingUntil = 0;
        }
    }

    /** True while a note is (still) sounding. */
    public boolean playing(double now) { return now < playingUntil; }

    public synchronized void stop() {
        playingUntil = 0;
        if (track != null) {
            try { track.stop(); } catch (Exception ignored) { }
            track.release();
            track = null;
        }
    }
}
