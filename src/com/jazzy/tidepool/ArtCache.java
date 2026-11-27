package com.jazzy.tidepool;

import android.content.Context;
import android.os.Environment;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;

/**
 * Cover art cache that never forgets: /sdcard/Tidepool/art/<package>/<kind>-<date>-<sha8>.<ext>
 * (falls back to the app's files/art if all-files access isn't granted). A new file is added only
 * when the downloaded image differs from the newest one, so every version ever seen stays.
 *   kind "square": OculusDB store cover, 720x720 (OculusDB's API is open to anyone: oculusdb.rui2015.me,
 *                  source codeberg.org/Kaiya/OculusDB; it mirrors Meta's Store). Its record for the package
 *                  (Store ID mapping etc.) is archived beside the art too: oculusdb-<date>-<sha8>.json holds
 *                  the stable mapping fields (a new version only when they change), oculusdb-raw.json the
 *                  latest full response.
 *   kind "wide":   Anagan79Dev/LauncherIcons meta_landscape (what Quest Games Optimizer uses), 374x210.
 *                  OFF (WIDE_SOURCE) until QGO's developer gives their blessing; old wide files stay archived.
 * <kind>.checked = last check (ms), <kind>.missing = source has no art (rechecked weekly).
 */
public class ArtCache {
    static final String TAG = LauncherActivity.TAG;
    static final long RECHECK = 24 * 3600_000L, RECHECK_MISSING = 7 * 24 * 3600_000L;
    /** Quest Games Optimizer's LauncherIcons wide art: off until its developer says it's OK (Jazzy, 2026-11-27). */
    static final boolean WIDE_SOURCE = false;
    static final String[] KINDS = WIDE_SOURCE ? new String[]{"wide", "square"} : new String[]{"square"};
    /** OculusDB fields kept in the versioned mapping archive (stable; prices/ratings left out so it doesn't churn). */
    static final String[] MAP_FIELDS = {"id", "packageName", "displayName", "display_name", "canonicalName",
            "publisher_name", "imageLink", "platform", "hmd", "website_url", "genre_names", "release_date"};
    // stand-in images some sources serve when they have no real art (sha-256 prefix): never shown
    static final String[] PLACEHOLDERS = {"99827f4a"};   // LauncherIcons "Cover Landscape Image 16:9"

    static boolean placeholder(String name) {
        for (String p : PLACEHOLDERS) if (name.contains("-" + p + ".")) return true;
        return false;
    }

    static File root(Context c) {
        File f = new File(Environment.getExternalStorageDirectory(), "Tidepool/art");
        try {
            if (Environment.isExternalStorageManager() && (f.isDirectory() || f.mkdirs())) {
                File readme = new File(f, "README.txt");
                if (!readme.exists()) write(readme, ("Tidepool's cover art cache. One folder per app; every version of an image\n"
                        + "is kept (kind-date-sha.ext), newest = current. square = OculusDB store cover\n"
                        + "(oculusdb.rui2015.me), oculusdb-*.json = its Store ID record; wide = Quest Games\n"
                        + "Optimizer's LauncherIcons (not fetched for now). Delete a folder to fetch that app again.\n").getBytes());
                return f;
            }
        } catch (Throwable ignored) { }
        File g = new File(c.getFilesDir(), "art");
        g.mkdirs();
        return g;
    }

    /** Keep OculusDB's record: the latest raw response, plus a versioned file of the stable mapping fields. */
    static void archiveRecord(File dir, byte[] raw, org.json.JSONObject o) {
        try {
            write(new File(dir, "oculusdb-raw.json"), raw);
            org.json.JSONObject m = new org.json.JSONObject();
            for (String k : MAP_FIELDS) if (o.has(k)) m.put(k, o.get(k));
            byte[] b = m.toString(1).getBytes("UTF-8");
            String sha = sha(b).substring(0, 8);
            File[] old = dir.listFiles((d, n) -> n.startsWith("oculusdb-2") && n.endsWith(".json"));
            if (old != null) for (File f : old) if (f.getName().contains("-" + sha + ".")) return;   // unchanged
            String name = "oculusdb-" + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date()) + "-" + sha + ".json";
            write(new File(dir, name), b);
            Log.i(TAG, "ART new OculusDB record " + dir.getName() + " -> " + name);
        } catch (Throwable t) { Log.w(TAG, "ART record " + dir.getName() + ": " + t); }
    }

    /** Newest cached file of this kind, or null. */
    static File current(File root, String pkg, String kind) {
        File[] fs = new File(root, pkg).listFiles((d, n) -> n.startsWith(kind + "-") && !n.endsWith(".part") && !placeholder(n));
        if (fs == null || fs.length == 0) return null;
        Arrays.sort(fs, (a, b) -> b.getName().compareTo(a.getName()));
        return fs[0];
    }

    /** Checks the source if due; returns true if a new version was saved. Network thread only. */
    static boolean refresh(File root, String pkg, String kind) {
        File dir = new File(root, pkg);
        File checked = new File(dir, kind + ".checked"), missing = new File(dir, kind + ".missing");
        long now = System.currentTimeMillis();
        long last = checked.exists() ? checked.lastModified() : 0;
        if (now - last < (missing.exists() ? RECHECK_MISSING : RECHECK)) return false;
        dir.mkdirs();
        byte[] img = null;
        try {
            if (kind.equals("wide")) {
                img = get("https://raw.githubusercontent.com/Anagan79Dev/LauncherIcons/main/meta_landscape/" + pkg + ".jpg");
            } else {
                byte[] js = get("https://oculusdb.rui2015.me/api/v1/packagename/" + pkg);
                if (js != null) {
                    org.json.JSONObject o = new org.json.JSONObject(new String(js, "UTF-8"));
                    if (o.length() > 0) archiveRecord(dir, js, o);
                    String link = o.optString("imageLink", "");
                    if (link.startsWith("/")) img = get("https://oculusdb.rui2015.me" + link);
                }
            }
        } catch (Throwable t) {
            Log.i(TAG, "ART " + kind + " " + pkg + ": " + t);
            return false;   // network trouble: try again next time, don't mark anything
        }
        try { write(checked, String.valueOf(now).getBytes()); checked.setLastModified(now); } catch (Throwable ignored) { }
        if (img == null || img.length < 200) {
            try { write(missing, new byte[0]); } catch (Throwable ignored) { }
            return false;
        }
        missing.delete();
        String sha;
        try { sha = sha(img); } catch (Exception e) { return false; }
        File cur = current(root, pkg, kind);
        if (cur != null && cur.getName().contains("-" + sha.substring(0, 8) + ".")) return false;   // unchanged
        String ext = (img[0] & 0xff) == 0x89 ? "png" : (img[0] == 'R' && img[8] == 'W') ? "webp" : "jpg";
        String name = kind + "-" + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date())
                + "-" + sha.substring(0, 8) + "." + ext;
        try {
            File part = new File(dir, name + ".part");
            write(part, img);
            part.renameTo(new File(dir, name));
            Log.i(TAG, "ART new " + kind + " " + pkg + " -> " + name + (cur != null ? " (kept " + cur.getName() + ")" : ""));
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "ART save " + pkg + ": " + t);
            return false;
        }
    }

    /** Body of a 200 response, null for 404/410; throws on other failures. */
    static byte[] get(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(15000);
        c.setRequestProperty("User-Agent", "Tidepool-launcher");
        int code = c.getResponseCode();
        if (code == 404 || code == 410) { c.disconnect(); return null; }
        if (code != 200) { c.disconnect(); throw new Exception("HTTP " + code); }
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] b = new byte[16384];
            for (int r; (r = in.read(b)) > 0; ) bo.write(b, 0, r);
            return bo.toByteArray();
        } finally { c.disconnect(); }
    }

    static String sha(byte[] b) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (byte x : MessageDigest.getInstance("SHA-256").digest(b)) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    static void write(File f, byte[] b) throws Exception {
        try (FileOutputStream fo = new FileOutputStream(f)) { fo.write(b); }
    }
}
