package dev.routeair.bridge;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;

public class BridgeService extends Service {
    static final String TAG = "RouteAirBridge";
    static final String ACTION_TONE = "tone";
    static final String ACTION_BRIDGE = "bridge";
    static final String ACTION_STOP = "stop";
    static final String ACTION_KEEP = "keep";
    static final String ACTION_VOL_UP = "volup";
    static final String ACTION_VOL_DOWN = "voldown";
    static volatile int bridgeVolume = 100;
    static volatile boolean active; // bridge capturing: volume keys go to the headphones
    private android.content.BroadcastReceiver volReceiver;
    private int savedMusicVolume = -1;
    static final int VID = 0x0d8c, PID = 0x0014;

    interface Listener { void onLog(String line); }
    static Listener listener;

    /** UI state: adapter present/held and whether tablet audio is being bridged. */
    interface StateListener { void onState(); }
    static StateListener stateListener;
    static volatile boolean adapterHeld;
    static void notifyState() {
        StateListener l = stateListener;
        if (l != null) new Handler(Looper.getMainLooper()).post(l::onState);
    }
    static final List<String> history = new ArrayList<>();

    static java.io.File logFile;
    static volatile long capFrames;
    static volatile int capPeak;

    static void log(String s) {
        Log.i(TAG, s);
        java.io.File f = logFile;
        if (f != null) {
            try (java.io.FileWriter w = new java.io.FileWriter(f, true)) {
                w.write(new java.text.SimpleDateFormat("HH:mm:ss.SSS").format(new java.util.Date()) + " " + s + "\n");
            } catch (Exception ignored) {}
        }
        synchronized (history) { history.add(s); if (history.size() > 300) history.remove(0); }
        Listener l = listener;
        if (l != null) new Handler(Looper.getMainLooper()).post(() -> l.onLog(s));
    }

    private UsbDeviceConnection conn;
    private boolean opened, streaming;
    private MediaProjection projection;
    private AudioRecord record;
    private Thread captureThread;
    private volatile boolean capturing;
    private PowerManager.WakeLock wakeLock;

    static UsbDevice findDevice(UsbManager um) {
        for (UsbDevice d : um.getDeviceList().values())
            if (d.getVendorId() == VID && d.getProductId() == PID) return d;
        return null;
    }

    @Override public IBinder onBind(Intent i) { return null; }

    private Notification notification(String text) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("bridge", "Route Air Bridge", NotificationManager.IMPORTANCE_LOW));
        PendingIntent pi = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent down = PendingIntent.getService(this, 1,
                new Intent(this, BridgeService.class).setAction(ACTION_VOL_DOWN), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent up = PendingIntent.getService(this, 2,
                new Intent(this, BridgeService.class).setAction(ACTION_VOL_UP), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, "bridge")
                .setContentTitle("Route Air")
                .setContentText(text + (capturing ? " · " + bridgeVolume + "%" : ""))
                .setSmallIcon(R.drawable.ic_stat_bridge)
                .setColor(0xFF1DB9A0)
                .setContentIntent(pi)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "Тише", down).build())
                .addAction(new Notification.Action.Builder(null, "Громче", up).build())
                .build();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (logFile == null) logFile = new java.io.File(getExternalFilesDir(null), "log.txt");
        Native.setLatencyMs(getSharedPreferences("bridge", MODE_PRIVATE).getInt("latency", 10));
        setBridgeVolume(getSharedPreferences("bridge", MODE_PRIVATE).getInt("volume", bridgeVolume));
        String action = intent != null ? intent.getAction() : null;
        if (action == null) { shutdown(); stopSelf(); return START_NOT_STICKY; }
        if (ACTION_VOL_UP.equals(action) || ACTION_VOL_DOWN.equals(action)) {
            setBridgeVolume(bridgeVolume + (ACTION_VOL_UP.equals(action) ? 5 : -5));
            getSharedPreferences("bridge", MODE_PRIVATE).edit().putInt("volume", bridgeVolume).apply();
            getSystemService(NotificationManager.class).notify(1,
                    notification(capturing ? "Звук идёт в наушники" : "Адаптер подключён"));
            notifyState();
            return START_STICKY;
        }
        if (ACTION_STOP.equals(action)) {
            // Stop our own driver but keep holding the device awake; hand it back to Android's audio.
            stopCapture();
            if (opened) {
                String rep = Native.release();
                for (String line : rep.split("\n")) if (!line.isEmpty()) log(line);
                opened = false;
                streaming = false;
            }
            log("Мост остановлен, адаптер удерживается");
            try {
                startForeground(1, notification("Адаптер подключён"), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } catch (Exception e) { log("startForeground error: " + e); }
            notifyState();
            return START_STICKY;
        }
        try {
            if (ACTION_BRIDGE.equals(action)) {
                startForeground(1, notification("Звук идёт в наушники"),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION | ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(1, notification(ACTION_KEEP.equals(action) ? "Адаптер подключён" : "Тестовый тон"),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            }
        } catch (Exception e) { log("startForeground error: " + e); }

        registerDetachReceiver();
        if (wakeLock == null) {
            wakeLock = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "routeair:bridge");
            wakeLock.acquire();
        }
        if (ACTION_KEEP.equals(action)) { holdDevice(); notifyState(); return START_STICKY; }
        if (!holdDevice()) return START_NOT_STICKY;
        if (!openDevice()) return START_NOT_STICKY;

        if (ACTION_TONE.equals(action)) {
            stopCapture();
            Native.setTone(true);
            startStream();
            log("Тон 440 Гц отправляется в адаптер. Слышно в наушниках?");
        } else if (ACTION_BRIDGE.equals(action)) {
            Native.setTone(false);
            int code = intent.getIntExtra("code", 0);
            Intent data = intent.getParcelableExtra("data");
            startCapture(code, data);
            startStream();
        }
        notifyState();
        return START_NOT_STICKY;
    }

    private UsbDevice heldDev;

    /**
     * Opens the adapter and keeps the usbfs handle open. While a usbfs handle is open the kernel
     * holds a runtime-PM reference, so neither the adapter nor the DWC3 controller autosuspends.
     * The Route Air cannot survive a USB suspend/resume (descriptor read error -71), so this must
     * happen within ~4 s of enumeration.
     */
    private boolean holdDevice() {
        UsbManager um = getSystemService(UsbManager.class);
        UsbDevice dev = findDevice(um);
        if (dev == null) { log("Адаптер не найден. Вставьте Route Air в планшет."); closeConn(); return false; }
        if (conn != null && heldDev != null && heldDev.getDeviceName().equals(dev.getDeviceName())) return true;
        closeConn();
        if (!um.hasPermission(dev)) { log("Нет разрешения на USB. Нажмите «Доступ к адаптеру»."); return false; }
        conn = um.openDevice(dev);
        if (conn == null) {
            log("Адаптер уснул и не открылся (" + dev.getDeviceName() + "). Он сейчас переподключится — приложение подхватит его автоматически.");
            return false;
        }
        heldDev = dev;
        adapterHeld = true;
        log("Адаптер удерживается активным: " + dev.getDeviceName());
        return true;
    }

    private void closeConn() {
        if (streaming) { Native.stop(); streaming = false; }
        if (conn != null) { conn.close(); conn = null; }
        heldDev = null;
        opened = false;
        adapterHeld = false;
    }

    private android.content.BroadcastReceiver detachReceiver;

    /** Adapter unplugged: stop everything and give the speakers their volume back. */
    private void registerDetachReceiver() {
        if (detachReceiver != null) return;
        detachReceiver = new android.content.BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                UsbDevice d = i.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                if (d == null || d.getVendorId() != VID || d.getProductId() != PID) return;
                log("Адаптер отключён");
                shutdown();
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf();
            }
        };
        registerReceiver(detachReceiver, new android.content.IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED),
                Context.RECEIVER_EXPORTED);
    }

    private boolean openDevice() {
        if (opened) return true;
        UsbDevice dev = heldDev;
        if (conn == null || dev == null) return false;
        UsbInterface streamIf = null;
        for (int i = 0; i < dev.getInterfaceCount(); i++) {
            UsbInterface it = dev.getInterface(i);
            log("interface id=" + it.getId() + " alt=" + it.getAlternateSetting() + " class=" + it.getInterfaceClass()
                    + " sub=" + it.getInterfaceSubclass() + " eps=" + it.getEndpointCount());
            if (it.getInterfaceClass() == 1 && it.getInterfaceSubclass() == 2 && streamIf == null) streamIf = it;
        }
        if (streamIf == null) { log("Нет интерфейса AudioStreaming"); return false; }
        boolean claimed = conn.claimInterface(streamIf, true);
        log("claimInterface(" + streamIf.getId() + ", force) = " + claimed);
        String rep = Native.open(conn.getFileDescriptor(), streamIf.getId(), 1, 0x02);
        for (String line : rep.split("\n")) if (!line.isEmpty()) log(line);
        opened = rep.contains("READY");
        return opened;
    }

    private void startStream() {
        if (streaming) return;
        Native.start();
        streaming = true;
        Handler h = new Handler(Looper.getMainLooper());
        h.postDelayed(new Runnable() {
            @Override public void run() {
                if (!streaming) return;
                log(Native.status() + " captured=" + capFrames + " peak=" + capPeak);
                capPeak = 0;
                h.postDelayed(this, 10000);
            }
        }, 1500);
    }

    static void setBridgeVolume(int v) {
        bridgeVolume = Math.max(0, Math.min(100, v));
        Native.setVolume(bridgeVolume);
        notifyState();
    }

    static volatile boolean keysToBridge; // fallback mode: accessibility service handles volume keys
    private android.media.audiofx.DynamicsProcessing speakerKill;

    /** Headphone gain follows the normal Android media volume (keys and the shade slider). */
    private void syncGainFromSystem() {
        android.media.AudioManager am = getSystemService(android.media.AudioManager.class);
        int max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC);
        int idx = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC);
        // 3 dB per step, like a typical volume curve; 0 = silence.
        setBridgeVolume(idx <= 0 ? 0 : 100 - (max - idx) * 6);
    }

    /**
     * Preferred mode: put a -90 dB gain effect on the global output mix (session 0). It sits on the
     * speaker output only, after the capture tap, so the speaker goes silent while the system
     * volume keeps working and is mirrored to the headphones.
     */
    private boolean silenceSpeakerWithEffect() {
        try {
            android.media.audiofx.DynamicsProcessing.Config cfg =
                    new android.media.audiofx.DynamicsProcessing.Config.Builder(
                            android.media.audiofx.DynamicsProcessing.VARIANT_FAVOR_TIME_RESOLUTION,
                            2, false, 0, false, 0, false, 0, false)
                            .setInputGainAllChannelsTo(-90f)
                            .build();
            speakerKill = new android.media.audiofx.DynamicsProcessing(Integer.MAX_VALUE, 0, cfg);
            speakerKill.setEnabled(true);
            log("Динамики заглушены эффектом (−90 дБ), громкость системы управляет наушниками");
            return true;
        } catch (Throwable t) {
            log("Эффект на динамики недоступен: " + t);
            speakerKill = null;
            return false;
        }
    }

    private void muteSpeaker() {
        android.media.AudioManager am = getSystemService(android.media.AudioManager.class);
        active = true;
        if (silenceSpeakerWithEffect()) {
            keysToBridge = false;
            syncGainFromSystem();
            if (volReceiver == null) {
                volReceiver = new android.content.BroadcastReceiver() {
                    @Override public void onReceive(Context c, Intent i) { if (active) syncGainFromSystem(); }
                };
                registerReceiver(volReceiver, new android.content.IntentFilter("android.media.VOLUME_CHANGED_ACTION"),
                        Context.RECEIVER_EXPORTED);
            }
            return;
        }
        keysToBridge = true;
        if (savedMusicVolume < 0) savedMusicVolume = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC);
        am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, 0, 0);
        log("Динамики планшета заглушены (громкость была " + savedMusicVolume + ")");
        if (volReceiver == null) {
            // If anything raises the speaker volume while bridging, put it back to zero.
            volReceiver = new android.content.BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent i) {
                    if (!active) return;
                    if (am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) > 0)
                        am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, 0, 0);
                }
            };
            registerReceiver(volReceiver, new android.content.IntentFilter("android.media.VOLUME_CHANGED_ACTION"),
                    Context.RECEIVER_EXPORTED);
        }
    }

    private void restoreSpeaker() {
        active = false;
        keysToBridge = false;
        if (speakerKill != null) {
            try { speakerKill.setEnabled(false); speakerKill.release(); } catch (Throwable ignored) {}
            speakerKill = null;
            log("Эффект с динамиков снят");
        }
        if (volReceiver != null) { unregisterReceiver(volReceiver); volReceiver = null; }
        if (savedMusicVolume < 0) return;
        getSystemService(android.media.AudioManager.class)
                .setStreamVolume(android.media.AudioManager.STREAM_MUSIC, savedMusicVolume, 0);
        log("Громкость динамиков восстановлена: " + savedMusicVolume);
        savedMusicVolume = -1;
    }

    private void startCapture(int code, Intent data) {
        stopCapture();
        if (data == null) { log("Нет разрешения на захват звука"); return; }
        MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
        projection = mpm.getMediaProjection(code, data);
        if (projection == null) { log("MediaProjection = null"); return; }
        projection.registerCallback(new MediaProjection.Callback() {
            @Override public void onStop() { log("Захват звука остановлен системой"); stopCapture(); }
        }, new Handler(Looper.getMainLooper()));

        AudioPlaybackCaptureConfiguration cfg = new AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build();
        final int inRate = 48000;
        AudioFormat fmt = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(inRate)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build();
        int minBuf = AudioRecord.getMinBufferSize(inRate, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        try {
            record = new AudioRecord.Builder()
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(Math.max(minBuf * 2, inRate / 10 * 4))
                    .setAudioPlaybackCaptureConfig(cfg)
                    .build();
        } catch (SecurityException e) {
            log("Нет разрешения на запись звука: " + e.getMessage()); return;
        }
        record.startRecording();
        capturing = true;
        muteSpeaker();
        log("Захват системного звука запущен (48 кГц → 44,1 кГц)");
        captureThread = new Thread(() -> captureLoop(inRate), "capture");
        captureThread.setPriority(Thread.MAX_PRIORITY);
        captureThread.start();
    }

    private void captureLoop(int inRate) {
        final int chunk = inRate / 100; // 10 ms
        short[] in = new short[chunk * 2];
        short[] out = new short[chunk * 2 + 16];
        final double step = (double) inRate / 44100.0;
        double pos = 0;
        short prevL = 0, prevR = 0;
        while (capturing) {
            int n = record.read(in, 0, in.length);
            if (n <= 0) { if (n < 0) log("AudioRecord.read error " + n); continue; }
            int frames = n / 2;
            capFrames += frames;
            for (int k = 0; k < n; k++) { int a = Math.abs(in[k]); if (a > capPeak) capPeak = a; }
            int o = 0;
            while (pos < frames - 1 && o < out.length / 2) {
                int i = (int) Math.floor(pos);
                double f = pos - i;
                int aL, aR, bL, bR;
                if (i < 0) { aL = prevL; aR = prevR; } else { aL = in[i * 2]; aR = in[i * 2 + 1]; }
                bL = in[(i + 1) * 2]; bR = in[(i + 1) * 2 + 1];
                out[o * 2] = (short) (aL + (bL - aL) * f);
                out[o * 2 + 1] = (short) (aR + (bR - aR) * f);
                o++;
                pos += step;
            }
            pos -= frames;
            prevL = in[(frames - 1) * 2]; prevR = in[(frames - 1) * 2 + 1];
            Native.write(out, o);
        }
    }

    private void stopCapture() {
        if (capturing) restoreSpeaker();
        capturing = false;
        if (captureThread != null) { try { captureThread.join(500); } catch (InterruptedException ignored) {} captureThread = null; }
        if (record != null) { try { record.stop(); } catch (Exception ignored) {} record.release(); record = null; }
        if (projection != null) { projection.stop(); projection = null; }
        notifyState();
    }

    private void shutdown() {
        stopCapture();
        closeConn();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        wakeLock = null;
        log("Остановлено");
        notifyState();
    }

    @Override public void onDestroy() {
        shutdown();
        if (detachReceiver != null) { unregisterReceiver(detachReceiver); detachReceiver = null; }
        super.onDestroy();
    }
}
