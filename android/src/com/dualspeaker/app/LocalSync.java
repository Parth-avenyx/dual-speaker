package com.dualspeaker.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.audiofx.AudioEffect;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Keeps this phone's speaker in step with the listeners.
 *
 * The music app's own sound reaches this phone's speaker at once, while the
 * listeners get it a little later over the internet. Android does not let an
 * app delay another app's sound, so instead: silence the music app's own
 * output with an audio effect on its session (the captured copy is taken
 * before effects, so it is not affected), and play the captured copy here,
 * delayed by exactly as much as the listeners are behind.
 *
 * If anything is not possible on this phone, it switches itself off and the
 * music plays normally.
 */
class LocalSync {

    interface Status { void sync(String text); }

    private static final int MIN_ADJUST_MS = 25;

    private final Context ctx;
    private final int rate;
    private final Status status;

    // delay line: interleaved stereo
    private final short[] fifo;
    private final int fifoCap;
    private int fifoRead, fifoCount;
    private final Object lock = new Object();

    private final Set<Integer> sessions = new LinkedHashSet<Integer>();
    private final Map<Integer, AudioEffect> mutes = new HashMap<Integer, AudioEffect>();

    private volatile boolean active;        // listeners present and delay known
    private volatile boolean broken;        // proved not to work on this phone
    private volatile int targetFrames = -1;
    private volatile int remoteMs = 0;
    private volatile String lastStatus = "";

    private AudioTrack track;
    private Thread player;
    private int trackLatencyFrames;

    // safety check: the listeners must still get sound after we silence the music app
    private long mutedAt;
    private boolean soundBeforeMute;
    private long lastSoundAt;

    private BroadcastReceiver receiver;

    LocalSync(Context ctx, int rate, Status status) {
        this.ctx = ctx.getApplicationContext();
        this.rate = rate;
        this.status = status;
        fifoCap = rate * 3;
        fifo = new short[fifoCap * 2];
        listenForSessions();
        findPlayingSessions();
    }

    // ---------------- inputs ----------------

    /** How far behind the slowest listener is (ms); 0 = no listeners. */
    synchronized void setRemoteDelay(int ms) {
        if (broken) return;
        if (ms <= 0) { remoteMs = 0; stop(); report(""); return; }
        if (Math.abs(ms - remoteMs) < MIN_ADJUST_MS && active) return;
        remoteMs = ms;
        if (!active) { Diag.log("listeners " + ms + " ms behind: starting sync"); start(); }
        if (active) targetFrames = Math.max(0, (int) ((long) ms * rate / 1000) - trackLatencyFrames);
    }

    /** Captured audio (always called, from the capture thread). */
    void write(short[] buf, int frames) {
        int peak = 0;
        for (int i = 0; i < frames * 2; i++) { int a = Math.abs(buf[i]); if (a > peak) peak = a; }
        long now = System.currentTimeMillis();
        if (peak > 100) lastSoundAt = now;
        if (!active) return;
        safetyCheck(now);
        synchronized (lock) {
            for (int i = 0; i < frames; i++) {
                int w = (fifoRead + fifoCount) % fifoCap;
                fifo[w * 2] = buf[2 * i];
                fifo[w * 2 + 1] = buf[2 * i + 1];
                if (fifoCount < fifoCap) fifoCount++;
                else fifoRead = (fifoRead + 1) % fifoCap;
            }
            lock.notifyAll();
        }
    }

    synchronized void release() {
        stop();
        if (receiver != null) { try { ctx.unregisterReceiver(receiver); } catch (Throwable ignored) { } receiver = null; }
    }

    // ---------------- on / off ----------------

    private void start() {
        active = true;
        try {
            startTrack();
        } catch (Throwable t) {
            giveUp("Speakers not in sync: this phone can't play the delayed copy.");
            return;
        }
        muteAll();
        if (mutes.isEmpty()) {
            // Can't silence the music app yet: don't play twice.
            pauseCopy();
            report("To sync the speakers, pause the music and play it again.");
        } else {
            report("Speakers in sync ✓");
        }
    }

    private void stop() {
        active = false;
        unmuteAll();
        if (player != null) { player.interrupt(); player = null; }
        synchronized (lock) { lock.notifyAll(); }
        if (track != null) { try { track.pause(); track.flush(); track.release(); } catch (Throwable ignored) { } track = null; }
        synchronized (lock) { fifoCount = 0; }
    }

    private synchronized void giveUp(String why) {
        Diag.log("sync off: " + why);
        broken = true;
        stop();
        report(why);
    }

    private void report(String s) {
        if (s.equals(lastStatus)) return;
        lastStatus = s;
        status.sync(s);
    }

    private volatile boolean copyOn;
    private void pauseCopy() { copyOn = false; }

    // ---------------- silencing the music app ----------------

    private void listenForSessions() {
        receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                int s = i.getIntExtra(AudioEffect.EXTRA_AUDIO_SESSION, 0);
                String pkg = i.getStringExtra(AudioEffect.EXTRA_PACKAGE_NAME);
                if (s == 0 || ctx.getPackageName().equals(pkg)) return;
                Diag.log("session " + (i.getAction().endsWith("OPEN_AUDIO_EFFECT_CONTROL_SESSION") ? "open " : "close ") + s + " " + pkg);
                synchronized (LocalSync.this) {
                    if (AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION.equals(i.getAction())) {
                        sessions.add(s);
                        if (active) {
                            mute(s);
                            if (!mutes.isEmpty()) report("Speakers in sync ✓");
                        }
                    } else {
                        sessions.remove(s);
                        AudioEffect e = mutes.remove(s);
                        if (e != null) { try { e.release(); } catch (Throwable ignored) { } }
                    }
                }
            }
        };
        IntentFilter f = new IntentFilter();
        f.addAction(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION);
        f.addAction(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION);
        try {   // Android 13+: must say whether other apps may send it (they must)
            Method m = Context.class.getMethod("registerReceiver", BroadcastReceiver.class, IntentFilter.class, int.class);
            m.invoke(ctx, receiver, f, 2 /* RECEIVER_EXPORTED */);
        } catch (Throwable t) {
            ctx.registerReceiver(receiver, f);
        }
    }

    /** Sessions already playing before the room started (works on some phones). */
    private void findPlayingSessions() {
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            List<?> list = (List<?>) AudioManager.class.getMethod("getActivePlaybackConfigurations").invoke(am);
            for (Object cfg : list) {
                try {
                    int s = (Integer) cfg.getClass().getMethod("getSessionId").invoke(cfg);
                    AudioAttributes a = (AudioAttributes) cfg.getClass().getMethod("getAudioAttributes").invoke(cfg);
                    if (s > 0 && a.getUsage() == AudioAttributes.USAGE_MEDIA) sessions.add(s);
                    Diag.log("playing session " + s + " usage " + a.getUsage());
                } catch (Throwable t) { Diag.log("session id hidden: " + t.getClass().getSimpleName()); }
            }
        } catch (Throwable ignored) { }
    }

    private void muteAll() { for (int s : sessions) mute(s); }

    private void mute(int session) {
        if (mutes.containsKey(session) || track == null || session == track.getAudioSessionId()) return;
        try {
            Class<?> dp = Class.forName("android.media.audiofx.DynamicsProcessing");
            Class<?> cfg = Class.forName("android.media.audiofx.DynamicsProcessing$Config");
            AudioEffect fx = (AudioEffect) dp.getConstructor(int.class, int.class, cfg)
                    .newInstance(1000, session, null);
            dp.getMethod("setInputGainAllChannelsTo", float.class).invoke(fx, -96f);
            fx.setEnabled(true);
            if (!fx.hasControl() || !fx.getEnabled()) {
                Diag.log("mute " + session + ": control=" + fx.hasControl() + " enabled=" + fx.getEnabled());
                fx.release();
                return;
            }
            Diag.log("mute " + session + ": ok");
            mutes.put(session, fx);
            if (!verifying) startVerify();
            mutedAt = System.currentTimeMillis();
            soundBeforeMute = mutedAt - lastSoundAt < 500;
            copyOn = true;
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            Diag.log("mute " + session + " failed: " + c);
        }
    }

    private void unmuteAll() {
        for (AudioEffect e : mutes.values()) { try { e.setEnabled(false); e.release(); } catch (Throwable ignored) { } }
        mutes.clear();
        copyOn = false;
    }

    /** If silencing the music app also silenced the copy, undo it for good. */
    private void safetyCheck(long now) {
        if (mutedAt == 0 || !soundBeforeMute) return;
        long since = now - mutedAt;
        if (since > 4000) { mutedAt = 0; return; }     // passed
        if (since > 1500 && now - lastSoundAt > 1500) {
            mutedAt = 0;
            new Thread() { public void run() {
                giveUp("Speakers not in sync: this phone doesn't allow it.");
            } }.start();
        }
    }

    // ---------------- checking that the music app really went quiet ----------------

    private volatile boolean verifying;
    private volatile long gapUntil;

    /**
     * Listens to what this phone actually outputs. For a moment our copy is
     * left out: if music is still coming out, the music app wasn't silenced and
     * the speaker would play everything twice, so sync is switched off.
     */
    private void startVerify() {
        verifying = true;
        new Thread() { public void run() {
            android.media.audiofx.Visualizer v = null;
            try {
                v = new android.media.audiofx.Visualizer(0);
                v.setMeasurementMode(android.media.audiofx.Visualizer.MEASUREMENT_MODE_PEAK_RMS);
                v.setEnabled(true);
                for (int attempt = 0; attempt < 8 && active && !broken; attempt++) {
                    Thread.sleep(attempt == 0 ? 2500 : 2000);
                    if (System.currentTimeMillis() - lastSoundAt > 300) continue;   // nothing playing right now
                    int base = loudest(v, 300);
                    gapUntil = System.currentTimeMillis() + 450;
                    Thread.sleep(170);
                    int gap = quietest(v, 220);
                    Diag.log("check: with copy " + base + " mB, without " + gap + " mB");
                    if (base <= -9000) {
                        giveUp("Speakers not in sync: this phone won't let Dual Speaker check its sound.");
                        return;
                    }
                    if (gap > -4500 && gap > base - 1500) {
                        giveUp("Speakers not in sync: this phone won't let Dual Speaker quiet the music app (it would echo).");
                        return;
                    }
                    Diag.log("check passed");
                    return;
                }
            } catch (Throwable t) {
                Diag.log("check failed: " + t);
                giveUp("Speakers not in sync: this phone won't let Dual Speaker check its sound.");
            } finally {
                if (v != null) { try { v.setEnabled(false); v.release(); } catch (Throwable ignored) { } }
                verifying = false;
            }
        } }.start();
    }

    private static int loudest(android.media.audiofx.Visualizer v, int ms) throws InterruptedException {
        int best = -9600;
        android.media.audiofx.Visualizer.MeasurementPeakRms m = new android.media.audiofx.Visualizer.MeasurementPeakRms();
        for (long end = System.currentTimeMillis() + ms; System.currentTimeMillis() < end; ) {
            v.getMeasurementPeakRms(m);
            if (m.mRms > best) best = m.mRms;
            Thread.sleep(30);
        }
        return best;
    }

    private static int quietest(android.media.audiofx.Visualizer v, int ms) throws InterruptedException {
        int best = 0;
        android.media.audiofx.Visualizer.MeasurementPeakRms m = new android.media.audiofx.Visualizer.MeasurementPeakRms();
        for (long end = System.currentTimeMillis() + ms; System.currentTimeMillis() < end; ) {
            v.getMeasurementPeakRms(m);
            if (m.mRms < best) best = m.mRms;
            Thread.sleep(30);
        }
        return best;
    }

    // ---------------- delayed playback ----------------

    private void startTrack() throws Exception {
        AudioAttributes.Builder ab = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC);
        try {   // never capture our own copy (would echo)
            AudioAttributes.Builder.class.getMethod("setAllowedCapturePolicy", int.class).invoke(ab, 3 /* ALLOW_CAPTURE_BY_NONE */);
        } catch (Throwable t) {
            throw new Exception("capture policy");
        }
        AudioFormat fmt = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(rate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .build();
        int min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        int bytes = Math.max(min, rate / 25 * 4);          // ~40 ms
        track = new AudioTrack(ab.build(), fmt, bytes, AudioTrack.MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE);
        if (track.getState() != AudioTrack.STATE_INITIALIZED) throw new Exception("track");
        trackLatencyFrames = bytes / 4;
        track.play();
        final AudioTrack t = track;
        player = new Thread() {
            public void run() { playLoop(t); }
        };
        player.setPriority(Thread.MAX_PRIORITY);
        player.start();
    }

    private void playLoop(AudioTrack t) {
        int chunk = rate / 100;                         // 10 ms
        short[] out = new short[chunk * 2];
        short[] silence = new short[chunk * 2];
        int slack = rate * 3 / 100;                     // 30 ms tolerance
        boolean primed = false;
        while (active && !Thread.currentThread().isInterrupted()) {
            int target = targetFrames;
            boolean have;
            synchronized (lock) {
                if (target < 0) { have = false; }
                else {
                    if (!primed) {
                        if (fifoCount >= target + chunk) primed = true;
                    } else if (fifoCount > target + slack + chunk) {
                        int skip = fifoCount - target - chunk;     // too late: jump ahead
                        fifoRead = (fifoRead + skip) % fifoCap;
                        fifoCount -= skip;
                    } else if (fifoCount < chunk) {
                        primed = false;                              // ran dry: refill to target
                    }
                    // listeners fell further behind: pause briefly so this speaker waits for them
                    boolean wait = primed && fifoCount + slack < target;
                    have = primed && !wait && fifoCount >= chunk;
                    if (have) {
                        for (int i = 0; i < chunk; i++) {
                            out[2 * i] = fifo[fifoRead * 2];
                            out[2 * i + 1] = fifo[fifoRead * 2 + 1];
                            fifoRead = (fifoRead + 1) % fifoCap;
                        }
                        fifoCount -= chunk;
                    }
                }
            }
            try {
                boolean gap = System.currentTimeMillis() < gapUntil;
                t.write(have && copyOn && !gap ? out : silence, 0, out.length);
            } catch (Throwable e) {
                return;
            }
        }
    }
}
