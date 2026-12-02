package com.jayjay.jjremote;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognizerIntent;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {

    private static final int REQ_VOICE = 42;

    // palette
    private static final int BG = Color.parseColor("#0B0F17");
    private static final int CARD = Color.parseColor("#151B26");
    private static final int KEY = Color.parseColor("#222B3A");
    private static final int ACCENT = Color.parseColor("#F59E0B");
    private static final int RED = Color.parseColor("#DC2626");
    private static final int GREEN = Color.parseColor("#16A34A");
    private static final int MUTED = Color.parseColor("#9CA3AF");

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ExecutorService textWorker = Executors.newSingleThreadExecutor();

    private SharedPreferences prefs;
    private SonyTv tv;
    private SonyIr ir;

    private LinearLayout setupCard;
    private EditText ipField, pskField, textField;
    private TextView statusChip, setupStatus, logView, textStatus;
    private Switch liveSwitch;
    private Button langBtn;
    private boolean filipino = true;
    private final StringBuilder logBuf = new StringBuilder();
    private String lastSentText = null;
    private Runnable pendingLive;

    // ================================================================ lifecycle

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        prefs = getSharedPreferences("jjremote", MODE_PRIVATE);

        tv = new SonyTv(this::log);
        ir = new SonyIr(this);
        tv.ip = prefs.getString("ip", "");
        tv.cookie = prefs.getString("cookie", "");
        tv.psk = prefs.getString("psk", "");
        tv.mode = prefs.getString("mode", "scalar");
        tv.macAddress = prefs.getString("mac", "");
        String id = prefs.getString("deviceId", "");
        if (id.isEmpty()) {
            id = "JJRemote:" + UUID.randomUUID();
            prefs.edit().putString("deviceId", id).apply();
        }
        tv.deviceId = id;
        filipino = prefs.getBoolean("filipino", true);

        setContentView(buildUi());
        refreshStatus();

        if (!tv.ip.isEmpty()) {
            worker.execute(() -> {
                int n = tv.loadCodesFromTv();
                if (n > 0) log("Na-load ang " + n + " button codes mula sa TV.");
                if (!tv.cookie.isEmpty() && "scalar".equals(tv.mode)) {
                    // renew the auth cookie quietly (cookies expire after ~2 weeks)
                    String r = tv.pairStart();
                    if ("ok".equals(r)) saveSession();
                }
            });
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        worker.shutdownNow();
        textWorker.shutdownNow();
    }

    // ================================================================ UI building

    private int dp(float v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private GradientDrawable round(int color, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(round(CARD, 20));
        c.setPadding(dp(14), dp(14), dp(14), dp(14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(0, dp(12), 0, 0);
        c.setLayoutParams(lp);
        return c;
    }

    private TextView label(String s, float size, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private Button btn(String text, int color, float textSize) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(textSize);
        b.setBackground(round(color, 16));
        b.setStateListAnimator(null);
        b.setPadding(dp(4), 0, dp(4), 0);
        return b;
    }

    private LinearLayout row() {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER);
        return r;
    }

    private void addWeighted(LinearLayout row, View v, int heightDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(heightDp), 1f);
        lp.setMargins(dp(4), dp(4), dp(4), dp(4));
        row.addView(v, lp);
    }

    private EditText field(String hint, int inputType) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setHintTextColor(MUTED);
        e.setTextColor(Color.WHITE);
        e.setInputType(inputType);
        e.setBackground(round(KEY, 14));
        e.setPadding(dp(14), dp(12), dp(14), dp(12));
        return e;
    }

    /** A remote key: tap = one press, hold = repeat (for arrows/volume). */
    private Button key(String text, int color, boolean repeat, String... names) {
        Button b = btn(text, color, 18);
        if (!repeat) {
            b.setOnClickListener(v -> { haptic(v); press(names); });
        } else {
            final Runnable[] rep = new Runnable[1];
            b.setOnTouchListener((v, ev) -> {
                switch (ev.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        haptic(v);
                        v.setAlpha(0.6f);
                        press(names);
                        rep[0] = new Runnable() {
                            @Override public void run() { press(names); ui.postDelayed(this, 180); }
                        };
                        ui.postDelayed(rep[0], 500);
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        v.setAlpha(1f);
                        if (rep[0] != null) ui.removeCallbacks(rep[0]);
                        return true;
                }
                return false;
            });
        }
        return b;
    }

    private void haptic(View v) { v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY); }

    private View buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);
        scroll.setFillViewport(true);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(20), dp(16), dp(28));
        scroll.addView(root);

        // ---- header
        LinearLayout head = row();
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = label("JJ Remote", 26, Color.WHITE, true);
        head.addView(title, new LinearLayout.LayoutParams(0, -2, 1f));
        statusChip = label("", 13, Color.WHITE, true);
        statusChip.setPadding(dp(12), dp(6), dp(12), dp(6));
        head.addView(statusChip);
        Button gear = btn("⚙", KEY, 18);
        gear.setOnClickListener(v -> setupCard.setVisibility(setupCard.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE));
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(dp(46), dp(46));
        glp.setMargins(dp(8), 0, 0, 0);
        head.addView(gear, glp);
        root.addView(head);
        root.addView(label("Sony BRAVIA • voice at keyboard typing", 13, MUTED, false));

        // ---- setup card
        setupCard = card();
        setupCard.addView(label("Ikonekta ang TV", 17, Color.WHITE, true));
        setupCard.addView(label("Dapat nasa iisang Wi-Fi ang phone at TV. Sa TV: Settings → Network → Home Network Setup → Remote Device / Renderer = On.", 13, MUTED, false));
        ipField = field("IP address ng TV (hal. 192.168.1.5)", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        ipField.setText(tv.ip);
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(-1, -2);
        flp.setMargins(0, dp(10), 0, 0);
        setupCard.addView(ipField, flp);
        LinearLayout sr = row();
        Button find = btn("🔍 Hanapin ang TV", KEY, 15);
        find.setOnClickListener(v -> discover());
        Button pair = btn("🔗 Ikonekta (PIN)", ACCENT, 15);
        pair.setOnClickListener(v -> startPairing());
        addWeighted(sr, find, 50);
        addWeighted(sr, pair, 50);
        setupCard.addView(sr);
        pskField = field("Pre-Shared Key (opsyonal, kung meron sa TV)", InputType.TYPE_CLASS_TEXT);
        pskField.setText(tv.psk);
        setupCard.addView(pskField, flp);
        setupStatus = label("", 13, ACCENT, false);
        setupStatus.setPadding(0, dp(8), 0, 0);
        setupCard.addView(setupStatus);
        root.addView(setupCard);

        // ---- typing card
        LinearLayout type = card();
        type.addView(label("Mag-type o magsalita", 17, Color.WHITE, true));
        textField = field("I-type dito… (o pindutin ang 🎤)", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        textField.setTextSize(18);
        textField.setImeOptions(EditorInfo.IME_ACTION_SEND);
        textField.setOnEditorActionListener((v, actionId, ev) -> {
            if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                sendText(true);
                return true;
            }
            return false;
        });
        textField.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b2, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b2, int c) { }
            @Override public void afterTextChanged(Editable s) {
                if (liveSwitch != null && liveSwitch.isChecked()) scheduleLive();
            }
        });
        type.addView(textField, flp);

        LinearLayout tr = row();
        Button mic = btn("🎤", ACCENT, 26);
        mic.setOnClickListener(v -> { haptic(v); startVoice(); });
        Button send = btn("📤 Ipadala sa TV", GREEN, 16);
        send.setOnClickListener(v -> { haptic(v); sendText(false); });
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(dp(72), dp(64));
        mlp.setMargins(dp(4), dp(8), dp(4), dp(4));
        tr.addView(mic, mlp);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0, dp(64), 1f);
        slp.setMargins(dp(4), dp(8), dp(4), dp(4));
        tr.addView(send, slp);
        type.addView(tr);

        LinearLayout tr2 = row();
        Button clear = btn("✖ Burahin", KEY, 14);
        clear.setOnClickListener(v -> {
            textField.setText("");
            if (!liveSwitch.isChecked()) textWorker.execute(() -> { tv.sendText(""); lastSentText = ""; });
        });
        Button enter = btn("⏎ Enter / Search", KEY, 14);
        enter.setOnClickListener(v -> { haptic(v); press("Confirm"); });
        langBtn = btn("", KEY, 14);
        langBtn.setOnClickListener(v -> {
            filipino = !filipino;
            prefs.edit().putBoolean("filipino", filipino).apply();
            updateLangBtn();
        });
        updateLangBtn();
        addWeighted(tr2, clear, 44);
        addWeighted(tr2, enter, 44);
        addWeighted(tr2, langBtn, 44);
        type.addView(tr2);

        liveSwitch = new Switch(this);
        liveSwitch.setText("Live mode — sabay lumalabas sa TV habang nagta-type");
        liveSwitch.setTextColor(Color.WHITE);
        liveSwitch.setTextSize(13);
        liveSwitch.setChecked(prefs.getBoolean("live", false));
        liveSwitch.setOnCheckedChangeListener((CompoundButton cb, boolean on) -> {
            prefs.edit().putBoolean("live", on).apply();
            if (on) scheduleLive();
        });
        liveSwitch.setPadding(0, dp(8), 0, 0);
        type.addView(liveSwitch);
        textStatus = label("Tip: buksan muna ang search box sa TV bago magpadala.", 12, MUTED, false);
        textStatus.setPadding(0, dp(6), 0, 0);
        type.addView(textStatus);
        root.addView(type);

        // ---- top keys
        LinearLayout keys = card();
        LinearLayout k1 = row();
        Button power = btn("Power", RED, 15);
        power.setOnClickListener(v -> { haptic(v); powerDialog(); });
        addWeighted(k1, power, 52);
        addWeighted(k1, key("Input", KEY, false, "Input"), 52);
        addWeighted(k1, key("⌂ Home", KEY, false, "Home"), 52);
        addWeighted(k1, key("☰", KEY, false, "Options", "ActionMenu"), 52);
        keys.addView(k1);

        // ---- d-pad
        LinearLayout pad = new LinearLayout(this);
        pad.setOrientation(LinearLayout.VERTICAL);
        pad.setGravity(Gravity.CENTER_HORIZONTAL);
        pad.setPadding(0, dp(10), 0, dp(6));
        int s = 74;
        pad.addView(padRow(null, key("▲", KEY, true, "Up"), null, s));
        Button ok = key("OK", ACCENT, false, "Confirm");
        ok.setBackground(round(ACCENT, 40));
        pad.addView(padRow(key("◀", KEY, true, "Left"), ok, key("▶", KEY, true, "Right"), s));
        pad.addView(padRow(null, key("▼", KEY, true, "Down"), null, s));
        keys.addView(pad);

        LinearLayout k2 = row();
        addWeighted(k2, key("↩ Back", KEY, false, "Return", "Back"), 52);
        addWeighted(k2, key("🔇", KEY, false, "Mute"), 52);
        keys.addView(k2);

        // volume + channel
        LinearLayout vc = row();
        vc.addView(rocker("VOL", "VolumeUp", "VolumeDown"), new LinearLayout.LayoutParams(0, -2, 1f));
        vc.addView(rocker("CH", "ChannelUp", "ChannelDown"), new LinearLayout.LayoutParams(0, -2, 1f));
        keys.addView(vc);

        LinearLayout k3 = row();
        addWeighted(k3, key("⏪", KEY, false, "Rewind"), 48);
        addWeighted(k3, key("▶", KEY, false, "Play"), 48);
        addWeighted(k3, key("⏸", KEY, false, "Pause"), 48);
        addWeighted(k3, key("⏩", KEY, false, "Forward"), 48);
        keys.addView(k3);

        LinearLayout k4 = row();
        addWeighted(k4, key("YouTube", Color.parseColor("#B91C1C"), false, "YouTube"), 48);
        addWeighted(k4, key("Netflix", Color.parseColor("#7F1D1D"), false, "Netflix"), 48);
        keys.addView(k4);
        root.addView(keys);

        // ---- diagnostics
        LinearLayout diag = card();
        LinearLayout dr = row();
        TextView dt = label("Diagnostics", 15, Color.WHITE, true);
        dr.addView(dt, new LinearLayout.LayoutParams(0, -2, 1f));
        Button test = btn("Test", KEY, 13);
        test.setOnClickListener(v -> runTest());
        dr.addView(test, new LinearLayout.LayoutParams(dp(80), dp(40)));
        Button showLog = btn("Log", KEY, 13);
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(dp(70), dp(40));
        llp.setMargins(dp(8), 0, 0, 0);
        dr.addView(showLog, llp);
        diag.addView(dr);
        logView = label("", 11, MUTED, false);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setTextIsSelectable(true);
        logView.setPadding(0, dp(8), 0, 0);
        logView.setVisibility(View.GONE);
        showLog.setOnClickListener(v -> logView.setVisibility(logView.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE));
        diag.addView(logView);
        root.addView(diag);

        TextView foot = label("JJ Remote v1.1 • gawa ni Jay Jay", 11, MUTED, false);
        foot.setGravity(Gravity.CENTER);
        foot.setPadding(0, dp(14), 0, 0);
        root.addView(foot);

        return scroll;
    }

    private LinearLayout padRow(View l, View c, View r, int size) {
        LinearLayout row = row();
        View[] vs = {l, c, r};
        for (View v : vs) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(size), dp(size));
            lp.setMargins(dp(6), dp(4), dp(6), dp(4));
            if (v == null) { v = new View(this); }
            row.addView(v, lp);
        }
        return row;
    }

    private LinearLayout rocker(String name, String up, String down) {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        col.setPadding(dp(4), dp(6), dp(4), dp(6));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(50));
        lp.setMargins(dp(4), dp(3), dp(4), dp(3));
        col.addView(key("＋", KEY, true, up), lp);
        TextView t = label(name, 12, MUTED, true);
        t.setGravity(Gravity.CENTER);
        col.addView(t, new LinearLayout.LayoutParams(-1, -2));
        col.addView(key("－", KEY, true, down), lp);
        return col;
    }

    private void updateLangBtn() { langBtn.setText(filipino ? "🗣 Filipino" : "🗣 English"); }

    // ================================================================ status / log

    private void refreshStatus() {
        boolean paired = !tv.ip.isEmpty() && (!tv.cookie.isEmpty() || !tv.psk.isEmpty() || "cers".equals(tv.mode) && prefs.getBoolean("paired", false));
        if (useIr()) {
            statusChip.setText("📡 IR mode");
            statusChip.setBackground(round(GREEN, 20));
            setupCard.setVisibility(View.GONE);
        } else if (tv.ip.isEmpty()) {
            statusChip.setText("Walang TV");
            statusChip.setBackground(round(RED, 20));
            setupCard.setVisibility(View.VISIBLE);
        } else if (paired) {
            statusChip.setText("● " + tv.ip);
            statusChip.setBackground(round(GREEN, 20));
        } else {
            statusChip.setText("Hindi pa naka-pair");
            statusChip.setBackground(round(Color.parseColor("#B45309"), 20));
            setupCard.setVisibility(View.VISIBLE);
        }
    }

    private void log(String msg) {
        String line = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date()) + "  " + msg + "\n";
        ui.post(() -> {
            logBuf.insert(0, line);
            if (logBuf.length() > 8000) logBuf.setLength(8000);
            if (logView != null) logView.setText(logBuf.toString());
        });
    }

    private void toast(String s) { ui.post(() -> Toast.makeText(this, s, Toast.LENGTH_SHORT).show()); }

    private void saveSession() {
        prefs.edit()
                .putString("ip", tv.ip)
                .putString("cookie", tv.cookie)
                .putString("psk", tv.psk)
                .putString("mode", tv.mode)
                .putString("mac", tv.macAddress)
                .apply();
    }

    private boolean readSetupFields() {
        String ip = ipField.getText().toString().trim();
        if (ip.isEmpty()) { setupStatus.setText("Ilagay muna ang IP address ng TV, o pindutin ang Hanapin."); return false; }
        if (!ip.equals(tv.ip)) { tv.cookie = ""; }
        tv.ip = ip;
        tv.psk = pskField.getText().toString().trim();
        saveSession();
        return true;
    }

    // ================================================================ actions

    private void press(String... names) {
        if (useIr()) {
            worker.execute(() -> {
                String code = null;
                for (String n : names) { code = tv.codes.get(n.toLowerCase(Locale.ROOT)); if (code != null) break; }
                if (code == null) { toast("Walang IR code para sa " + names[0]); return; }
                String err = ir.sendIrcc(code, 3);
                if (err != null) { log(names[0] + " IR → " + err); toast(err); }
            });
            return;
        }
        if (tv.ip.isEmpty()) { toast("I-setup muna ang TV (⚙)"); return; }
        worker.execute(() -> {
            SonyTv.Result r = tv.sendKey(names);
            if (!r.ok()) {
                log(names[0] + " → " + r);
                if (r.code == 403 || r.code == 401) toast("Kailangang i-pair ulit ang TV");
                else if (r.error != null && r.error.startsWith("timeout")) toast("Hindi maabot ang TV");
            }
        });
    }

    private boolean wifiPaired() {
        return !tv.ip.isEmpty() && (!tv.cookie.isEmpty() || !tv.psk.isEmpty() || prefs.getBoolean("paired", false));
    }

    /** Buttons go through the IR blaster unless the TV is paired over Wi-Fi. */
    private boolean useIr() { return ir.available() && !wifiPaired(); }

    private void discover() {
        setupStatus.setText("Hinahanap ang TV sa Wi-Fi…");
        worker.execute(() -> {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            WifiManager.MulticastLock lock = null;
            try {
                if (wm != null) { lock = wm.createMulticastLock("jjremote"); lock.acquire(); }
                List<String> found = SonyTv.discover(this::log, 3500);
                ui.post(() -> {
                    if (found.isEmpty()) {
                        setupStatus.setText("Walang nakitang TV. I-type na lang ang IP address (TV: Settings → Network → Network Status).");
                        return;
                    }
                    if (found.size() == 1) {
                        pickIp(found.get(0));
                        return;
                    }
                    List<String> names = new ArrayList<>();
                    for (String f : found) { String[] p = f.split("\\|"); names.add(p[1] + " — " + p[0]); }
                    new AlertDialog.Builder(this)
                            .setTitle("Piliin ang TV")
                            .setItems(names.toArray(new String[0]), (d, i) -> pickIp(found.get(i)))
                            .show();
                });
            } finally {
                if (lock != null && lock.isHeld()) lock.release();
            }
        });
    }

    private void pickIp(String entry) {
        String[] p = entry.split("\\|");
        ipField.setText(p[0]);
        setupStatus.setText("Nakita: " + p[1] + " sa " + p[0] + ". Pindutin ang Ikonekta.");
    }

    private void startPairing() {
        if (!readSetupFields()) return;
        setupStatus.setText("Kumokonekta sa " + tv.ip + "…");
        worker.execute(() -> {
            int n = tv.loadCodesFromTv();
            if (n > 0) log("Na-load ang " + n + " button codes mula sa TV.");
            String r = tv.pairStart();
            ui.post(() -> {
                if ("ok".equals(r)) {
                    onPaired();
                } else if ("pin".equals(r)) {
                    setupStatus.setText("May lumabas na PIN sa TV. I-type ito.");
                    askPin();
                } else {
                    setupStatus.setText(r);
                    refreshStatus();
                }
            });
        });
    }

    private void askPin() {
        EditText pin = field("4-digit PIN", InputType.TYPE_CLASS_NUMBER);
        LinearLayout box = new LinearLayout(this);
        box.setPadding(dp(20), dp(10), dp(20), 0);
        box.addView(pin, new LinearLayout.LayoutParams(-1, -2));
        new AlertDialog.Builder(this)
                .setTitle("PIN sa TV")
                .setMessage("I-type ang PIN na nakikita sa screen ng TV.")
                .setView(box)
                .setPositiveButton("OK", (d, w) -> {
                    String code = pin.getText().toString();
                    setupStatus.setText("Sinusuri ang PIN…");
                    worker.execute(() -> {
                        String err = tv.pairWithPin(code);
                        ui.post(() -> {
                            if (err == null) onPaired();
                            else { setupStatus.setText(err); refreshStatus(); }
                        });
                    });
                })
                .setNegativeButton("Kanselahin", null)
                .show();
    }

    private void onPaired() {
        prefs.edit().putBoolean("paired", true).apply();
        worker.execute(() -> { tv.fetchMac(); saveSession(); });
        saveSession();
        setupStatus.setText("✅ Konektado na! Subukan ang mga button.");
        refreshStatus();
        setupCard.setVisibility(View.GONE);
        toast("Konektado sa TV!");
    }

    private void powerDialog() {
        new AlertDialog.Builder(this)
                .setTitle("Power")
                .setItems(new String[]{"I-off ang TV", "I-on ang TV"}, (d, i) -> {
                    if (i == 0) press("PowerOff", "TvPower", "Power");
                    else worker.execute(() -> tv.powerOn());
                })
                .show();
    }

    // ================================================================ text + voice

    private void scheduleLive() {
        if (pendingLive != null) ui.removeCallbacks(pendingLive);
        pendingLive = () -> sendText(false);
        ui.postDelayed(pendingLive, 350);
    }

    private void sendText(boolean thenEnter) {
        if (useIr()) {
            textStatus.setTextColor(ACCENT);
            textStatus.setText("IR mode: ihahanda pa ang pag-type sa keyboard ng TV. Ipadala kay Claude ang picture ng keyboard sa TV.");
            return;
        }
        if (tv.ip.isEmpty()) { toast("I-setup muna ang TV (⚙)"); return; }
        final String text = textField.getText().toString();
        if (text.equals(lastSentText) && !thenEnter) return;
        textStatus.setText("Ipinapadala…");
        textWorker.execute(() -> {
            String r = tv.sendText(text);
            if (r.startsWith("OK")) lastSentText = text;
            if (r.startsWith("OK") && thenEnter) {
                try { Thread.sleep(250); } catch (InterruptedException ignored) { }
                tv.sendKey("Confirm");
            }
            ui.post(() -> {
                if (r.startsWith("OK")) {
                    textStatus.setTextColor(GREEN);
                    textStatus.setText(text.isEmpty() ? "✔ Nabura sa TV" : "✔ Naipadala: \"" + text + "\"");
                } else {
                    textStatus.setTextColor(ACCENT);
                    textStatus.setText(r);
                }
            });
        });
    }

    private void startVoice() {
        Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        String lang = filipino ? "fil-PH" : "en-US";
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, lang);
        i.putExtra(RecognizerIntent.EXTRA_PROMPT, filipino ? "Magsalita…" : "Speak now…");
        i.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
        try {
            startActivityForResult(i, REQ_VOICE);
        } catch (ActivityNotFoundException e) {
            textStatus.setTextColor(ACCENT);
            textStatus.setText("Walang voice typing service sa device na ito. Gamitin ang 🎤 ng keyboard (Gboard) sa text box.");
            textField.requestFocus();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_VOICE || resultCode != RESULT_OK || data == null) return;
        ArrayList<String> res = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
        if (res == null || res.isEmpty()) return;
        String spoken = res.get(0);
        boolean live = liveSwitch.isChecked();
        textField.setText(spoken);
        textField.setSelection(spoken.length());
        if (!live) sendText(false); // live mode already sends via the text watcher
    }

    // ================================================================ diagnostics

    private void runTest() {
        if (!readSetupFields()) { setupCard.setVisibility(View.VISIBLE); return; }
        logView.setVisibility(View.VISIBLE);
        log("=== TEST " + tv.ip + " (mode " + tv.mode + ", cookie " + (tv.cookie.isEmpty() ? "wala" : "meron") + ") ===");
        worker.execute(() -> {
            log("interfaceInfo → " + tv.rpc("system", "getInterfaceInformation", null, "1.0"));
            log("powerStatus → " + tv.rpc("system", "getPowerStatus", null, "1.0"));
            log("appControl methods → " + tv.rpc("appControl", "getMethodTypes", "", "1.0"));
            log("textForm → " + tv.rpc("appControl", "getTextForm", null, "1.0"));
            SonyTv.Result c = tv.http("GET", "http://" + tv.ip + "/cers/api/getStatus", null, null, null, 3000);
            log("cers status → " + c);
            log("codes loaded: " + tv.loadCodesFromTv());
            log("=== TAPOS. I-screenshot ang log at ipadala kay Claude. ===");
        });
    }
}
