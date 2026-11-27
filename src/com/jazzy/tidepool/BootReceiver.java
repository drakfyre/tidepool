package com.jazzy.tidepool;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

/**
 * After boot (gear menu > Start with the headset, prefs "ui"):
 *  - boot_bg (default ON): the background part only: the resident "tap to open" notification service
 *    (which also runs the update checks).
 *  - boot_panel (default OFF, only together with boot_bg): also open the full launcher panel. Android 10+ blocks activity starts
 *    from the background unless the app may draw overlays; grant it once over adb:
 *    appops set com.jazzy.tidepool SYSTEM_ALERT_WINDOW allow.
 * Test without rebooting: am broadcast -a com.jazzy.tidepool.TEST_BOOT -p com.jazzy.tidepool
 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context ctx, Intent intent) {
        final Context app = ctx.getApplicationContext();
        final PendingResult pr = goAsync();
        boolean overlay = android.provider.Settings.canDrawOverlays(app);
        android.content.SharedPreferences ui = app.getSharedPreferences("ui", Context.MODE_PRIVATE);
        boolean bg = TidepoolService.enabled(app), panel = bg && ui.getBoolean("boot_panel", false);   // (tracking on = the tracker is the service)   // app needs the service on
        note(app, "BOOT " + intent.getAction() + " background=" + bg + " panel=" + panel + " canDrawOverlays=" + overlay);
        TidepoolService.start(app);   // (does nothing if the service is turned off)   // the "tap to open Tidepool" notification
        if (!panel) { pr.finish(); return; }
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
