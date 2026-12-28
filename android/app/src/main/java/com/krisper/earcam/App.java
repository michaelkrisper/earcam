package com.krisper.earcam;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.util.Log;
import android.widget.Toast;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

/**
 * Starts the self-update with the app. The app itself is the Rust library, shown by the
 * platform's NativeActivity.
 */
public final class App extends Application implements Application.ActivityLifecycleCallbacks {
    @Override
    public void onCreate() {
        super.onCreate();
        // UpdateJob has a process of its own, which must not schedule itself again.
        if (!getPackageName().equals(getProcessName())) return;
        // Debug builds are usually signed with another key, so an update would be refused.
        if ((getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0) return;
        UpdateJob.schedule(this);
        registerActivityLifecycleCallbacks(this);
    }

    /**
     * Empty: an update waits for the permission to install apps. Not empty: the user has
     * been asked. A file, because the two processes share nothing else.
     */
    private static File permission(Context context) {
        return new File(context.getFilesDir(), "update-permission");
    }

    /** Has the app ask for the permission when it is next opened, but only once ever. */
    static void requestPermission(Context context) throws IOException {
        permission(context).createNewFile();
    }

    @Override
    public void onActivityResumed(Activity activity) {
        File permission = permission(this);
        if (!permission.exists() || permission.length() > 0) return;
        if (getPackageManager().canRequestPackageInstalls()) return;
        try {
            Files.write(permission.toPath(), new byte[] {1});
        } catch (IOException e) {
            Log.w("EarCam", "update: " + e);
            return;
        }
        Toast.makeText(this, "Für automatische Updates bitte einmal erlauben", Toast.LENGTH_LONG).show();
        activity.startActivity(new Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName())));
    }

    @Override public void onActivityCreated(Activity activity, Bundle state) {}
    @Override public void onActivityStarted(Activity activity) {}
    @Override public void onActivityPaused(Activity activity) {}
    @Override public void onActivityStopped(Activity activity) {}
    @Override public void onActivitySaveInstanceState(Activity activity, Bundle state) {}
    @Override public void onActivityDestroyed(Activity activity) {}
}
