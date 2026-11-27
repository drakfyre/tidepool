package com.jazzy.tidepool;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.os.Build;
import android.util.Log;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Self-updater (ported from CalHUD's). Tidepool's releases live on GitHub:
 *   https://github.com/drakfyre/tidepool/releases/latest/download/tidepool.json
 *   {"version_code": 10, "version_name": "0.9.1", "apk": "https://.../tidepool-0.9.1.apk", "sha256": "...", "notes": "..."}
 * (written by publish.sh). If version_code is newer than ours, the APK is downloaded to the cache,
 * its sha256 checked, and handed to PackageInstaller. Since Android 12 an app may update ITSELF
 * without a confirmation dialog (USER_ACTION_NOT_REQUIRED + UPDATE_PACKAGES_WITHOUT_USER_ACTION) once
 * "install unknown apps" is allowed for it; otherwise Android asks with a tap (UpdateReceiver).
 * PackageInstaller refuses a different signing key, so only our own builds can replace us.
 *
 * Checked 90 s after the resident service starts, then every 6 h, and from the gear menu.
 * adb: am broadcast -a com.jazzy.tidepool.TUNE -p com.jazzy.tidepool --ez update_check true
 *      [--es update_url URL] (test release; "" clears the override)
 */
final class Updater {
    static final String TAG = LauncherActivity.TAG;
    static final String URL_LATEST = "https://github.com/drakfyre/tidepool/releases/latest/download/tidepool.json";
    static final String CHANNEL = "updates";
    static final int NOTIFY_ID = 3;
    static final long PERIOD_MS = 6 * 3600_000L;
    private static volatile boolean busy;
    /** Called (any thread) whenever the status changes, so an open gear menu can refresh. */
    static volatile Runnable listener;

    /** Updater state in files/updater.json, shared by the panel and the ":tracker" process (which runs the
     *  periodic checks while tracking is on). Old installs' SharedPreferences "updater" is simply not used. */
    static SharedPreferences prefs(Context c) { return new FilePrefs(c, "updater"); }

    /** Is the panel open? (written by LauncherActivity on resume/pause; read by whichever process updates) */
    static boolean panelOpen(Context c) { return new FilePrefs(c, "panel").getBoolean("open", false); }

    static String url(Context c) {
        String o = prefs(c).getString("url_override", "");
        return !o.isEmpty() ? o : URL_LATEST;
    }

    /** Auto-update switch, in updater.json so the ":tracker" process sees changes (older builds kept it in
     *  the panel's "ui" prefs: used once as the starting value). */
    static boolean auto(Context c) {
        FilePrefs p = new FilePrefs(c, "updater");
        if (p.contains("auto")) return p.getBoolean("auto", true);
        return c.getSharedPreferences("ui", Context.MODE_PRIVATE).getBoolean("autoupdate", true);
    }

    static void setAuto(Context c, boolean on) {
        new FilePrefs(c, "updater").edit().putBoolean("auto", on).commit();
        c.getSharedPreferences("ui", Context.MODE_PRIVATE).edit().putBoolean("autoupdate", on).apply();
    }

    static long myVersion(Context c) {
        try { return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).getLongVersionCode(); }
        catch (PackageManager.NameNotFoundException e) { return 0; }
    }

    static String myVersionName(Context c) {
        try { return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName; }
        catch (PackageManager.NameNotFoundException e) { return "?"; }
    }

    static void status(Context c, String state, String latest, String message) {
        SharedPreferences.Editor e = prefs(c).edit().putString("state", state).putString("message", message == null ? "" : message);
        if (latest != null) e.putString("latest", latest);
        if (!"downloading".equals(state) && !"installing".equals(state)) e.putLong("checked_ms", System.currentTimeMillis());
        e.apply();
        Log.i(TAG, "UPDATE " + state + (latest != null ? " latest " + latest : "") + (message != null && !message.isEmpty() ? " " + message : ""));
        Runnable l = listener;
        if (l != null) l.run();
    }

    /** One line for the gear menu. */
    static String describe(Context c) {
        SharedPreferences p = prefs(c);
        String st = p.getString("state", ""), latest = p.getString("latest", ""), msg = p.getString("message", "");
        long at = p.getLong("checked_ms", 0);
        String when = at == 0 ? "" : " (" + android.text.format.DateUtils.getRelativeTimeSpanString(at, System.currentTimeMillis(), 60_000) + ")";
        switch (st) {
            case "checking": return "Checking…";
            case "up_to_date": return "Up to date" + when;
            case "downloading": return "Downloading " + latest + "… " + msg;
            case "installing": return "Installing " + latest + "…";
            case "needs_tap": return latest + " is ready: tap the notification to install";
            case "error": return "Last check failed" + when + ": " + msg;
            default: return "Not checked yet";
        }
    }

    /** Check (and install) on a background thread. beforeInstall runs just before installing. */
    static void checkAsync(Context ctx, Runnable beforeInstall) {
        final Context c = ctx.getApplicationContext();
        if (busy) return;
        busy = true;
        new Thread(() -> {
            try {
                check(c, beforeInstall);
            } catch (Exception e) {
                Log.w(TAG, "update check failed", e);
                status(c, "error", null, String.valueOf(e.getMessage()));
            } finally {
                busy = false;
            }
        }, "tidepool-updater").start();
    }

    private static void check(Context c, Runnable beforeInstall) throws Exception {
        status(c, "checking", null, "");
        JSONObject m = new JSONObject(new String(get(url(c), 256 * 1024), StandardCharsets.UTF_8));
        long latest = m.getLong("version_code");
        String latestName = m.optString("version_name", String.valueOf(latest));
        long mine = myVersion(c);
        if (latest <= mine) { status(c, "up_to_date", latestName, ""); return; }

        File apk = new File(c.getCacheDir(), "update.apk");
        status(c, "downloading", latestName, "0%");
        byte[] sha = download(m.getString("apk"), apk, pct -> status(c, "downloading", latestName, pct + "%"));
        String want = m.optString("sha256", "");
        if (!want.isEmpty() && !want.equalsIgnoreCase(hex(sha))) {
            apk.delete();
            throw new Exception("download corrupted (sha256 mismatch)");
        }
        // Android may fail to parse the archive here on Horizon OS (null); PackageInstaller still
        // refuses another package, another signing key or a downgrade.
        PackageInfo info = c.getPackageManager().getPackageArchiveInfo(apk.getPath(), 0);
        if (info != null && (!c.getPackageName().equals(info.packageName) || info.getLongVersionCode() <= mine)) {
            apk.delete();
            throw new Exception("downloaded file is " + info.packageName + " " + info.getLongVersionCode() + ", not a newer Tidepool");
        }
        if (beforeInstall != null) beforeInstall.run();
        status(c, "installing", latestName, "");
        install(c, apk, latestName);
    }

    interface Progress { void at(int pct); }

    private static HttpURLConnection open(String url) throws Exception {
        HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();   // follows GitHub's https redirects
        h.setConnectTimeout(20000);
        h.setReadTimeout(30000);
        h.setRequestProperty("User-Agent", "Tidepool-updater");
        h.setRequestProperty("Cache-Control", "no-cache");
        h.setInstanceFollowRedirects(true);
        int code = h.getResponseCode();
        if (code != 200) { h.disconnect(); throw new Exception("HTTP " + code + (code == 404 ? " (no release yet?)" : "")); }
        return h;
    }

    private static byte[] get(String url, int max) throws Exception {
        HttpURLConnection h = open(url);
        try (InputStream in = h.getInputStream()) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                if (out.size() > max) throw new Exception("response too large");
            }
            return out.toByteArray();
        } finally { h.disconnect(); }
    }

    private static byte[] download(String url, File to, Progress p) throws Exception {
        HttpURLConnection h = open(url);
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        long total = h.getContentLengthLong(), done = 0;
        int lastPct = -1;
        try (InputStream in = h.getInputStream(); OutputStream out = new FileOutputStream(to)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                md.update(buf, 0, n);
                done += n;
                int pct = total > 0 ? (int) (100 * done / total) : -1;
                if (pct >= lastPct + 10) { lastPct = pct; p.at(pct); }
            }
        } finally { h.disconnect(); }
        return md.digest();
    }

    private static void install(Context c, File apk, String versionName) throws Exception {
        PackageInstaller pi = c.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(c.getPackageName());
        params.setSize(apk.length());
        if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
        int id = pi.createSession(params);
        try (PackageInstaller.Session s = pi.openSession(id)) {
            try (InputStream in = new FileInputStream(apk); OutputStream out = s.openWrite("base.apk", 0, apk.length())) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                s.fsync(out);
            }
            Intent i = new Intent(c, UpdateReceiver.class).putExtra("version_name", versionName);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
            PendingIntent done = PendingIntent.getBroadcast(c, id, i, flags);
            Log.i(TAG, "UPDATE committing install session " + id + " for " + versionName);
            s.commit(done.getIntentSender());
        }
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    /** A notification about an update (tap = intent, or open Tidepool). */
    @SuppressWarnings("deprecation")
    static void notify(Context c, String text, PendingIntent tap) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "App updates", NotificationManager.IMPORTANCE_HIGH));
        if (tap == null) {
            Intent open = new Intent(c, LauncherActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            tap = PendingIntent.getActivity(c, 1, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        }
        Notification.Builder b = new Notification.Builder(c, CHANNEL)
                .setContentTitle("Tidepool")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setAutoCancel(true)
                .setContentIntent(tap)
                .setPriority(Notification.PRIORITY_MAX);
        nm.notify(NOTIFY_ID, b.build());
    }
}
