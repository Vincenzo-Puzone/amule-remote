package it.vincenzo.amuleremote;

import android.app.job.JobParameters;
import android.app.job.JobService;
import android.content.SharedPreferences;

import org.json.JSONObject;

/** Periodic background job: logs in, reads the download list, notifies finished files. */
public class CheckJob extends JobService {

    private volatile Thread worker;

    @Override public boolean onStartJob(JobParameters params) {
        SharedPreferences prefs = getSharedPreferences("amule", MODE_PRIVATE);
        String url = prefs.getString("url", ""), pw = prefs.getString("password", "");
        if (url.isEmpty() || pw.isEmpty()) return false;
        worker = new Thread(() -> {
            boolean retry = false;
            try {
                Api api = new Api();
                api.configure(url, pw);
                api.login();
                JSONObject r = api.get("downloads?status=all&limit=1000000000");
                DownloadWatcher.check(this, r.optJSONArray("downloads"));
            } catch (Api.ApiException e) {
                retry = false; // wrong password or blocked: try again at the next period
                android.util.Log.w("AmuleApi", "job: " + e);
            } catch (Exception e) {
                retry = true;  // network problem
                android.util.Log.w("AmuleApi", "job: " + e);
            }
            jobFinished(params, retry);
        });
        worker.start();
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) {
        Thread t = worker;
        if (t != null) t.interrupt();
        return true;
    }
}
