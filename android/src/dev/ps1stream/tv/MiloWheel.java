package dev.ps1stream.tv;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.Log;

/**
 * Steering from the Milo Motion app (com.milo.motion), which owns the motion sensor. Milo's
 * "Milo Driver" game starts its BridgeService and then this game; we bind to that service, register
 * a Messenger, and receive one message per sensor sample:
 *   what = MSG_WHEEL, arg1 = steer -1000..1000, arg2 = bit 0 gas, bit 1 brake.
 * Binder rather than a socket: the TV's Low Power Standby firewall blocks network traffic of
 * background apps (loopback too). Values older than STALE_MS count as "no wheel" (neutral), so a
 * closed Milo app never leaves the car steering or accelerating.
 */
final class MiloWheel {
    private static final String TAG = "PS1Milo";
    private static final int MSG_REGISTER = 1, MSG_WHEEL = 2;
    private static final long STALE_MS = 400;
    private static final ComponentName SERVICE =
        new ComponentName("com.milo.motion", "com.milo.motion.BridgeService");

    private volatile long lastAt;            // uptime of the last reading
    private volatile int steer;              // -1000..1000
    private volatile boolean gas, brake;
    private volatile long messages;
    private HandlerThread thread;
    private Messenger inbox;
    private Context ctx;
    private boolean bound;

    private final ServiceConnection conn = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder service) {
            Message m = Message.obtain(null, MSG_REGISTER);
            m.replyTo = inbox;
            try {
                new Messenger(service).send(m);
                Log.i(TAG, "registered with Milo Motion");
            } catch (RemoteException e) {
                Log.w(TAG, "Milo register failed", e);
            }
        }
        @Override public void onServiceDisconnected(ComponentName name) { lastAt = 0; }
    };

    void start(Context context) {
        if (thread != null) return;
        ctx = context.getApplicationContext();
        thread = new HandlerThread("milo-wheel", android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY);
        thread.start();
        inbox = new Messenger(new Handler(thread.getLooper(), new Handler.Callback() {
            @Override public boolean handleMessage(Message m) {
                if (m.what != MSG_WHEEL) return false;
                steer = Math.max(-1000, Math.min(1000, m.arg1));
                gas = (m.arg2 & 1) != 0;
                brake = (m.arg2 & 2) != 0;
                lastAt = SystemClock.uptimeMillis();
                if (messages++ == 0) Log.i(TAG, "Milo wheel connected");
                return true;
            }
        }));
        // No BIND_AUTO_CREATE: only connects while Milo Driver has its bridge running.
        try {
            bound = ctx.bindService(new Intent().setComponent(SERVICE), conn, 0);
        } catch (RuntimeException e) {
            bound = false;
        }
        Log.i(TAG, bound ? "waiting for Milo Motion" : "Milo Motion not installed");
    }

    void stop() {
        if (bound) {
            try { ctx.unbindService(conn); } catch (RuntimeException ignored) {}
            bound = false;
        }
        if (thread != null) {
            thread.quitSafely();
            thread = null;
        }
        lastAt = 0;
    }

    boolean active() { return lastAt != 0 && SystemClock.uptimeMillis() - lastAt < STALE_MS; }
    int steer() { return active() ? steer : 0; }
    boolean gas() { return active() && gas; }
    boolean brake() { return active() && brake; }
    long messages() { return messages; }
}
