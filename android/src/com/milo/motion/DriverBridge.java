package com.milo.motion;

import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import java.util.Locale;

/**
 * Milo Driver: the PS1 "Driver" game runs in the PS1 Stream app (dev.ps1stream.tv). Milo keeps the
 * sensor link and, while that game is in front, a thread here feeds every sensor sample to the
 * Driver wheel scene and sends the result to the game through BridgeService (Binder Messenger;
 * the game side is MiloWheel.java in the PS1 project). That foreground service also keeps this
 * process running while Milo is in the background.
 */
final class DriverBridge {
    static final String PS1_PACKAGE = "dev.ps1stream.tv";
    private static final String TAG = "MiloBle";

    private final Context ctx;
    private final Link link;
    private final CarScene scene;
    private final AccelTools.LinearAccel la = new AccelTools.LinearAccel();
    private volatile boolean running, handedOver;
    private Thread thread;
    private long sent;

    DriverBridge(Context ctx, Link link, CarScene scene) {
        this.ctx = ctx;
        this.link = link;
        this.scene = scene;
    }

    boolean isRunning() { return running; }

    /** Opens the Driver game (disc id from prefs "driverId"). Returns an error message, or null. */
    static String launchGame(Context ctx, String discId) {
        Intent i = new Intent().setComponent(new ComponentName(PS1_PACKAGE, PS1_PACKAGE + ".MainActivity"))
                .putExtra("id", discId).putExtra("autostart", true).putExtra("finishAfterLaunch", true);
        try {
            ctx.startActivity(i);
            return null;
        } catch (ActivityNotFoundException e) {
            return "PS1 Stream (dev.ps1stream.tv) is not installed on this TV";
        } catch (RuntimeException e) {
            return "Could not open Driver: " + e.getMessage();
        }
    }

    /** Starts feeding the game. Call while Milo is still in front (foreground-service rule). */
    void start() {
        if (running) return;
        running = true;
        try {
            ctx.startForegroundService(new Intent(ctx, BridgeService.class));
        } catch (RuntimeException e) {
            Log.w(TAG, "driver bridge: foreground service not started", e);
        }
        thread = new Thread(this::loop, "driver-bridge");
        thread.setPriority(Thread.MAX_PRIORITY);
        thread.start();
        Log.i(TAG, "driver bridge started");
    }

    /** Milo's UI loop has stopped (activity paused): from now on only this thread polls the link. */
    void handOver() { handedOver = true; }

    /** Stops feeding (Milo is in front again). The UI loop may poll the link after this returns. */
    void stop() {
        if (!running) return;
        running = false;
        if (thread != null) {
            try { thread.join(1000); } catch (InterruptedException ignored) {}
            thread = null;
        }
        ctx.stopService(new Intent(ctx, BridgeService.class));
        Log.i(TAG, "driver bridge stopped after " + sent + " messages");
    }

    private void loop() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY);
        double lastLog = 0;
        try {
            while (running) {
                if (!handedOver) { Thread.sleep(5); continue; }
                Link.Sample s = link.poll();
                if (s == null) { Thread.sleep(2); continue; }
                if (s.p.hasAccelAxes) la.update(s.p.ax, s.p.ay, s.p.az, s.p.roll, s.p.pitch, s.p.gyro, s.t);
                scene.onSample(s.p, s.t, la);
                int steer = (int) Math.round(MotionProcessor.clamp(scene.steerOut, -1, 1) * 1000);
                if (BridgeService.sendWheel(steer, scene.gas, scene.brake)) sent++;
                if (s.t - lastLog > 1.0) {
                    lastLog = s.t;
                    Log.i(TAG, String.format(Locale.US, "driver bridge steer=%d push=%.1f gas=%b brake=%b sent=%d",
                            steer, scene.push, scene.gas, scene.brake, sent));
                }
            }
        } catch (InterruptedException ignored) {
        } catch (RuntimeException e) {
            Log.w(TAG, "driver bridge failed", e);
        }
    }
}
