package dev.routeair.bridge;

import android.Manifest;
import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.media.projection.MediaProjectionManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

public class MainActivity extends Activity {
    static final String ACTION_PERM = "dev.routeair.bridge.USB_PERMISSION";
    static final int BG = 0xFF15171B;
    private static final int REQ_CAPTURE = 7;

    private BridgeButton bridge;
    private TextView status, hint, volLabel;
    private SeekBar vol;
    private LinearLayout volRow;
    private boolean autoOffer;     // adapter was just plugged in: offer the bridge once
    private boolean consentShowing;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private final BroadcastReceiver permReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            if (i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) keepAlive();
            refresh();
        }
    };

    private int dp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    private void keepAlive() {
        startForegroundService(new Intent(this, BridgeService.class).setAction(BridgeService.ACTION_KEEP));
    }

    @Override
    protected void onCreate(Bundle b) {
        // Grab the adapter immediately: it dies if the USB controller is allowed to suspend it.
        if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(getIntent().getAction())) { keepAlive(); autoOffer = true; }
        super.onCreate(b);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(BG);

        // top bar
        TextView title = new TextView(this);
        title.setText("Route Air");
        title.setTextColor(0xFFE8EAED);
        title.setTextSize(22);
        FrameLayout.LayoutParams tlp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.leftMargin = dp(24); tlp.topMargin = dp(20);
        root.addView(title, tlp);

        ImageButton settings = new ImageButton(this);
        settings.setImageResource(R.drawable.ic_settings);
        settings.setBackground(null);
        settings.setContentDescription("Настройки");
        settings.setOnClickListener(v -> startActivity(new Intent(this, SettingsActivity.class)));
        FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP | Gravity.END);
        slp.rightMargin = dp(12); slp.topMargin = dp(12);
        root.addView(settings, slp);

        // centre column
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_HORIZONTAL);

        bridge = new BridgeButton(this);
        bridge.setOnClickListener(v -> onBridgeTapped());
        col.addView(bridge, new LinearLayout.LayoutParams(dp(300), dp(300)));

        status = new TextView(this);
        status.setTextColor(0xFFE8EAED);
        status.setTextSize(22);
        status.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams stl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stl.topMargin = dp(8);
        col.addView(status, stl);

        hint = new TextView(this);
        hint.setTextColor(0xFF9AA0A6);
        hint.setTextSize(15);
        hint.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams hl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hl.topMargin = dp(6);
        col.addView(hint, hl);

        volRow = new LinearLayout(this);
        volRow.setOrientation(LinearLayout.VERTICAL);
        volRow.setGravity(Gravity.CENTER_HORIZONTAL);
        volLabel = new TextView(this);
        volLabel.setTextColor(0xFF9AA0A6);
        volLabel.setTextSize(14);
        volRow.addView(volLabel);
        vol = new SeekBar(this);
        vol.setMax(100);
        vol.setProgressTintList(android.content.res.ColorStateList.valueOf(BridgeButton.ACCENT));
        vol.setThumbTintList(android.content.res.ColorStateList.valueOf(BridgeButton.ACCENT));
        vol.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar s, int p, boolean user) {
                if (!user) return;
                BridgeService.setBridgeVolume(p);
                getSharedPreferences("bridge", MODE_PRIVATE).edit().putInt("volume", p).apply();
            }
            public void onStartTrackingTouch(SeekBar s) {}
            public void onStopTrackingTouch(SeekBar s) {}
        });
        volRow.addView(vol, new LinearLayout.LayoutParams(dp(320), ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams vl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        vl.topMargin = dp(28);
        col.addView(volRow, vl);

        root.addView(col, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        setContentView(root);

        registerReceiver(permReceiver, new IntentFilter(ACTION_PERM), Context.RECEIVER_NOT_EXPORTED);
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
        BridgeService.setBridgeVolume(getSharedPreferences("bridge", MODE_PRIVATE).getInt("volume", BridgeService.bridgeVolume));

        Updater.checkDaily(this);

        UsbManager um = getSystemService(UsbManager.class);
        UsbDevice d = BridgeService.findDevice(um);
        if (d != null) {
            if (um.hasPermission(d)) keepAlive(); else requestUsb();
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(intent.getAction())) { keepAlive(); autoOffer = true; }
        handler.postDelayed(this::refresh, 300);
    }

    @Override
    protected void onResume() {
        super.onResume();
        BridgeService.stateListener = this::refresh;
        refresh();
    }

    @Override
    protected void onPause() {
        BridgeService.stateListener = null;
        super.onPause();
    }

    private boolean adapterPresent() {
        return BridgeService.findDevice(getSystemService(UsbManager.class)) != null;
    }

    private void refresh() {
        boolean present = adapterPresent();
        boolean on = BridgeService.active;
        bridge.setAvailable(present || on);
        bridge.setActive(on);
        if (on) {
            status.setText("Звук идёт в наушники");
            hint.setText("Нажмите, чтобы вернуть звук на динамики");
        } else if (present) {
            status.setText("Адаптер подключён");
            hint.setText("Нажмите, чтобы слушать планшет в наушниках");
        } else {
            status.setText("Адаптер не подключён");
            hint.setText("Вставьте Route Air в разъём USB-C");
        }
        volRow.setVisibility(on ? View.VISIBLE : View.INVISIBLE);
        volLabel.setText("Громкость наушников · " + BridgeService.bridgeVolume + "%");
        vol.setProgress(BridgeService.bridgeVolume);

        // Freshly plugged in: offer the bridge right away (system asks for capture consent).
        if (autoOffer && present && !on && !consentShowing) {
            autoOffer = false;
            handler.postDelayed(() -> { if (!BridgeService.active && adapterPresent()) startBridge(); }, 700);
        }
    }

    private void onBridgeTapped() {
        if (BridgeService.active) {
            startService(new Intent(this, BridgeService.class).setAction(BridgeService.ACTION_STOP));
        } else if (adapterPresent()) {
            UsbManager um = getSystemService(UsbManager.class);
            if (!um.hasPermission(BridgeService.findDevice(um))) { requestUsb(); return; }
            startBridge();
        }
    }

    void requestUsb() {
        UsbManager um = getSystemService(UsbManager.class);
        UsbDevice d = BridgeService.findDevice(um);
        if (d == null || um.hasPermission(d)) return;
        Intent i = new Intent(ACTION_PERM).setPackage(getPackageName());
        um.requestPermission(d, PendingIntent.getBroadcast(this, 0, i, PendingIntent.FLAG_MUTABLE));
    }

    private void startBridge() {
        consentShowing = true;
        MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE);
    }

    @Override
    protected void onActivityResult(int req, int code, Intent data) {
        super.onActivityResult(req, code, data);
        if (req != REQ_CAPTURE) return;
        consentShowing = false;
        if (code != RESULT_OK || data == null) { refresh(); return; }
        startForegroundService(new Intent(this, BridgeService.class)
                .setAction(BridgeService.ACTION_BRIDGE)
                .putExtra("code", code)
                .putExtra("data", data));
    }

    @Override
    protected void onDestroy() {
        unregisterReceiver(permReceiver);
        super.onDestroy();
    }
}
