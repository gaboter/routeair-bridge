package dev.routeair.bridge;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

/** Everything technical lives here, away from the main screen. */
public class SettingsActivity extends Activity {
    private LinearLayout list;
    private TextView keysState, logView;
    private boolean tone;

    private int dp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setStatusBarColor(MainActivity.BG);
        getWindow().setNavigationBarColor(MainActivity.BG);
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(MainActivity.BG);
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(dp(24), dp(20), dp(24), dp(24));
        scroll.addView(list);
        setContentView(scroll);

        TextView title = text("Настройки", 22, 0xFFE8EAED);
        list.addView(title);

        // volume keys service
        section("Кнопки громкости");
        keysState = text("", 14, 0xFF9AA0A6);
        list.addView(keysState);
        list.addView(button("Открыть «Специальные возможности»",
                v -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))));

        // latency
        section("Задержка");
        final TextView latLabel = text("", 14, 0xFF9AA0A6);
        list.addView(latLabel);
        SeekBar lat = new SeekBar(this);
        lat.setMax(100);
        int saved = getSharedPreferences("bridge", MODE_PRIVATE).getInt("latency", 10);
        lat.setProgress(saved);
        latLabel.setText(latText(saved));
        lat.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar s, int p, boolean u) {
                latLabel.setText(latText(p));
                Native.setLatencyMs(p);
                getSharedPreferences("bridge", MODE_PRIVATE).edit().putInt("latency", p).apply();
            }
            public void onStartTrackingTouch(SeekBar s) {}
            public void onStopTrackingTouch(SeekBar s) {}
        });
        list.addView(lat);

        // diagnostics
        section("Проверка");
        final Button toneBtn = button("Тестовый тон 440 Гц: выкл.", null);
        toneBtn.setOnClickListener(v -> {
            tone = !tone;
            if (tone) {
                startForegroundService(new Intent(this, BridgeService.class).setAction(BridgeService.ACTION_TONE));
            } else {
                Native.setTone(false);
            }
            toneBtn.setText("Тестовый тон 440 Гц: " + (tone ? "вкл." : "выкл."));
        });
        list.addView(toneBtn);

        section("Обновления");
        String ver = "?";
        try { ver = getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (Exception ignored) {}
        list.addView(text("Версия " + ver + ". Новые версии публикуются на GitHub: " + Updater.REPO, 14, 0xFF9AA0A6));
        list.addView(button("Проверить обновления", v -> Updater.check(this, true)));

        section("Журнал");
        logView = text("", 12, 0xFF80868B);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setTextIsSelectable(true);
        list.addView(logView);
    }

    @Override
    protected void onResume() {
        super.onResume();
        String enabled = Settings.Secure.getString(getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        boolean on = enabled != null && enabled.contains(getPackageName() + "/");
        keysState.setText(on
                ? "Включено: пока звук идёт в наушники, кнопки громкости меняют их громкость."
                : "Выключено. Включите «Route Air: кнопки громкости», чтобы кнопки планшета меняли громкость наушников.");
        StringBuilder sb = new StringBuilder();
        synchronized (BridgeService.history) {
            int from = Math.max(0, BridgeService.history.size() - 40);
            for (int i = from; i < BridgeService.history.size(); i++) sb.append(BridgeService.history.get(i)).append('\n');
        }
        logView.setText(sb.length() == 0 ? "пусто" : sb);
    }

    private String latText(int ms) {
        return "Запас буфера: " + ms + " мс. Меньше — меньше задержка, но возможен треск.";
    }

    private TextView text(String s, float size, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(color);
        return t;
    }

    private void section(String name) {
        TextView t = text(name, 16, BridgeButton.ACCENT);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(28);
        lp.bottomMargin = dp(6);
        list.addView(t, lp);
    }

    private Button button(String s, View.OnClickListener l) {
        Button btn = new Button(this);
        btn.setText(s);
        btn.setAllCaps(false);
        btn.setTextColor(0xFFE8EAED);
        btn.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF23262B);
        bg.setCornerRadius(dp(12));
        btn.setBackground(bg);
        btn.setPadding(dp(16), 0, dp(16), 0);
        if (l != null) btn.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52));
        lp.topMargin = dp(8);
        btn.setLayoutParams(lp);
        return btn;
    }
}
