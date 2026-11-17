package com.milo.motion;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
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
    }

    // Links live from onStart to onStop (NOT onResume/onPause): system dialogs such as the
    // permission prompt or the Wi-Fi "Connect to Milo-Motion?" prompt pause the activity, and
    // stopping the links there would cancel the very request the dialog is asking about.
    @Override protected void onStart() {
        super.onStart();
        String[] missing = missingPermissions();
        if (missing.length == 0 || asked) startLinks();
        else { asked = true; requestPermissions(missing, REQ_PERMS); }
    }

    @Override protected void onStop() {
        link.stop();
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

    @Override public void exitGame() { finish(); }
}
