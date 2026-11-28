package com.milo.motion;

import android.os.SystemClock;
import android.util.Log;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * A connection to the Milo sensor (Bluetooth LE or Wi-Fi). Packet decoding, ping/pong latency
 * and event handling are shared here so both transports behave identically.
 */
public abstract class Link {
    public static final String BT_OFF = "BLUETOOTH_OFF", SCANNING = "SEARCHING", CONNECTING = "CONNECTING",
            STREAMING = "STREAMING", NO_DATA = "NO_DATA", SENSOR_ERROR = "SENSOR_ERROR",
            DISCONNECTED = "DISCONNECTED", STOPPED = "STOPPED", UNAVAILABLE = "UNAVAILABLE",
            NEEDS_OK = "WIFI_NEEDS_OK", SKIPPED = "WIFI_SKIPPED";

    /** One received sample: decoded packet + receive time (s, elapsedRealtime) + which link. */
    public static final class Sample {
        public final Packet p;
        public final double t;
        public final Link src;
        Sample(Packet p, double t, Link src) { this.p = p; this.t = t; this.src = src; }
    }

    protected static final String TAG = "MiloBle";
    public final ConcurrentLinkedQueue<Sample> samples;
    public volatile String state = STOPPED;
    public volatile String detail = "";
    public volatile double rttMs = -1;
    public volatile int packets = 0, invalid = 0, gaps = 0, reconnects = 0;
    public volatile String deviceName = "-";
    /** Milo X microphone, 40 ms windows (EVENT 0x04): RMS and peak-to-peak of the sound in mV,
     *  pitch in Hz (0 = no clear note; firmware with pitch only). */
    public volatile double micRms = -1, micPp = 0, micHz = 0, micAper = 1, micT = 0;
    public volatile int micCount = 0;
    protected volatile double lastDataT = 0;
    private int lastSeq = -1;
    private long pingId = 0;
    private final Map<Long, Double> pings = new HashMap<>();

    protected Link(ConcurrentLinkedQueue<Sample> out) { this.samples = out; }

    public static double now() { return SystemClock.elapsedRealtimeNanos() / 1e9; }

    /** Short name shown in the HUD, e.g. "BLE" or "WI-FI". */
    public abstract String type();

    public abstract void start();

    public abstract void stop();

    public abstract void reconnect();

    public abstract void sendCommand(String cmd);

    /** Next sample for the game (a manager may filter by active link). */
    public Sample poll() { return samples.poll(); }

    protected void setState(String s, String d) {
        if (!s.equals(state) || !d.equals(detail)) Log.i(TAG, type() + " " + s + " " + d);
        state = s;
        detail = d;
    }

    protected void resetSeq() { lastSeq = -1; }

    /** DATA packet from the sensor. Returns true if valid. */
    protected boolean handleData(byte[] v, double t) {
        Packet p = Packet.parseData(v);
        if (p == null) { invalid++; return false; }
        packets++;
        if (lastSeq >= 0 && p.seq != ((lastSeq + 1) & 0xFFFF)) gaps++;
        lastSeq = p.seq;
        lastDataT = t;
        samples.add(new Sample(p, t, this));
        while (samples.size() > 400) samples.poll();
        return true;
    }

    /** EVENT packet: pong / status / error. */
    protected void handleEvent(byte[] v, double t) {
        long id = Packet.pongId(v);
        if (id >= 0) {
            synchronized (pings) {
                Double sent = pings.remove(id);
                if (sent != null) {
                    double ms = (t - sent) * 1000.0;
                    rttMs = rttMs < 0 ? ms : 0.8 * rttMs + 0.2 * ms;
                }
            }
        } else if (v != null && v.length >= 5 && v[0] == Packet.EV_MIC) {
            micRms = Packet.u16(v, 1);
            micPp = Packet.u16(v, 3);
            micHz = v.length >= 7 ? Packet.u16(v, 5) / 10.0 : 0;
            micAper = v.length >= 8 ? (v[7] & 0xFF) / 255.0 : (micHz > 0 ? 0 : 1);   // 7-byte firmware: only clear notes
            micT = t;
            micCount++;
        } else if (v != null && v.length >= 4 && v[0] == Packet.EV_STATUS && v[3] == 0) {
            setState(SENSOR_ERROR, "MPU6050 not found - check wiring");
        } else if (v != null && v.length >= 2 && v[0] == Packet.EV_ERR) {
            setState(SENSOR_ERROR, "MPU6050 read error " + (v[1] & 0xFF));
        }
    }

    /** Creates a ping command and remembers its send time. */
    protected String nextPing() {
        long id = ++pingId;
        synchronized (pings) {
            pings.put(id, now());
            if (pings.size() > 20) pings.remove(Collections.min(pings.keySet()));
        }
        return "p" + id;
    }
}
