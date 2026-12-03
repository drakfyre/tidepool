package com.jazzy.tidepool;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import org.json.JSONObject;

/**
 * JSON files shared between TrackerService (":tracker" process) and the panel (main process),
 * in files/tracker/ (ported from CalHUD's Store). SharedPreferences can't be shared across
 * processes, so the tracker's settings live here too.
 *
 *   settings.json  written by the panel (gear menu > Tracker), read by the service
 *   live.json      written by the service every 2 s, read by the UI
 *   history.json   written by the service, one entry per day, read by the UI
 *
 * Writes go to a temp file and are renamed into place, so readers never see half a file.
 */
final class TrackerStore {
    static final String TAG = "Tidepool";
    static final String SETTINGS = "settings.json";
    static final String LIVE = "live.json";
    static final String HISTORY = "history.json";

    static File dir(Context c) { File d = new File(c.getFilesDir(), "tracker"); d.mkdirs(); return d; }
    static File file(Context c, String name) { return new File(dir(c), name); }

    static JSONObject read(Context c, String name) {
        File f = file(c, name);
        if (!f.exists()) return new JSONObject();
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new FileReader(f))) {
            String line;
            while ((line = r.readLine()) != null) sb.append(line).append('\n');
            return new JSONObject(sb.toString());
        } catch (Exception e) {
            Log.w(TAG, "can't read " + name, e);
            return new JSONObject();
        }
    }

    static void write(Context c, String name, JSONObject o) {
        File f = file(c, name), tmp = new File(f.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(o.toString(1).getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            Log.w(TAG, "can't write " + name, e);
            return;
        }
        if (!tmp.renameTo(f)) Log.w(TAG, "rename failed for " + name);
    }

    // ---------- settings ----------

    /** Settings with defaults filled in. */
    static final class Settings {
        static final double DEFAULT_ACTIVE_MET = 2.5;
        double weightKg = 70, milestoneKcal = 25, goalKcal = 300, goalActiveMin = 45, activeMet = DEFAULT_ACTIVE_MET;
        double graceMin = 5;
        boolean paused, countResting, grace;
        long resetSeq, updateCheckSeq;

        static Settings load(Context c) {
            JSONObject o = read(c, SETTINGS);
            Settings s = new Settings();
            s.weightKg = o.optDouble("weight_kg", s.weightKg);
            s.milestoneKcal = Math.max(1, o.optDouble("milestone_kcal", s.milestoneKcal));
            s.goalKcal = Math.max(1, o.optDouble("goal_kcal", s.goalKcal));
            s.goalActiveMin = Math.max(1, o.optDouble("goal_active_min", s.goalActiveMin));
            s.activeMet = Math.max(1.0, o.optDouble("active_met", s.activeMet));
            s.paused = o.optBoolean("paused", false);
            s.countResting = o.optBoolean("count_resting", false);
            s.grace = o.optBoolean("grace", false);
            s.graceMin = Math.max(1, Math.min(60, o.optDouble("grace_min", s.graceMin)));
            s.resetSeq = o.optLong("reset_seq", 0);
            s.updateCheckSeq = o.optLong("update_check_seq", 0);
            return s;
        }
    }

    /** Changes one settings key, keeping the others (used by adb commands). */
    static synchronized void putSetting(Context c, String key, Object value) {
        JSONObject o = read(c, SETTINGS);
        try { o.put(key, value); } catch (Exception ignored) {}
        write(c, SETTINGS, o);
    }
}
