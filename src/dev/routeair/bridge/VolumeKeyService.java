package dev.routeair.bridge;

import android.accessibilityservice.AccessibilityService;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

/**
 * While the bridge is running, the tablet's volume keys control the headphone (bridge) volume
 * in 5 % steps, and an accessibility overlay shows the level (toasts from background are
 * rate-limited by Android, an overlay is not).
 */
public class VolumeKeyService extends AccessibilityService {
    static final int STEP = 5;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private LinearLayout panel;
    private TextView label;
    private ProgressBar bar;
    private final Runnable hide = () -> { if (panel != null) panel.setVisibility(android.view.View.GONE); };

    @Override
    protected boolean onKeyEvent(KeyEvent e) {
        if (!BridgeService.active || !BridgeService.keysToBridge) return false;
        int code = e.getKeyCode();
        if (code != KeyEvent.KEYCODE_VOLUME_UP && code != KeyEvent.KEYCODE_VOLUME_DOWN) return false;
        final boolean up = code == KeyEvent.KEYCODE_VOLUME_UP;
        if (e.getAction() == KeyEvent.ACTION_DOWN) {
            if (e.getRepeatCount() == 0) {
                stopRepeat();
                step(up);
                // Hold to repeat, like stock Android: first repeat after 400 ms, then every 100 ms.
                repeater = new Runnable() {
                    @Override public void run() { step(up); handler.postDelayed(this, 100); }
                };
                handler.postDelayed(repeater, 400);
            }
            // system-generated repeats (if any) are ignored; our own timer drives the repeat
        } else if (e.getAction() == KeyEvent.ACTION_UP) {
            stopRepeat();
            getSharedPreferences("bridge", MODE_PRIVATE).edit().putInt("volume", BridgeService.bridgeVolume).apply();
        }
        return true; // consume: speakers stay silent
    }

    private Runnable repeater;

    private void stopRepeat() {
        if (repeater != null) { handler.removeCallbacks(repeater); repeater = null; }
    }

    private void step(boolean up) {
        int v = BridgeService.bridgeVolume;
        v = up ? (v / STEP + 1) * STEP : ((v + STEP - 1) / STEP - 1) * STEP; // snap to the 5 % grid
        BridgeService.setBridgeVolume(v);
        show(BridgeService.bridgeVolume);
    }

    private void show(int v) {
        if (panel == null) {
            float d = getResources().getDisplayMetrics().density;
            panel = new LinearLayout(this);
            panel.setOrientation(LinearLayout.VERTICAL);
            int p = (int) (16 * d);
            panel.setPadding(p, p, p, p);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0xE6202124);
            bg.setCornerRadius(16 * d);
            panel.setBackground(bg);
            label = new TextView(this);
            label.setTextColor(0xFFFFFFFF);
            label.setTextSize(16);
            panel.addView(label);
            bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
            bar.setMax(100);
            panel.addView(bar, new LinearLayout.LayoutParams((int) (220 * d), (int) (12 * d)));
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
            lp.y = (int) (48 * d);
            getSystemService(WindowManager.class).addView(panel, lp);
        }
        label.setText("Наушники: " + v + "%");
        bar.setProgress(v);
        panel.setVisibility(android.view.View.VISIBLE);
        handler.removeCallbacks(hide);
        handler.postDelayed(hide, 1500);
    }

    @Override
    public void onDestroy() {
        if (panel != null) { try { getSystemService(WindowManager.class).removeView(panel); } catch (Exception ignored) {} }
        super.onDestroy();
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {}
    @Override public void onInterrupt() {}
}
