package dev.routeair.bridge;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.DownloadManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.Uri;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Checks the latest GitHub release and offers to download and install a newer APK.
 * Release tags look like "v1.2.0"; the APK must be attached to the release as an asset.
 */
final class Updater {
    static final String REPO = "gaboter/routeair-bridge";
    private static final long DAY = 24L * 60 * 60 * 1000;

    /** Automatic check, at most once a day. */
    static void checkDaily(Activity a) {
        android.content.SharedPreferences p = a.getSharedPreferences("bridge", Context.MODE_PRIVATE);
        long now = System.currentTimeMillis();
        if (now - p.getLong("update_checked", 0) < DAY) return;
        p.edit().putLong("update_checked", now).apply();
        check(a, false);
    }

    /** @param manual show "up to date" / errors too (from Settings). */
    static void check(Activity a, boolean manual) {
        new Thread(() -> {
            try {
                JSONObject rel = new JSONObject(get("https://api.github.com/repos/" + REPO + "/releases/latest"));
                String tag = rel.getString("tag_name");
                String notes = rel.optString("body", "");
                String apkUrl = null;
                JSONArray assets = rel.getJSONArray("assets");
                for (int i = 0; i < assets.length(); i++) {
                    JSONObject as = assets.getJSONObject(i);
                    if (as.getString("name").endsWith(".apk")) { apkUrl = as.getString("browser_download_url"); break; }
                }
                String current = a.getPackageManager().getPackageInfo(a.getPackageName(), 0).versionName;
                final String url = apkUrl;
                boolean newer = url != null && compare(tag, current) > 0;
                ui(() -> {
                    if (a.isFinishing()) return;
                    if (newer) offer(a, tag, notes, url);
                    else if (manual) Toast.makeText(a, "Установлена последняя версия (" + current + ")", Toast.LENGTH_SHORT).show();
                });
            } catch (Exception e) {
                if (manual) ui(() -> Toast.makeText(a, "Не удалось проверить обновления", Toast.LENGTH_SHORT).show());
            }
        }, "update-check").start();
    }

    private static void offer(Activity a, String tag, String notes, String url) {
        String msg = "Доступна новая версия " + tag + "." + (notes.isEmpty() ? "" : "\n\n" + notes);
        new AlertDialog.Builder(a)
                .setTitle("Обновление Route Air")
                .setMessage(msg)
                .setPositiveButton("Обновить", (d, w) -> download(a, tag, url))
                .setNegativeButton("Позже", null)
                .show();
    }

    private static void download(Activity a, String tag, String url) {
        if (!a.getPackageManager().canRequestPackageInstalls()) {
            Toast.makeText(a, "Разрешите установку обновлений для Route Air и нажмите «Обновить» ещё раз", Toast.LENGTH_LONG).show();
            a.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + a.getPackageName())));
            return;
        }
        DownloadManager dm = a.getSystemService(DownloadManager.class);
        DownloadManager.Request r = new DownloadManager.Request(Uri.parse(url))
                .setTitle("Route Air " + tag)
                .setMimeType("application/vnd.android.package-archive")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalFilesDir(a, Environment.DIRECTORY_DOWNLOADS, "RouteAir-" + tag + ".apk");
        final long id = dm.enqueue(r);
        Toast.makeText(a, "Загрузка обновления…", Toast.LENGTH_SHORT).show();
        final Context app = a.getApplicationContext();
        app.registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                if (i.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1) != id) return;
                app.unregisterReceiver(this);
                Uri apk = dm.getUriForDownloadedFile(id);
                if (apk == null) { Toast.makeText(app, "Не удалось скачать обновление", Toast.LENGTH_SHORT).show(); return; }
                Intent install = new Intent(Intent.ACTION_VIEW)
                        .setDataAndType(apk, "application/vnd.android.package-archive")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                app.startActivity(install);
            }
        }, new IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE), Context.RECEIVER_EXPORTED);
    }

    /** Compares "v1.2.3" style versions. */
    static int compare(String a, String b) {
        String[] x = a.replaceAll("^[vV]", "").split("[.\\-]"), y = b.replaceAll("^[vV]", "").split("[.\\-]");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int p = i < x.length ? num(x[i]) : 0, q = i < y.length ? num(y[i]) : 0;
            if (p != q) return Integer.compare(p, q);
        }
        return 0;
    }

    private static int num(String s) {
        try { return Integer.parseInt(s.replaceAll("\\D.*", "")); } catch (Exception e) { return 0; }
    }

    private static String get(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestProperty("Accept", "application/vnd.github+json");
        c.setRequestProperty("User-Agent", "RouteAirBridge");
        c.setConnectTimeout(8000);
        c.setReadTimeout(8000);
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toString("UTF-8");
        } finally { c.disconnect(); }
    }

    private static void ui(Runnable r) { new Handler(Looper.getMainLooper()).post(r); }
}
