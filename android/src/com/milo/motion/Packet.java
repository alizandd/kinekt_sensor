package com.milo.motion;

/** Decodes the firmware's 11-byte BLE DATA packet and EVENT packets. Never throws. */
public final class Packet {
    public int seq;
    public double roll, pitch, gyro, accel;
    public boolean sensorOk;
    public boolean hasGyroAxes;
    public double gx, gy, gz;          // deg/s, sensor frame (firmware >= 1.2, 17-byte packet)
    public boolean hasAccelAxes;
    public double ax, ay, az;          // g, sensor frame, +-8 g (firmware >= 1.3, 19-byte packet)

    public static int u16(byte[] b, int i) { return (b[i] & 0xFF) | ((b[i + 1] & 0xFF) << 8); }

    public static int i16(byte[] b, int i) { return (short) u16(b, i); }

    /** @return decoded packet, or null if malformed / out of range. */
    public static Packet parseData(byte[] b) {
        if (b == null || b.length < 11) return null;
        Packet p = new Packet();
        p.seq = u16(b, 0);
        p.roll = i16(b, 2) / 100.0;
        p.pitch = i16(b, 4) / 100.0;
        p.gyro = i16(b, 6) / 10.0;
        p.accel = u16(b, 8) / 1000.0;
        p.sensorOk = (b[10] & 1) != 0;
        if (b.length >= 17) {
            p.hasGyroAxes = true;
            p.gx = i16(b, 11) / 10.0;
            p.gy = i16(b, 13) / 10.0;
            p.gz = i16(b, 15) / 10.0;
        }
        if (b.length >= 19) {            // firmware >= 1.3: bytes 6..9 carry ax, ay; az at 17
            p.hasAccelAxes = true;
            p.ax = i16(b, 6) / 1000.0;
            p.ay = i16(b, 8) / 1000.0;
            p.az = i16(b, 17) / 1000.0;
            p.accel = Math.sqrt(p.ax * p.ax + p.ay * p.ay + p.az * p.az);
            p.gyro = Math.sqrt(p.gx * p.gx + p.gy * p.gy + p.gz * p.gz);
        }
        if (p.roll < -180.5 || p.roll > 180.5 || p.pitch < -90.5 || p.pitch > 90.5) return null;
        return p;
    }

    public static final int EV_PONG = 1, EV_STATUS = 2, EV_ERR = 3, EV_MIC = 4;   // EV_MIC: Milo X microphone, u16 rms mV, u16 pp mV, u16 pitch 0.1 Hz

    /** Pong id, or -1 if not a pong packet. */
    public static long pongId(byte[] b) {
        if (b == null || b.length < 5 || b[0] != EV_PONG) return -1;
        return (b[1] & 0xFFL) | ((b[2] & 0xFFL) << 8) | ((b[3] & 0xFFL) << 16) | ((b[4] & 0xFFL) << 24);
    }
}
