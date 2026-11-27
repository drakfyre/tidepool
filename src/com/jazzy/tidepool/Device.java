package com.jazzy.tidepool;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

/**
 * Which headset we're on. Quest 2 (Jazzy, 2026-11-27): about half Fathom's GPU and no colour passthrough
 * camera for apps, so there Tidepool is sea-only (no Auto/Room/Sea button, no camera) and the Effects
 * (wet tiles, fish, galaxy) start Off; people can still turn them on in the gear menu.
 * Debug on any headset: am broadcast -a com.jazzy.tidepool.TUNE -p com.jazzy.tidepool --ez fake_q2 true|false
 * (prefs ui "fake_q2"; restart the panel to see it).
 */
final class Device {
    private Device() {}

    /** Quest 2 = codename "hollywood". */
    static boolean quest2(Context c) {
        return "hollywood".equalsIgnoreCase(Build.DEVICE) || "Quest 2".equalsIgnoreCase(Build.MODEL)
                || c.getSharedPreferences("ui", Context.MODE_PRIVATE).getBoolean("fake_q2", false);
    }

    /** Can this headset show the room through the camera (Room / Auto background)? */
    static boolean roomView(Context c) { return !quest2(c); }

    /** First run on a Quest 2: the Effects default to Off (written once, so the gear menu shows the truth). */
    static void applyDefaults(Context c) {
        if (!quest2(c)) return;
        SharedPreferences ui = c.getSharedPreferences("ui", Context.MODE_PRIVATE);
        if (ui.getBoolean("q2_defaults", false)) return;
        ui.edit().putBoolean("wet", false).putBoolean("fish", false).putBoolean("galaxy", false)
                .putBoolean("q2_defaults", true).apply();
    }
}
