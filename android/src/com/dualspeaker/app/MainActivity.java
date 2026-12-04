package com.dualspeaker.app;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/** Dual Speaker: share this phone's sound with other phones using a room code. */
public class MainActivity extends Activity {

    public static final String JOIN_URL = "https://parth-avenyx.github.io/dual-speaker/";
    private static final int REQ_CAPTURE = 1;
    private static final int REQ_PERM = 2;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;
    private CheckBox cbMedia, cbGame, cbOther;
    private Button startBtn;
    private TextView statusView, codeView, joinStatus;
    private android.widget.EditText joinInput;
    private Button joinBtn;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences("dual", MODE_PRIVATE);

        ScrollView scroll = new ScrollView(this);
        scroll.setFitsSystemWindows(true);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int p = dp(20);
        root.setPadding(p, p, p, p);
        scroll.addView(root);

        String ver = "";
        try { ver = " " + getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (Throwable ignored) { }
        root.addView(text("Dual Speaker" + ver, 26, true));
        root.addView(text("Plays this phone's sound on other phones' speakers too — iPhone or Android, "
                + "anywhere with internet.", 14, false));

        TextView codeLabel = text("Room code", 14, false);
        codeLabel.setGravity(Gravity.CENTER);
        codeLabel.setTextColor(Color.GRAY);
        root.addView(codeLabel);
        codeView = text(RoomService.roomCode(this), 48, true);
        codeView.setGravity(Gravity.CENTER);
        codeView.setLetterSpacing(0.15f);
        root.addView(codeView);

        startBtn = button("START", new View.OnClickListener() {
            public void onClick(View v) { toggle(); }
        });
        startBtn.setTextSize(22);
        root.addView(startBtn);

        root.addView(button("Choose speaker", new View.OnClickListener() {
            public void onClick(View v) { chooseSpeaker(); }
        }));

        root.addView(button("Copy report (if something's wrong)", new View.OnClickListener() {
            public void onClick(View v) { copyReport(); }
        }));
        root.addView(button("Share join link", new View.OnClickListener() {
            public void onClick(View v) { share(); }
        }));

        statusView = text("", 16, true);
        statusView.setTextColor(Color.rgb(120, 200, 255));
        root.addView(statusView);

        TextView how = text("On the other phone: connect it to its speaker, open the link, enter the code, "
                + "tap Join.\n" + JOIN_URL, 14, false);
        how.setTextIsSelectable(true);
        root.addView(how);

        // ---- the other way round: play another phone's room here ----
        TextView joinHead = text("Join a room (play another phone's sound here)", 18, true);
        joinHead.setPadding(0, dp(24), 0, dp(4));
        root.addView(joinHead);
        joinInput = new android.widget.EditText(this);
        joinInput.setHint("6-digit code");
        joinInput.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        joinInput.setFilters(new android.text.InputFilter[] { new android.text.InputFilter.LengthFilter(6) });
        joinInput.setTextSize(28);
        joinInput.setGravity(Gravity.CENTER);
        joinInput.setLetterSpacing(0.15f);
        joinInput.setText(prefs.getString("join_code", ""));
        root.addView(joinInput);
        joinBtn = button("JOIN", new View.OnClickListener() {
            public void onClick(View v) { toggleJoin(); }
        });
        joinBtn.setTextSize(20);
        root.addView(joinBtn);
        joinStatus = text("", 15, true);
        joinStatus.setTextColor(Color.rgb(129, 201, 149));
        root.addView(joinStatus);

        root.addView(text("Send", 16, true));
        cbMedia = check("Music & videos (Spotify, YouTube, ...)", "u_media", true);
        cbGame = check("Games", "u_game", true);
        cbOther = check("Other app sounds", "u_other", true);
        root.addView(cbMedia);
        root.addView(cbGame);
        root.addView(cbOther);
        TextView note = text("Notifications, ringtones and calls are never sent; they only play on this phone.", 13, false);
        note.setTextColor(Color.GRAY);
        root.addView(note);
        TextView tip = text("When you tap START, Android asks to share your screen: tap Start (choose "
                + "\"Entire screen\" if asked). That's how Android lets an app pass sound on. "
                + "Nothing is recorded or saved. Uses about 60 MB of data per hour.", 12, false);
        tip.setTextColor(Color.GRAY);
        root.addView(tip);

        setContentView(scroll);
    }

    @Override
    protected void onResume() {
        super.onResume();
        codeView.setText(RoomService.roomCode(this));
        Hub.setListener(new Hub.Listener() {
            public void status(final String s, final boolean running) {
                ui.post(new Runnable() {
                    public void run() {
                        statusView.setText(s);
                        codeView.setText(RoomService.roomCode(MainActivity.this));
                        startBtn.setText(RoomService.isRunning() ? "STOP" : "START");
                    }
                });
            }
        });
        startBtn.setText(RoomService.isRunning() ? "STOP" : "START");
        JoinService.setListener(new JoinService.Listener() {
            public void status(final String s, final boolean running) {
                ui.post(new Runnable() {
                    public void run() {
                        joinStatus.setText(s);
                        joinBtn.setText(JoinService.isRunning() ? "LEAVE" : "JOIN");
                    }
                });
            }
        });
        joinBtn.setText(JoinService.isRunning() ? "LEAVE" : "JOIN");
    }

    @Override
    protected void onPause() {
        Hub.setListener(null);
        JoinService.setListener(null);
        super.onPause();
    }

    private void toggle() {
        if (RoomService.isRunning()) {
            RoomService.stopRoom(this);
            startBtn.setText("START");
            return;
        }
        if (usages().length == 0) { statusView.setText("Tick at least one kind of sound"); return; }
        if (JoinService.isRunning()) JoinService.stop(this);        // one job at a time
        List<String> need = new ArrayList<String>();
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            need.add(android.Manifest.permission.RECORD_AUDIO);
        if (Build.VERSION.SDK_INT >= 33 && !prefs.getBoolean("asked_notif", false)
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
            need.add("android.permission.POST_NOTIFICATIONS");
            prefs.edit().putBoolean("asked_notif", true).apply();
        }
        if (!need.isEmpty()) {
            requestPermissions(need.toArray(new String[0]), REQ_PERM);
            return;
        }
        askCapture();
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        if (req != REQ_PERM) return;
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) askCapture();
        else statusView.setText("Dual Speaker needs the audio permission to pass sound to the other phones.");
    }

    private void askCapture() {
        MediaProjectionManager m = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        startActivityForResult(m.createScreenCaptureIntent(), REQ_CAPTURE);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        if (req != REQ_CAPTURE) return;
        if (res != RESULT_OK || data == null) {
            statusView.setText("Sharing was not allowed, so nothing can be sent.");
            return;
        }
        Intent svc = new Intent(this, RoomService.class)
                .putExtra(RoomService.EXTRA_RESULT, res)
                .putExtra(RoomService.EXTRA_DATA, data)
                .putExtra(RoomService.EXTRA_USAGES, usages());
        try {
            Method m = Context.class.getMethod("startForegroundService", Intent.class);
            m.invoke(this, svc);
        } catch (Throwable t) {
            startService(svc);
        }
        statusView.setText("Opening room " + RoomService.roomCode(this) + "…");
        startBtn.setText("STOP");
    }

    /** Opens Android's own screen for picking the Bluetooth speaker this phone plays on. */
    private void chooseSpeaker() {
        try {
            startActivity(new Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS));
            statusView.setText("Tap the speaker you want this phone to play on, then come back.");
        } catch (Throwable t) {
            statusView.setText("Open Bluetooth settings and tap the speaker you want.");
        }
    }

    private void toggleJoin() {
        if (JoinService.isRunning()) {
            JoinService.stop(this);
            joinBtn.setText("JOIN");
            joinStatus.setText("");
            return;
        }
        String code = joinInput.getText().toString().replaceAll("\\D", "");
        if (code.length() != 6) { joinStatus.setText("Enter the 6-digit code shown on the main phone."); return; }
        if (code.equals(RoomService.roomCode(this))) { joinStatus.setText("That's this phone's own room code. Enter the other phone's code."); return; }
        if (RoomService.isRunning()) RoomService.stopRoom(this);     // one job at a time
        prefs.edit().putString("join_code", code).apply();
        if (Build.VERSION.SDK_INT >= 33 && !prefs.getBoolean("asked_notif", false)
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
            prefs.edit().putBoolean("asked_notif", true).apply();
            requestPermissions(new String[] { "android.permission.POST_NOTIFICATIONS" }, REQ_PERM + 10);
        }
        JoinService.start(this, code);
        joinBtn.setText("LEAVE");
        joinStatus.setText("Joining room " + code + "\u2026");
        try {
            ((android.view.inputmethod.InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE))
                    .hideSoftInputFromWindow(joinInput.getWindowToken(), 0);
        } catch (Throwable ignored) { }
    }

    private void copyReport() {
        android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        cm.setPrimaryClip(android.content.ClipData.newPlainText("Dual Speaker report", RoomService.report(this)));
        android.widget.Toast.makeText(this, "Report copied. Paste it in the chat.", android.widget.Toast.LENGTH_LONG).show();
    }

    private void share() {
        String code = RoomService.roomCode(this);
        Intent i = new Intent(Intent.ACTION_SEND);
        i.setType("text/plain");
        i.putExtra(Intent.EXTRA_TEXT, "Join my Dual Speaker room " + code + ": " + JOIN_URL + "?room=" + code);
        startActivity(Intent.createChooser(i, "Share join link"));
    }

    private int[] usages() {
        List<Integer> u = new ArrayList<Integer>();
        if (cbMedia.isChecked()) u.add(RoomService.USAGE_MEDIA);
        if (cbGame.isChecked()) u.add(RoomService.USAGE_GAME);
        if (cbOther.isChecked()) u.add(RoomService.USAGE_UNKNOWN);
        int[] r = new int[u.size()];
        for (int i = 0; i < r.length; i++) r[i] = u.get(i);
        return r;
    }

    private CheckBox check(String label, final String key, boolean def) {
        CheckBox c = new CheckBox(this);
        c.setText(label);
        c.setTextSize(15);
        c.setChecked(prefs.getBoolean(key, def));
        c.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(CompoundButton b, boolean v) { prefs.edit().putBoolean(key, v).apply(); }
        });
        return c;
    }

    private TextView text(String s, int sp, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, dp(10), 0, dp(4));
        return t;
    }

    private Button button(String s, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(s);
        b.setOnClickListener(l);
        return b;
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }
}
