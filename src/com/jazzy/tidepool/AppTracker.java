package com.jazzy.tidepool;

import android.app.AppOpsManager;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Process;
import android.util.Log;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Which app is in front right now, from UsageStats activity events. Needs the usage-access
 * app-op, which adb grants:  appops set com.jazzy.tidepool GET_USAGE_STATS allow
 *
 * Horizon OS resumes a lot of its own panels (home, system bar, quick settings, guardian...),
 * so those packages are skipped; when none of the user's apps has a resumed activity the
 * answer is {@link #HOME}. Panel apps can be resumed side by side; the most recently resumed
 * one wins. Launching an immersive app stops the panels, so it's the only one left.
 */
final class AppTracker {
    static final String HOME = "home";
    static final String UNKNOWN = "unknown";

    private static final String[] SYSTEM_PREFIXES = {
        "com.oculus.vrshell", "com.oculus.systemux", "com.oculus.panelapp.", "com.oculus.guardian",
        "com.oculus.os.", "com.oculus.shellenv", "com.oculus.vrguardianservice", "com.oculus.systemactivities",
        "com.android.systemui", "com.android.permissioncontroller", "com.meta.handseducationmodule",
        "com.android.packageinstaller", "com.google.android.packageinstaller", "android",
        "com.jazzy.tidepool",   // time in our own launcher counts as "Menus" too
    };

    private final Context ctx;
    private final UsageStatsManager usm;
    /** Resumed activities ("pkg/class") of non-system apps, in resume order (last = newest). */
    private final LinkedHashMap<String, String> resumed = new LinkedHashMap<>();
    private final Map<String, String> labels = new HashMap<>();
    private long lastQuery;
    private boolean allowed;
    private long nextPermCheck;

    AppTracker(Context ctx) {
        this.ctx = ctx;
        usm = ctx.getSystemService(UsageStatsManager.class);
        // Replay the last 12 h so an app that was already open counts from the start.
        lastQuery = System.currentTimeMillis() - 12 * 3600_000L;
    }

    static boolean isSystem(String pkg) {
        for (String p : SYSTEM_PREFIXES)
            if (p.endsWith(".") ? pkg.startsWith(p) : pkg.equals(p)) return true;
        return false;
    }

    private boolean checkAllowed() {
        long now = System.currentTimeMillis();
        if (allowed || now < nextPermCheck) return allowed;
        nextPermCheck = now + 30_000;
        AppOpsManager ao = ctx.getSystemService(AppOpsManager.class);
        allowed = ao.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.getPackageName())
            == AppOpsManager.MODE_ALLOWED;
        if (!allowed) Log.w(TrackerService.TAG, "no usage access: appops set " + ctx.getPackageName() + " GET_USAGE_STATS allow");
        return allowed;
    }

    /** The current app's package, {@link #HOME}, or {@link #UNKNOWN} without usage access. */
    String current() {
        if (usm == null || !checkAllowed()) return UNKNOWN;
        long now = System.currentTimeMillis();
        try {
            UsageEvents ev = usm.queryEvents(lastQuery, now + 1);
            UsageEvents.Event e = new UsageEvents.Event();
            while (ev.hasNextEvent()) {
                ev.getNextEvent(e);
                String pkg = e.getPackageName();
                if (pkg == null || isSystem(pkg)) continue;
                String key = pkg + "/" + e.getClassName();
                switch (e.getEventType()) {
                    case UsageEvents.Event.ACTIVITY_RESUMED:
                        resumed.remove(key);
                        resumed.put(key, pkg);
                        break;
                    case UsageEvents.Event.ACTIVITY_PAUSED:
                    case UsageEvents.Event.ACTIVITY_STOPPED:
                    case 24: // ACTIVITY_DESTROYED
                        resumed.remove(key);
                        break;
                }
                lastQuery = Math.max(lastQuery, e.getTimeStamp() + 1);
            }
        } catch (Exception ex) { Log.w(TrackerService.TAG, "queryEvents", ex); }
        String pkg = HOME;
        for (String p : resumed.values()) pkg = p;  // newest
        return pkg;
    }

    /** Human name for a package ("Beat Saber"), cached. */
    String label(String pkg) {
        if (HOME.equals(pkg)) return "Menus";
        if (UNKNOWN.equals(pkg)) return "Unknown app";
        String l = labels.get(pkg);
        if (l != null) return l;
        try {
            PackageManager pm = ctx.getPackageManager();
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            l = pm.getApplicationLabel(ai).toString();
        } catch (Exception e) { l = pkg; }
        labels.put(pkg, l);
        return l;
    }
}
