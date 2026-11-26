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
 *   kind "wide":   Anagan79Dev/LauncherIcons meta_landscape (what Quest Games Optimizer uses), 374x210
 *   kind "square": OculusDB store cover, 720x720
 * <kind>.checked = last check (ms), <kind>.missing = source has no art (rechecked weekly).
 */
public class ArtCache {
    static final String TAG = LauncherActivity.TAG;
    static final long RECHECK = 24 * 3600_000L, RECHECK_MISSING = 7 * 24 * 3600_000L;
    static final String[] KINDS = {"wide", "square"};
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
                        + "is kept (kind-date-sha.ext), newest = current. wide = LauncherIcons meta_landscape,\n"
                        + "square = OculusDB cover. Delete a folder to make Tidepool fetch that app again.\n").getBytes());
                return f;
            }
        } catch (Throwable ignored) { }
        File g = new File(c.getFilesDir(), "art");
        g.mkdirs();
        return g;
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
                    String link = new org.json.JSONObject(new String(js, "UTF-8")).optString("imageLink", "");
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
