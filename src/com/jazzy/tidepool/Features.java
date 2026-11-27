package com.jazzy.tidepool;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

/**
 * Tidepool's two features, chosen in onboarding (Launcher / Tracker / Both) and switched later in the gear
 * menu (Jazzy, 2026-11-27): two independent switches rather than modes, so more features can join later.
 *  - launcher: the app tiles (off = the panel shows the tracker over the water instead)
 *  - tracking: the calorie tracker (TrackerService in ":tracker")
 * At least one is always on: turning off the last one turns the other on (one-tap swap).
 * Main process only (the tracker never reads these prefs).
 *
 * Which background service runs: tracking on -> TrackerService (its notification is the shortcut, and it
 * does the update checks), TidepoolService off. Tracking off -> TidepoolService if "Start Tidepool
 * background service" is on. Every start goes through TidepoolService.start, which asks here.
 */
final class Features {
    static SharedPreferences ui(Context c) { return c.getSharedPreferences("ui", Context.MODE_PRIVATE); }

    static boolean launcher(Context c) { return ui(c).getBoolean("feat_launcher", true); }
    static boolean tracking(Context c) { return ui(c).getBoolean("feat_tracking", false); }
    static boolean onboarded(Context c) {
        if (ui(c).getBoolean("onboarded", false)) return true;
        // Jazzy: only FRESH installs see the welcome page. Updated from an older build (install and update
        // times differ) = silently launcher-only, as before; tracking can be turned on in the gear menu.
        try {
            android.content.pm.PackageInfo pi = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            if (pi.firstInstallTime != pi.lastUpdateTime) {
                ui(c).edit().putBoolean("onboarded", true).putBoolean("feat_launcher", true).putBoolean("feat_tracking", false).commit();
                Log.i(LauncherActivity.TAG, "FEATURES upgrade from an older build: launcher only, no welcome page");
                return true;
            }
        } catch (Exception ignored) { }
        return false;
    }

    /** Sets both (keeps at least one on; returns a note if it had to switch one on, else null). */
    static String set(Context c, boolean launcher, boolean tracking, boolean fromLauncherSwitch) {
        String note = null;
        if (!launcher && !tracking) {
            if (fromLauncherSwitch) { tracking = true; note = "Tidepool needs at least one, so calorie tracking is now on."; }
            else { launcher = true; note = "Tidepool needs at least one, so the launcher is now on."; }
        }
        ui(c).edit().putBoolean("feat_launcher", launcher).putBoolean("feat_tracking", tracking).putBoolean("onboarded", true).commit();
        Log.i(LauncherActivity.TAG, "FEATURES launcher=" + launcher + " tracking=" + tracking);
        applyServices(c);
        return note;
    }

    /** Start / stop the right background service for the current switches. */
    static void applyServices(Context c) {
        if (tracking(c)) {
            c.stopService(new android.content.Intent(c, TidepoolService.class));
            TrackerService.start(c);
        } else {
            TrackerService.stop(c);
            TidepoolService.start(c);   // (does nothing if the background service is switched off)
        }
    }
}
