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

    private static final long LIMIT_ALL = 1000000000L;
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
    /** Body of the last eD2k search, to repeat it on another server if it came back empty. */
    private JSONObject searchBody = null;
    private boolean searchRetried = false;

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
            if (tab == 1 && searchId != 0) refreshResults();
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
        String url = prefs.getString("url", ""), pw = prefs.getString("password", "");
        if (!url.isEmpty() && !pw.isEmpty()) {
            api.configure(url, pw);
            showMain();
            bg(() -> { api.login(); return null; }, r -> flushPendingLinks(), this::toastErr);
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
            if ("invalid_credentials".equals(a.code)) m = "Password errata";
            else if ("rate_limited".equals(a.code)) m = "Troppi tentativi: riprova tra qualche minuto";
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

        TextView title = text("aMule Remote", 28, Color.WHITE);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        box.addView(title);
        box.addView(text("Comanda aMule tramite amuleapi (REST)", 14, C_DIM));

        View sp = new View(this);
        box.addView(sp, lp(1, dp(24), 0));

        box.addView(text("Indirizzo del PC (IP:porta o nome .ts.net)", 14, C_DIM));
        EditText url = input("es. 192.168.1.121:4713", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        url.setText(prefs.getString("url", ""));
        box.addView(url);

        box.addView(text("Password (admin o guest di amuleapi)", 14, C_DIM));
        EditText pw = input("password", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        pw.setImeOptions(EditorInfo.IME_ACTION_DONE);
        box.addView(pw);

        TextView err = text(message == null ? "" : message, 14, C_BAD);
        box.addView(err);

        Button go = button("Accedi", null);
        box.addView(go, lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0));
        View.OnClickListener doLogin = v -> {
            String u = url.getText().toString().trim(), p = pw.getText().toString();
            if (u.isEmpty() || p.isEmpty()) { err.setText("Inserisci indirizzo e password"); return; }
            go.setEnabled(false);
            err.setText("");
            bg(() -> api.loginAny(u, p), r -> {
                prefs.edit().putString("url", api.getBase()).putString("password", p).apply();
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
                "\nSul PC, in ~/.aMule/amuleapi.conf imposta:\n" +
                "  [Server]\n  BindAddress=0.0.0.0\n\n" +
                "poi riavvia aMule. La password si imposta con:\n" +
                "  amuleapi --set-admin-pass-stdin\n" +
                "oppure da aMule → Preferenze → Controllo remoto.\n\n" +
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
                .setPositiveButton("Pulisci", (d, w) -> bg(() -> api.post("downloads_clear_completed", null),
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
        bg(() -> api.get("downloads?status=all&limit=" + LIMIT_ALL), r -> {
            dlBusy = false;
            JSONArray a = r.optJSONArray("downloads");
            DownloadWatcher.check(this, a);
            List<JSONObject> list = new ArrayList<>();
            if (a != null) for (int i = 0; i < a.length(); i++) list.add(a.optJSONObject(i));
            Collections.sort(list, (x, y) -> {
                int c = Integer.compare(statusRank(x.optString("status")), statusRank(y.optString("status")));
                return c != 0 ? c : x.optString("name").compareToIgnoreCase(y.optString("name"));
            });
            downloads.clear();
            downloads.addAll(list);
            downloadsAdapter.notifyDataSetChanged();
            downloadsEmpty.setVisibility(list.isEmpty() ? View.VISIBLE : View.GONE);
        }, e -> { dlBusy = false; statusBar.setText("Errore: " + e.getMessage()); statusBar.setTextColor(C_BAD); });
    }

    private static int statusRank(String s) {
        switch (s) {
            case "downloading": return 0;
            case "waiting": case "hashing": case "allocating": return 1;
            case "paused": return 2;
            case "stopped": return 3;
            case "completed": return 5;
            default: return 4;
        }
    }

    private static String statusLabel(String s) {
        switch (s) {
            case "downloading": return "In download";
            case "waiting": return "In attesa";
            case "paused": return "In pausa";
            case "stopped": return "Fermato";
            case "completed": return "Completato";
            case "hashing": return "Verifica hash";
            case "allocating": return "Allocazione";
            case "completing": return "Completamento";
            case "erroneous": return "Errore";
            case "insufficient_disk": return "Disco pieno";
            default: return s;
        }
    }

    private static int statusColor(String s) {
        switch (s) {
            case "downloading": return C_OK;
            case "completed": return C_ACCENT;
            case "erroneous": case "insufficient_disk": return C_BAD;
            case "waiting": case "hashing": case "allocating": return C_WARN;
            default: return C_DIM;
        }
    }

    private static final String[] PRIO_VALUES = {"auto", "low", "normal", "high"};
    private static final String[] PRIO_LABELS = {"Auto", "Bassa", "Normale", "Alta"};

    private static String prioLabel(JSONObject d) {
        String p = d.optString("priority");
        String l = p;
        for (int i = 0; i < PRIO_VALUES.length; i++) if (PRIO_VALUES[i].equals(p)) l = PRIO_LABELS[i];
        return d.optBoolean("priority_auto") ? "Auto (" + l + ")" : l;
    }

    private View bindDownload(JSONObject d, View convert) {
        Row row = convert instanceof Row ? (Row) convert : new Row(this, true);
        String st = d.optString("status");
        JSONObject prog = d.optJSONObject("progress");
        double pct = prog != null ? prog.optDouble("percent", 0) : 0;
        if (Double.isNaN(pct)) pct = 0;
        JSONObject src = d.optJSONObject("sources");
        row.title.setText(d.optString("name"));
        row.bar.setProgress((int) Math.round(pct * 10));
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.ITALY, "%.1f%%", pct)).append(" · ")
          .append(fmtBytes(d.optLong("completed_bytes"))).append(" / ").append(fmtBytes(d.optLong("size_bytes")));
        long speed = d.optLong("speed_bytes_per_second");
        if (speed > 0) sb.append(" · ").append(fmtBytes(speed)).append("/s");
        if (src != null && !"completed".equals(st))
            sb.append(" · ").append(src.optInt("transferring")).append("/").append(src.optInt("total")).append(" fonti");
        long rem = d.optLong("remaining_seconds", -1);
        if (speed > 0 && rem > 0) sb.append(" · ").append(fmtDuration(rem));
        row.info.setText(sb);
        row.state.setText(statusLabel(st) + "  ·  priorità " + prioLabel(d));
        row.state.setTextColor(statusColor(st));
        return row;
    }

    private void downloadActions(JSONObject d) {
        String hash = d.optString("hash"), st = d.optString("status");
        boolean completed = "completed".equals(st);
        List<String> labels = new ArrayList<>();
        List<Runnable> acts = new ArrayList<>();
        if (!completed) {
            if ("paused".equals(st) || "stopped".equals(st)) {
                labels.add("▶  Riprendi");
                acts.add(() -> patchDownload(hash, "action", "resume"));
            } else {
                labels.add("⏸  Pausa");
                acts.add(() -> patchDownload(hash, "action", "pause"));
            }
            labels.add("⇅  Priorità…");
            acts.add(() -> new AlertDialog.Builder(this).setTitle("Priorità")
                    .setItems(PRIO_LABELS, (dd, w) -> patchDownload(hash, "priority", PRIO_VALUES[w])).show());
            labels.add("✕  Annulla download");
            acts.add(() -> deleteDownload(hash));
        } else {
            labels.add("✓  Rimuovi dalla lista");
            acts.add(() -> bg(() -> api.post("downloads_clear_completed", new JSONObject().put("hash", hash)),
                    r -> refreshDownloads(), this::toastErr));
            labels.add("🗑  Elimina file dal disco");
            acts.add(() -> deleteDownload(hash));
        }
        labels.add("ⓘ  Copia link ed2k");
        acts.add(() -> {
            String link = d.optString("ed2k_link");
            if (link.isEmpty()) link = "ed2k://|file|" + d.optString("name").replace("|", "_") + "|" + d.optLong("size_bytes") + "|" + hash + "|/";
            android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            cm.setPrimaryClip(android.content.ClipData.newPlainText("ed2k", link));
            toast("Link copiato");
        });
        new AlertDialog.Builder(this)
                .setTitle(d.optString("name"))
                .setItems(labels.toArray(new String[0]), (dd, w) -> acts.get(w).run())
                .show();
    }

    private void patchDownload(String hash, String key, String value) {
        bg(() -> api.patch("downloads/" + hash, new JSONObject().put(key, value)),
                r -> refreshDownloads(), this::toastErr);
    }

    private void deleteDownload(String hash) {
        // The API wants a snapshot of exactly what is being deleted.
        bg(() -> api.get("downloads/" + hash), f -> {
            JSONObject target = new JSONObject();
            try {
                target.put("ecid", f.opt("ecid")).put("name", f.optString("name"))
                      .put("directory", f.opt("directory")).put("status", f.optString("status"));
            } catch (Exception ignored) { }
            boolean done = "completed".equals(f.optString("status"));
            String q = done
                    ? "Eliminare DAL DISCO il file?\n\n" + f.optString("name") + "\n" + f.optString("directory")
                    : "Annullare il download?\n\n" + f.optString("name");
            new AlertDialog.Builder(this).setMessage(q)
                    .setPositiveButton(done ? "Elimina" : "Annulla download", (dd, w) ->
                            bg(() -> api.delete("downloads/" + hash, new JSONObject().put("confirmed_target", target)),
                                    r -> { toast("Fatto"); refreshDownloads(); }, this::toastErr))
                    .setNegativeButton("No", null).show();
        }, this::toastErr);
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

    private void addLinks(List<String> links) {
        bg(() -> api.post("downloads", new JSONObject().put("links", new JSONArray(links))), r -> {
            JSONArray res = r.optJSONArray("results");
            int failed = 0;
            String msg = "";
            if (res != null) for (int i = 0; i < res.length(); i++) {
                JSONObject it = res.optJSONObject(i);
                if (it != null && !it.optBoolean("ok", true)) {
                    failed++;
                    JSONObject er = it.optJSONObject("error");
                    if (er != null) msg = er.optString("message", er.optString("code"));
                }
            }
            if (failed > 0) toast(failed + " di " + links.size() + " link rifiutati: " + msg);
            else toast(links.size() == 1 ? "Link aggiunto" : links.size() + " link aggiunti");
            refreshDownloads();
        }, this::toastErr);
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
                new String[]{"Tutto", "Globale", "Locale", "Kad"});
        type.setAdapter(ta);
        row.addView(type);
        box.addView(row);

        LinearLayout row2 = new LinearLayout(this);
        Spinner ftype = new Spinner(this);
        final String[] fvals = {"", "audio", "video", "picture", "text", "program", "archive", "disc_image"};
        ftype.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item,
                new String[]{"Qualsiasi tipo", "Audio", "Video", "Immagini", "Testi", "Programmi", "Archivi", "Immagini disco"}));
        row2.addView(ftype, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        Button go = button("Cerca", null);
        Button stop = button("Stop", v -> {
            if (searchId == 0) return;
            long id = searchId;
            bg(() -> api.post("search/" + id + "/stop", null), r -> searchInfo.setText("Ricerca fermata · " + results.size() + " risultati"), this::toastErr);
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

        final String[] tvals = {"all", "global", "local", "kad"};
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
                body.put("query", query).put("type", tvals[type.getSelectedItemPosition()]);
                String ft = fvals[ftype.getSelectedItemPosition()];
                if (!ft.isEmpty()) body.put("file_type", ft);
            } catch (Exception ignored) { }
            searchBody = "kad".equals(tvals[type.getSelectedItemPosition()]) ? null : body;
            searchRetried = false;
            bg(() -> {
                if (old != 0) try { api.delete("search/" + old, null); } catch (Exception ignored) { }
                return api.post("search", body);
            }, r -> {
                searchId = r.optLong("search_id");
                searchStarted = System.currentTimeMillis();
                searchInfo.setText("Ricerca in corso…");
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

    private void refreshResults() {
        if (srBusy || searchId == 0) return;
        srBusy = true;
        final long id = searchId;
        bg(() -> api.get("search/" + id + "/results?limit=" + LIMIT_ALL), r -> {
            srBusy = false;
            if (id != searchId) return;
            JSONArray a = r.optJSONArray("results");
            if (a == null) a = r.optJSONArray("search_results");
            List<JSONObject> list = new ArrayList<>();
            if (a != null) for (int i = 0; i < a.length(); i++) list.add(a.optJSONObject(i));
            Collections.sort(list, (x, y) -> Integer.compare(srcTotal(y), srcTotal(x)));
            results.clear();
            results.addAll(list);
            resultsAdapter.notifyDataSetChanged();
            long secs = (System.currentTimeMillis() - searchStarted) / 1000;
            JSONObject pr = r.optJSONObject("progress");
            String state = pr == null ? "" : ("running".equals(pr.optString("state"))
                    ? "in corso " + pr.optInt("percent") + "%" : "terminata");
            if (list.isEmpty() && pr != null && !"running".equals(pr.optString("state"))
                    && searchBody != null && !searchRetried) {
                retryOnOtherServer();
                return;
            }
            int total = r.optInt("total", list.size());
            if (total > list.size()) state += " (" + total + " totali)";
            searchInfo.setText(list.size() + " risultati" + (state.isEmpty() ? " · " + secs + " s" : " · " + state)
                    + " — tocca un risultato per scaricarlo");
        }, e -> { srBusy = false; searchInfo.setText("Errore: " + e.getMessage()); });
    }

    /**
     * An eD2k search that ends with no results usually means the server has stopped answering
     * searches on a connection that has been up for hours, while aMule still reports it as
     * connected. Switch to another server (as one would do by hand) and repeat the search once.
     */
    private void retryOnOtherServer() {
        searchRetried = true;
        final long old = searchId;
        final JSONObject body = searchBody;
        searchId = 0;
        searchInfo.setText("Nessun risultato: cambio server e riprovo…");
        bg(() -> {
            try { api.delete("search/" + old, null); } catch (Exception ignored) { }
            JSONObject e = api.get("status").optJSONObject("ed2k");
            String curIp = e == null ? "" : ipv4(e.optString("server_ip"));
            int curPort = e == null ? 0 : e.optInt("server_port");
            JSONArray a = api.get("servers?limit=" + LIMIT_ALL).optJSONArray("servers");
            JSONObject best = null;
            if (a != null) for (int i = 0; i < a.length(); i++) {
                JSONObject s = a.optJSONObject(i);
                if (s == null) continue;
                if (ipv4(s.optString("address")).equals(curIp) && s.optInt("port") == curPort) continue;
                if (best == null
                        || (s.optInt("failed_count") == 0) && best.optInt("failed_count") > 0
                        || (s.optInt("failed_count") == 0) == (best.optInt("failed_count") == 0)
                           && s.optLong("user_count") > best.optLong("user_count"))
                    best = s;
            }
            if (best == null) throw new Exception("nessun altro server in elenco");
            api.post("servers/" + best.optLong("ecid") + "/connect", null);
            long until = System.currentTimeMillis() + 40000;
            while (true) {
                Thread.sleep(1500);
                JSONObject st = api.get("status").optJSONObject("ed2k");
                if (st != null && "connected".equals(st.optString("state"))
                        && !(ipv4(st.optString("server_ip")).equals(curIp) && st.optInt("server_port") == curPort))
                    break;
                if (System.currentTimeMillis() > until) throw new Exception("il nuovo server non risponde");
            }
            return api.post("search", body);
        }, r -> {
            if (searchBody != body) return; // a new search was started meanwhile
            searchId = r.optLong("search_id");
            searchStarted = System.currentTimeMillis();
            searchInfo.setText("Ricerca in corso sul nuovo server…");
            refreshResults();
        }, ex -> {
            if (searchBody != body) return;
            searchInfo.setText("0 risultati · cambio server non riuscito: " + ex.getMessage());
        });
    }

    private static String fileTypeLabel(String t) {
        switch (t) {
            case "audio": return "Audio";
            case "video": return "Video";
            case "picture": return "Immagine";
            case "text": return "Testo";
            case "program": return "Programma";
            case "archive": return "Archivio";
            case "disc_image": return "Immagine disco";
            default: return t;
        }
    }

    private static int srcTotal(JSONObject r) {
        JSONObject s = r.optJSONObject("sources");
        return s != null ? s.optInt("total") : r.optInt("sources");
    }

    private View bindResult(JSONObject r, View convert) {
        Row row = convert instanceof Row ? (Row) convert : new Row(this, false);
        row.title.setText(r.optString("name"));
        JSONObject s = r.optJSONObject("sources");
        StringBuilder sb = new StringBuilder(fmtBytes(r.optLong("size_bytes")));
        if (s != null) {
            sb.append(" · ").append(s.optInt("total")).append(" fonti");
            if (s.has("complete")) sb.append(" (").append(s.optInt("complete")).append(" complete)");
        } else sb.append(" · ").append(r.optInt("sources")).append(" fonti");
        String ft = r.optString("file_type");
        if (!ft.isEmpty()) sb.append(" · ").append(fileTypeLabel(ft));
        row.info.setText(sb);
        String st = r.optString("status");
        boolean have = r.optBoolean("already_downloaded") || "downloading".equals(st) || "queued".equals(st);
        row.state.setVisibility(have || !st.isEmpty() && !"new".equals(st) ? View.VISIBLE : View.GONE);
        row.state.setText(r.optBoolean("already_downloaded") ? "Già scaricato" : statusLabel(st));
        row.state.setTextColor(have ? C_OK : C_DIM);
        return row;
    }

    private void resultActions(JSONObject r) {
        String hash = r.optString("hash");
        new AlertDialog.Builder(this)
                .setTitle(r.optString("name"))
                .setMessage(fmtBytes(r.optLong("size_bytes")) + " · " + srcTotal(r) + " fonti")
                .setPositiveButton("Scarica", (d, w) -> bg(
                        () -> api.post("search/results/" + hash + "/download", new JSONObject().put("category_index", 0)),
                        x -> { toast("Aggiunto ai download"); refreshResults(); }, this::toastErr))
                .setNegativeButton("Annulla", null).show();
    }

    // ------------------------------------------------------------------ servers tab

    private static final String[] SRV_PRIO_VALUES = {"low", "normal", "high"};
    private static final String[] SRV_PRIO_LABELS = {"Bassa", "Normale", "Alta"};

    private static String srvPrioLabel(String p) {
        for (int i = 0; i < SRV_PRIO_VALUES.length; i++) if (SRV_PRIO_VALUES[i].equals(p)) return SRV_PRIO_LABELS[i];
        return p;
    }

    private View buildServers() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        LinearLayout bar = new LinearLayout(this);
        bar.setPadding(dp(6), dp(4), dp(6), 0);
        bar.addView(button("+ Aggiungi server", v -> addServerDialog()), lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        bar.addView(button("Connetti al migliore", v -> {
            JSONObject e = lastStatus == null ? null : lastStatus.optJSONObject("ed2k");
            boolean up = e != null && !"disconnected".equals(e.optString("state"));
            Runnable go = () -> bg(() -> api.post("networks/connect", new JSONObject().put("network", "ed2k")),
                    r -> toast("Connessione…"), this::toastErr);
            if (!up) { go.run(); return; }
            bg(() -> api.post("networks/disconnect", new JSONObject().put("network", "ed2k")),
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

    private static String ipv4(String v) {
        Matcher m = Pattern.compile("\\d+\\.\\d+\\.\\d+\\.\\d+").matcher(v == null ? "" : v);
        return m.find() ? m.group() : "";
    }

    private boolean isCurrentServer(JSONObject s) {
        JSONObject e = lastStatus == null ? null : lastStatus.optJSONObject("ed2k");
        if (e == null || !"connected".equals(e.optString("state"))) return false;
        String ip = ipv4(e.optString("server_ip"));
        return !ip.isEmpty() && ip.equals(ipv4(s.optString("address"))) && e.optInt("server_port") == s.optInt("port");
    }

    private void refreshServers() {
        if (svBusy || !mainShown) return;
        svBusy = true;
        bg(() -> api.get("servers?limit=" + LIMIT_ALL), r -> {
            svBusy = false;
            JSONArray a = r.optJSONArray("servers");
            List<JSONObject> list = new ArrayList<>();
            if (a != null) for (int i = 0; i < a.length(); i++) list.add(a.optJSONObject(i));
            Collections.sort(list, (x, y) -> {
                int c = Boolean.compare(isCurrentServer(y), isCurrentServer(x));
                return c != 0 ? c : Long.compare(y.optLong("user_count"), x.optLong("user_count"));
            });
            servers.clear();
            servers.addAll(list);
            serversAdapter.notifyDataSetChanged();
            serversInfo.setText(list.size() + " server — tocca un server per connetterti, cambiarlo o rimuoverlo");
        }, e -> { svBusy = false; serversInfo.setText("Errore: " + e.getMessage()); });
    }

    private String serverAddr(JSONObject s) {
        String a = s.optString("address");
        return a.contains(":") ? a : a + ":" + s.optInt("port");
    }

    private View bindServer(JSONObject s, View convert) {
        Row row = convert instanceof Row ? (Row) convert : new Row(this, false);
        boolean cur = isCurrentServer(s);
        String name = s.optString("name");
        row.title.setText((cur ? "● " : "") + (name.isEmpty() ? serverAddr(s) : name));
        row.title.setTextColor(cur ? C_OK : Color.WHITE);
        StringBuilder sb = new StringBuilder(serverAddr(s));
        String cc = s.optString("country_code");
        if (!cc.isEmpty()) sb.append(" (").append(cc.toUpperCase(Locale.ROOT)).append(")");
        sb.append("\n").append(fmtInt(s.optLong("user_count"))).append(" utenti · ")
          .append(fmtInt(s.optLong("file_count"))).append(" file");
        int ping = s.optInt("ping_ms");
        if (ping > 0) sb.append(" · ").append(ping).append(" ms");
        row.info.setText(sb);
        StringBuilder st = new StringBuilder();
        if (cur) st.append("Connesso · ");
        st.append("priorità ").append(srvPrioLabel(s.optString("priority")));
        if (s.optBoolean("permanent")) st.append(" · statico");
        int failed = s.optInt("failed_count");
        if (failed > 0) st.append(" · ").append(failed).append(" tentativi falliti");
        row.state.setVisibility(View.VISIBLE);
        row.state.setText(st);
        row.state.setTextColor(cur ? C_OK : failed > 0 ? C_WARN : C_DIM);
        return row;
    }

    private void serverActions(JSONObject s) {
        long ecid = s.optLong("ecid");
        boolean perm = s.optBoolean("permanent");
        String desc = s.optString("description");
        String title = s.optString("name").isEmpty() ? serverAddr(s) : s.optString("name");
        String[] items = {
                "⇄  Connetti a questo server",
                "⇅  Priorità… (ora " + srvPrioLabel(s.optString("priority")) + ")",
                perm ? "☆  Rendi non statico" : "★  Rendi statico (non viene mai rimosso)",
                "✕  Rimuovi server"};
        AlertDialog.Builder b = new AlertDialog.Builder(this).setTitle(title + (desc.isEmpty() ? "" : "\n" + desc));
        b.setItems(items, (d, w) -> {
            switch (w) {
                case 0:
                    bg(() -> api.post("servers/" + ecid + "/connect", null),
                            r -> toast("Connessione a " + title + "…"), this::toastErr);
                    break;
                case 1:
                    new AlertDialog.Builder(this).setTitle("Priorità server").setItems(SRV_PRIO_LABELS, (dd, i) ->
                            bg(() -> api.patch("servers/" + ecid, new JSONObject().put("priority", SRV_PRIO_VALUES[i])),
                                    r -> refreshServers(), this::toastErr)).show();
                    break;
                case 2:
                    bg(() -> api.patch("servers/" + ecid, new JSONObject().put("permanent", !perm)),
                            r -> refreshServers(), this::toastErr);
                    break;
                case 3:
                    new AlertDialog.Builder(this).setMessage("Rimuovere il server " + title + " (" + serverAddr(s) + ")?")
                            .setPositiveButton("Rimuovi", (dd, i) -> bg(() -> api.delete("servers/" + ecid, null),
                                    r -> { toast("Server rimosso"); refreshServers(); }, this::toastErr))
                            .setNegativeButton("Annulla", null).show();
                    break;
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
                    if (a.isEmpty()) { toast("Inserisci IP:porta"); return; }
                    JSONObject body = new JSONObject();
                    try { body.put("address", a); if (!n.isEmpty()) body.put("name", n); } catch (Exception ignored) { }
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
        box.addView(text("Connessione sempre aperta (10–15 MB/giorno mentre scarichi) con notifica fissa. Spento: controllo ogni 15 minuti.", 12, C_DIM));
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
                .setMessage("Disconnettere l'app da " + api.getBase() + "?")
                .setPositiveButton("Esci", (d, w) -> {
                    io.execute(() -> { try { api.post("auth/logout", null); } catch (Exception ignored) { } });
                    prefs.edit().remove("password").apply();
                    DownloadWatcher.cancel(this);
                    LiveService.stop(this);
                    showLogin(null);
                })
                .setNegativeButton("Annulla", null).show()),
                lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        return sv;
    }

    private void toggleNetwork(String net) {
        JSONObject n = lastStatus == null ? null : lastStatus.optJSONObject(net);
        String st = n == null ? "disconnected" : n.optString("state");
        boolean up = "connected".equals(st) || "connecting".equals(st);
        bg(() -> api.post("networks/" + (up ? "disconnect" : "connect"), new JSONObject().put("network", net)),
                r -> { toast(up ? "Disconnessione…" : "Connessione…"); refreshStatus(); }, this::toastErr);
    }

    private void refreshStatus() {
        if (stBusy || !mainShown) return;
        stBusy = true;
        bg(() -> api.get("status"), s -> {
            stBusy = false;
            lastStatus = s;
            renderStatus();
        }, e -> {
            stBusy = false;
            statusBar.setText("Non connesso: " + e.getMessage());
            statusBar.setTextColor(C_BAD);
        });
    }

    private static String netState(JSONObject n) {
        if (n == null) return "—";
        switch (n.optString("state")) {
            case "connected": return "Connesso";
            case "connecting": return "Connessione…";
            case "disabled": return "Disattivato";
            default: return "Disconnesso";
        }
    }

    private void renderStatus() {
        JSONObject s = lastStatus;
        if (s == null || statusBar == null) return;
        JSONObject e = s.optJSONObject("ed2k"), k = s.optJSONObject("kad"), sp = s.optJSONObject("speeds");
        long dl = sp == null ? 0 : sp.optLong("download_speed_bytes_per_second");
        long ul = sp == null ? 0 : sp.optLong("upload_speed_bytes_per_second");

        String eTxt = netState(e);
        boolean eOk = e != null && "connected".equals(e.optString("state"));
        if (eOk) eTxt = e.optBoolean("high_id") ? "High ID" : "Low ID";
        String kTxt = netState(k);
        boolean kOk = k != null && "connected".equals(k.optString("state"));
        if (kOk && k.optBoolean("firewalled_tcp")) kTxt = "Firewalled";
        JSONObject kNet = k == null ? null : k.optJSONObject("network");
        if (kOk && kNet != null && kNet.has("node_count")) kTxt = (k.optBoolean("firewalled_tcp") ? "FW" : "OK") + " · " + kNet.optInt("node_count") + " nodi";
        statusBar.setText("eD2k: " + eTxt + "   Kad: " + kTxt + "    ↓ " + fmtBytes(dl) + "/s   ↑ " + fmtBytes(ul) + "/s");
        statusBar.setTextColor(eOk || kOk ? 0xFFDDE3EA : C_WARN);

        StringBuilder b = new StringBuilder();
        b.append("Server app: ").append(api.getBase().replaceFirst("^https?://", "")).append(api.isAdmin() ? "" : " (guest)").append("\n\n");
        b.append("eD2k: ").append(netState(e));
        if (eOk) {
            String name = e.optString("server_name");
            if (name.isEmpty()) name = e.optString("server_ip") + ":" + e.optString("server_port");
            b.append("\n  Server: ").append(name).append(e.optBoolean("high_id") ? " (High ID)" : " (Low ID)");
            JSONObject eNet = e.optJSONObject("network");
            if (eNet != null) b.append("\n  Utenti: ").append(fmtInt(eNet.optLong("user_count")))
                    .append(" · File: ").append(fmtInt(eNet.optLong("file_count")));
        }
        b.append("\n\nKad: ").append(netState(k));
        if (kOk) b.append(k.optBoolean("firewalled_tcp") ? "\n  Stato: OK (firewalled)" : "\n  Stato: OK");
        if (kNet != null) {
            b.append("\n  Nodi: ").append(fmtInt(kNet.optLong("node_count")));
            b.append("\n  Utenti: ").append(fmtInt(kNet.optLong("user_count")))
             .append(" · File: ").append(fmtInt(kNet.optLong("file_count")));
        }
        b.append("\n\nDownload: ").append(fmtBytes(dl)).append("/s · Upload: ").append(fmtBytes(ul)).append("/s");
        statusDetail.setText(b);

        boolean eUp = e != null && ("connected".equals(e.optString("state")) || "connecting".equals(e.optString("state")));
        boolean kUp = k != null && ("connected".equals(k.optString("state")) || "connecting".equals(k.optString("state")));
        ed2kBtn.setText(eUp ? "Disconnetti eD2k" : "Connetti eD2k");
        kadBtn.setText(kUp ? "Disconnetti Kad" : "Connetti Kad");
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
