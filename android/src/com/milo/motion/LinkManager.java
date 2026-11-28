package com.milo.motion;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Chooses the transport. AUTO: Bluetooth first; if it is missing, off, or does not stream
 * within 6 s, Wi-Fi (sensor hotspot) is started as well. The active link is BLE whenever BLE
 * streams, otherwise Wi-Fi. Only samples from the active link reach the game.
 */
public final class LinkManager extends Link {
    public static final int AUTO = 0, BLE_ONLY = 1, WIFI_ONLY = 2;
    public static final String[] MODE_NAMES = {"AUTO", "BLUETOOTH", "WI-FI"};
    private static final double BLE_GRACE_S = 6.0;

    public final BleClient ble;
    public final WifiLink wifi;
    private final SharedPreferences prefs;
    private final Handler h = new Handler(Looper.getMainLooper());
    private int mode;
    private boolean running = false, bleAllowed = true;
    private double bleNotStreamingSince = 0;
    private volatile Link active = null;

    public LinkManager(Context ctx, SharedPreferences prefs) {
        super(new ConcurrentLinkedQueue<>());
        this.prefs = prefs;
        ble = new BleClient(ctx, samples);
        wifi = new WifiLink(ctx, samples, prefs);
        mode = prefs.getInt("linkMode", AUTO);
    }

    public int mode() { return mode; }

    /** The link whose microphone readings count (the active one, else Bluetooth). */
    public Link micLink() {
        Link a = active;
        return a != null ? a : ble;
    }

    public void setMode(int m) {
        mode = m;
        prefs.edit().putInt("linkMode", m).apply();
        Log.i(TAG, "link mode " + MODE_NAMES[m]);
        if (running) { stop(); start(); }
    }

    /** Bluetooth runtime permission missing: run Wi-Fi only (still useful). */
    public void setBleAllowed(boolean allowed) { bleAllowed = allowed; }

    @Override public String type() {
        Link a = active;
        if (a != null) return a.type();
        return mode == WIFI_ONLY || (wifi.isRunning() && !STREAMING.equals(ble.state)) ? "WI-FI" : "BLE";
    }

    @Override public void start() {
        if (running) return;
        running = true;
        bleNotStreamingSince = now();
        boolean bleUsable = bleAllowed && ble.hardwarePresent();
        if (mode != WIFI_ONLY && bleUsable) ble.start();
        if (mode == WIFI_ONLY || (mode == AUTO && !bleUsable)) wifi.start();
        if (mode == BLE_ONLY && !bleUsable) setState(UNAVAILABLE, bleAllowed ? "This TV has no Bluetooth" : "Bluetooth permission denied");
        h.post(tick);
    }

    @Override public void stop() {
        running = false;
        h.removeCallbacksAndMessages(null);
        ble.stop();
        wifi.stop();
        active = null;
        samples.clear();
        setState(STOPPED, "");
    }

    @Override public void reconnect() {
        Link a = active;
        if (a != null) a.reconnect();
        else { ble.reconnect(); wifi.reconnect(); }
    }

    @Override public void sendCommand(String cmd) {
        Link a = active;
        if (a != null) a.sendCommand(cmd);
    }

    /** Only samples from the active link; samples from the other link are dropped. */
    @Override public Sample poll() {
        Sample s;
        while ((s = samples.poll()) != null) {
            Link a = active;
            if (a == null || s.src == a) return s;
        }
        return null;
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!running) return;
            double t = now();
            boolean bleStreaming = STREAMING.equals(ble.state);
            if (bleStreaming) bleNotStreamingSince = t;
            // AUTO fallback: BLE did not deliver for a while -> also bring up Wi-Fi
            if (mode == AUTO && !wifi.isRunning() && !bleStreaming && t - bleNotStreamingSince > BLE_GRACE_S) {
                Log.i(TAG, "BLE not streaming for " + BLE_GRACE_S + " s -> starting Wi-Fi fallback");
                wifi.start();
            }
            Link prev = active;
            if (mode == BLE_ONLY) active = ble;
            else if (mode == WIFI_ONLY) active = wifi;
            else active = bleStreaming ? ble : (STREAMING.equals(wifi.state) ? wifi : null);
            if (prev != active) Log.i(TAG, "active link: " + (active == null ? "none" : active.type()));

            // mirror the relevant link's status for the game/HUD
            Link show = active != null ? active : (wifi.isRunning() && !BleClient.CONNECTING.equals(ble.state) ? wifi : ble);
            if (mode == BLE_ONLY && UNAVAILABLE.equals(state)) show = null;
            if (show != null) {
                state = show.state;
                detail = show.detail;
                rttMs = show.rttMs;
                invalid = show.invalid;
                gaps = show.gaps;
                deviceName = show.deviceName;
            }
            reconnects = ble.reconnects + wifi.reconnects;
            h.postDelayed(this, 100);
        }
    };
}
