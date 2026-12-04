package com.dualspeaker.app;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.security.SecureRandom;

/**
 * Hosts a room: captures the phone's audio (media / games / other, never
 * notifications or calls) and streams it over WebRTC to everyone who joins
 * the room code from the web page.
 */
public class RoomService extends Service {

    public static final String EXTRA_RESULT = "result";
    public static final String EXTRA_DATA = "data";
    public static final String EXTRA_USAGES = "usages";
    private static final int FGS_TYPE_MEDIA_PROJECTION = 32;
    private static final int NOTIF_ID = 1;

    public static final int USAGE_UNKNOWN = 0, USAGE_MEDIA = 1, USAGE_GAME = 14;

    private static RoomService instance;

    private final Handler main = new Handler(Looper.getMainLooper());
    private MediaProjection projection;
    private WebView web;
    private int[] usages;
    private volatile boolean running;
    private AudioRecord rec;
    private Thread captureThread;

    // captured PCM (interleaved stereo shorts) waiting for the web page
    private short[] ring;
    private int ringCap, ringRead, ringCount;
    private final Object ringLock = new Object();
    private volatile LocalSync sync;
    private volatile String syncText = "";

    public static boolean isRunning() { return instance != null; }

    /** Text the user can paste to us when something doesn't work. */
    public static String report(Context c) {
        StringBuilder b = new StringBuilder("Dual Speaker report\n");
        try { b.append("app ").append(c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName); } catch (Throwable ignored) { }
        b.append(", Android ").append(android.os.Build.VERSION.RELEASE).append(" (").append(android.os.Build.VERSION.SDK_INT).append("), ")
         .append(android.os.Build.MANUFACTURER).append(' ').append(android.os.Build.MODEL).append('\n');
        RoomService s = instance;
        if (s == null) b.append("room not running\n");
        else if (s.bridge != null) b.append("state ").append(s.bridge.state).append(", listeners ").append(s.bridge.listeners)
                .append(", ").append(s.bridge.health).append(", sync: ").append(s.syncText).append('\n');
        return b.append(Diag.dump()).toString();
    }

    public static void stopRoom(Context c) {
        c.stopService(new Intent(c, RoomService.class));
    }

    /** Six-digit room code that stays the same between sessions. */
    public static String roomCode(Context c) {
        SharedPreferences p = c.getSharedPreferences("dual", MODE_PRIVATE);
        String code = p.getString("room", null);
        if (code == null) {
            code = newCode();
            p.edit().putString("room", code).apply();
        }
        return code;
    }

    private static String newCode() {
        return String.format("%06d", new SecureRandom().nextInt(1000000));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (instance != null || intent == null) return START_NOT_STICKY;
        instance = this;
        // Foreground first (Android requires it before the projection is used).
        startForegroundTyped(buildNotification("Starting room " + roomCode(this) + "…"));
        try {
            int result = intent.getIntExtra(EXTRA_RESULT, 0);
            Intent data = intent.getParcelableExtra(EXTRA_DATA);
            usages = intent.getIntArrayExtra(EXTRA_USAGES);
            MediaProjectionManager m = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            projection = m.getMediaProjection(result, data);
            if (projection == null) throw new IllegalStateException("sharing was not allowed");
            registerProjectionCallback();
            running = true;
            startWeb();
            Hub.post("Starting room " + roomCode(this) + "…", true);
        } catch (Throwable t) {
            Hub.post("Could not start: " + t.getMessage(), false);
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        instance = null;
        if (web != null) {
            try { web.evaluateJavascript("window.dualStop && dualStop()", null); } catch (Throwable ignored) { }
            final WebView w = web;
            web = null;
            main.postDelayed(new Runnable() { public void run() { try { w.destroy(); } catch (Throwable ignored) { } } }, 300);
        }
        if (captureThread != null) captureThread.interrupt();
        if (sync != null) { try { sync.release(); } catch (Throwable ignored) { } sync = null; }
        if (projection != null) { try { projection.stop(); } catch (Throwable ignored) { } }
        Hub.post("Stopped", false);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent i) { return null; }

    // ---------------- web (WebRTC) ----------------

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    private void startWeb() throws Exception {
        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        try {   // keep the page running while the screen is off or the app is in the background
            Method m = WebView.class.getMethod("setRendererPriorityPolicy", int.class, boolean.class);
            m.invoke(web, 2 /* RENDERER_PRIORITY_IMPORTANT */, false);
        } catch (Throwable ignored) { }
        bridge = new Bridge();
        web.addJavascriptInterface(bridge, "Android");
        String html = asset("sender.html").replace("/*ROOM*/", asset("room.js"));
        web.loadDataWithBaseURL("https://dualspeaker.local/", html, "text/html", "utf-8", null);
    }

    private String asset(String name) throws Exception {
        InputStream in = getAssets().open(name);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] b = new byte[8192];
        int n;
        while ((n = in.read(b)) > 0) out.write(b, 0, n);
        in.close();
        return out.toString("UTF-8");
    }

    /** Methods the web page calls. */
    private Bridge bridge;

    private class Bridge {
        private volatile int listeners;
        private volatile String state = "";
        private volatile String health = "";
        private String lastNotif = "";

        @JavascriptInterface
        public String roomCode() { return RoomService.roomCode(RoomService.this); }

        @JavascriptInterface
        public String newRoomCode() {
            String c = newCode();
            getSharedPreferences("dual", MODE_PRIVATE).edit().putString("room", c).apply();
            return c;
        }

        @JavascriptInterface
        public void ready(float sampleRate) {
            startCapture((int) sampleRate);
        }

        @JavascriptInterface
        public String read(int frames) {
            short[] out = new short[frames * 2];
            synchronized (ringLock) {
                if (ring == null) return "";
                int maxKeep = frames * 4;
                // keep latency low: if too much is queued, skip ahead
                if (ringCount > maxKeep) {
                    int skip = ringCount - frames * 2;
                    ringRead = (ringRead + skip) % ringCap;
                    ringCount -= skip;
                }
                int n = Math.min(frames, ringCount);
                for (int i = 0; i < n; i++) {
                    out[2 * i] = ring[ringRead * 2];
                    out[2 * i + 1] = ring[ringRead * 2 + 1];
                    ringRead = (ringRead + 1) % ringCap;
                }
                ringCount -= n;
            }
            byte[] b = new byte[out.length * 2];
            for (int i = 0; i < out.length; i++) {
                b[2 * i] = (byte) out[i];
                b[2 * i + 1] = (byte) (out[i] >> 8);
            }
            return Base64.encodeToString(b, Base64.NO_WRAP);
        }

        @JavascriptInterface
        public void state(String st, String room) {
            if (!st.equals(state)) Diag.log("room " + room + ": " + st);
            state = st;
            update(room);
        }

        @JavascriptInterface
        public void health(String engine, int readsPerSec, float level) {
            String meter;
            if (!"running".equals(engine)) {
                meter = "Audio engine: " + engine + " (waking it up...)";
            } else if (readsPerSec < 40) {
                meter = "Audio engine is being slowed down by the phone (" + readsPerSec + "/94). "
                        + "Keep Dual Speaker open on screen.";
            } else if (level < 0.003f) {
                meter = "Sending: silence. Play something, or that app blocks sharing its sound.";
            } else {
                int bars = Math.max(1, Math.min(10, (int) Math.round(Math.sqrt(level) * 10)));
                StringBuilder sb = new StringBuilder("Sending sound: ");
                for (int i = 0; i < 10; i++) sb.append(i < bars ? '\u2588' : '\u2591');
                meter = sb.toString();
            }
            health = meter;
            update(RoomService.roomCode(RoomService.this));
        }

        /** Slowest listener's delay in ms (0 = nobody listening). */
        @JavascriptInterface
        public void remoteDelay(int ms) {
            Diag.log("listener delay " + ms + " ms");
            LocalSync ls = sync;
            if (ls != null) ls.setRemoteDelay(ms);
        }

        void refresh() { update(RoomService.roomCode(RoomService.this)); }

        @JavascriptInterface
        public void listeners(int n) {
            Diag.log("listeners: " + n);
            listeners = n;
            update(RoomService.roomCode(RoomService.this));
        }

        private void update(String room) {
            String text;
            if (state.equals("live")) {
                text = listeners == 0
                        ? "Room " + room + " is open.\nOn the other phone, open the link and enter " + room + "."
                        : "Playing on " + (listeners + 1) + " speakers ✔\n" + listeners
                          + (listeners == 1 ? " phone" : " phones") + " joined room " + room + ".";
            } else if (state.equals("offline")) {
                text = "No internet. Trying again…";
            } else if (state.equals("reconnecting")) {
                text = "Reconnecting…";
            } else if (state.equals("waiting-id")) {
                text = "Opening room " + room + "…";
            } else {
                text = "Problem: " + state;
            }
            if (state.equals("live") && listeners > 0)
                text += "\n" + (syncText.length() > 0 ? syncText : "Syncing speakers\u2026");
            Hub.post(health.length() > 0 && state.equals("live") ? text + "\n\n" + health : text, true);
            if (text.equals(lastNotif)) return;
            lastNotif = text;
            final String n = text;
            main.post(new Runnable() {
                public void run() {
                    NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                    if (instance != null) nm.notify(NOTIF_ID, buildNotification(n.replace('\n', ' ')));
                }
            });
        }
    }

    // ---------------- capture ----------------

    private void startCapture(final int rate) {
        synchronized (ringLock) {
            if (ring != null) return;
            ringCap = rate;               // up to 1 s
            ring = new short[ringCap * 2];
        }
        captureThread = new Thread() {
            public void run() {
                try {
                    try {
                        sync = new LocalSync(RoomService.this, rate, new LocalSync.Status() {
                            public void sync(String text) { syncText = text; if (bridge != null) bridge.refresh(); }
                        });
                    } catch (Throwable ignored) { }
                    rec = buildRecorder(rate);
                    rec.startRecording();
                    short[] buf = new short[480 * 2];
                    while (running && !isInterrupted()) {
                        int n = rec.read(buf, 0, buf.length);
                        if (n < 0) throw new Exception("capture stopped (" + n + ")");
                        int frames = n / 2;
                        LocalSync ls = sync;
                        if (ls != null) ls.write(buf, frames);
                        synchronized (ringLock) {
                            for (int i = 0; i < frames; i++) {
                                int w = (ringRead + ringCount) % ringCap;
                                ring[w * 2] = buf[2 * i];
                                ring[w * 2 + 1] = buf[2 * i + 1];
                                if (ringCount < ringCap) ringCount++;
                                else ringRead = (ringRead + 1) % ringCap;
                            }
                        }
                    }
                } catch (Throwable t) {
                    if (running) Hub.post("Audio capture problem: " + t.getMessage(), true);
                } finally {
                    if (rec != null) { try { rec.stop(); } catch (Throwable ignored) { } rec.release(); rec = null; }
                }
            }
        };
        captureThread.start();
    }

    private AudioRecord buildRecorder(int rate) throws Exception {
        Class<?> cfgCls = Class.forName("android.media.AudioPlaybackCaptureConfiguration");
        Class<?> bCls = Class.forName("android.media.AudioPlaybackCaptureConfiguration$Builder");
        Object b = bCls.getConstructor(MediaProjection.class).newInstance(projection);
        Method add = bCls.getMethod("addMatchingUsage", int.class);
        for (int u : usages) add.invoke(b, u);
        Object cfg = bCls.getMethod("build").invoke(b);
        AudioFormat fmt = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(rate)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build();
        int min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        AudioRecord.Builder rb = new AudioRecord.Builder()
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(Math.max(min * 2, 480 * 4 * 8));
        AudioRecord.Builder.class.getMethod("setAudioPlaybackCaptureConfig", cfgCls).invoke(rb, cfg);
        AudioRecord r = rb.build();
        if (r.getState() != AudioRecord.STATE_INITIALIZED) throw new Exception("could not start");
        return r;
    }

    private void registerProjectionCallback() {
        try {
            projection.registerCallback(new MediaProjection.Callback() {
                @Override public void onStop() { if (running) stopSelf(); }
            }, main);
        } catch (Throwable ignored) { }
    }

    // ---------------- notification ----------------

    private void startForegroundTyped(Notification n) {
        try {
            Method m = Service.class.getMethod("startForeground", int.class, Notification.class, int.class);
            m.invoke(this, NOTIF_ID, n, FGS_TYPE_MEDIA_PROJECTION);
        } catch (Throwable t) {
            startForeground(NOTIF_ID, n);
        }
    }

    private Notification buildNotification(String text) {
        Notification.Builder b;
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            Class<?> chC = Class.forName("android.app.NotificationChannel");
            Object ch = chC.getConstructor(String.class, CharSequence.class, int.class)
                    .newInstance("room", "Dual Speaker room", 2);
            NotificationManager.class.getMethod("createNotificationChannel", chC).invoke(nm, ch);
            b = (Notification.Builder) Notification.Builder.class
                    .getConstructor(Context.class, String.class).newInstance(this, "room");
        } catch (Throwable t) {
            b = new Notification.Builder(this);
        }
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), 0x04000000 /* FLAG_IMMUTABLE */);
        return b.setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle("Dual Speaker")
                .setContentText(text)
                .setContentIntent(open)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .build();
    }
}
