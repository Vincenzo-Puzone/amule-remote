package it.vincenzo.amuleremote;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;

/**
 * Always-on foreground service: keeps the eMule-Qt event stream open
 * (/api/v1/events?topics=downloads) and notifies finished downloads instantly.
 */
public class LiveService extends Service {

    static final String CHANNEL = "servizio";
    /** Sent by the notification's delete intent: the user swiped it away (Android 14+). */
    private static final String ACTION_REPOST = "it.vincenzo.amuleremote.REPOST";
    private static final int NOTIF_ID = 1;
    private static final String TAG = "AmuleApi";

    private volatile boolean running;
    private Thread worker;
    private volatile HttpURLConnection current;

    static boolean enabled(Context ctx) {
        return ctx.getSharedPreferences("amule", MODE_PRIVATE).getBoolean("live", true);
    }

    static boolean configured(Context ctx) {
        SharedPreferences p = ctx.getSharedPreferences("amule", MODE_PRIVATE);
        return !p.getString("url", "").isEmpty() && !p.getString("apikey", "").isEmpty();
    }

    /** Starts the service if the user wants it and the app is logged in. */
    static void startIfWanted(Context ctx) {
        if (!enabled(ctx) || !configured(ctx)) return;
        try {
            Intent i = new Intent(ctx, LiveService.class);
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i); else ctx.startService(i);
        } catch (RuntimeException e) {
            Log.w(TAG, "cannot start live service: " + e);
        }
    }

    static void stop(Context ctx) {
        ctx.stopService(new Intent(ctx, LiveService.class));
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        // Always (re)post the ongoing notification with the current state: on Android 14+
        // the user can swipe it away while the service keeps running, and startForeground
        // on an already-foreground service does not bring it back by itself.
        String text = lastText != null ? lastText : "Connessione a eMule-Qt…";
        lastText = text;
        Notification n = buildNotification(text);
        if (Build.VERSION.SDK_INT >= 34)
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        else
            startForeground(NOTIF_ID, n);
        try {
            getSystemService(NotificationManager.class).notify(NOTIF_ID, n);
        } catch (SecurityException ignored) { }
        if (intent != null && ACTION_REPOST.equals(intent.getAction())) return START_STICKY;
        if (!configured(this)) { stopSelf(); return START_NOT_STICKY; }
        if (worker == null || !worker.isAlive()) {
            running = true;
            worker = new Thread(this::loop, "amule-events");
            worker.start();
        }
        return START_STICKY;
    }

    @Override public void onDestroy() {
        running = false;
        HttpURLConnection c = current;
        if (c != null) new Thread(c::disconnect).start();
        if (worker != null) worker.interrupt();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    private void loop() {
        long backoff = 5000;
        while (running) {
            SharedPreferences p = getSharedPreferences("amule", MODE_PRIVATE);
            String url = p.getString("url", ""), key = p.getString("apikey", "");
            if (url.isEmpty() || key.isEmpty()) break;
            try {
                Api api = new Api();
                api.configure(url, key);
                // Catch anything that finished while we were not listening.
                DownloadWatcher.check(this, api.listAll("downloads", ""));
                updateNotification("In ascolto: avviso appena un download finisce");
                backoff = 5000;
                listen(api);
            } catch (Api.ApiException e) {
                Log.w(TAG, "live: " + e);
                updateNotification("Non connesso: " + e.getMessage());
                if (e.status == 401 || e.status == 429) backoff = Math.max(backoff, 60000);
            } catch (Exception e) {
                if (!running) break;
                Log.w(TAG, "live: " + e);
                updateNotification("Non connesso, riprovo… (" + e.getClass().getSimpleName() + ")");
            }
            if (!running) break;
            try { Thread.sleep(backoff); } catch (InterruptedException ie) { break; }
            backoff = Math.min(backoff * 2, 5 * 60000);
        }
    }

    /** Reads the SSE stream until it breaks. */
    private void listen(Api api) throws Exception {
        HttpURLConnection c = api.openStream("events?topics=downloads");
        current = c;
        try {
            int code = c.getResponseCode();
            if (code != 200) throw new Api.ApiException(code, "", "events HTTP " + code);
            BufferedReader in = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8));
            String line, event = null;
            StringBuilder data = new StringBuilder();
            while (running && (line = in.readLine()) != null) {
                if (line.isEmpty()) {             // end of one event
                    if (event != null) dispatch(api, event, data.length() > 0 ? data.toString() : "{}");
                    event = null;
                    data.setLength(0);
                } else if (line.startsWith("event:")) {
                    event = line.substring(6).trim();
                } else if (line.startsWith("data:")) {
                    if (data.length() > 0) data.append('\n');
                    data.append(line.substring(5).trim());
                }                                   // ":" comments (keepalive) and "id:" are ignored
            }
        } finally {
            current = null;
            c.disconnect();
        }
    }

    private void dispatch(Api api, String event, String data) {
        try {
            if ("downloads.completed".equals(event)) DownloadWatcher.onCompleted(this, new JSONObject(data));
            // The gap could not be replayed: compare the whole list again.
            else if ("sync.reset".equals(event)) DownloadWatcher.check(this, api.listAll("downloads", ""));
        } catch (Exception e) {
            Log.w(TAG, "bad event " + event + ": " + e);
        }
    }

    // ------------------------------------------------------------ ongoing notification

    private Notification buildNotification(String text) {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm.getNotificationChannel(CHANNEL) == null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL, "Servizio in background",
                        NotificationManager.IMPORTANCE_MIN);
                ch.setDescription("Notifica fissa necessaria per gli avvisi in tempo reale. Puoi nasconderla da qui.");
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);
            }
        }
        Intent open = new Intent(this, MainActivity.class).setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 1, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        b.setSmallIcon(R.drawable.ic_stat_download)
         .setContentTitle("eMule-Qt")
         .setContentText(text)
         .setOngoing(true)
         .setShowWhen(false)
         .setContentIntent(pi)
         .setDeleteIntent(PendingIntent.getService(this, 2,
                 new Intent(this, LiveService.class).setAction(ACTION_REPOST),
                 PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
        if (Build.VERSION.SDK_INT < 26) b.setPriority(Notification.PRIORITY_MIN);
        return b.build();
    }

    private String lastText;

    private void updateNotification(String text) {
        if (text.equals(lastText)) return;
        lastText = text;
        try {
            getSystemService(NotificationManager.class).notify(NOTIF_ID, buildNotification(text));
        } catch (SecurityException ignored) { }
    }
}
