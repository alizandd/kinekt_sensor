package dev.ps1stream.tv;

import android.app.Activity;
import android.graphics.Color;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.opengl.GLSurfaceView;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.util.Log;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;

import java.io.File;
import java.util.Locale;

import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

/** Fullscreen emulator: loader thread, emulation thread (audio-paced), GL renderer. */
public class EmuActivity extends Activity {
    private static final String TAG = "PS1Emu";
    // libretro joypad bit indices
    private static final int B = 0, Y = 1, SELECT = 2, START = 3, UP = 4, DOWN = 5, LEFT = 6, RIGHT = 7,
        A = 8, X = 9, L = 10, R = 11, L2 = 12, R2 = 13, L3 = 14, R3 = 15;

    private GLSurfaceView surface;
    private TextView status;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private volatile boolean loaded, running, destroyed;
    private Thread emuThread;
    private volatile int keyButtons, axisButtons;
    private final MiloWheel milo = new MiloWheel();   // steering from the Milo Motion sensor app
    private boolean showStats = true;
    private String loadError;
    private long lastFrames, lastStatsAt, lastBytes;
    private CartGames.Cart cart;                       // non-null: Sega Genesis cartridge (Genesis Plus GX)
    private float steerAcc;
    private boolean fill;                              // picture stretched over the whole screen
    private int filter;                                // 0 Super-xBR HD, 1 sharp pixels, 2 CRT, 3 xBR
    private long labelUntil;                           // a setting's name stays on screen until then
    private boolean swan;                              // PS1 on SwanStation (GPU renderer, HD)
    private volatile boolean hw;                       // the core renders on the GPU: frames run on the GL thread
    // hardware rendering: the GL thread runs a frame per screen refresh and hands its sound to the
    // audio thread through this queue (so neither waits for the other)
    private final java.util.concurrent.LinkedBlockingQueue<short[]> hwAudio = new java.util.concurrent.LinkedBlockingQueue<>();
    private final short[] hwBuf = new short[8192];
    static final String[] FILTER_NAMES = {"سوپر HD (نرم‌ترین)", "پیکسلی تیز", "CRT (تلویزیون قدیمی)", "HD (xBR)"};                            // cartridge: D-pad pulse-width accumulator for the wheel

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        String gameId = getIntent().getStringExtra("id");
        swan = !CartGames.isCart(gameId) && getIntent().getBooleanExtra("swan", false) && Native.hasSwan(this);
        surface = new GLSurfaceView(this);
        surface.setEGLContextClientVersion(swan ? 3 : 2);   // SwanStation draws with OpenGL ES 3
        surface.setPreserveEGLContextOnPause(true);
        surface.setRenderer(new GLSurfaceView.Renderer() {
            private int w, h;
            @Override public void onSurfaceCreated(GL10 gl, EGLConfig config) { Native.glSetup(); }
            @Override public void onSurfaceChanged(GL10 gl, int width, int height) { w = width; h = height; }
            @Override public void onDrawFrame(GL10 gl) {
                if (!hw) { Native.glRender(w, h); return; }
                boolean run = running;
                if (run) applyInput();
                int n = Native.glRunFrame(w, h, run, hwBuf);
                if (n > 0) {
                    while (hwAudio.size() > 8) hwAudio.poll();   // audio thread fell behind: drop the oldest
                    hwAudio.offer(java.util.Arrays.copyOf(hwBuf, n));
                }
            }
        });

        status = new TextView(this);
        status.setTextColor(Color.WHITE);
        status.setShadowLayer(3, 1, 1, Color.BLACK);
        status.setTextSize(14);
        status.setPadding(24, 16, 24, 16);
        status.setText("در حال اتصال به سرور…");

        FrameLayout root = new FrameLayout(this);
        root.addView(surface);
        root.addView(status, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START));
        setContentView(root);
        hideSystemUi();

        final String id = getIntent().getStringExtra("id");
        fill = getIntent().getBooleanExtra("fill", true);
        filter = getIntent().getIntExtra("filter", 0);
        if (CartGames.isCart(id)) cart = CartGames.find(id);
        final DiscFetcher fetcher = new DiscFetcher(getIntent().getStringExtra("url"), id);
        final int cacheChunks = Math.max(8, getIntent().getIntExtra("cacheMb", 32) * 1024 * 1024 / (64 * DiscFetcher.SECTOR));
        new Thread(new Runnable() {
            @Override public void run() { load(fetcher, cacheChunks); }
        }, "loader").start();
        milo.start(this);
        ui.post(statsTick);
    }

    private void load(DiscFetcher fetcher, int cacheChunks) {
        String error;
        if (cart != null) {
            try {
                File system = dir("system"), saves = dir("saves");
                File rom = CartGames.rom(dir("roms"), getIntent().getStringExtra("url"), cart.id);
                Log.i(TAG, "cartridge " + cart.title + " " + rom + " (" + rom.length() + " bytes)");
                Native.load(Native.GENESIS);
                error = Native.initRom(system.getPath(), saves.getPath(), new File(saves, cart.id + ".srm").getPath(), rom.getPath());
            } catch (Throwable t) {
                Log.e(TAG, "cartridge load failed", t);
                error = t.toString();
            }
            finishLoad(error);
            return;
        }
        try {
            Native.load(swan ? Native.SWAN : Native.PCSX);
            String cue = fetcher.loadCue();
            Log.i(TAG, "disc " + fetcher.title + " (" + fetcher.sectors + " sectors)\n" + cue);
            File system = dir("system"), saves = dir("saves");
            if (swan) {
                ensureBios(system, fetcher);
                int scale = getIntent().getIntExtra("hdScale", 0);
                if (scale > 0) Native.setOption("swanstation_GPU_ResolutionScale", String.valueOf(scale));
                String tf = getIntent().getStringExtra("texFilter");
                if (tf != null) Native.setOption("swanstation_GPU_TextureFilter", tf);
            }
            File memcard = new File(saves, fetcher.discId + ".srm");
            error = Native.init(system.getPath(), saves.getPath(), memcard.getPath(), fetcher, cue, fetcher.sectors, cacheChunks);
        } catch (Throwable t) {
            Log.e(TAG, "load failed", t);
            error = t.toString();
        }
        finishLoad(error);
    }

    private void finishLoad(String error) {
        final String e = error;
        ui.post(new Runnable() {
            @Override public void run() {
                if (destroyed) return;
                if (e != null) { loadError = e; status.setText("خطا: " + e + "\n\nBack = بازگشت"); return; }
                loaded = true;
                hw = Native.isHardware();
                Native.setFill(fill);
                Native.setFilter(filter);
                startEmulation();
            }
        });
    }

    /**
     * SwanStation needs a BIOS image (PCSX uses its built-in HLE one): the open-source OpenBIOS that
     * the server keeps next to each disc (games/<id>/bios.bin, the same file the web player loads).
     */
    private void ensureBios(File system, DiscFetcher fetcher) throws java.io.IOException {
        File f = new File(system, "openbios.bin");
        if (f.length() == 524288) return;
        String base = fetcher.baseUrl;
        java.io.IOException last = null;
        for (String disc : new String[] {fetcher.discId, "driver-openbios"}) {
            try {
                java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(base + "games/" + disc + "/bios.bin").openConnection();
                c.setConnectTimeout(10000);
                c.setReadTimeout(20000);
                if (c.getResponseCode() != 200) { c.disconnect(); continue; }
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(524288);
                java.io.InputStream in = c.getInputStream();
                byte[] buf = new byte[16384];
                for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
                in.close();
                if (out.size() != 524288) continue;
                File tmp = new File(system, "openbios.tmp");
                java.io.FileOutputStream fo = new java.io.FileOutputStream(tmp);
                try { out.writeTo(fo); } finally { fo.close(); }
                if (!tmp.renameTo(f)) throw new java.io.IOException("cannot save " + f);
                Log.i(TAG, "BIOS saved from " + disc);
                return;
            } catch (java.io.IOException e) { last = e; }
        }
        throw last != null ? last : new java.io.IOException("BIOS not found on the server");
    }

    /** External files dir when available, so a BIOS can be pushed into system/ with adb. */
    private File dir(String name) {
        File base = getExternalFilesDir(null);
        File d = new File(base != null ? base : getFilesDir(), name);
        d.mkdirs();
        return d;
    }

    private void startEmulation() {
        if (!loaded || running || destroyed) return;
        running = true;
        emuThread = new Thread(new Runnable() {
            @Override public void run() { emulationLoop(); }
        }, "emu");
        emuThread.setPriority(Thread.MAX_PRIORITY);
        emuThread.start();
    }

    private void emulationLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        double[] av = Native.avInfo();
        double fps = av[0] > 0 ? av[0] : 60;
        int rate = av[1] > 0 ? (int) Math.round(av[1]) : 44100;
        AudioTrack track = null;
        try {
            int min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
            int size = Math.max(min, rate * 4 / 15); // ~66 ms of stereo 16-bit
            track = new AudioTrack(AudioManager.STREAM_MUSIC, rate, AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT, size, AudioTrack.MODE_STREAM);
            if (track.getState() != AudioTrack.STATE_INITIALIZED) { track.release(); track = null; }
            else track.play();
        } catch (Exception e) {
            Log.w(TAG, "audio unavailable", e);
            track = null;
        }
        if (hw) {   // frames run on the GL thread (one per screen refresh); this thread only plays the sound
            while (running) {
                short[] a;
                try { a = hwAudio.poll(100, java.util.concurrent.TimeUnit.MILLISECONDS); } catch (InterruptedException e) { break; }
                if (a != null && track != null) track.write(a, 0, a.length);
            }
            hwAudio.clear();
            if (track != null) { track.pause(); track.flush(); track.release(); }
            return;
        }
        short[] audio = new short[8192];
        long frameNs = (long) (1e9 / fps), next = System.nanoTime();
        while (running) {
            applyInput();
            int n = Native.runFrame(audio);
            if (track != null) {
                track.write(audio, 0, n); // blocks when the buffer is full: paces emulation
            } else {
                next += frameNs;
                long wait = next - System.nanoTime();
                if (wait > 0) { try { Thread.sleep(wait / 1000000, (int) (wait % 1000000)); } catch (InterruptedException ignored) {} }
                else if (wait < -frameNs * 5) next = System.nanoTime();
            }
        }
        if (track != null) { track.pause(); track.flush(); track.release(); }
    }

    /** Remote / gamepad buttons and the Milo wheel, for the next frame. */
    private void applyInput() {
        int buttons = keyButtons | axisButtons, lx = 0;
        if (milo.active() && cart != null) {      // Sega pad has no stick: the wheel pulses the D-pad
            buttons |= wheelDpad(milo.steer() / 1000f);
            if (milo.gas()) buttons |= 1 << cart.gas;
            if (milo.brake()) buttons |= 1 << cart.brake;
        } else if (milo.active()) {                // Milo wheel: turn = left stick X, push = gas, pull = brake
            lx = milo.steer() * 32767 / 1000;
            if (milo.gas()) buttons |= 1 << B;     // Cross = accelerate
            if (milo.brake()) buttons |= 1 << Y;   // Square = brake / reverse
        }
        Native.setAnalog(lx, 0, 0, 0);
        Native.setButtons(buttons);
    }

    /**
     * Digital steering from the analog wheel: below the dead zone nothing, above 0.85 held, in
     * between LEFT/RIGHT is pressed on that fraction of frames (pulse-width), so small turns steer gently.
     */
    private int wheelDpad(float s) {
        float a = Math.abs(s);
        if (a < 0.08f) { steerAcc = 0; return 0; }
        boolean press;
        if (a > 0.85f) press = true;
        else {
            steerAcc += (a - 0.08f) / 0.77f;
            press = steerAcc >= 1;
            if (press) steerAcc -= 1;
        }
        return press ? 1 << (s < 0 ? LEFT : RIGHT) : 0;
    }

    private void stopEmulation() {
        running = false;
        if (emuThread != null) {
            try { emuThread.join(5000); } catch (InterruptedException ignored) {}
            emuThread = null;
        }
        if (loaded) Native.saveMemcard();
    }

    private final Runnable statsTick = new Runnable() {
        @Override public void run() {
            if (destroyed) return;
            if (loaded && loadError == null && System.currentTimeMillis() >= labelUntil) {
                long now = System.nanoTime(), frames = Native.frameCount();
                long[] s = Native.discStats();
                if (lastStatsAt != 0 && showStats && cart != null) {
                    double secs = (now - lastStatsAt) / 1e9;
                    status.setText(String.format(Locale.US, "%.1f fps  |  %s", (frames - lastFrames) / secs, cart.title)
                        + (milo.active() ? String.format(Locale.US, "  |  Milo wheel %+d%s%s", milo.steer() / 10,
                            milo.gas() ? "  GAS" : "", milo.brake() ? "  BRAKE" : "") : ""));
                } else if (lastStatsAt != 0 && showStats) {
                    double secs = (now - lastStatsAt) / 1e9;
                    status.setText(String.format(Locale.US,
                        "%.1f fps  |  net %.1f MB (%.0f KB/s)  req %d  avg %d ms  miss %d  fail %d  cache %d",
                        (frames - lastFrames) / secs, s[0] / 1048576.0, (s[0] - lastBytes) / 1024.0 / secs,
                        s[1], s[1] > 0 ? s[5] / s[1] : 0, s[3], s[4], s[6])
                        + (milo.active() ? String.format(Locale.US, "  |  Milo wheel %+d%s%s", milo.steer() / 10,
                            milo.gas() ? "  GAS" : "", milo.brake() ? "  BRAKE" : "") : ""));
                }
                status.setVisibility(showStats ? View.VISIBLE : View.GONE);
                lastFrames = frames;
                lastBytes = s[0];
                lastStatsAt = now;
            }
            ui.postDelayed(this, 1000);
        }
    };

    // ---- input ----

    private static int buttonFor(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_UP: return UP;
            case KeyEvent.KEYCODE_DPAD_DOWN: return DOWN;
            case KeyEvent.KEYCODE_DPAD_LEFT: return LEFT;
            case KeyEvent.KEYCODE_DPAD_RIGHT: return RIGHT;
            case KeyEvent.KEYCODE_BUTTON_A: case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: return B; // Cross
            case KeyEvent.KEYCODE_BUTTON_B: case KeyEvent.KEYCODE_BACK: return A;                 // Circle
            case KeyEvent.KEYCODE_BUTTON_X: return Y;                                             // Square
            case KeyEvent.KEYCODE_BUTTON_Y: return X;                                             // Triangle
            case KeyEvent.KEYCODE_BUTTON_L1: return L;
            case KeyEvent.KEYCODE_BUTTON_R1: return R;
            case KeyEvent.KEYCODE_BUTTON_L2: return L2;
            case KeyEvent.KEYCODE_BUTTON_R2: return R2;
            case KeyEvent.KEYCODE_BUTTON_THUMBL: return L3;
            case KeyEvent.KEYCODE_BUTTON_THUMBR: return R3;
            case KeyEvent.KEYCODE_BUTTON_START: case KeyEvent.KEYCODE_MENU: return START;
            case KeyEvent.KEYCODE_BUTTON_SELECT: return SELECT;
            default: return -1;
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        if (code == KeyEvent.KEYCODE_INFO || code == KeyEvent.KEYCODE_PROG_RED || code == KeyEvent.KEYCODE_BUTTON_MODE) {
            if (event.getAction() == KeyEvent.ACTION_UP) showStats = !showStats;
            return true;
        }
        if (code == KeyEvent.KEYCODE_PROG_YELLOW) {
            if (event.getAction() == KeyEvent.ACTION_UP && loaded) {   // cycle the picture filter
                filter = (filter + 1) % FILTER_NAMES.length;
                Native.setFilter(filter);
                getSharedPreferences("settings", MODE_PRIVATE).edit().putInt("filter", filter).apply();
                status.setVisibility(View.VISIBLE);
                status.setText("کیفیت تصویر: " + FILTER_NAMES[filter]);
                labelUntil = System.currentTimeMillis() + 2500;
            }
            return true;
        }
        if (code == KeyEvent.KEYCODE_PROG_GREEN || code == KeyEvent.KEYCODE_TV_ZOOM_MODE) {
            if (event.getAction() == KeyEvent.ACTION_UP && loaded) {   // full screen <-> original aspect
                fill = !fill;
                Native.setFill(fill);
                getSharedPreferences("settings", MODE_PRIVATE).edit().putBoolean("fill", fill).apply();
            }
            return true;
        }
        if (code == KeyEvent.KEYCODE_BACK && (loadError != null || !loaded)) {
            if (event.getAction() == KeyEvent.ACTION_UP) finish();
            return true;
        }
        if (code == KeyEvent.KEYCODE_BACK && event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() >= 15) {
            finish(); // long-press Back exits; a short press is Circle
            return true;
        }
        int b = buttonFor(code);
        // Sega: TV remotes have no Start (long MENU opens the TV settings), and Sega games need it for
        // their title screens and pause, so a short Back press is Start (long-press Back still exits).
        if (cart != null && code == KeyEvent.KEYCODE_BACK) b = START;
        if (b < 0) return super.dispatchKeyEvent(event);
        if (event.getAction() == KeyEvent.ACTION_DOWN) keyButtons |= 1 << b;
        else if (event.getAction() == KeyEvent.ACTION_UP) keyButtons &= ~(1 << b);
        return true;
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent e) {
        if ((e.getSource() & InputDevice.SOURCE_JOYSTICK) != InputDevice.SOURCE_JOYSTICK
            || e.getAction() != MotionEvent.ACTION_MOVE) return super.dispatchGenericMotionEvent(e);
        float x = e.getAxisValue(MotionEvent.AXIS_HAT_X), y = e.getAxisValue(MotionEvent.AXIS_HAT_Y);
        if (Math.abs(x) < 0.5f) x = e.getAxisValue(MotionEvent.AXIS_X);
        if (Math.abs(y) < 0.5f) y = e.getAxisValue(MotionEvent.AXIS_Y);
        float lt = Math.max(e.getAxisValue(MotionEvent.AXIS_LTRIGGER), e.getAxisValue(MotionEvent.AXIS_BRAKE));
        float rt = Math.max(e.getAxisValue(MotionEvent.AXIS_RTRIGGER), e.getAxisValue(MotionEvent.AXIS_GAS));
        int m = 0;
        if (x < -0.5f) m |= 1 << LEFT;
        if (x > 0.5f) m |= 1 << RIGHT;
        if (y < -0.5f) m |= 1 << UP;
        if (y > 0.5f) m |= 1 << DOWN;
        if (lt > 0.5f) m |= 1 << L2;
        if (rt > 0.5f) m |= 1 << R2;
        axisButtons = m;
        return true;
    }

    // ---- lifecycle ----

    private void hideSystemUi() {
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }

    @Override
    protected void onResume() {
        super.onResume();
        hideSystemUi();
        surface.onResume();
        startEmulation();
    }

    /** First time a game is closed: its current picture becomes the card thumbnail on the start screen. */
    private void saveThumbnail() {
        if (!loaded || Native.frameCount() < 300) return;          // skip boot logos / black screens
        String id = getIntent().getStringExtra("id");
        File f = MainActivity.Thumbs.file(this, id);
        if (f.isFile()) return;
        int[] px = Native.snapshot();
        if (px == null || px.length < 3) return;
        try {
            android.graphics.Bitmap b = android.graphics.Bitmap.createBitmap(px, 2, px[0], px[0], px[1], android.graphics.Bitmap.Config.ARGB_8888);
            android.graphics.Bitmap scaled = android.graphics.Bitmap.createScaledBitmap(b, 640, 480, true);
            java.io.FileOutputStream out = new java.io.FileOutputStream(f);
            try { scaled.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out); } finally { out.close(); }
            Log.i(TAG, "thumbnail saved " + f);
        } catch (Exception e) {
            Log.w(TAG, "thumbnail not saved", e);
        }
    }

    @Override
    protected void onPause() {
        saveThumbnail();
        stopEmulation();
        surface.onPause();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        milo.stop();
        stopEmulation();
        super.onDestroy();
        if (loaded) Native.shutdown();
        // The core keeps global state; this activity runs in its own process (":emu").
        Process.killProcess(Process.myPid());
    }
}
