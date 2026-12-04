package com.dualspeaker.app;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Method;

/**
 * "Join a room": plays another phone's room on this phone's speaker, also
 * with the screen off or the app in the background.
 */
public class JoinService extends Service {

    public static final String EXTRA_CODE = "code";
    private static final int NOTIF_ID = 2;
    private static final int FGS_TYPE_MEDIA_PLAYBACK = 2;

    public interface Listener { void status(String text, boolean running); }

    private static JoinService instance;
    private static Listener listener;
    private static String lastText = "";

    private final Handler main = new Handler(Looper.getMainLooper());
    private WebView web;
    private String code;
    private String notifText = "";
    private PowerManager.WakeLock cpuLock;
    private WifiManager.WifiLock wifiLock;

    public static boolean isRunning() { return instance != null; }
    public static String code() { JoinService s = instance; return s == null ? null : s.code; }

    public static synchronized void setListener(Listener l) {
        listener = l;
        if (l != null) l.status(isRunning() ? lastText : "", isRunning());
    }

    private static synchronized void post(String text, boolean running) {
        lastText = text;
        if (listener != null) listener.status(text, running);
    }

    public static void start(Context c, String code) {
        Intent i = new Intent(c, JoinService.class).putExtra(EXTRA_CODE, code);
        try {
            Method m = Context.class.getMethod("startForegroundService", Intent.class);
            m.invoke(c, i);
        } catch (Throwable t) {
            c.startService(i);
        }
    }

    public static void stop(Context c) { c.stopService(new Intent(c, JoinService.class)); }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) return START_NOT_STICKY;
        String newCode = intent.getStringExtra(EXTRA_CODE);
        if (instance != null) {
            if (newCode != null && !newCode.equals(code)) { stopWeb(); code = newCode; startWeb(); }
            return START_NOT_STICKY;
        }
        instance = this;
        code = newCode;
        startForegroundTyped(buildNotification("Joining room " + code + "…"));
        Diag.log("join room " + code);
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            cpuLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "dualspeaker:join");
            cpuLock.acquire();
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            wifiLock = wm.createWifiLock(3 /* WIFI_MODE_FULL_LOW_LATENCY */, "dualspeaker:join");
            wifiLock.acquire();
        } catch (Throwable ignored) { }
        startWeb();
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        instance = null;
        stopWeb();
        try { if (cpuLock != null && cpuLock.isHeld()) cpuLock.release(); } catch (Throwable ignored) { }
        try { if (wifiLock != null && wifiLock.isHeld()) wifiLock.release(); } catch (Throwable ignored) { }
        post("", false);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent i) { return null; }

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    private void startWeb() {
        try {
            web = new WebView(this);
            WebSettings s = web.getSettings();
            s.setJavaScriptEnabled(true);
            s.setMediaPlaybackRequiresUserGesture(false);
            s.setAllowFileAccess(false);
            s.setAllowContentAccess(false);
            try {
                Method m = WebView.class.getMethod("setRendererPriorityPolicy", int.class, boolean.class);
                m.invoke(web, 2 /* RENDERER_PRIORITY_IMPORTANT */, false);
            } catch (Throwable ignored) { }
            web.addJavascriptInterface(new Bridge(), "Android");
            // Scripts are served as files from the app (inlining would corrupt the decoder's
            // embedded binary data).
            web.setWebViewClient(new android.webkit.WebViewClient() {
                @Override
                public android.webkit.WebResourceResponse shouldInterceptRequest(WebView v, android.webkit.WebResourceRequest req) {
                    android.net.Uri u = req.getUrl();
                    String name = u.getLastPathSegment();
                    if ("dualspeaker.local".equals(u.getHost()) && name != null
                            && (name.equals("opus-decoder.min.js") || name.equals("room.js") || name.equals("player.js"))) {
                        try {
                            return new android.webkit.WebResourceResponse("application/javascript", "utf-8", getAssets().open(name));
                        } catch (Throwable ignored) { }
                    }
                    return null;
                }
            });
            String html = asset("receiver.html");
            web.loadDataWithBaseURL("https://dualspeaker.local/", html, "text/html", "utf-8", null);
            post("Joining room " + code + "…", true);
        } catch (Throwable t) {
            post("Could not join: " + t.getMessage(), false);
            stopSelf();
        }
    }

    private void stopWeb() {
        if (web == null) return;
        final WebView w = web;
        web = null;
        try { w.evaluateJavascript("window.dualStop && dualStop()", null); } catch (Throwable ignored) { }
        main.postDelayed(new Runnable() { public void run() { try { w.destroy(); } catch (Throwable ignored) { } } }, 1000);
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

    private class Bridge {
        @JavascriptInterface
        public String joinCode() { return code; }

        @JavascriptInterface
        public void status(final String text, float level) {
            if (instance == null) return;
            post(text, true);
            if (text.equals(notifText)) return;
            notifText = text;
            if (text.startsWith("Playing") || text.startsWith("Main phone") || text.startsWith("Room") || text.startsWith("No internet"))
                Diag.log("join: " + text);
            main.post(new Runnable() {
                public void run() {
                    if (instance == null) return;
                    NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                    nm.notify(NOTIF_ID, buildNotification(text));
                }
            });
        }
    }

    private void startForegroundTyped(Notification n) {
        try {
            Method m = Service.class.getMethod("startForeground", int.class, Notification.class, int.class);
            m.invoke(this, NOTIF_ID, n, FGS_TYPE_MEDIA_PLAYBACK);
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
                    .newInstance("join", "Dual Speaker: playing a room", 2);
            NotificationManager.class.getMethod("createNotificationChannel", chC).invoke(nm, ch);
            b = (Notification.Builder) Notification.Builder.class
                    .getConstructor(Context.class, String.class).newInstance(this, "join");
        } catch (Throwable t) {
            b = new Notification.Builder(this);
        }
        PendingIntent open = PendingIntent.getActivity(this, 1,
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
