package it.vincenzo.amuleremote;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Notices downloads that switched to "completed" since the last check and posts a notification.
 * Shared by the app (checks every few seconds while open) and CheckJob (every 15 min in background).
 */
public final class DownloadWatcher {

    static final String CHANNEL = "download_completati";
    static final int JOB_ID = 4713;
    private static final String PREFS = "watcher";

    private DownloadWatcher() { }

    /**
     * Pure logic, kept separate so it can be tested on its own.
     * @param known   hash -> "1" if it was already completed last time, "0" if it was in progress
     * @param current hash -> status from the API
     * @return hashes completed now that were not completed at the previous check
     */
    static List<String> newlyCompleted(Map<String, String> known, Map<String, String> current) {
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, String> e : current.entrySet()) {
            boolean doneNow = "completed".equals(e.getValue());
            String before = known.get(e.getKey());
            if (doneNow && !"1".equals(before)) out.add(e.getKey());
        }
        return out;
    }

    /** In-memory copy of the saved state (hash -> "1" completed / "0" in progress); null = no snapshot yet. */
    private static Map<String, String> state;
    private static boolean loaded;

    private static Map<String, String> load(Context ctx) {
        if (!loaded) {
            Set<String> saved = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getStringSet("state", null);
            if (saved != null) {
                state = new HashMap<>();
                for (String s : saved) {
                    int i = s.indexOf('=');
                    if (i > 0) state.put(s.substring(0, i), s.substring(i + 1));
                }
            }
            loaded = true;
        }
        return state;
    }

    private static void save(Context ctx) {
        Set<String> next = new HashSet<>();
        for (Map.Entry<String, String> e : state.entrySet()) next.add(e.getKey() + "=" + e.getValue());
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putStringSet("state", next).apply();
    }

    /** Compares the full download list with the last state, notifies the finished ones, saves the new state. */
    static synchronized void check(Context ctx, JSONArray downloads) {
        if (downloads == null) return;
        Map<String, String> known = load(ctx);
        Map<String, String> current = new HashMap<>();
        Map<String, JSONObject> byHash = new HashMap<>();
        for (int i = 0; i < downloads.length(); i++) {
            JSONObject d = downloads.optJSONObject(i);
            if (d == null) continue;
            current.put(d.optString("hash"), d.optString("status"));
            byHash.put(d.optString("hash"), d);
        }
        // First run: only take a snapshot, so old completed files are not announced.
        if (known != null) {
            for (String h : newlyCompleted(known, current)) notifyDone(ctx, byHash.get(h));
        }
        Map<String, String> next = new HashMap<>();
        for (Map.Entry<String, String> e : current.entrySet())
            next.put(e.getKey(), "completed".equals(e.getValue()) ? "1" : "0");
        if (!next.equals(known)) { state = next; save(ctx); }
    }

    /** One live event from /events?channels=downloads. */
    static synchronized void onEvent(Context ctx, String type, JSONObject d) {
        String h = d.optString("hash");
        if (h.isEmpty() || "download_removed".equals(type)) return;
        Map<String, String> known = load(ctx);
        if (known == null) return; // no snapshot yet: the full check on (re)connect creates it
        boolean done = "download_completed".equals(type) || "completed".equals(d.optString("status"));
        String before = known.get(h);
        if (done) {
            if (!"1".equals(before)) {
                notifyDone(ctx, d);
                known.put(h, "1");
                save(ctx);
            }
        } else if (before == null) {
            known.put(h, "0");
            save(ctx);
        }
    }

    static void ensureChannel(Context ctx) {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        if (nm.getNotificationChannel(CHANNEL) != null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL, "Download completati",
                NotificationManager.IMPORTANCE_DEFAULT);
        ch.setDescription("Avviso quando aMule finisce di scaricare un file");
        nm.createNotificationChannel(ch);
    }

    static void notifyDone(Context ctx, JSONObject d) {
        if (d == null) return;
        String name = d.optString("name", "");
        long size = d.optLong("size_bytes");
        String text = (name.isEmpty() ? "Un download è terminato" : name) + (size > 0 ? " (" + MainActivity.fmtBytes(size) + ")" : "");
        post(ctx, d.optString("hash").hashCode(), "Download completato", text);
    }

    static void post(Context ctx, int id, String title, String text) {
        ensureChannel(ctx);
        Intent open = new Intent(ctx, MainActivity.class).setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(ctx, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(ctx, CHANNEL) : new Notification.Builder(ctx);
        b.setSmallIcon(R.drawable.ic_stat_download)
         .setContentTitle(title)
         .setContentText(text)
         .setStyle(new Notification.BigTextStyle().bigText(text))
         .setColor(0xFFCF7A2E)
         .setAutoCancel(true)
         .setContentIntent(pi);
        try {
            ctx.getSystemService(NotificationManager.class).notify(id, b.build());
        } catch (SecurityException ignored) {
            // notifications not allowed by the user
        }
    }

    /** Background check every 15 minutes (the minimum Android allows), only with network. */
    static void schedule(Context ctx) {
        JobScheduler js = ctx.getSystemService(JobScheduler.class);
        if (js.getPendingJob(JOB_ID) != null) return;
        JobInfo job = new JobInfo.Builder(JOB_ID, new ComponentName(ctx, CheckJob.class))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPeriodic(15 * 60 * 1000L)
                .setPersisted(true)
                .build();
        try {
            js.schedule(job);
        } catch (RuntimeException e) {
            android.util.Log.w("AmuleApi", "cannot schedule background check: " + e);
        }
    }

    static void cancel(Context ctx) {
        ctx.getSystemService(JobScheduler.class).cancel(JOB_ID);
    }
}
