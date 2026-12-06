package dev.ps1stream.tv;

/** JNI bridge to the libretro host in cpp/frontend.cpp. */
final class Native {
    private static boolean loaded;

    private Native() {}

    static final int PCSX = 0, GENESIS = 1, SWAN = 2;

    /**
     * Loads a core + the host built against it: PCSX (PS1, software), GENESIS (Genesis Plus GX,
     * cartridges) or SWAN (SwanStation, PS1 on the GPU). The hosts export the same JNI symbols, so
     * only one may be loaded per process (EmuActivity runs in its own ":emu" process, killed when it
     * closes).
     */
    static synchronized void load(int core) {
        if (loaded) return;
        // cores first: explicit for API < 23 dependency resolution
        System.loadLibrary(core == GENESIS ? "genplus" : core == SWAN ? "swanstation" : "retro");
        System.loadLibrary(core == GENESIS ? "mdfront" : core == SWAN ? "swanfront" : "ps1front");
        loaded = true;
    }

    /** Whether the SwanStation core is in this APK (it is built for some ABIs only). */
    static boolean hasSwan(android.content.Context c) {
        return new java.io.File(c.getApplicationInfo().nativeLibraryDir, "libswanstation.so").isFile();
    }

    /** Returns null on success, otherwise an error message. */
    static native String init(String systemDir, String saveDir, String memcardPath,
                              DiscFetcher fetcher, String cue, long sectors, int cacheChunks);
    /** Cartridge mode: loads a ROM file from local storage. Returns null on success. */
    static native String initRom(String systemDir, String saveDir, String savePath, String romPath);
    /** {fps, sampleRate} */
    static native double[] avInfo();
    /** Runs one frame; returns the number of interleaved stereo samples written. */
    static native int runFrame(short[] audio);
    static native void setButtons(int mask);
    /** DualShock sticks, -32768..32767 (left x/y, right x/y). */
    static native void setAnalog(int lx, int ly, int rx, int ry);
    /** true: stretch the picture over the whole screen; false: keep the game's aspect ratio. */
    static native void setFill(boolean fill);
    /** Picture filter: 0 smooth HD (xBR), 1 sharp pixels, 2 CRT scanlines. */
    static native void setFilter(int filter);
    /** Last frame as {width, height, ARGB...}, or null. */
    static native int[] snapshot();
    static native void glSetup();
    static native void glRender(int width, int height);
    static native void saveMemcard();
    static native long frameCount();
    /** {bytes, requests, hits, misses, failures, fetchMs, cachedChunks} */
    static native long[] discStats();
    static native void shutdown();
    /** Core option override (before init), e.g. ("swanstation_GPU_ResolutionScale", "3"). */
    static native void setOption(String key, String value);
    /** True when the core renders on the GPU: frames then run on the GL thread (glRunFrame). */
    static native boolean isHardware();
    /** GPU cores, on the GL thread: run one frame when run is true, then draw it. Returns audio samples. */
    static native int glRunFrame(int width, int height, boolean run, short[] audio);
}
