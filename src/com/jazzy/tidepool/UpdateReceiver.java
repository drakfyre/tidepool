package com.jazzy.tidepool;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.util.Log;

/**
 * Two jobs:
 *  - PackageInstaller's result for an update session (Updater.install). If Android wants the user to
 *    confirm, post a notification that opens the confirmation (and try opening it right away).
 *  - MY_PACKAGE_REPLACED: we were just updated. Bring back the resident notification, say so, and
 *    reopen the panel if it was open when the update started (SYSTEM_ALERT_WINDOW lets us start it).
 */
public class UpdateReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent intent) {
        if (Intent.ACTION_MY_PACKAGE_REPLACED.equals(intent.getAction())) {
            String v = Updater.myVersionName(c);
            // only our own self-update says so (adb/SideQuest installs replace the package too)
            boolean mine = "installing".equals(Updater.prefs(c).getString("state", ""));
            Log.i(Updater.TAG, "UPDATE package replaced: now " + v + (mine ? " (self-update)" : " (installed from outside)"));
            Updater.status(c, "up_to_date", v, mine ? "updated" : "");
            TidepoolService.start(c);
            boolean reopen = mine && Updater.prefs(c).getBoolean("reopen", false);
            Updater.prefs(c).edit().putBoolean("reopen", false).apply();
            if (mine) Updater.notify(c, "Updated to " + v + " ✨", null);
            if (reopen) {
                try {
                    c.startActivity(new Intent(c, LauncherActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                } catch (Exception e) { Log.w(Updater.TAG, "UPDATE couldn't reopen the panel", e); }
            }
            return;
        }
        int st = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        String ver = intent.getStringExtra("version_name");
        if (st == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
            Updater.status(c, "needs_tap", ver, "");
            if (confirm == null) return;
            confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            PendingIntent tap = PendingIntent.getActivity(c, 0, confirm, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            Updater.notify(c, "Update " + ver + " is ready. Tap to install.", tap);
            try { c.startActivity(confirm); } catch (Exception ignored) { }
        } else if (st == PackageInstaller.STATUS_SUCCESS) {
            Log.i(Updater.TAG, "UPDATE installed");
        } else {
            String msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
            Updater.prefs(c).edit().putBoolean("reopen", false).apply();
            Updater.status(c, "error", ver, "install failed: " + msg);
        }
    }
}
