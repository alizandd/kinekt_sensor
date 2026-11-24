package com.milo.motion;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.os.ParcelUuid;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.lang.reflect.Method;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Bluetooth LE link. A Milo X controller that is already paired with the TV (it is the TV's remote)
 * is used directly: the app opens GATT on that bonded device, no scan, and shares the remote's own
 * link. Otherwise it scans for an old "Milo-Motion" sensor by service UUID. Then it connects, subscribes to DATA/EVENT,
 * pings once per second and reconnects automatically. All BLE calls run on the main looper.
 */
@SuppressLint("MissingPermission")  // permissions are checked by MainActivity before start()
public final class BleClient extends Link {
    public static final UUID SERVICE = UUID.fromString("4d494c4f-0000-4a0b-9c1e-6d696c6f6d6f");
    public static final UUID DATA = UUID.fromString("4d494c4f-0001-4a0b-9c1e-6d696c6f6d6f");
    public static final UUID CMD = UUID.fromString("4d494c4f-0002-4a0b-9c1e-6d696c6f6d6f");
    public static final UUID EVENT = UUID.fromString("4d494c4f-0003-4a0b-9c1e-6d696c6f6d6f");
    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    private final Context ctx;
    private final Handler h = new Handler(Looper.getMainLooper());
    private BluetoothAdapter adapter;
    private BluetoothLeScanner scanner;
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic cmdChar;
    private boolean running = false, scanning = false, ready = false;
    private double connectStartT = 0;
    // Paired Milo X: tried first; after it turns out not to carry the Milo service, scan instead for a while.
    private boolean viaPaired = false, refreshed = false;
    private double pairedSkipUntil = 0;
    private final Runnable scanTask = this::scanLoop;   // one instance so removeCallbacks works

    public BleClient(Context ctx, ConcurrentLinkedQueue<Sample> out) {
        super(out);
        this.ctx = ctx.getApplicationContext();
    }

    @Override public String type() { return "BLE"; }

    /** False if the TV has no Bluetooth LE hardware at all. */
    public boolean hardwarePresent() {
        BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        return bm != null && bm.getAdapter() != null
                && ctx.getPackageManager().hasSystemFeature("android.hardware.bluetooth_le");
    }

    @Override public void start() {
        if (running) return;
        running = true;
        BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        adapter = bm == null ? null : bm.getAdapter();
        if (adapter == null) {
            setState(UNAVAILABLE, "This TV has no Bluetooth");
            return;
        }
        h.post(scanTask);
        h.postDelayed(watchdog, 500);
        h.postDelayed(pinger, 1000);
    }

    @Override public void stop() {
        running = false;
        h.removeCallbacksAndMessages(null);
        stopScan();
        closeGatt();
        setState(STOPPED, "");
    }

    @Override public void reconnect() {
        if (!running) return;
        closeGatt();
        h.removeCallbacks(scanTask);
        h.postDelayed(scanTask, 300);
    }

    // ---------------- scanning ----------------
    private void scanLoop() {
        if (!running || gatt != null) return;
        if (adapter == null || !adapter.isEnabled()) {
            setState(BT_OFF, "Bluetooth is off");
            h.postDelayed(scanTask, 2000);
            return;
        }
        scanner = adapter.getBluetoothLeScanner();
        if (scanner == null) {
            h.postDelayed(scanTask, 2000);
            return;
        }
        if (!scanning && now() >= pairedSkipUntil) {
            BluetoothDevice paired = pairedMilo();
            if (paired != null) {
                connect(paired, paired.getName(), true);
                return;
            }
        }
        if (!scanning) {
            ScanFilter f = new ScanFilter.Builder().setServiceUuid(new ParcelUuid(SERVICE)).build();
            ScanSettings s = new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
            try {
                scanner.startScan(Collections.singletonList(f), s, scanCb);
                scanning = true;
                setState(SCANNING, "Looking for Milo-Motion sensor...");
            } catch (Exception e) {
                setState(DISCONNECTED, "scan error: " + e.getMessage());
                h.postDelayed(scanTask, 3000);
            }
        }
    }

    private void stopScan() {
        if (scanning && scanner != null) {
            try { scanner.stopScan(scanCb); } catch (Exception ignored) { }
        }
        scanning = false;
    }

    /** A bonded Bluetooth LE device named "Milo X…" (the controller paired as the TV's remote), or null. */
    private BluetoothDevice pairedMilo() {
        try {
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            if (bonded == null) return null;
            for (BluetoothDevice d : bonded) {
                String n = d.getName();
                int t = d.getType();
                if (n != null && n.startsWith("Milo X")
                        && (t == BluetoothDevice.DEVICE_TYPE_LE || t == BluetoothDevice.DEVICE_TYPE_DUAL)) {
                    return d;
                }
            }
        } catch (SecurityException e) {
            Log.w(TAG, "no permission to list paired devices: " + e.getMessage());
        }
        return null;
    }

    private void connect(BluetoothDevice d, String name, boolean paired) {
        viaPaired = paired;
        refreshed = false;
        deviceName = (name != null ? name : "Milo") + " " + d.getAddress();
        setState(CONNECTING, paired ? deviceName + " (paired remote)" : deviceName);
        connectStartT = now();
        gatt = d.connectGatt(ctx, false, gattCb, BluetoothDevice.TRANSPORT_LE);
    }

    /** Drops the TV's cached GATT table (hidden API), so a service added by a firmware update shows up. */
    private static boolean refreshCache(BluetoothGatt g) {
        try {
            Method m = g.getClass().getMethod("refresh");
            Object r = m.invoke(g);
            return r instanceof Boolean && (Boolean) r;
        } catch (Exception e) {
            return false;
        }
    }

    private final ScanCallback scanCb = new ScanCallback() {
        @Override public void onScanResult(int type, ScanResult r) {
            if (gatt != null || !running) return;
            stopScan();
            String n = r.getScanRecord() != null ? r.getScanRecord().getDeviceName() : null;
            connect(r.getDevice(), n, false);
        }

        @Override public void onScanFailed(int code) {
            scanning = false;
            setState(DISCONNECTED, "scan failed (" + code + "), retrying");
            h.postDelayed(scanTask, 3000);
        }
    };

    // ---------------- GATT ----------------
    private void closeGatt() {
        ready = false;
        cmdChar = null;
        if (gatt != null) {
            try { gatt.disconnect(); gatt.close(); } catch (Exception ignored) { }
            gatt = null;
        }
    }

    private final BluetoothGattCallback gattCb = new BluetoothGattCallback() {
        @Override public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            h.post(() -> {
                if (g != gatt) return;
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH);  // ~11-15 ms interval
                    g.discoverServices();
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    closeGatt();
                    reconnects++;
                    setState(DISCONNECTED, "sensor disconnected (status " + status + "), searching...");
                    h.postDelayed(scanTask, 1000);
                }
            });
        }

        @Override public void onServicesDiscovered(BluetoothGatt g, int status) {
            h.post(() -> {
                if (g != gatt) return;
                BluetoothGattService svc = g.getService(SERVICE);
                if (svc == null && viaPaired && !refreshed) {
                    // The TV may hold the remote's GATT table from before the Milo service existed.
                    refreshed = true;
                    if (refreshCache(g)) {
                        Log.i(TAG, "Milo service missing on the paired remote; refreshed the GATT cache, rediscovering");
                        h.postDelayed(() -> { if (g == gatt) g.discoverServices(); }, 300);
                        return;
                    }
                }
                if (svc == null) {
                    setState(DISCONNECTED, viaPaired ? "paired Milo X has no motion service (update its firmware?)" : "Milo service not found");
                    if (viaPaired) pairedSkipUntil = now() + 30.0;  // look for an old sensor meanwhile
                    closeGatt();
                    h.postDelayed(scanTask, 2000);
                    return;
                }
                cmdChar = svc.getCharacteristic(CMD);
                enableNotify(g, svc.getCharacteristic(DATA));   // EVENT follows in onDescriptorWrite
            });
        }

        @Override public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
            h.post(() -> {
                if (g != gatt) return;
                if (d.getCharacteristic().getUuid().equals(DATA)) {
                    BluetoothGattService svc = g.getService(SERVICE);
                    enableNotify(g, svc.getCharacteristic(EVENT));
                } else {
                    ready = true;
                    resetSeq();
                    lastDataT = now();
                    setState(STREAMING, deviceName);
                    sendCommand("i");
                }
            });
        }

        @SuppressWarnings("deprecation")
        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            byte[] v = c.getValue();
            double t = now();
            if (DATA.equals(c.getUuid())) {
                if (handleData(v, t) && !STREAMING.equals(state) && ready) setState(STREAMING, deviceName);
            } else if (EVENT.equals(c.getUuid())) {
                handleEvent(v, t);
            }
        }
    };

    @SuppressWarnings("deprecation")
    private void enableNotify(BluetoothGatt g, BluetoothGattCharacteristic c) {
        if (c == null) return;
        g.setCharacteristicNotification(c, true);
        BluetoothGattDescriptor d = c.getDescriptor(CCCD);
        if (d == null) return;
        d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
        g.writeDescriptor(d);
    }

    @SuppressWarnings("deprecation")
    @Override public void sendCommand(String cmd) {
        h.post(() -> {
            if (!ready || gatt == null || cmdChar == null) return;
            cmdChar.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
            cmdChar.setValue(cmd.getBytes(StandardCharsets.US_ASCII));
            gatt.writeCharacteristic(cmdChar);
        });
    }

    // ---------------- timers ----------------
    private final Runnable pinger = new Runnable() {
        @Override public void run() {
            if (!running) return;
            if (ready) sendCommand(nextPing());
            h.postDelayed(this, 1000);
        }
    };

    private final Runnable watchdog = new Runnable() {
        @Override public void run() {
            if (!running) return;
            if (ready && STREAMING.equals(state) && now() - lastDataT > 1.0) {
                setState(NO_DATA, "connected, but no data for 1 s");
            }
            // A connect attempt that hangs (e.g. the TV still holds a stale link) is restarted.
            if (CONNECTING.equals(state) && now() - connectStartT > 8.0) {
                setState(DISCONNECTED, "connect timed out, retrying...");
                reconnect();
            }
            if (adapter != null && !adapter.isEnabled() && !BT_OFF.equals(state)) {
                closeGatt();
                stopScan();
                scanLoop();
            }
            h.postDelayed(this, 500);
        }
    };
}
