package com.milo.motion;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiNetworkSpecifier;
import android.os.Handler;
import android.os.Looper;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Wi-Fi link to the sensor's own hotspot "Milo-Motion" (no router needed).
 * Android 10+ joins it with a WifiNetworkSpecifier: the first time the TV asks the user
 * "Connect?", afterwards it connects silently. The network is app-only, so the TV keeps
 * its normal (Ethernet) internet. Protocol: UDP 192.168.4.1:4210, see firmware header.
 */
public final class WifiLink extends Link {
    public static final String SSID = "Milo-Motion", PASS = "milo-motion";
    private static final String HOST = "192.168.4.1";
    private static final int PORT = 4210;

    private final Context ctx;
    private final android.content.SharedPreferences prefs;
    private final Handler h = new Handler(Looper.getMainLooper());
    private final ConcurrentLinkedQueue<String> outbox = new ConcurrentLinkedQueue<>();
    private ConnectivityManager cm;
    private ConnectivityManager.NetworkCallback cb;
    private volatile Network network;
    private volatile boolean running = false;
    private Thread io;

    public WifiLink(Context ctx, ConcurrentLinkedQueue<Sample> out, android.content.SharedPreferences prefs) {
        super(out);
        this.ctx = ctx.getApplicationContext();
        this.prefs = prefs;
    }

    @Override public String type() { return "WI-FI"; }

    public boolean isRunning() { return running; }

    /** True once Android has granted the hotspot to this app (then no system prompt appears). */
    public boolean approved() { return prefs.getBoolean("wifiApproved", false); }

    @Override public void start() {
        if (running) return;
        running = true;
        cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (approved()) request();
        else setState(NEEDS_OK, "Press OK to connect over Wi-Fi");   // the game shows an explanation first
    }

    /** User pressed OK on the explanation screen: now ask Android (system prompt appears). */
    public void proceed() {
        if (running && (NEEDS_OK.equals(state) || SKIPPED.equals(state)) && cb == null) request();
    }

    /** User pressed BACK on the explanation screen: do not ask now (menu "Reconnect" asks again). */
    public void skip() {
        if (NEEDS_OK.equals(state)) setState(SKIPPED, "Wi-Fi skipped - Settings > Reconnect sensor to try again");
    }

    private void request() {
        if (!running) return;
        WifiNetworkSpecifier spec = new WifiNetworkSpecifier.Builder()
                .setSsid(SSID).setWpa2Passphrase(PASS).build();
        NetworkRequest req = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(spec).build();
        cb = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network n) {
                network = n;
                if (!approved()) prefs.edit().putBoolean("wifiApproved", true).apply();
                setState(CONNECTING, "Wi-Fi joined, contacting sensor...");
                startIo(n);
            }

            @Override public void onUnavailable() {   // user declined, or hotspot not found
                network = null;
                cb = null;
                if (approved()) {                     // granted before: sensor probably off, retry quietly
                    setState(DISCONNECTED, "Milo-Motion Wi-Fi not found (sensor off?), retrying...");
                    h.postDelayed(WifiLink.this::request, 10000);
                } else {                              // never granted: explain again instead of re-prompting
                    setState(NEEDS_OK, "Wi-Fi was not connected. Press OK to try again");
                }
            }

            @Override public void onLost(Network n) {
                network = null;
                stopIo();
                reconnects++;
                setState(DISCONNECTED, "Wi-Fi lost, reconnecting...");
            }
        };
        setState(SCANNING, "Joining Wi-Fi \"" + SSID + "\" (accept on TV if asked)");
        try {
            cm.requestNetwork(req, cb);
        } catch (Exception e) {
            setState(UNAVAILABLE, "Wi-Fi request failed: " + e.getMessage());
            cb = null;
        }
    }

    @Override public void stop() {
        running = false;
        h.removeCallbacksAndMessages(null);
        stopIo();
        if (cb != null) {
            try { cm.unregisterNetworkCallback(cb); } catch (Exception ignored) { }
            cb = null;
        }
        network = null;
        setState(STOPPED, "");
    }

    @Override public void reconnect() {
        if (!running) return;
        boolean wasSkipped = SKIPPED.equals(state);
        stop();
        start();
        if (wasSkipped && !approved()) setState(NEEDS_OK, "Press OK to connect over Wi-Fi");
    }

    @Override public void sendCommand(String cmd) { outbox.add(cmd); }

    private void stopIo() {
        Thread t = io;
        io = null;
        if (t != null) t.interrupt();
    }

    private void startIo(Network n) {
        stopIo();
        Thread t = new Thread(() -> ioLoop(n), "MiloWifi");
        io = t;
        t.start();
    }

    private void ioLoop(Network n) {
        try (DatagramSocket s = new DatagramSocket()) {
            n.bindSocket(s);                         // route over the sensor's Wi-Fi, not Ethernet
            s.setSoTimeout(100);
            InetAddress host = InetAddress.getByName(HOST);
            byte[] buf = new byte[64];
            double lastHello = 0, lastPing = 0;
            boolean streaming = false;
            resetSeq();
            lastDataT = now();
            while (running && io == Thread.currentThread()) {
                double t = now();
                if (t - lastHello > 1.0) { send(s, host, "h"); lastHello = t; }
                if (streaming && t - lastPing > 1.0) { send(s, host, nextPing()); lastPing = t; }
                String cmd;
                while ((cmd = outbox.poll()) != null) send(s, host, cmd);
                try {
                    DatagramPacket dp = new DatagramPacket(buf, buf.length);
                    s.receive(dp);
                    if (dp.getLength() < 2) continue;
                    byte[] body = Arrays.copyOfRange(buf, 1, dp.getLength());
                    double rt = now();
                    if (buf[0] == 'D') {
                        if (handleData(body, rt) && !STREAMING.equals(state)) {
                            streaming = true;
                            deviceName = SSID + " " + HOST;
                            setState(STREAMING, deviceName);
                        }
                    } else if (buf[0] == 'E') {
                        handleEvent(body, rt);
                    }
                } catch (SocketTimeoutException ignored) {
                    // no packet in 100 ms: fall through to the watchdog
                }
                if (streaming && now() - lastDataT > 1.0 && STREAMING.equals(state)) {
                    setState(NO_DATA, "Wi-Fi connected, but no data for 1 s");
                }
            }
        } catch (Exception e) {
            if (running) setState(DISCONNECTED, "Wi-Fi socket error: " + e.getMessage());
        }
    }

    private static void send(DatagramSocket s, InetAddress host, String msg) {
        byte[] b = msg.getBytes(StandardCharsets.US_ASCII);
        try { s.send(new DatagramPacket(b, b.length, host, PORT)); } catch (Exception ignored) { }
    }
}
