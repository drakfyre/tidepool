package com.jazzy.tidepool;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The back of a tile (hold a tile: it spins around, Jazzy 2026-12-06): a Favorite button plus version, dates, size,
 * where it came from, play time and calories. Facts are read off the GL thread; a fact we can't get is left out.
 */
class TileBack {
    static final int H = 768;
    /** The Favorite button in face fractions: left, top, right, bottom. */
    static final float[] BTN = {0.10f, 0.775f, 0.90f, 0.905f};

    String title = "", sub = "", pkg = "";
    final List<String[]> rows = new ArrayList<>();   // {name, value}

    static TileBack load(Context ctx, Apps.App app) {
        TileBack b = new TileBack();
        b.title = app.label;
        b.pkg = app.pkg;
        PackageManager pm = ctx.getPackageManager();
        JSONObject store = storeRecord(ArtCache.root(ctx), app.pkg);
        if (store != null) b.sub = store.optString("publisher_name", "").trim();
        PackageInfo pi = null;
        try { pi = pm.getPackageInfo(app.pkg, 0); } catch (Exception e) { Log.w(LauncherActivity.TAG, "BACK " + app.pkg + ": " + e); }
        if (pi != null) {
            String code = String.valueOf(pi.getLongVersionCode());
            String name = pi.versionName == null ? "" : pi.versionName.trim();
            b.row("Version", name.isEmpty() ? code : name.contains(code) ? name : name + " (" + code + ")");
            if (pi.lastUpdateTime > DATE_OK) b.row("Updated", date(pi.lastUpdateTime));
            if (pi.firstInstallTime > DATE_OK) b.row("Installed", date(pi.firstInstallTime));   // (system apps say 2009)
            b.row("Size", size(ctx, pi.applicationInfo));
            b.row("From", source(pm, pi));
        }
        b.row("Type", (app.vr ? "VR" : "2D panel") + genres(store));
        b.row("Played", played(ctx, app));
        if (Features.tracking(ctx)) {
            double[] k = Apps.burnByApp(ctx).get(app.pkg);
            if (k != null && k[0] >= 0.5) {
                double s = k[Apps.rateHead(ctx) ? 2 : 1];
                b.row("Burned", String.format(Locale.US, "%.0f kcal", k[0])
                        + (s >= Apps.RATE_MIN_ACTIVE_S ? String.format(Locale.US, ", %.1f/min", k[0] / (s / 60)) : ""));
            }
        }
        return b;
    }

    void row(String k, String v) { if (v != null && !v.isEmpty()) rows.add(new String[]{k, v}); }

    static final long DATE_OK = 1420070400000L;   // 2015: older = a system image placeholder
    static String date(long ms) { return new java.text.SimpleDateFormat("MMM d, yyyy", Locale.US).format(new java.util.Date(ms)); }

    static JSONObject storeRecord(File artRoot, String pkg) {
        try {
            File[] fs = new File(artRoot, pkg).listFiles((d, n) -> n.startsWith("oculusdb-2") && n.endsWith(".json"));
            if (fs == null || fs.length == 0) return null;
            java.util.Arrays.sort(fs, (x, y) -> y.getName().compareTo(x.getName()));
            return new JSONObject(new String(java.nio.file.Files.readAllBytes(fs[0].toPath()), "UTF-8"));
        } catch (Throwable t) { return null; }
    }

    static String genres(JSONObject store) {
        JSONArray g = store == null ? null : store.optJSONArray("genre_names");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; g != null && i < Math.min(2, g.length()); i++) sb.append(", ").append(g.optString(i));
        return sb.toString();
    }

    /** With usage access: app (APK + OBB) and data apart, as Android counts them. Without: just the APK files. */
    static String size(Context ctx, ApplicationInfo ai) {
        if (ai == null) return null;
        if (Permissions.usageAccess(ctx)) {
            try {
                android.app.usage.StorageStats s = ctx.getSystemService(android.app.usage.StorageStatsManager.class)
                        .queryStatsForPackage(ai.storageUuid, ai.packageName, android.os.Process.myUserHandle());
                long data = s.getDataBytes();   // (includes the cache)
                return bytes(s.getAppBytes()) + (data >= 1_000_000 ? " + " + bytes(data) + " data" : "");
            } catch (Throwable t) { Log.w(LauncherActivity.TAG, "BACK size " + ai.packageName + ": " + t); }
        }
        long n = ai.sourceDir == null ? 0 : new File(ai.sourceDir).length();
        if (ai.splitSourceDirs != null) for (String f : ai.splitSourceDirs) n += new File(f).length();
        return n > 0 ? bytes(n) + " APK" : null;
    }

    static String bytes(long n) {
        if (n >= 1_000_000_000L) return String.format(Locale.US, "%.1f GB", n / 1e9);
        if (n >= 10_000_000L) return String.format(Locale.US, "%.0f MB", n / 1e6);
        return String.format(Locale.US, "%.1f MB", n / 1e6);
    }

    static String source(PackageManager pm, PackageInfo pi) {
        if (pi.applicationInfo != null && (pi.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0) return "Built into the headset";
        String by = null;
        try { by = android.os.Build.VERSION.SDK_INT >= 30 ? pm.getInstallSourceInfo(pi.packageName).getInstallingPackageName()
                : pm.getInstallerPackageName(pi.packageName); } catch (Exception ignored) { }
        if ("com.oculus.ocms".equals(by)) return "Meta Store";
        if (by == null || by.contains("packageinstaller") || by.equals("com.android.shell")) return "Sideloaded";
        if (by.equals(pi.packageName)) return "Updates itself";
        try { return pm.getApplicationLabel(pm.getApplicationInfo(by, 0)).toString(); } catch (Exception e) { return by; }
    }

    /** "5.2 h this month, last Dec 3" with usage access; else Tidepool's own launch count. */
    static String played(Context ctx, Apps.App app) {
        SharedPreferences u = ctx.getSharedPreferences("usage", Context.MODE_PRIVATE);
        String k = app.pkg + "/" + app.cls;
        long last = u.getLong(k + ".t", 0), fg = 0;
        int n = u.getInt(k + ".n", 0);
        if (Permissions.usageAccess(ctx) && !Apps.SHELL.contains(app.pkg)) {
            try {
                android.app.usage.UsageStatsManager usm = ctx.getSystemService(android.app.usage.UsageStatsManager.class);
                long now = System.currentTimeMillis();
                android.app.usage.UsageStats y = usm.queryAndAggregateUsageStats(now - 365L * 86400_000L, now).get(app.pkg);
                android.app.usage.UsageStats m = usm.queryAndAggregateUsageStats(now - 30L * 86400_000L, now).get(app.pkg);
                if (y != null) last = Math.max(last, y.getLastTimeUsed());
                if (m != null) fg = m.getTotalTimeInForeground();
            } catch (Exception e) { Log.w(LauncherActivity.TAG, "BACK usage", e); }
        }
        String when = last > DATE_OK ? new java.text.SimpleDateFormat("MMM d", Locale.US).format(new java.util.Date(last)) : null;
        if (fg >= 60_000) return (fg >= 3600_000 ? String.format(Locale.US, "%.1f h", fg / 3600e3) : fg / 60_000 + " min")
                + " in 30 days" + (when != null ? ", last " + when : "");
        if (n > 0) return n + (n == 1 ? " launch" : " launches") + (when != null ? ", last " + when : "");
        return when != null ? "last " + when : null;
    }

    /** The whole back face. aspect = the tile's width / height. */
    Bitmap draw(int color, boolean fav, float aspect) {
        int W = Math.round(H * aspect);
        Bitmap bm = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bm);
        TextPaint p = new TextPaint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
        p.setShader(new LinearGradient(0, 0, 0, H, Apps.blend(color, 0xff10121c, 0.72f), Apps.blend(color, 0xff05060a, 0.88f), Shader.TileMode.CLAMP));
        c.drawRect(0, 0, W, H, p);
        p.setShader(null);
        float l = W * 0.10f, r = W * 0.90f, y = H * 0.145f;
        Typeface med = Typeface.create("sans-serif-medium", Typeface.NORMAL), reg = Typeface.create("sans-serif", Typeface.NORMAL);
        p.setTypeface(med);
        p.setColor(0xffffffff);
        float ts = H * 0.078f;
        p.setTextSize(ts);
        while (p.measureText(title) > r - l && ts > H * 0.056f) p.setTextSize(ts -= 1);
        text(c, p, title, l, y, r - l);
        p.setTypeface(reg);
        p.setTextSize(H * 0.042f);
        p.setColor(Apps.blend(color, 0xffffffff, 0.6f));
        y += H * 0.055f;
        text(c, p, sub.isEmpty() ? pkg : sub, l, y, r - l);
        p.setColor(0x40ffffff);
        y += H * 0.026f;
        c.drawRect(l, y, r, y + 2, p);
        // rows share the space down to the package name (or the button)
        boolean foot = !sub.isEmpty();
        float bottom = H * (foot ? 0.705f : 0.745f), step = Math.min(H * 0.07f, (bottom - y) / Math.max(1, rows.size()));
        float nameW = H * 0.205f;
        for (String[] kv : rows) {
            y += step;
            p.setTextSize(H * 0.047f);
            p.setColor(0xffb9b4d0);
            c.drawText(kv[0], l, y, p);
            p.setColor(0xfff7f4ff);
            float vs = H * 0.047f;
            while (p.measureText(kv[1]) > r - l - nameW && vs > H * 0.038f) p.setTextSize(vs -= 1);
            text(c, p, kv[1], l + nameW, y, r - l - nameW);
        }
        if (foot) {
            p.setTextSize(H * 0.032f);
            p.setColor(0xff9c97b5);
            text(c, p, pkg, l, H * 0.75f, r - l);
        }
        RectF b = new RectF(BTN[0] * W, BTN[1] * H, BTN[2] * W, BTN[3] * H);
        float rad = b.height() / 2;
        p.setColor(fav ? 0xffffd36b : 0x33ffffff);
        c.drawRoundRect(b, rad, rad, p);
        p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(4); p.setColor(0xffffd36b);
        c.drawRoundRect(b, rad, rad, p);
        p.setStyle(Paint.Style.FILL);
        p.setTypeface(med);
        p.setTextAlign(Paint.Align.CENTER);
        p.setTextSize(H * 0.06f);
        p.setColor(fav ? 0xff33220a : 0xffffe3a0);
        c.drawText(fav ? "★  Favorited" : "☆  Favorite", b.centerX(), b.centerY() + H * 0.021f, p);
        return bm;
    }

    static void text(Canvas c, TextPaint p, String s, float x, float y, float maxW) {
        c.drawText(TextUtils.ellipsize(s, p, maxW, TextUtils.TruncateAt.END).toString(), x, y, p);
    }
}
