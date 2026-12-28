package com.krisper.earcam;

import android.app.ActivityManager;
import android.app.ActivityManager.RunningAppProcessInfo;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.net.Network;
import android.util.Log;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Self-update from GitHub, out of sight: once a day while the phone lies idle, and after
 * every start of the app. CI publishes the Android build of every merge together with
 * version.json in the release "android".
 *
 * An update ends the app, so it waits until the app is closed. This job runs in a process
 * of its own because quitting ends the app's process (see android_main), and a download
 * with it.
 *
 * Android does not ask, because the app updates itself (USER_ACTION_NOT_REQUIRED plus
 * UPDATE_PACKAGES_WITHOUT_USER_ACTION in the manifest). It only wants "install unknown
 * apps" allowed once.
 */
public final class UpdateJob extends JobService {
    private static final String TAG = "EarCam";
    private static final String BUILDS =
            "https://github.com/michaelkrisper/earcam/releases/download/android/";
    private static final int DAILY = 1;
    private static final int START = 2;
    private static final long MINUTE_MS = 60_000;
    private static final int TIMEOUT_MS = 30_000;

    static void schedule(Context context) {
        JobScheduler jobs = context.getSystemService(JobScheduler.class);
        ComponentName job = new ComponentName(context, UpdateJob.class);
        // Scheduling again would start the day over, or stop a job that is just running.
        if (jobs.getPendingJob(DAILY) == null) {
            jobs.schedule(new JobInfo.Builder(DAILY, job)
                    .setPeriodic(24 * 60 * MINUTE_MS)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setRequiresDeviceIdle(true)
                    .setPersisted(true)
                    .build());
        }
        if (jobs.getPendingJob(START) == null) {
            jobs.schedule(new JobInfo.Builder(START, job)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setBackoffCriteria(MINUTE_MS, JobInfo.BACKOFF_POLICY_LINEAR)
                    .build());
        }
    }

    @Override
    public boolean onStartJob(JobParameters params) {
        new Thread(() -> jobFinished(params, update(params.getNetwork()))).start();
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return true;
    }

    /** Returns whether to come back soon: there is an update, but the app is open. */
    private boolean update(Network network) {
        try {
            JSONObject latest = new JSONObject(
                    new String(get(network, "version.json"), StandardCharsets.UTF_8));
            PackageManager packages = getPackageManager();
            long installed = packages.getPackageInfo(getPackageName(), 0).getLongVersionCode();
            if (latest.getLong("versionCode") <= installed) return false;
            if (!packages.canRequestPackageInstalls()) {
                App.requestPermission(this);
                return false;
            }
            if (appIsOpen()) return true;
            byte[] apk = get(network, latest.getString("apk"));
            byte[] sha256 = MessageDigest.getInstance("SHA-256").digest(apk);
            if (!HexFormat.of().formatHex(sha256).equals(latest.getString("sha256"))) {
                throw new IOException("checksum mismatch");
            }
            // It may have been opened during the download.
            if (appIsOpen()) return true;
            Log.i(TAG, "installing update " + latest.getString("versionName"));
            install(apk);
        } catch (IOException | JSONException | GeneralSecurityException
                | PackageManager.NameNotFoundException e) {
            // Tomorrow, or the next start, tries again.
            Log.w(TAG, "update: " + e);
        }
        return false;
    }

    /** Over the network the job was given: the camera's WiFi has no internet. */
    private static byte[] get(Network network, String name) throws IOException {
        if (network == null) throw new IOException("no network");
        HttpURLConnection c = (HttpURLConnection) network.openConnection(new URL(BUILDS + name));
        try {
            c.setConnectTimeout(TIMEOUT_MS);
            c.setReadTimeout(TIMEOUT_MS);
            if (c.getResponseCode() != 200) {
                throw new IOException(name + ": HTTP " + c.getResponseCode());
            }
            try (InputStream in = c.getInputStream()) {
                return in.readAllBytes();
            }
        } finally {
            c.disconnect();
        }
    }

    private boolean appIsOpen() {
        List<RunningAppProcessInfo> own =
                getSystemService(ActivityManager.class).getRunningAppProcesses();
        return own != null && own.stream().anyMatch(p -> p.processName.equals(getPackageName())
                && p.importance <= RunningAppProcessInfo.IMPORTANCE_VISIBLE);
    }

    private void install(byte[] apk) throws IOException {
        PackageInstaller installer = getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params =
                new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(getPackageName());
        params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
        int id = installer.createSession(params);
        try (PackageInstaller.Session session = installer.openSession(id)) {
            try (OutputStream out = session.openWrite("earcam.apk", 0, apk.length)) {
                out.write(apk);
                session.fsync(out);
            }
            session.commit(PendingIntent.getBroadcast(this, id, new Intent(this, Result.class),
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE).getIntentSender());
        }
    }

    /** The installer's answer; on success it never arrives, the process is gone by then. */
    public static final class Result extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            int status = intent.getIntExtra(
                    PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
            Log.w(TAG, "update not installed: " + status + " "
                    + intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE));
            // Android wants to ask when updates follow each other closely. Drop this one
            // rather than bother anybody; the next check tries again.
            if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                context.getPackageManager().getPackageInstaller().abandonSession(
                        intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1));
            }
        }
    }
}
