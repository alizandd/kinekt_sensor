package com.milo.motion;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;
import android.util.Log;

/**
 * Milo Driver: while the PS1 Driver game (dev.ps1stream.tv) is in front, this foreground service
 * (1) keeps Milo's process running so the sensor link and DriverBridge stay alive, and
 * (2) is the channel to the game: the game binds here and registers a Messenger (MSG_REGISTER,
 *     replyTo), and DriverBridge sends it one MSG_WHEEL per sensor sample:
 *     arg1 = steer -1000..1000, arg2 = bit 0 gas, bit 1 brake.
 * Binder, not a socket: the TV's Low Power Standby firewall blocks background apps' network,
 * loopback included (sendto EPERM), but not Binder.
 */
public final class BridgeService extends Service {
    static final int MSG_REGISTER = 1, MSG_WHEEL = 2;
    private static final String CHANNEL = "milo_driver";
    private static volatile Messenger client;

    private final Messenger inbox = new Messenger(new Handler(Looper.getMainLooper(), m -> {
        if (m.what == MSG_REGISTER && m.replyTo != null) {
            client = m.replyTo;
            Log.i("MiloBle", "driver bridge: game registered");
        }
        return true;
    }));

    /** Sends one wheel reading to the game, if it is bound. Returns false when no game is listening. */
    static boolean sendWheel(int steer, boolean gas, boolean brake) {
        Messenger c = client;
        if (c == null) return false;
        try {
            c.send(Message.obtain(null, MSG_WHEEL, steer, (gas ? 1 : 0) | (brake ? 2 : 0)));
            return true;
        } catch (RemoteException e) {
            client = null;                      // the game exited
            return false;
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Milo Driver", NotificationManager.IMPORTANCE_LOW));
        Notification n = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle("Milo Driver")
                .setContentText("Milo X is steering the Driver game")
                .setOngoing(true)
                .build();
        startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        return START_NOT_STICKY;
    }

    @Override public IBinder onBind(Intent intent) { return inbox.getBinder(); }

    @Override public boolean onUnbind(Intent intent) {
        client = null;
        return false;
    }
}
