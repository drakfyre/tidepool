package com.jazzy.tidepool;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

/**
 * Opens Tidepool after boot. Android 10+ blocks activity starts from the background unless the app
 * may draw overlays; grant it once over adb: appops set com.jazzy.tidepool SYSTEM_ALERT_WINDOW allow.
 * Test without rebooting: am broadcast -a com.jazzy.tidepool.TEST_BOOT -p com.jazzy.tidepool
 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context ctx, Intent intent) {
        final Context app = ctx.getApplicationContext();
        final PendingResult pr = goAsync();
        boolean overlay = android.provider.Settings.canDrawOverlays(app);
        note(app, "BOOT " + intent.getAction() + " canDrawOverlays=" + overlay);
        TidepoolService.start(app);   // the "tap to open Tidepool" notification
        // give the Horizon shell a few seconds to come up first (goAsync allows ~10 s)
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            try {
                app.startActivity(new Intent(app, LauncherActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("from_boot", true));
                note(app, "BOOT startActivity sent");
            } catch (Throwable t) {
                note(app, "BOOT startActivity failed: " + t);
            }
            pr.finish();
        }, 6000);
    }

    static void note(Context c, String s) {
        Log.i(LauncherActivity.TAG, s);
        try (java.io.FileWriter fw = new java.io.FileWriter(new java.io.File(c.getFilesDir(), "log.txt"), true)) {
            fw.write(new java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US).format(new java.util.Date()) + " " + s + "\n");
        } catch (Exception ignored) { }
    }
}
