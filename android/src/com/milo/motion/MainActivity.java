package com.milo.motion;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.ComponentName;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;

import java.util.ArrayList;
import java.util.List;

public final class MainActivity extends Activity implements GameView.Host {
    private static final int REQ_PERMS = 1;
    private LinkManager link;
    private GameView view;
    private boolean asked = false;
    private DriverBridge driver;      // non-null while the PS1 Driver game is fed from here

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        link = new LinkManager(this, getSharedPreferences("milo", Context.MODE_PRIVATE));
        // test hook: adb shell am start -n com.milo.motion/.MainActivity --ei linkMode 2   (0 auto, 1 BLE, 2 Wi-Fi)
        int m = getIntent().getIntExtra("linkMode", -1);
        if (m >= 0 && m <= 2) link.setMode(m);
        view = new GameView(this, link, this);
        setContentView(view);
        view.requestFocus();
        // test hook: --ei screen 4  opens a game directly (4 = Milo Racer)
        int sc = getIntent().getIntExtra("screen", -2);
        if (sc >= -1) view.openScreenForTest(sc);
    }

    // Links live from onStart to onStop (NOT onResume/onPause): system dialogs such as the
    // permission prompt or the Wi-Fi "Connect to Milo-Motion?" prompt pause the activity, and
    // stopping the links there would cancel the very request the dialog is asking about.
    @Override protected void onStart() {
        super.onStart();
        if (driver != null) {                       // back from the Driver game: the UI loop polls again
            driver.stop();
            driver = null;
            view.driverScene().driverReturned(BleClient.now());
        }
        MouseService.appUsesSensor(true);           // the TV-wide mouse lets go of the sensor
        String[] missing = missingPermissions();
        if (missing.length == 0 || asked) startLinks();
        else { asked = true; requestPermissions(missing, REQ_PERMS); }
    }

    @Override protected void onStop() {
        if (driver == null) {                       // Milo Driver keeps the sensor link while the game runs
            link.stop();
            MouseService.appUsesSensor(false);      // outside Milo, Milo X is the TV's mouse
        }
        super.onStop();
    }

    @Override protected void onResume() {
        super.onResume();
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        view.startLoop();
    }

    @Override protected void onPause() {
        view.stopLoop();
        if (driver != null) driver.handOver();
        super.onPause();
    }

    private String[] btPerms() {
        return Build.VERSION.SDK_INT >= 31
                ? new String[]{Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT}
                : new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
    }

    private String[] missingPermissions() {
        List<String> need = new ArrayList<>();
        for (String p : btPerms()) if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) need.add(p);
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.NEARBY_WIFI_DEVICES);
        return need.toArray(new String[0]);
    }

    private void startLinks() {
        boolean bt = true;
        for (String p : btPerms()) if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) bt = false;
        link.setBleAllowed(bt);          // no Bluetooth permission -> Wi-Fi still works
        link.start();
    }

    @Override public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        if (code == REQ_PERMS) startLinks();
    }

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        if (view.onKey(e)) return true;
        return super.dispatchKeyEvent(e);
    }

    @Override protected void onDestroy() {
        if (driver != null) { driver.stop(); driver = null; link.stop(); MouseService.appUsesSensor(false); }
        super.onDestroy();
    }

    @Override public void exitGame() { finish(); }

    /** "Retro Games" tile: the PS1 Stream app's game list (PS1 discs and Sega cartridges). */
    @Override public String openRetroGames() {
        try {
            startActivity(new Intent().setComponent(new ComponentName(DriverBridge.PS1_PACKAGE, DriverBridge.PS1_PACKAGE + ".MainActivity"))
                    .putExtra("fromMilo", true));   // leaving a game there comes back to this menu
            return null;
        } catch (ActivityNotFoundException e) {
            return "PS1 Stream is not installed on this TV";
        }
    }

    @Override public void launchDriver(CarScene wheel) {
        if (driver != null) return;
        DriverBridge b = new DriverBridge(this, link, wheel);
        b.start();
        String err = DriverBridge.launchGame(this, "driver-openbios");   // Milo Driver = the PS1 Driver game only
        if (err != null) {
            b.stop();
            wheel.driverFailed(err, BleClient.now());
            return;
        }
        driver = b;
    }
}
