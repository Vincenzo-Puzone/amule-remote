package it.vincenzo.amuleremote;

import android.app.job.JobParameters;
import android.app.job.JobService;
import android.content.SharedPreferences;

/** Periodic background job: reads the download list, notifies finished files. */
public class CheckJob extends JobService {

    private volatile Thread worker;

    @Override public boolean onStartJob(JobParameters params) {
        SharedPreferences prefs = getSharedPreferences("amule", MODE_PRIVATE);
        String url = prefs.getString("url", ""), key = prefs.getString("apikey", "");
        if (url.isEmpty() || key.isEmpty()) return false;
        worker = new Thread(() -> {
            boolean retry = false;
            try {
                Api api = new Api();
                api.configure(url, key);
                DownloadWatcher.check(this, api.listAll("downloads", ""));
            } catch (Api.ApiException e) {
                retry = false; // wrong key or refused: try again at the next period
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
