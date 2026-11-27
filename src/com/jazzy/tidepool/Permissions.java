package com.jazzy.tidepool;

import android.app.Activity;
import android.app.AppOpsManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Environment;
import android.os.Process;
import android.util.Log;

/**
 * Everything Tidepool can ask for, grantable from inside the headset (gear menu > Permissions):
 *  - runtime permissions (camera, notifications) get Android's normal permission popup;
 *  - special app access (install unknown apps, usage access, display over other apps, all files
 *    access) opens the REAL Android Settings page for Tidepool. On Horizon OS the plain
 *    android.settings.* actions go to Meta's Settings (which hides these pages), but the same action
 *    with a "package:" Uri resolves to com.android.settings' per-app page (verified 2026-11-27).
 * Anything that would still need adb goes in ADB_ONLY, shown by the wireless debugging guide.
 */
final class Permissions {
    static final String PKG = "com.jazzy.tidepool";

    /** One grantable thing: what it's for, whether it's granted, how to grant it. */
    static final class Item {
        final String name, why;
        final Check check;
        final Grant grant;
        Item(String name, String why, Check check, Grant grant) { this.name = name; this.why = why; this.check = check; this.grant = grant; }
    }
    interface Check { boolean ok(Context c); }
    interface Grant { void open(Activity a); }

    static final int REQ_CAMERA = 1, REQ_NOTIFY = 2;

    static final Item[] ITEMS = {
        new Item("Passthrough camera", "the moving water refracts your real room",
            c -> granted(c, "android.permission.CAMERA") && granted(c, "horizonos.permission.HEADSET_CAMERA"),
            a -> request(a, REQ_CAMERA, "android.permission.CAMERA", "horizonos.permission.HEADSET_CAMERA")),
        new Item("Notifications", "the \"Tap to open\" shortcut and update news",
            c -> granted(c, "android.permission.POST_NOTIFICATIONS"),
            a -> request(a, REQ_NOTIFY, "android.permission.POST_NOTIFICATIONS")),
        new Item("Install updates", "updates install by themselves instead of asking each time",
            c -> c.getPackageManager().canRequestPackageInstalls(),
            a -> settings(a, "android.settings.MANAGE_UNKNOWN_APP_SOURCES")),
        new Item("Usage access", "Recently used / Most used count apps opened from anywhere, not just Tidepool",
            Permissions::usageAccess,
            a -> settings(a, "android.settings.USAGE_ACCESS_SETTINGS")),
        new Item("Display over other apps", "lets \"Start Tidepool app\" open the panel at startup",
            android.provider.Settings::canDrawOverlays,
            a -> settings(a, "android.settings.action.MANAGE_OVERLAY_PERMISSION")),
        new Item("All files access", "keeps downloaded tile art in /sdcard/Tidepool, safe across reinstalls",
            c -> Environment.isExternalStorageManager(),
            a -> settings(a, "android.settings.MANAGE_APP_ALL_FILES_ACCESS_PERMISSION")),
    };

    /** Grants that only adb can give (shown with their commands in the wireless debugging guide). Empty for now. */
    static final String[][] ADB_ONLY = {
        // {"what it's for", "adb shell command"},
    };

    static boolean granted(Context c, String perm) { return c.checkSelfPermission(perm) == 0; }

    static boolean usageAccess(Context c) {
        AppOpsManager ops = c.getSystemService(AppOpsManager.class);
        return ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), c.getPackageName())
                == AppOpsManager.MODE_ALLOWED;
    }

    static void request(Activity a, int code, String... perms) {
        a.requestPermissions(perms, code);
    }

    /** The real Android Settings page for Tidepool (the package Uri is what routes it past Meta's relay). */
    static void settings(Activity a, String action) {
        try {
            a.startActivity(new Intent(action, Uri.parse("package:" + a.getPackageName())).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception e) {
            Log.w(LauncherActivity.TAG, "PERM settings page " + action + " failed", e);
        }
    }

    /** Android's own Developer options (home of Wireless debugging); exported, so it opens directly. */
    static void developerOptions(Activity a) {
        try {
            a.startActivity(new Intent().setClassName("com.android.settings", "com.android.settings.Settings$DevelopmentSettingsDashboardActivity")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception e) {
            Log.w(LauncherActivity.TAG, "PERM developer options failed (developer mode off?)", e);
            android.widget.Toast.makeText(a, "Developer options aren't available. Turn on Developer Mode first (step 1).", android.widget.Toast.LENGTH_LONG).show();
        }
    }

    /** The camera only matters where there's a room view (not on a Quest 2). */
    static boolean shown(Context c, Item it) { return it != ITEMS[0] || Device.roomView(c); }

    static int missing(Context c) {
        int n = 0;
        for (Item it : ITEMS) if (shown(c, it) && !it.check.ok(c)) n++;
        return n;
    }
}
