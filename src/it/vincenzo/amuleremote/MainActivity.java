package it.vincenzo.amuleremote;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class MainActivity extends Activity {

    private static final int C_BG = 0xFF14181F, C_BAR = 0xFF1C222B, C_ACCENT = 0xFF3D8BE8,
            C_DIM = 0xFF9AA4B2, C_OK = 0xFF3CB371, C_WARN = 0xFFE0A030, C_BAD = 0xFFE05050;

    private final Api api = new Api();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newFixedThreadPool(3);
    private SharedPreferences prefs;

    private boolean mainShown = false, resumed = false;
    private int tab = 0; // 0 downloads, 1 search, 2 servers, 3 status
    private final List<String> pendingLinks = new ArrayList<>();

    // main screen views
    private TextView statusBar;
    private FrameLayout content;
    private Button[] tabButtons;
    private View downloadsView, searchView, serversView, statusView;

    // servers
    private final List<JSONObject> servers = new ArrayList<>();
    private BaseAdapter serversAdapter;
    private TextView serversInfo;
    private boolean svBusy = false;

    // downloads
    private final List<JSONObject> downloads = new ArrayList<>();
    private BaseAdapter downloadsAdapter;
    private TextView downloadsEmpty;
    private boolean dlBusy = false;

    // search
    private final List<JSONObject> results = new ArrayList<>();
    private BaseAdapter resultsAdapter;
    private TextView searchInfo;
    private long searchId = 0;
    private long searchStarted = 0;
    private boolean srBusy = false;

    // status
    private TextView statusDetail;
    private Button ed2kBtn, kadBtn;
    private JSONObject lastStatus;
    private boolean stBusy = false;
    private Button batteryBtn;

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!resumed || !mainShown) return;
            refreshStatus();
            if (tab == 0) refreshDownloads();
            if (tab == 1 && searchId != 0 && searchId != finishedSearch) refreshResults();
            if (tab == 2) refreshServers();
            ui.postDelayed(this, 3000);
        }
    };

    // ------------------------------------------------------------------ lifecycle

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences("amule", MODE_PRIVATE);
        getWindow().getDecorView().setBackgroundColor(C_BG);
        collectLinks(getIntent());
        String url = prefs.getString("url", ""), key = prefs.getString("apikey", "");
        if (!url.isEmpty() && !key.isEmpty()) {
            api.configure(url, key);
            showMain();
            flushPendingLinks();
        } else {
            showLogin(null);
        }
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        collectLinks(intent);
        if (mainShown) flushPendingLinks();
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        ui.removeCallbacks(tick);
        ui.post(tick);
    }

    @Override protected void onPause() {
        super.onPause();
        resumed = false;
        ui.removeCallbacks(tick);
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        io.shutdownNow();
    }

    // ------------------------------------------------------------------ async helper

    interface Job<T> { T run() throws Exception; }
    interface Ok<T> { void on(T value); }
    interface Err { void on(Exception e); }

    private <T> void bg(Job<T> job, Ok<T> ok, Err err) {
        io.execute(() -> {
            try {
                T v = job.run();
                ui.post(() -> { if (ok != null && !isFinishing()) ok.on(v); });
            } catch (Exception e) {
                ui.post(() -> { if (err != null && !isFinishing()) err.on(e); });
            }
        });
    }

    private void toastErr(Exception e) {
        String m = e.getMessage();
        if (e instanceof java.net.ConnectException || e instanceof java.net.SocketTimeoutException
                || e instanceof java.net.UnknownHostException || e instanceof java.net.NoRouteToHostException)
            m = "Impossibile raggiungere " + api.getBase() + "\n(" + e.getClass().getSimpleName() + ")";
        else if (e instanceof Api.ApiException) {
            Api.ApiException a = (Api.ApiException) e;
            if (a.status == 401) m = "Chiave API errata";
            else if (a.status == 429) m = "Troppe richieste: riprova tra poco";
            else if (a.status == 403) m = "Operazione non permessa (" + a.getMessage() + ")";
        }
        toast(m == null ? e.toString() : m);
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }

    // ------------------------------------------------------------------ view helpers

    private int dp(float v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private TextView text(String s, float sp, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        return t;
    }

    private Button button(String s, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(s);
        b.setAllCaps(false);
        b.setOnClickListener(l);
        return b;
    }

    private EditText input(String hint, int type) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setSingleLine(true); // must come before setInputType, or it un-masks passwords
        e.setInputType(type);
        e.setHintTextColor(0xFF59626E);
        e.setTextColor(Color.WHITE);
        return e;
    }

    private static LinearLayout.LayoutParams lp(int w, int h, float weight) {
        return new LinearLayout.LayoutParams(w, h, weight);
    }

    private LinearLayout vbox(int padDp) {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(dp(padDp), dp(padDp), dp(padDp), dp(padDp));
        return l;
    }

    /** Android 15+ draws edge-to-edge: pad the root by the system bars and the keyboard. */
    private void setRoot(View v) {
        if (android.os.Build.VERSION.SDK_INT < 30) { setContentView(v); return; }
        v.setOnApplyWindowInsetsListener((view, in) -> {
            int t = android.view.WindowInsets.Type.systemBars() | android.view.WindowInsets.Type.ime()
                    | android.view.WindowInsets.Type.displayCutout();
            android.graphics.Insets i = in.getInsets(t);
            view.setPadding(i.left, i.top, i.right, i.bottom);
            return android.view.WindowInsets.CONSUMED;
        });
        setContentView(v);
        v.requestApplyInsets();
    }

    @Override public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (code == 1) askBatteryExemption(false); // right after the notification permission dialog
    }

    /**
     * Opens the system dialog "let the app always run in background?" so Samsung / Android
     * battery saving does not freeze the live service. Asked once automatically; again only
     * when the user turns the real-time switch back on.
     */
    private void askBatteryExemption(boolean force) {
        if (!LiveService.enabled(this)) return;
        android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
        if (pm.isIgnoringBatteryOptimizations(getPackageName())) return;
        if (!force && prefs.getBoolean("asked_battery", false)) return;
        prefs.edit().putBoolean("asked_battery", true).apply();
        try {
            startActivity(new Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName())));
        } catch (Exception e) {
            android.util.Log.w("AmuleApi", "battery dialog: " + e);
        }
    }

    /** Hides the battery button once the exemption is granted (the system dialog does not stop us, so check on every resume). */
    private void updateBatteryButton() {
        if (batteryBtn == null) return;
        android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
        batteryBtn.setVisibility(pm.isIgnoringBatteryOptimizations(getPackageName()) ? View.GONE : View.VISIBLE);
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) updateBatteryButton(); // also fires when the system dialog closes
    }

    // ------------------------------------------------------------------ login screen

    private void showLogin(String message) {
        mainShown = false;
        ui.removeCallbacks(tick);
        ScrollView sv = new ScrollView(this);
        LinearLayout box = vbox(24);
        sv.addView(box);

        TextView title = text("eMule-Qt", 28, Color.WHITE);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        box.addView(title);
        box.addView(text("Comanda eMule-Qt tramite la sua API REST", 14, C_DIM));

        View sp = new View(this);
        box.addView(sp, lp(1, dp(24), 0));

        box.addView(text("Indirizzo del PC (IP:porta o nome .ts.net)", 14, C_DIM));
        EditText url = input("es. 192.168.1.46:4711", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        String saved = prefs.getString("url", "");
        // Coming from the aMule version (password saved, no key): that address no longer works.
        boolean old = prefs.contains("password") || saved.endsWith(":4713") || saved.contains("pve-amule");
        url.setText(old ? "192.168.1.46:4711" : saved);
        box.addView(url);

        box.addView(text("Chiave API (apiKey di eMule-Qt)", 14, C_DIM));
        EditText pw = input("chiave", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        pw.setImeOptions(EditorInfo.IME_ACTION_DONE);
        box.addView(pw);

        TextView err = text(message == null ? "" : message, 14, C_BAD);
        box.addView(err);

        Button go = button("Accedi", null);
        box.addView(go, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0));
        View.OnClickListener doLogin = v -> {
            String u = url.getText().toString().trim(), p = pw.getText().toString();
            String p2 = p.trim();
            if (u.isEmpty() || p2.isEmpty()) { err.setText("Inserisci indirizzo e chiave API"); return; }
            go.setEnabled(false);
            err.setText("");
            bg(() -> api.connectAny(u, p2), r -> {
                prefs.edit().putString("url", api.getBase()).putString("apikey", p2).remove("password").apply();
                showMain();
                flushPendingLinks();
                ui.removeCallbacks(tick);
                if (resumed) ui.post(tick);
            }, e -> {
                go.setEnabled(true);
                toastErr(e);
                err.setText("Accesso non riuscito: " + e.getMessage());
            });
        };
        go.setOnClickListener(doLogin);
        pw.setOnEditorActionListener((v, id, ev) -> {
            if (id == EditorInfo.IME_ACTION_DONE) { doLogin.onClick(go); return true; }
            return false;
        });

        TextView help = text(
                "\nLa chiave è apiKey nella sezione webserver: di preferences.yml di eMule-Qt " +
                "(o Opzioni → Interfaccia web). L'API REST deve essere attiva (restApiEnabled).\n\n" +
                "Puoi anche aprire i link ed2k:// e magnet: dal browser con quest'app per aggiungerli subito.",
                13, C_DIM);
        help.setTypeface(Typeface.MONOSPACE);
        box.addView(help);

        setRoot(sv);
    }

    // ------------------------------------------------------------------ main screen

    private void showMain() {
        mainShown = true;
        DownloadWatcher.schedule(this);
        LiveService.startIfWanted(this);
        if (android.os.Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
                && !prefs.getBoolean("asked_notif", false)) {
            prefs.edit().putBoolean("asked_notif", true).apply();
            requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 1);
        } else {
            askBatteryExemption(false);
        }
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(C_BG);

        statusBar = text("Connessione…", 13, C_DIM);
        statusBar.setBackgroundColor(C_BAR);
        statusBar.setPadding(dp(12), dp(8), dp(12), dp(8));
        root.addView(statusBar, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0));

        content = new FrameLayout(this);
        root.addView(content, lp(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        LinearLayout nav = new LinearLayout(this);
        nav.setBackgroundColor(C_BAR);
        String[] names = {"Download", "Cerca", "Server", "Stato"};
        tabButtons = new Button[names.length];
        for (int i = 0; i < names.length; i++) {
            final int idx = i;
            Button b = button(names[i], v -> selectTab(idx));
            b.setBackgroundColor(Color.TRANSPARENT);
            tabButtons[i] = b;
            nav.addView(b, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        }
        root.addView(nav, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0));

        downloadsView = buildDownloads();
        searchView = buildSearch();
        serversView = buildServers();
        statusView = buildStatus();
        content.addView(downloadsView);
        content.addView(searchView);
        content.addView(serversView);
        content.addView(statusView);
        setRoot(root);
        selectTab(tab);
    }

    private void selectTab(int i) {
        tab = i;
        downloadsView.setVisibility(i == 0 ? View.VISIBLE : View.GONE);
        searchView.setVisibility(i == 1 ? View.VISIBLE : View.GONE);
        serversView.setVisibility(i == 2 ? View.VISIBLE : View.GONE);
        statusView.setVisibility(i == 3 ? View.VISIBLE : View.GONE);
        for (int k = 0; k < tabButtons.length; k++)
            tabButtons[k].setTextColor(k == i ? C_ACCENT : C_DIM);
        if (i == 0) refreshDownloads();
        if (i == 2) refreshServers();
        if (i == 3) renderStatus();
    }

    // ------------------------------------------------------------------ downloads tab

    private View buildDownloads() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);

        LinearLayout bar = new LinearLayout(this);
        bar.setPadding(dp(6), dp(4), dp(6), 0);
        bar.addView(button("+ Aggiungi link", v -> addLinkDialog()), lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        bar.addView(button("Pulisci completati", v -> new AlertDialog.Builder(this)
                .setMessage("Rimuovere dalla lista i download completati? (i file restano su disco)")
                .setPositiveButton("Pulisci", (d, w) -> bg(() -> api.post("downloads/clear-completed", new JSONObject()),
                        r -> refreshDownloads(), this::toastErr))
                .setNegativeButton("Annulla", null).show()), lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        box.addView(bar);

        downloadsEmpty = text("Nessun download", 15, C_DIM);
        downloadsEmpty.setGravity(Gravity.CENTER);
        downloadsEmpty.setPadding(0, dp(32), 0, 0);
        downloadsEmpty.setVisibility(View.GONE);
        box.addView(downloadsEmpty);

        ListView lv = new ListView(this);
        downloadsAdapter = new ListAdapter(downloads, this::bindDownload);
        lv.setAdapter(downloadsAdapter);
        lv.setOnItemClickListener((p, v, pos, id) -> downloadActions(downloads.get(pos)));
        box.addView(lv, lp(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        return box;
    }

    private void refreshDownloads() {
        if (dlBusy || !mainShown) return;
        dlBusy = true;
        bg(() -> api.listAll("downloads", ""), a -> {
            dlBusy = false;
            DownloadWatcher.check(this, a);
            List<JSONObject> list = new ArrayList<>();
            for (int i = 0; i < a.length(); i++) list.add(a.optJSONObject(i));
            Collections.sort(list, (x, y) -> {
                int c = Integer.compare(statusRank(dlState(x)), statusRank(dlState(y)));
                return c != 0 ? c : x.optString("fileName").compareToIgnoreCase(y.optString("fileName"));
            });
            downloads.clear();
            downloads.addAll(list);
            downloadsAdapter.notifyDataSetChanged();
            downloadsEmpty.setVisibility(list.isEmpty() ? View.VISIBLE : View.GONE);
        }, e -> { dlBusy = false; statusBar.setText("Errore: " + e.getMessage()); statusBar.setTextColor(C_BAD); });
    }

    /** Status of a download, with "stopped" and "downloading"/"waiting" told apart. */
    private static String dlState(JSONObject d) {
        String s = d.optString("status");
        if (d.optBoolean("isStopped") && !"complete".equals(s)) return "stopped";
        if (d.optBoolean("isPaused") && !"complete".equals(s)) return "paused";
        if ("ready".equals(s) || "empty".equals(s))
            return d.optLong("datarate") > 0 || d.optInt("transferringSrcCount") > 0 ? "downloading" : "waiting";
        return s;
    }

    private static int statusRank(String s) {
        switch (s) {
            case "downloading": return 0;
            case "waiting": case "hashing": case "waitingforhash": case "completing": return 1;
            case "paused": return 2;
            case "stopped": return 3;
            case "complete": return 5;
            default: return 4;
        }
    }

    private static String statusLabel(String s) {
        switch (s) {
            case "downloading": return "In download";
            case "waiting": return "In attesa";
            case "paused": return "In pausa";
            case "stopped": return "Fermato";
            case "complete": return "Completato";
            case "hashing": return "Verifica hash";
            case "waitingforhash": return "In attesa di verifica";
            case "completing": return "Completamento";
            case "error": return "Errore";
            case "insufficient": return "Disco pieno";
            default: return s;
        }
    }

    private static int statusColor(String s) {
        switch (s) {
            case "downloading": return C_OK;
            case "complete": return C_ACCENT;
            case "error": case "insufficient": return C_BAD;
            case "waiting": case "hashing": case "waitingforhash": case "completing": return C_WARN;
            default: return C_DIM;
        }
    }

    private static final String[] PRIO_VALUES = {"auto", "low", "normal", "high"};
    private static final String[] PRIO_LABELS = {"Auto", "Bassa", "Normale", "Alta"};

    private static String prioLabel(JSONObject d) {
        String p = d.optString("downPriority");
        String l = p;
        switch (p) {
            case "veryLow": l = "Molto bassa"; break;
            case "low": l = "Bassa"; break;
            case "normal": l = "Normale"; break;
            case "high": l = "Alta"; break;
            case "veryHigh": l = "Molto alta"; break;
            case "auto": l = "Auto"; break;
        }
        return d.optBoolean("isAutoDownPriority") && !"auto".equals(p) ? "Auto (" + l + ")" : l;
    }

    /** Short Italian verdict of eMule-Qt's fake check; "" when it has nothing to say. */
    private static String confidenceLabel(String c) {
        switch (c) {
            case "spam": return "Spam";
            case "likely_fake": return "Probabile falso";
            case "suspect": return "Sospetto";
            case "caution": return "Attenzione";
            case "looks_good": return "Sembra buono";
            case "genuine": return "Autentico";
            default: return "";
        }
    }

    private static int confidenceColor(String c) {
        switch (c) {
            case "spam": case "likely_fake": return C_BAD;
            case "suspect": case "caution": return C_WARN;
            case "looks_good": case "genuine": return C_OK;
            default: return C_DIM;
        }
    }

    private View bindDownload(JSONObject d, View convert) {
        Row row = convert instanceof Row ? (Row) convert : new Row(this, true);
        String st = dlState(d);
        double pct = d.optDouble("percentCompleted", 0);
        if (Double.isNaN(pct)) pct = 0;
        row.title.setText(d.optString("fileName"));
        row.bar.setProgress((int) Math.round(pct * 10));
        StringBuilder sb = new StringBuilder();
        long size = d.optLong("fileSize"), done = d.optLong("completedSize");
        sb.append(String.format(Locale.ITALY, "%.1f%%", pct)).append(" · ")
          .append(fmtBytes(done)).append(" / ").append(fmtBytes(size));
        long speed = d.optLong("datarate");
        if (speed > 0) sb.append(" · ").append(fmtBytes(speed)).append("/s");
        if (!"complete".equals(st))
            sb.append(" · ").append(d.optInt("transferringSrcCount")).append("/").append(d.optInt("sourceCount")).append(" fonti");
        if (speed > 0 && size > done) sb.append(" · ").append(fmtDuration((size - done) / speed));
        row.info.setText(sb);
        String conf = confidenceLabel(d.optString("confidence"));
        boolean bad = d.optInt("fakeScore") >= 50;
        row.state.setText(statusLabel(st) + "  ·  priorità " + prioLabel(d) + (bad && !conf.isEmpty() ? "  ·  " + conf : ""));
        row.state.setTextColor(bad ? confidenceColor(d.optString("confidence")) : statusColor(st));
        return row;
    }

    private void downloadActions(JSONObject d) {
        String hash = d.optString("hash"), st = dlState(d);
        boolean completed = "complete".equals(st);
        List<String> labels = new ArrayList<>();
        List<Runnable> acts = new ArrayList<>();
        if (!completed) {
            if ("paused".equals(st) || "stopped".equals(st)) {
                labels.add("▶  Riprendi");
                acts.add(() -> downloadCall(hash, "resume"));
            } else {
                labels.add("⏸  Pausa");
                acts.add(() -> downloadCall(hash, "pause"));
                labels.add("⏹  Ferma (lascia le fonti)");
                acts.add(() -> downloadCall(hash, "stop"));
            }
            labels.add("⇅  Priorità…");
            acts.add(() -> new AlertDialog.Builder(this).setTitle("Priorità")
                    .setItems(PRIO_LABELS, (dd, w) -> bg(() -> api.patch("downloads/" + hash,
                                    new JSONObject().put("priority", PRIO_VALUES[w])),
                            r -> refreshDownloads(), this::toastErr)).show());
            labels.add("✕  Annulla download");
            acts.add(() -> cancelDownload(d));
        } else {
            labels.add("✓  Rimuovi dalla lista");
            acts.add(() -> bg(() -> api.post("downloads/clear-completed",
                            new JSONObject().put("hashes", new JSONArray().put(hash))),
                    r -> refreshDownloads(), this::toastErr));
        }
        labels.add("ⓘ  Copia link ed2k");
        acts.add(() -> {
            String link = "ed2k://|file|" + d.optString("fileName").replace("|", "_") + "|" + d.optLong("fileSize") + "|" + hash + "|/";
            android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            cm.setPrimaryClip(android.content.ClipData.newPlainText("ed2k", link));
            toast("Link copiato");
        });
        new AlertDialog.Builder(this)
                .setTitle(d.optString("fileName"))
                .setItems(labels.toArray(new String[0]), (dd, w) -> acts.get(w).run())
                .show();
    }

    private void downloadCall(String hash, String action) {
        bg(() -> api.post("downloads/" + hash + "/" + action, null), r -> refreshDownloads(), this::toastErr);
    }

    private void cancelDownload(JSONObject d) {
        new AlertDialog.Builder(this)
                .setMessage("Annullare il download?\nLa parte già scaricata viene cancellata.\n\n" + d.optString("fileName"))
                .setPositiveButton("Annulla download", (dd, w) ->
                        bg(() -> api.post("downloads/" + d.optString("hash") + "/cancel", new JSONObject().put("confirm", true)),
                                r -> { toast("Download annullato"); refreshDownloads(); }, this::toastErr))
                .setNegativeButton("No", null).show();
    }

    private static final Pattern LINK_RE = Pattern.compile(
            "(ed2k://\\|(?:file|server|serverlist)\\|.+?\\|/(?:\\|sources,[^|\\s]*\\|/)?|magnet:\\?.+?(?=\\s*(?:ed2k://|magnet:|$)))",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    private static List<String> extractLinks(String s) {
        List<String> out = new ArrayList<>();
        if (s == null) return out;
        Matcher m = LINK_RE.matcher(s);
        while (m.find()) out.add(m.group(1).trim());
        return out;
    }

    private void addLinkDialog() {
        EditText e = new EditText(this);
        e.setHint("ed2k://|file|…  oppure  magnet:?…");
        e.setMinLines(3);
        e.setGravity(Gravity.TOP);
        android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm.hasPrimaryClip() && cm.getPrimaryClip().getItemCount() > 0) {
            CharSequence c = cm.getPrimaryClip().getItemAt(0).getText();
            if (c != null && !extractLinks(c.toString()).isEmpty()) e.setText(c);
        }
        FrameLayout f = new FrameLayout(this);
        f.setPadding(dp(20), dp(8), dp(20), 0);
        f.addView(e);
        new AlertDialog.Builder(this).setTitle("Aggiungi link").setView(f)
                .setPositiveButton("Aggiungi", (d, w) -> {
                    String v = e.getText().toString().trim();
                    if (v.isEmpty()) return;
                    List<String> links = extractLinks(v);
                    if (links.isEmpty()) links.add(v);
                    addLinks(links);
                })
                .setNegativeButton("Annulla", null).show();
    }

    /**
     * Sends each link where eMule-Qt wants it: ed2k file links to the download queue,
     * magnet links to the torrents, ed2k server links to the server list.
     */
    private void addLinks(List<String> links) {
        bg(() -> {
            int ok = 0;
            List<String> errors = new ArrayList<>();
            List<String> files = new ArrayList<>();
            for (String l : links) {
                String low = l.toLowerCase(Locale.ROOT);
                try {
                    if (low.startsWith("magnet:")) {
                        api.post("torrents", new JSONObject().put("magnet", l));
                        ok++;
                    } else if (low.startsWith("ed2k://|server|")) {
                        String[] p = l.split("\\|");
                        api.post("servers", new JSONObject().put("address", p[2]).put("port", Integer.parseInt(p[3])));
                        ok++;
                    } else if (low.startsWith("ed2k://|serverlist|")) {
                        api.post("servers/import", new JSONObject().put("url", l.split("\\|")[2]));
                        ok++;
                    } else {
                        files.add(l);
                    }
                } catch (Exception e) {
                    errors.add(e.getMessage());
                }
            }
            for (int i = 0; i < files.size(); i += 100) {
                List<String> chunk = files.subList(i, Math.min(files.size(), i + 100));
                try {
                    api.post("downloads", new JSONObject().put("links", new JSONArray(chunk)));
                    ok += chunk.size();
                } catch (Exception e) {
                    errors.add(e.getMessage());
                }
            }
            if (ok == 0 && !errors.isEmpty()) throw new Exception(errors.get(0));
            return errors.isEmpty() ? (ok == 1 ? "Link aggiunto" : ok + " link aggiunti")
                    : ok + " aggiunti, " + errors.size() + " rifiutati: " + errors.get(0);
        }, msg -> { toast(msg); refreshDownloads(); }, this::toastErr);
    }

    private void collectLinks(Intent in) {
        if (in == null) return;
        String data = null;
        if (Intent.ACTION_VIEW.equals(in.getAction()) && in.getData() != null) data = in.getDataString();
        else if (Intent.ACTION_SEND.equals(in.getAction())) data = in.getStringExtra(Intent.EXTRA_TEXT);
        if (data == null) return;
        // Browsers may percent-encode the pipes of an ed2k link.
        if (data.toLowerCase(Locale.ROOT).startsWith("ed2k:") && data.contains("%7C")) data = Uri.decode(data);
        List<String> l = extractLinks(data);
        if (l.isEmpty() && Intent.ACTION_VIEW.equals(in.getAction())) l.add(data);
        pendingLinks.addAll(l);
        in.setAction(null); // don't re-add on recreation
    }

    private void flushPendingLinks() {
        if (pendingLinks.isEmpty()) return;
        List<String> l = new ArrayList<>(pendingLinks);
        pendingLinks.clear();
        addLinks(l);
        selectTab(0);
    }

    // ------------------------------------------------------------------ search tab

    private View buildSearch() {
        LinearLayout box = vbox(6);

        LinearLayout row = new LinearLayout(this);
        EditText q = input("Cerca file…", InputType.TYPE_CLASS_TEXT);
        q.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        row.addView(q, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        Spinner type = new Spinner(this);
        ArrayAdapter<String> ta = new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item,
                new String[]{"Automatica", "Server", "Globale", "Kad"});
        type.setAdapter(ta);
        row.addView(type);
        box.addView(row);

        LinearLayout row2 = new LinearLayout(this);
        Spinner ftype = new Spinner(this);
        final String[] fvals = {"", "Audio", "Video", "Image", "Doc", "Pro", "Arc", "Iso"};
        ftype.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item,
                new String[]{"Qualsiasi tipo", "Audio", "Video", "Immagini", "Documenti", "Programmi", "Archivi", "Immagini disco"}));
        row2.addView(ftype, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        Button go = button("Cerca", null);
        Button stop = button("Stop", v -> {
            if (searchId == 0) return;
            long id = searchId;
            searchId = 0; // keep the rows already shown
            bg(() -> api.delete("search/" + id, null), r -> searchInfo.setText("Ricerca fermata · " + results.size() + " risultati"), this::toastErr);
        });
        row2.addView(go);
        row2.addView(stop);
        box.addView(row2);

        searchInfo = text("", 13, C_DIM);
        searchInfo.setPadding(dp(6), dp(2), dp(6), dp(2));
        box.addView(searchInfo);

        ListView lv = new ListView(this);
        resultsAdapter = new ListAdapter(results, this::bindResult);
        lv.setAdapter(resultsAdapter);
        lv.setOnItemClickListener((p, v, pos, id) -> resultActions(results.get(pos)));
        box.addView(lv, lp(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        final String[] tvals = {"automatic", "ed2kServer", "ed2kGlobal", "kad"};
        View.OnClickListener start = v -> {
            String query = q.getText().toString().trim();
            if (query.isEmpty()) return;
            hideKeyboard(q);
            long old = searchId;
            searchId = 0;
            results.clear();
            resultsAdapter.notifyDataSetChanged();
            searchInfo.setText("Avvio ricerca…");
            JSONObject body = new JSONObject();
            try {
                body.put("expression", query).put("type", tvals[type.getSelectedItemPosition()]);
                String ft = fvals[ftype.getSelectedItemPosition()];
                if (!ft.isEmpty()) body.put("fileType", ft);
            } catch (Exception ignored) { }
            bg(() -> {
                if (old != 0) try { api.delete("search/" + old, null); } catch (Exception ignored) { }
                return api.post("search", body);
            }, r -> {
                searchId = r.optLong("searchID");
                searchStarted = System.currentTimeMillis();
                searchInfo.setText("queued".equals(r.optString("state"))
                        ? "In coda: parte appena una rete è connessa…" : "Ricerca in corso…");
                refreshResults();
            }, e -> { searchInfo.setText(""); toastErr(e); });
        };
        go.setOnClickListener(start);
        q.setOnEditorActionListener((v, id, ev) -> {
            if (id == EditorInfo.IME_ACTION_SEARCH || (ev != null && ev.getKeyCode() == KeyEvent.KEYCODE_ENTER)) {
                start.onClick(go);
                return true;
            }
            return false;
        });
        return box;
    }

    private void hideKeyboard(View v) {
        android.view.inputmethod.InputMethodManager im =
                (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        im.hideSoftInputFromWindow(v.getWindowToken(), 0);
    }

    /** Last state seen for the current search; a finished one is not polled again. */
    private String searchState = "";

    private void refreshResults() {
        if (srBusy || searchId == 0) return;
        srBusy = true;
        final long id = searchId;
        bg(() -> api.get("search/" + id + "/results?limit=1000"), r -> {
            srBusy = false;
            if (id != searchId) return;
            JSONArray a = r.optJSONArray("items");
            List<JSONObject> list = new ArrayList<>();
            if (a != null) for (int i = 0; i < a.length(); i++) list.add(a.optJSONObject(i));
            results.clear();
            results.addAll(list); // already sorted by sources, best first
            resultsAdapter.notifyDataSetChanged();
            long secs = (System.currentTimeMillis() - searchStarted) / 1000;
            searchState = r.optString("state");
            String state;
            switch (searchState) {
                case "queued": state = "in coda"; break;
                case "running": state = "in corso · " + secs + " s"; break;
                case "finished": state = "terminata"; break;
                case "failed": state = "non riuscita"; break;
                default: state = secs + " s";
            }
            int total = r.optInt("total", list.size());
            String count = list.size() + " risultati" + (total > list.size() ? " (" + total + " totali)" : "");
            searchInfo.setText(count + " · " + state + (list.isEmpty() ? "" : " — tocca un risultato per scaricarlo"));
            if ("finished".equals(searchState) || "failed".equals(searchState)) {
                // Nothing more will come: stop polling but keep the id for "Scarica".
                finishedSearch = id;
            }
        }, e -> { srBusy = false; searchInfo.setText("Errore: " + e.getMessage()); });
    }

    /** Id of a search whose results are final: still valid for downloads, no longer polled. */
    private long finishedSearch = 0;

    private static String fileTypeLabel(String t) {
        switch (t) {
            case "torrent": return "Torrent";
            case "nzb": return "Usenet";
            case "web": return "Web";
            case "container": return "Contenitore";
            case "ed3k": return "ed3k";
            default: return t;
        }
    }

    private View bindResult(JSONObject r, View convert) {
        Row row = convert instanceof Row ? (Row) convert : new Row(this, false);
        row.title.setText(r.optString("fileName"));
        StringBuilder sb = new StringBuilder(fmtBytes(r.optLong("fileSize")));
        sb.append(" · ").append(r.optInt("sourceCount")).append(" fonti");
        int complete = r.optInt("completeSourceCount");
        if (complete > 0) sb.append(" (").append(complete).append(" complete)");
        String mk = r.optString("metaKind");
        if (!mk.isEmpty()) sb.append(" · ").append(fileTypeLabel(mk));
        if (r.optBoolean("isKadResult")) sb.append(" · Kad");
        row.info.setText(sb);
        String c = r.optString("confidence");
        String label = confidenceLabel(c);
        if (r.optBoolean("seenBefore")) label = label.isEmpty() ? "Già visto" : label + " · già visto";
        row.state.setVisibility(label.isEmpty() ? View.GONE : View.VISIBLE);
        row.state.setText(label);
        row.state.setTextColor(confidenceColor(c));
        return row;
    }

    private void resultActions(JSONObject r) {
        String hash = r.optString("hash");
        long id = searchId != 0 ? searchId : finishedSearch;
        StringBuilder msg = new StringBuilder(fmtBytes(r.optLong("fileSize")) + " · " + r.optInt("sourceCount") + " fonti");
        String conf = confidenceLabel(r.optString("confidence"));
        if (!conf.isEmpty()) msg.append("\nGiudizio: ").append(conf);
        JSONArray why = r.optJSONArray("fakeReasons");
        if (why != null && why.length() > 0) {
            List<String> w = new ArrayList<>();
            for (int i = 0; i < why.length(); i++) w.add(why.optString(i).replace('_', ' '));
            msg.append(" (").append(TextUtils.join(", ", w)).append(")");
        }
        new AlertDialog.Builder(this)
                .setTitle(r.optString("fileName"))
                .setMessage(msg)
                .setPositiveButton("Scarica", (d, w) -> {
                    if (id == 0) { toast("Ricerca non più disponibile: ripetila"); return; }
                    bg(() -> api.post("search/" + id + "/download", new JSONObject().put("hash", hash)),
                            x -> { toast("Aggiunto ai download"); refreshDownloads(); }, this::toastErr);
                })
                .setNegativeButton("Annulla", null).show();
    }

    // ------------------------------------------------------------------ servers tab

    private View buildServers() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        LinearLayout bar = new LinearLayout(this);
        bar.setPadding(dp(6), dp(4), dp(6), 0);
        bar.addView(button("+ Aggiungi server", v -> addServerDialog()), lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        bar.addView(button("Connetti al migliore", v -> {
            boolean up = ed2kUp();
            Runnable go = () -> bg(() -> api.post("connection/connect", null),
                    r -> toast("Connessione…"), this::toastErr);
            if (!up) { go.run(); return; }
            bg(() -> api.post("connection/disconnect", null),
                    r -> ui.postDelayed(go, 1000), this::toastErr);
        }), lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        box.addView(bar);

        serversInfo = text("", 13, C_DIM);
        serversInfo.setPadding(dp(12), dp(2), dp(12), dp(2));
        box.addView(serversInfo);

        ListView lv = new ListView(this);
        serversAdapter = new ListAdapter(servers, this::bindServer);
        lv.setAdapter(serversAdapter);
        lv.setOnItemClickListener((p, v, pos, id) -> serverActions(servers.get(pos)));
        box.addView(lv, lp(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        return box;
    }

    private JSONObject connection() { return lastStatus == null ? null : lastStatus.optJSONObject("connection"); }

    private boolean ed2kUp() {
        JSONObject c = connection();
        return c != null && (c.optBoolean("isConnected") || c.optBoolean("isConnecting"));
    }

    private boolean isCurrentServer(JSONObject s) {
        JSONObject c = connection();
        if (c == null || !c.optBoolean("isConnected")) return false;
        JSONObject cur = c.optJSONObject("currentServer");
        if (cur == null) return false;
        String a = cur.optString("address");
        return cur.optInt("port") == s.optInt("port")
                && (a.equals(s.optString("address")) || a.equals(s.optString("addr")));
    }

    private void refreshServers() {
        if (svBusy || !mainShown) return;
        svBusy = true;
        bg(() -> api.listAll("servers", ""), a -> {
            svBusy = false;
            List<JSONObject> list = new ArrayList<>();
            for (int i = 0; i < a.length(); i++) list.add(a.optJSONObject(i));
            Collections.sort(list, (x, y) -> {
                int c = Boolean.compare(isCurrentServer(y), isCurrentServer(x));
                return c != 0 ? c : Long.compare(y.optLong("users"), x.optLong("users"));
            });
            servers.clear();
            servers.addAll(list);
            serversAdapter.notifyDataSetChanged();
            serversInfo.setText(list.size() + " server — tocca un server per connetterti o rimuoverlo");
        }, e -> { svBusy = false; serversInfo.setText("Errore: " + e.getMessage()); });
    }

    private static String serverAddr(JSONObject s) {
        String a = s.optString("address");
        return (a.contains(":") ? "[" + a + "]" : a) + ":" + s.optInt("port");
    }

    private View bindServer(JSONObject s, View convert) {
        Row row = convert instanceof Row ? (Row) convert : new Row(this, false);
        boolean cur = isCurrentServer(s);
        String name = s.optString("name");
        row.title.setText((cur ? "● " : "") + (name.isEmpty() ? serverAddr(s) : name));
        row.title.setTextColor(cur ? C_OK : Color.WHITE);
        StringBuilder sb = new StringBuilder(serverAddr(s));
        String ver = s.optString("version");
        if (!ver.isEmpty()) sb.append(" · ").append(ver);
        sb.append("\n").append(fmtInt(s.optLong("users"))).append(" utenti · ")
          .append(fmtInt(s.optLong("files"))).append(" file");
        int ping = s.optInt("ping");
        if (ping > 0) sb.append(" · ").append(ping).append(" ms");
        row.info.setText(sb);
        StringBuilder st = new StringBuilder();
        if (cur) st.append("Connesso");
        if (s.optBoolean("isStatic")) st.append(st.length() > 0 ? " · " : "").append("statico");
        if (s.optBoolean("disabled")) st.append(st.length() > 0 ? " · " : "").append("disattivato");
        int failed = s.optInt("failedCount");
        if (failed > 0) st.append(st.length() > 0 ? " · " : "").append(failed).append(" tentativi falliti");
        String desc = s.optString("description");
        if (!desc.isEmpty()) st.append(st.length() > 0 ? " · " : "").append(desc);
        row.state.setVisibility(st.length() > 0 ? View.VISIBLE : View.GONE);
        row.state.setText(st);
        row.state.setTextColor(cur ? C_OK : failed > 0 || s.optBoolean("disabled") ? C_WARN : C_DIM);
        return row;
    }

    private void serverActions(JSONObject s) {
        String path = "servers/" + Api.seg(s.optString("address")) + "/" + s.optInt("port");
        String title = s.optString("name").isEmpty() ? serverAddr(s) : s.optString("name");
        String[] items = {"⇄  Connetti a questo server", "✕  Rimuovi server"};
        new AlertDialog.Builder(this).setTitle(title).setItems(items, (d, w) -> {
            if (w == 0) {
                bg(() -> api.post(path + "/connect", null),
                        r -> toast("Connessione a " + title + "…"), this::toastErr);
            } else {
                new AlertDialog.Builder(this).setMessage("Rimuovere il server " + title + " (" + serverAddr(s) + ")?")
                        .setPositiveButton("Rimuovi", (dd, i) -> bg(() -> api.delete(path, null),
                                r -> { toast("Server rimosso"); refreshServers(); }, this::toastErr))
                        .setNegativeButton("Annulla", null).show();
            }
        }).show();
    }

    private void addServerDialog() {
        LinearLayout f = vbox(20);
        EditText addr = input("IP:porta  es. 176.123.5.89:4725", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        EditText name = input("Nome (facoltativo)", InputType.TYPE_CLASS_TEXT);
        f.addView(addr);
        f.addView(name);
        f.addView(text("Puoi anche incollare un link ed2k://|server|…|/ o ed2k://|serverlist|…|/ in \"+ Aggiungi link\" nella scheda Download.", 12, C_DIM));
        new AlertDialog.Builder(this).setTitle("Aggiungi server eD2k").setView(f)
                .setPositiveButton("Aggiungi", (d, w) -> {
                    String a = addr.getText().toString().trim(), n = name.getText().toString().trim();
                    int colon = a.lastIndexOf(':');
                    int port;
                    try { port = Integer.parseInt(a.substring(colon + 1)); } catch (Exception e) { port = 0; }
                    if (colon <= 0 || port <= 0) { toast("Inserisci IP:porta"); return; }
                    String host = a.substring(0, colon).replace("[", "").replace("]", "");
                    JSONObject body = new JSONObject();
                    try { body.put("address", host).put("port", port); if (!n.isEmpty()) body.put("name", n); } catch (Exception ignored) { }
                    bg(() -> api.post("servers", body), r -> { toast("Server aggiunto"); refreshServers(); }, this::toastErr);
                })
                .setNegativeButton("Annulla", null).show();
    }

    static String fmtInt(long v) { return String.format(Locale.ITALY, "%,d", v); }

    // ------------------------------------------------------------------ status tab

    private View buildStatus() {
        ScrollView sv = new ScrollView(this);
        LinearLayout box = vbox(12);
        sv.addView(box);

        statusDetail = text("…", 14, Color.WHITE);
        statusDetail.setLineSpacing(0, 1.12f);
        box.addView(statusDetail);

        ed2kBtn = button("eD2k", v -> toggleNetwork("ed2k"));
        kadBtn = button("Kad", v -> toggleNetwork("kad"));
        LinearLayout netRow = new LinearLayout(this);
        netRow.setPadding(0, dp(6), 0, 0);
        netRow.addView(ed2kBtn, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        netRow.addView(kadBtn, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        box.addView(netRow);
        android.widget.Switch live = new android.widget.Switch(this);
        live.setText("Avvisi in tempo reale anche ad app chiusa");
        live.setTextColor(Color.WHITE);
        live.setTextSize(14);
        live.setPadding(0, dp(10), 0, dp(2));
        live.setChecked(LiveService.enabled(this));
        live.setOnCheckedChangeListener((b, on) -> {
            prefs.edit().putBoolean("live", on).apply();
            if (on) { LiveService.startIfWanted(this); askBatteryExemption(true); } else LiveService.stop(this);
        });
        box.addView(live, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0));
        box.addView(text("Connessione sempre aperta (pochi KB: arrivano solo gli avvisi) con notifica fissa. Spento: controllo ogni 15 minuti.", 12, C_DIM));
        {
            batteryBtn = button("Escludi dal risparmio batteria (consigliato)", v -> {
                try {
                    startActivity(new Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:" + getPackageName())));
                } catch (Exception e) {
                    startActivity(new Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                }
            });
            box.addView(batteryBtn, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0));
            updateBatteryButton();
        }
        LinearLayout bottomRow = new LinearLayout(this);
        bottomRow.setPadding(0, dp(4), 0, 0);
        box.addView(bottomRow);
        bottomRow.addView(button("Notifica di prova", v -> {
            if (android.os.Build.VERSION.SDK_INT >= 33
                    && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                if (shouldShowRequestPermissionRationale(android.Manifest.permission.POST_NOTIFICATIONS)
                        || !prefs.getBoolean("asked_notif", false)) {
                    prefs.edit().putBoolean("asked_notif", true).apply();
                    requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 1);
                } else {
                    toast("Notifiche disattivate: attivale nelle impostazioni dell'app");
                    startActivity(new Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, getPackageName()));
                }
                return;
            }
            DownloadWatcher.post(this, 1, "Download completato", "Esempio.di.file.mkv (1,4 GB) — le notifiche funzionano");
        }), lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        bottomRow.addView(button("Cambia server / esci", v -> new AlertDialog.Builder(this)
                .setMessage("Disconnettere l'app da " + api.getBase() + "?\nLa chiave API salvata viene cancellata.")
                .setPositiveButton("Esci", (d, w) -> {
                    prefs.edit().remove("apikey").apply();
                    DownloadWatcher.cancel(this);
                    LiveService.stop(this);
                    showLogin(null);
                })
                .setNegativeButton("Annulla", null).show()),
                lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        return sv;
    }

    private void toggleNetwork(String net) {
        boolean up;
        String path;
        if ("kad".equals(net)) {
            JSONObject k = lastStatus == null ? null : lastStatus.optJSONObject("kad");
            up = k != null && k.optBoolean("running");
            path = up ? "kad/stop" : "kad/start";
        } else {
            up = ed2kUp();
            path = up ? "connection/disconnect" : "connection/connect";
        }
        bg(() -> api.post(path, null),
                r -> { toast(up ? "Disconnessione…" : "Connessione…"); refreshStatus(); }, this::toastErr);
    }

    /** One status = /snapshot (rates, counters) + /connection (server) + /kad (network size). */
    private void refreshStatus() {
        if (stBusy || !mainShown) return;
        stBusy = true;
        bg(() -> {
            JSONObject s = api.get("snapshot");
            s.put("connection", api.get("connection"));
            s.put("kadInfo", api.get("kad"));
            return s;
        }, s -> {
            stBusy = false;
            lastStatus = s;
            renderStatus();
        }, e -> {
            stBusy = false;
            statusBar.setText("Non connesso: " + e.getMessage());
            statusBar.setTextColor(C_BAD);
        });
    }

    private void renderStatus() {
        JSONObject s = lastStatus;
        if (s == null || statusBar == null) return;
        JSONObject c = s.optJSONObject("connection"), k = s.optJSONObject("kad"), ki = s.optJSONObject("kadInfo");
        JSONObject rates = s.optJSONObject("rates");
        long dl = rates == null ? 0 : Math.round(rates.optDouble("downKiBps", 0) * 1024);
        long ul = rates == null ? 0 : Math.round(rates.optDouble("upKiBps", 0) * 1024);

        boolean eOk = c != null && c.optBoolean("isConnected");
        String eTxt = eOk ? (c.optBoolean("isLowID") ? "Low ID" : "High ID")
                : c != null && c.optBoolean("isConnecting") ? "Connessione…" : "Disconnesso";
        boolean kOk = k != null && k.optBoolean("connected");
        boolean kRun = k != null && k.optBoolean("running");
        String kTxt = kOk ? (k.optBoolean("firewalled") ? "FW" : "OK") + (ki != null ? " · " + ki.optInt("contactCount") + " nodi" : "")
                : kRun ? "Connessione…" : "Spento";
        statusBar.setText("eD2k: " + eTxt + "   Kad: " + kTxt + "    ↓ " + fmtBytes(dl) + "/s   ↑ " + fmtBytes(ul) + "/s");
        statusBar.setTextColor(eOk || kOk ? 0xFFDDE3EA : C_WARN);

        StringBuilder b = new StringBuilder();
        b.append("eMule-Qt ").append(s.optString("version")).append(" su ")
         .append(api.getBase().replaceFirst("^https?://", ""));
        long up = s.optLong("uptimeSeconds");
        if (up > 0) b.append("\nAttivo da ").append(fmtDuration(up));
        if (s.optBoolean("offline") || s.optBoolean("netBlocked")) {
            String why = s.optString("netBlockReason");
            b.append("\n⚠ Rete bloccata").append(why.isEmpty() ? "" : ": " + why);
        }
        b.append("\n\neD2k: ").append(eOk ? "Connesso" : eTxt);
        if (eOk) {
            JSONObject cur = c.optJSONObject("currentServer");
            String name = cur == null ? "" : cur.optString("name");
            if (cur != null && name.isEmpty()) name = cur.optString("address") + ":" + cur.optInt("port");
            b.append("\n  Server: ").append(name).append(c.optBoolean("isLowID") ? " (Low ID)" : " (High ID)");
        }
        b.append("\n\nKad: ").append(kOk ? "Connesso" : kTxt);
        if (kOk) b.append(k.optBoolean("firewalled") ? "\n  Stato: firewalled" : "\n  Stato: OK");
        if (ki != null && kRun) {
            b.append("\n  Nodi: ").append(fmtInt(ki.optLong("contactCount")));
            b.append("\n  Utenti: ").append(fmtInt(ki.optLong("users")))
             .append(" · File: ").append(fmtInt(ki.optLong("files")));
        }
        JSONObject d = s.optJSONObject("downloads"), u = s.optJSONObject("uploads");
        b.append("\n\nDownload: ").append(fmtBytes(dl)).append("/s · Upload: ").append(fmtBytes(ul)).append("/s");
        if (d != null) b.append("\n  In coda: ").append(d.optInt("total")).append(" · attivi: ").append(d.optInt("transferring"))
                .append(" · completati: ").append(d.optInt("completed"));
        if (u != null) b.append("\n  Upload attivi: ").append(u.optInt("active")).append(" · in attesa: ").append(u.optInt("waiting"));
        b.append("\n  File condivisi: ").append(s.optInt("sharedFiles"));
        statusDetail.setText(b);

        ed2kBtn.setText(ed2kUp() ? "Disconnetti eD2k" : "Connetti eD2k");
        kadBtn.setText(kRun ? "Ferma Kad" : "Avvia Kad");
    }

    // ------------------------------------------------------------------ list plumbing

    interface Binder { View bind(JSONObject item, View convert); }

    private static class ListAdapter extends BaseAdapter {
        private final List<JSONObject> items;
        private final Binder binder;
        ListAdapter(List<JSONObject> items, Binder binder) { this.items = items; this.binder = binder; }
        @Override public int getCount() { return items.size(); }
        @Override public Object getItem(int p) { return items.get(p); }
        @Override public long getItemId(int p) { return p; }
        @Override public View getView(int p, View convert, ViewGroup parent) { return binder.bind(items.get(p), convert); }
    }

    private static class Row extends LinearLayout {
        final TextView title, info, state;
        final ProgressBar bar;
        Row(Context c, boolean withBar) {
            super(c);
            setOrientation(VERTICAL);
            float d = c.getResources().getDisplayMetrics().density;
            setPadding((int) (12 * d), (int) (10 * d), (int) (12 * d), (int) (10 * d));
            title = new TextView(c);
            title.setTextColor(Color.WHITE);
            title.setTextSize(15);
            title.setMaxLines(2);
            title.setEllipsize(TextUtils.TruncateAt.END);
            addView(title);
            bar = new ProgressBar(c, null, android.R.attr.progressBarStyleHorizontal);
            bar.setMax(1000);
            if (withBar) addView(bar, new LayoutParams(LayoutParams.MATCH_PARENT, (int) (8 * d)));
            info = new TextView(c);
            info.setTextColor(C_DIM);
            info.setTextSize(13);
            addView(info);
            state = new TextView(c);
            state.setTextSize(12);
            addView(state);
        }
    }

    // ------------------------------------------------------------------ formatting

    static String fmtBytes(long b) {
        if (b < 1024) return b + " B";
        String[] u = {"KB", "MB", "GB", "TB"};
        double v = b;
        int i = -1;
        do { v /= 1024; i++; } while (v >= 1024 && i < u.length - 1);
        return String.format(Locale.ITALY, v >= 100 ? "%.0f %s" : "%.1f %s", v, u[i]);
    }

    static String fmtDuration(long s) {
        if (s < 60) return s + " s";
        if (s < 3600) return (s / 60) + " min";
        if (s < 86400) return (s / 3600) + " h " + (s % 3600 / 60) + " min";
        return (s / 86400) + " g " + (s % 86400 / 3600) + " h";
    }
}
