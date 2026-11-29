package com.jazzy.tidepool;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.text.TextUtils;
import android.util.Log;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Every launchable app (2D LAUNCHER + Quest VR category), drawn into 256 px atlas cells. */
public class Apps {
    static final int CELL = 256, PAGE = 2048, PER_ROW = PAGE / CELL, PER_PAGE = PER_ROW * PER_ROW;

    static class App {
        String label, pkg, cls;
        String cat;                 // the MAIN category it was found under (launch with the same one)
        boolean vr, pinned;
        int color = 0xff6a7cff;     // average icon colour (tile glass tint, galaxy tint on hover)
        int page, cell;             // atlas position (a wide tile uses cell and cell+1)
        boolean wide;               // drawn from landscape art: a tile two columns wide
        boolean favCopy;            // the copy of a favorite shown at the top (the original stays in the full list)
        boolean rowBreak;           // start a new row here (the full list after the favorites)
        App favorite() {            // a copy for the favorites section: same art cell (star included), same app
            App c = new App();
            c.label = label; c.pkg = pkg; c.cls = cls; c.cat = cat; c.vr = vr; c.pinned = pinned;
            c.color = color; c.page = page; c.cell = cell; c.wide = wide; c.favCopy = true;
            return c;
        }
        ComponentName comp() { return new ComponentName(pkg, cls); }
    }

    final List<App> list = new ArrayList<>();
    final List<Bitmap> pages = new ArrayList<>();

    /** Builds the list and the atlas pages (call off the GL thread; takes a moment for ~100 apps). */
    // tile styles (switch in the panel corner): wide art first / square art first / classic icons
    static final int WIDE = 0, SQUARE = 1, ICONS = 2;

    // ---------------------------------------------------------------- sorting (favorites are also copied to the top, same order)
    static final int SORT_AZ = 0, SORT_RECENT = 1, SORT_MOST = 2, SORT_UPDATED = 3, SORT_INSTALLED = 4, SORT_KCAL = 5, SORT_RATE = 6;
    static final String[] SORT_NAMES = {"A to Z", "Recently used", "Most used", "Recently updated", "Recently installed",
            "\uD83D\uDD25 Total", "\uD83D\uDD25 Rate"};
    /** 🔥 Rate needs this much time (head or active, per {@link #rateHead}) in an app before its kcal/minute counts (a few seconds of flailing isn't a rate). */
    static final double RATE_MIN_ACTIVE_S = 180;
    /** 🔥 Rate = kcal per on-head minute (default, Jazzy 2026-11-29) or per ACTIVE minute (prefs ui rate_head=false). */
    static boolean rateHead(Context ctx) { return ctx.getSharedPreferences("ui", Context.MODE_PRIVATE).getBoolean("rate_head", true); }

    /**
     * All-time calories per package from the tracker's history.json (days.*.apps.<pkg>: kcal, active_s):
     * [kcal, active seconds, on-head seconds]. Days imported from CalHUD have no per-app data and add nothing.
     */
    static java.util.Map<String, double[]> burnByApp(Context ctx) {
        java.util.HashMap<String, double[]> out = new java.util.HashMap<>();
        org.json.JSONObject days = TrackerStore.read(ctx, TrackerStore.HISTORY).optJSONObject("days");
        if (days == null) return out;
        for (java.util.Iterator<String> d = days.keys(); d.hasNext(); ) {
            org.json.JSONObject apps = days.optJSONObject(d.next());
            apps = apps == null ? null : apps.optJSONObject("apps");
            if (apps == null) continue;
            for (java.util.Iterator<String> it = apps.keys(); it.hasNext(); ) {
                String pkg = it.next();
                org.json.JSONObject a = apps.optJSONObject(pkg);
                if (a == null) continue;
                double[] t = out.get(pkg);
                if (t == null) out.put(pkg, t = new double[3]);
                t[0] += a.optDouble("kcal", 0);
                t[1] += a.optDouble("active_s", 0);
                t[2] += a.optDouble("s", 0);
            }
        }
        return out;
    }

    /** Launches are counted by Tidepool itself (prefs "usage": key.t = last launch ms, key.n = count). */
    static void recordLaunch(Context ctx, App app) {
        android.content.SharedPreferences u = ctx.getSharedPreferences("usage", Context.MODE_PRIVATE);
        String k = app.pkg + "/" + app.cls;
        u.edit().putLong(k + ".t", System.currentTimeMillis()).putInt(k + ".n", u.getInt(k + ".n", 0) + 1).apply();
    }

    /** Horizon shell packages that Android always reports as in use (Library (classic), Meta Horizon Shell). */
    static final java.util.Set<String> SHELL = new java.util.HashSet<>(java.util.Arrays.asList("com.oculus.vrshell", "com.oculus.systemux"));

    static void sortList(Context ctx, PackageManager pm, List<App> list) {
        final int mode = ctx.getSharedPreferences("ui", Context.MODE_PRIVATE).getInt("sort", SORT_AZ);
        android.content.SharedPreferences u = ctx.getSharedPreferences("usage", Context.MODE_PRIVATE);
        // With usage access (gear menu > Permissions), Android's own records count every app opened from
        // anywhere: last used (past year) and foreground time (past 30 days). Without it, only launches from Tidepool.
        java.util.Map<String, android.app.usage.UsageStats> year = null, month = null;
        if ((mode == SORT_RECENT || mode == SORT_MOST) && Permissions.usageAccess(ctx)) {
            try {
                android.app.usage.UsageStatsManager usm = ctx.getSystemService(android.app.usage.UsageStatsManager.class);
                long now = System.currentTimeMillis();
                if (mode == SORT_RECENT) year = usm.queryAndAggregateUsageStats(now - 365L * 86400_000L, now);
                else month = usm.queryAndAggregateUsageStats(now - 30L * 86400_000L, now);
            } catch (Exception e) { Log.w(LauncherActivity.TAG, "usage stats", e); }
        }
        java.util.Map<String, double[]> burn = mode == SORT_KCAL || mode == SORT_RATE ? burnByApp(ctx) : null;
        final int rateIdx = rateHead(ctx) ? 2 : 1;
        final java.util.HashMap<App, Long> key = new java.util.HashMap<>();
        for (App a : list) {
            String k = a.pkg + "/" + a.cls;
            long v = 0;
            if (mode == SORT_RECENT) {
                v = u.getLong(k + ".t", 0);
                android.app.usage.UsageStats s = year != null && !SHELL.contains(a.pkg) ? year.get(a.pkg) : null;
                if (s != null) v = Math.max(v, s.getLastTimeUsed());
            } else if (mode == SORT_MOST) {
                android.app.usage.UsageStats s = month != null ? month.get(a.pkg) : null;
                // Horizon's shell packages are "in use" all the time (they draw home + panels): their own
                // numbers are meaningless, so they only count Tidepool launches (a tiny value: they sort low)
                v = month != null && !SHELL.contains(a.pkg) ? (s != null ? s.getTotalTimeInForeground() : 0) : u.getInt(k + ".n", 0);
            }
            else if (mode == SORT_UPDATED) { try { v = pm.getPackageInfo(a.pkg, 0).lastUpdateTime; } catch (Exception ignored) { } }
            else if (mode == SORT_INSTALLED) { try { v = pm.getPackageInfo(a.pkg, 0).firstInstallTime; } catch (Exception ignored) { } }
            else if (burn != null) {
                double[] b = burn.get(a.pkg);
                if (b == null) v = 0;
                else if (mode == SORT_KCAL) v = Math.round(b[0] * 100);   // centi-kcal
                // kcal per head/active minute (x1000); apps with too little time go after every rated app, by total
                else v = b[rateIdx] >= RATE_MIN_ACTIVE_S ? 1_000_000_000L + Math.round(b[0] / (b[rateIdx] / 60) * 1000) : Math.round(b[0] * 100);
            }
            key.put(a, v);
        }
        Collections.sort(list, (x, y) -> {
            if (mode != SORT_AZ) { int c = Long.compare(key.get(y), key.get(x)); if (c != 0) return c; }   // biggest first
            return x.label.compareToIgnoreCase(y.label);
        });
    }
    static final float WIDE_ASPECT = (1 + Pool.SIZE_K) / Pool.SIZE_K;   // two columns + the gap between

    /**
     * Meta's own Library hides these (Jazzy: hide what isn't on Meta's launcher). Copied from Horizon's SystemUX
     * (class next to the 'library_system_app' tag, v2.x on Fathom 2026-11-27): setup/NUX screens, stubs and
     * services that still have a launcher entry. Keep it in sync if Meta adds more.
     */
    static final Set<String> META_HIDDEN = new HashSet<>(java.util.Arrays.asList(
        "com.android.intentresolver", "com.android.managedprovisioning", "com.android.permissioncontroller",
        "com.android.settings", "com.facebook.horizon", "com.meta.handseducationmodule", "com.meta.pclinkservice.server",
        "com.meta.rl.trust.service", "com.meta.surfacetypingnux", "com.oculus.assistant", "com.oculus.extrapermissions",
        "com.oculus.eyetrackingnux", "com.oculus.firsttimenux", "com.oculus.guardian", "com.oculus.guardiansetup",
        "com.oculus.identitymanagement.service", "com.oculus.integrity", "com.oculus.metacam", "com.oculus.mrds",
        "com.oculus.os.clearactivity", "com.oculus.os.qrcodereader", "com.oculus.os.voidactivity",
        "com.oculus.os.vrlockscreen", "com.oculus.os.vrusb", "com.oculus.prescriptionlens", "com.oculus.q4b.mdm",
        "com.oculus.q4bservice", "com.oculus.systempermissions", "com.oculus.systemux", "com.oculus.vralertservice",
        "com.oculus.vrshell", "com.oculus.xrstreamingclient",
        // ours (Jazzy): helper apps with nothing to show
        "com.termux.api", "com.termux.boot"));

    /**
     * The part of META_HIDDEN that really opens something when Tidepool starts it (tested on Fathom 2026-11-27, from
     * Tidepool itself: Link (xrstreamingclient), the hands tutorial, Guardian setup, Termux:API / Termux:Boot info
     * screens). (System utilities = Meta's Files + a Clock activity; it isn't on Meta's list, so it always shows.) Everything else on the list was refused (not exported / needs a system
     * permission: Android Settings, QR reader, clear/void stubs, PC link service) or was never seen on a headset.
     */
    static final Set<String> META_LAUNCHABLE = new HashSet<>(java.util.Arrays.asList(
        "com.oculus.metacam",   // Camera: opens the sharing panel (the new Camera is a SystemUX overlay apps can't open)
        "com.oculus.xrstreamingclient", "com.meta.handseducationmodule",
        "com.oculus.guardiansetup", "com.termux.api", "com.termux.boot"));

    /** Gear menu > Tiles > Hide system apps: 0 = all on META_HIDDEN (default), 1 = only the unlaunchable ones, 2 = none. */
    static final int HIDE_ALL = 0, HIDE_UNLAUNCHABLE = 1, HIDE_NONE = 2;
    static int hideMode(Context c) {
        SharedPreferences ui = c.getSharedPreferences("ui", Context.MODE_PRIVATE);
        if (ui.contains("hide_mode")) return ui.getInt("hide_mode", HIDE_ALL);
        return ui.getBoolean("hide_sys", true) ? HIDE_ALL : HIDE_NONE;   // 0.9.7's Hide / Show switch
    }
    static boolean hidden(int mode, String pkg) {
        if (mode == HIDE_NONE || !META_HIDDEN.contains(pkg)) return false;
        return mode == HIDE_ALL || !META_LAUNCHABLE.contains(pkg);
    }

    static Apps load(Context ctx) {
        long t0 = System.currentTimeMillis();
        Apps a = new Apps();
        PackageManager pm = ctx.getPackageManager();
        SharedPreferences pins = ctx.getSharedPreferences("pins", Context.MODE_PRIVATE);
        Set<String> seen = new HashSet<>();
        int hideMode = hideMode(ctx);
        List<Object[]> found = new ArrayList<>();   // {ResolveInfo, vr, category}
        // INFO: older Quest VR games (Oculus Mobile SDK era, e.g. Until You Fall, Vader Immortal 2) mark their
        // main activity MAIN + INFO instead of LAUNCHER or the VR category. Meta's own system stubs use INFO too,
        // so only non-system apps count there (the classic Library is added on its own below).
        for (String cat : new String[]{"com.oculus.intent.category.VR", Intent.CATEGORY_LAUNCHER, Intent.CATEGORY_INFO}) {
            boolean info = cat.equals(Intent.CATEGORY_INFO);
            Intent q = new Intent(Intent.ACTION_MAIN).addCategory(cat);
            for (ResolveInfo ri : pm.queryIntentActivities(q, 0)) {
                ActivityInfo ai = ri.activityInfo;
                if (ai.packageName.equals(ctx.getPackageName())) continue;
                if (info && (ai.applicationInfo.flags & (ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0) continue;
                if (!seen.add(ai.packageName)) continue;   // one tile per app (VR entry wins)
                if (hidden(hideMode, ai.packageName)) continue;
                found.add(new Object[]{ri, !cat.equals(Intent.CATEGORY_LAUNCHER), cat});
            }
        }
        // the classic pre-Navigator library (Meta tagged it INFO, not LAUNCHER); Jazzy likes it
        Intent lib = new Intent(Intent.ACTION_MAIN).setComponent(
                new ComponentName("com.oculus.systemux", "com.oculus.panelapp.library.LibraryActivity"));
        List<ResolveInfo> libs = pm.queryIntentActivities(lib, 0);
        ResolveInfo libRi = libs.isEmpty() ? null : libs.get(0);

        java.io.File artRoot = ArtCache.root(ctx);
        for (Object[] f : found) {
            ResolveInfo ri = (ResolveInfo) f[0];
            App app = new App();
            app.pkg = ri.activityInfo.packageName;
            app.cls = ri.activityInfo.name;
            app.vr = (Boolean) f[1];
            if (f.length > 2) app.cat = (String) f[2];
            CharSequence l = ri.loadLabel(pm);
            app.label = l == null ? "" : l.toString().trim();
            if (looksLikeClass(app.label)) {   // no activity label: try the app's, else hide system stubs
                CharSequence al = ri.activityInfo.applicationInfo.loadLabel(pm);
                app.label = al == null ? "" : al.toString().trim();
                if (looksLikeClass(app.label)) {
                    if (app.pkg.startsWith("com.oculus.") || app.pkg.startsWith("com.meta.")) continue;
                    String store = storeName(artRoot, app.pkg);   // e.g. Vader Immortal 2's APK label is its package name
                    String[] seg = app.pkg.split("\\.");
                    app.label = store != null ? store : seg[seg.length - 1];
                }
            }
            if (app.label.indexOf(' ') < 0) {   // "UntilYouFall" -> the Store's "Until You Fall" (same letters only)
                String store = storeName(artRoot, app.pkg);
                if (store != null && squash(store).equals(squash(app.label))) app.label = store;
            }
            app.pinned = pins.getBoolean(app.pkg + "/" + app.cls, false);
            a.list.add(app);
        }
        // Two tiles, one name (STRIDE: Fates' APK calls itself plain "STRIDE"): those take their longer Store name.
        // Only on a clash, so short names like "Startenders" don't grow into full Store titles.
        java.util.HashMap<String, Integer> names = new java.util.HashMap<>();
        for (App x : a.list) names.merge(x.label.toLowerCase(java.util.Locale.ROOT), 1, Integer::sum);
        for (App x : a.list) {
            if (names.get(x.label.toLowerCase(java.util.Locale.ROOT)) < 2) continue;
            String store = storeName(artRoot, x.pkg);
            if (store != null && store.length() > x.label.length() && squash(store).startsWith(squash(x.label))) x.label = store;
        }
        if (libRi != null) {
            App app = new App();
            app.pkg = libRi.activityInfo.packageName;
            app.cls = libRi.activityInfo.name;
            app.label = "Library (classic)";
            app.pinned = pins.getBoolean(app.pkg + "/" + app.cls, false);
            a.list.add(app);
            found.add(new Object[]{libRi, false});
        }
        sortList(ctx, pm, a.list);
        // draw the cells in sorted order
        int style = ctx.getSharedPreferences("ui", Context.MODE_PRIVATE).getInt("style", WIDE);
        if (style == ICONS) style = SQUARE;   // no Icons-only mode any more: Store art + Fill / Small icon for the rest
        // Store-art mode, app without Store art: fill the tile with its icon like art (Jazzy's experiment) or the classic small icon
        boolean fillIcons = ctx.getSharedPreferences("ui", Context.MODE_PRIVATE).getBoolean("icon_fill", true);
        // OculusDB's "square" cover is sometimes another shape (STRIDE: Fates = a 1024x307 banner). By default such art
        // is ignored (the app gets its icon, Jazzy's pick); prefs ui "banner_wide" (no menu yet) turns wide ones into
        // wide tiles instead, fitted whole by drawArtCell.
        boolean bannerWide = ctx.getSharedPreferences("ui", Context.MODE_PRIVATE).getBoolean("banner_wide", false);
        Canvas c = null;
        int cursor = 0;   // next free cell, over all pages
        for (int i = 0; i < a.list.size(); i++) {
            App app = a.list.get(i);
            Bitmap art = null;
            if (style != ICONS) {
                String[] order = style == WIDE && ArtCache.WIDE_SOURCE ? new String[]{"wide", "square"} : new String[]{"square"};
                for (String kind : order) {
                    java.io.File f = ArtCache.current(artRoot, app.pkg, kind);
                    if (f == null) continue;
                    art = android.graphics.BitmapFactory.decodeFile(f.getPath());
                    if (art != null && !shapeOk(kind, art, bannerWide)) {
                        android.util.Log.i("Tidepool", "ART skip " + app.pkg + " " + kind + " " + art.getWidth() + "x" + art.getHeight());
                        art = null;
                    }
                    if (art != null) break;
                }
            }
            app.wide = art != null && art.getWidth() > art.getHeight() * 1.3f;
            int w = app.wide ? 2 : 1;
            if (cursor % PER_ROW + w > PER_ROW) cursor += PER_ROW - cursor % PER_ROW;   // wide cells stay in one atlas row
            if (cursor / PER_PAGE >= a.pages.size()) {
                Bitmap pg = Bitmap.createBitmap(PAGE, PAGE, Bitmap.Config.ARGB_8888);
                a.pages.add(pg);
            }
            app.page = cursor / PER_PAGE;
            app.cell = cursor % PER_PAGE;
            cursor += w;
            c = new Canvas(a.pages.get(app.page));
            int cx0 = (app.cell % PER_ROW) * CELL, cy0 = (app.cell / PER_ROW) * CELL;
            if (art != null) { drawArtCell(c, app, art, cx0, cy0); art.recycle(); continue; }
            ResolveInfo ri = null;
            for (Object[] f : found) {
                ResolveInfo r = (ResolveInfo) f[0];
                if (r.activityInfo.packageName.equals(app.pkg) && r.activityInfo.name.equals(app.cls)) { ri = r; break; }
            }
            Drawable icon = null;
            try {
                if (ri != null && ri.getIconResource() != 0) icon = ri.loadIcon(pm);
                else if (ri != null && ri.activityInfo.applicationInfo.icon != 0) icon = ri.activityInfo.applicationInfo.loadIcon(pm);
            } catch (Throwable t) { Log.w(LauncherActivity.TAG, "icon " + app.pkg + ": " + t); }
            if (style != ICONS && fillIcons && icon != null) {
                Bitmap ib = null;
                try {
                    ib = Bitmap.createBitmap(CELL, CELL, Bitmap.Config.ARGB_8888);
                    Canvas ic = new Canvas(ib);
                    ic.drawColor(0xff10121c);            // under transparent icon corners
                    icon.setBounds(0, 0, CELL, CELL);
                    icon.draw(ic);
                } catch (Throwable t) { ib = null; }
                if (ib != null) { drawArtCell(c, app, ib, cx0, cy0); ib.recycle(); continue; }
            }
            drawCell(c, app, icon, cx0, cy0);
        }
        // favorites: copies at the top in the same (sort-mode) order; the originals stay in the full list,
        // which then starts on a new row
        List<App> favs = new ArrayList<>();
        for (App x : a.list) if (x.pinned) favs.add(x.favorite());
        if (!favs.isEmpty()) {
            a.list.get(0).rowBreak = true;
            a.list.addAll(0, favs);
        }
        try (java.io.FileWriter fw = new java.io.FileWriter(new java.io.File(ctx.getFilesDir(), "apps.txt"))) {
            for (App x : a.list) fw.write((x.favCopy ? "F " : x.pinned ? "* " : "  ") + (x.vr ? "VR " : "2D ") + x.label + "  " + x.pkg + "/" + x.cls + "\n");
        } catch (Exception ignored) { }
        Log.i(LauncherActivity.TAG, "APPS " + a.list.size() + " apps, " + a.pages.size() + " atlas pages, "
                + (System.currentTimeMillis() - t0) + " ms");
        return a;
    }

    /** Card face: glassy gradient in the icon's colour, the icon, the name. */
    static void drawCell(Canvas c, App app, Drawable icon, int x0, int y0) {
        // icon -> small bitmap to find its average (saturated) colour
        Bitmap ib = null;
        if (icon != null) {
            ib = Bitmap.createBitmap(160, 160, Bitmap.Config.ARGB_8888);
            Canvas ic = new Canvas(ib);
            icon.setBounds(0, 0, 160, 160);
            try { icon.draw(ic); } catch (Throwable t) { ib = null; }
        }
        if (ib != null) {
            Bitmap s = Bitmap.createScaledBitmap(ib, 16, 16, true);
            float r = 0, g = 0, b = 0, n = 0;
            for (int y = 0; y < 16; y++) for (int x = 0; x < 16; x++) {
                int p = s.getPixel(x, y);
                float al = Color.alpha(p) / 255f;
                float[] hsv = new float[3];
                Color.colorToHSV(p, hsv);
                float wgt = al * (0.25f + hsv[1]);   // favour saturated pixels
                r += Color.red(p) * wgt; g += Color.green(p) * wgt; b += Color.blue(p) * wgt; n += wgt;
            }
            if (n > 0) {
                float[] hsv = new float[3];
                Color.RGBToHSV((int) (r / n), (int) (g / n), (int) (b / n), hsv);
                hsv[1] = Math.min(1f, hsv[1] * 1.4f + 0.12f);
                hsv[2] = Math.max(0.55f, Math.min(0.95f, hsv[2] * 1.2f));
                app.color = Color.HSVToColor(hsv);
            }
        } else {   // letter tile: colour from the name
            float[] hsv = {Math.abs(app.label.hashCode() % 360), 0.55f, 0.85f};
            app.color = Color.HSVToColor(hsv);
        }
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        // card background: the tile mesh's face covers uv 0.04..0.96, so paint the whole cell
        int top = blend(app.color, 0xff10121c, 0.55f), bot = blend(app.color, 0xff05060a, 0.82f);
        p.setShader(new LinearGradient(x0, y0, x0, y0 + CELL, top, bot, Shader.TileMode.CLAMP));
        c.drawRect(x0, y0, x0 + CELL, y0 + CELL, p);
        p.setShader(null);
        // soft glow behind the icon
        p.setShader(new android.graphics.RadialGradient(x0 + CELL / 2f, y0 + CELL * 0.40f, CELL * 0.42f,
                (app.color & 0x00ffffff) | 0x66000000, 0x00000000, Shader.TileMode.CLAMP));
        c.drawRect(x0, y0, x0 + CELL, y0 + CELL, p);
        p.setShader(null);
        float is = CELL * 0.50f, ix = x0 + (CELL - is) / 2, iy = y0 + CELL * 0.14f;
        if (ib != null) {
            c.drawBitmap(ib, null, new RectF(ix, iy, ix + is, iy + is), p);
        } else {
            p.setColor(app.color);
            c.drawRoundRect(new RectF(ix, iy, ix + is, iy + is), is * 0.22f, is * 0.22f, p);
            p.setColor(0xffffffff);
            p.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
            p.setTextAlign(Paint.Align.CENTER);
            p.setTextSize(is * 0.62f);
            String letter = app.label.isEmpty() ? "?" : app.label.substring(0, 1).toUpperCase();
            c.drawText(letter, ix + is / 2, iy + is * 0.72f, p);
        }
        // name: one line, shrink to fit, then ellipsize
        p.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        p.setTextAlign(Paint.Align.CENTER);
        float ts = CELL * 0.105f, maxW = CELL * 0.84f;
        p.setTextSize(ts);
        while (p.measureText(app.label) > maxW && ts > CELL * 0.075f) { ts -= 1; p.setTextSize(ts); }
        android.text.TextPaint tp = new android.text.TextPaint(p);
        String name = TextUtils.ellipsize(app.label, tp, maxW, TextUtils.TruncateAt.END).toString();
        p.setColor(0xaa000000);
        c.drawText(name, x0 + CELL / 2f + 1.5f, y0 + CELL * 0.83f + 2, p);
        p.setColor(0xfff4f2ff);
        c.drawText(name, x0 + CELL / 2f, y0 + CELL * 0.83f, p);
        if (app.vr) {   // little VR badge, top-left
            p.setTextSize(CELL * 0.07f);
            p.setTextAlign(Paint.Align.LEFT);
            p.setColor(0x99ffffff);
            c.drawText("VR", x0 + CELL * 0.09f, y0 + CELL * 0.13f, p);
        }
        if (app.pinned) {   // pinned star, top-right
            p.setTextSize(CELL * 0.10f);
            p.setTextAlign(Paint.Align.RIGHT);
            p.setColor(0xffffd36b);
            c.drawText("★", x0 + CELL * 0.92f, y0 + CELL * 0.15f, p);
        }
    }

    /** Square art must be roughly square; wide art (or a banner, with banner_wide on) must be clearly wide. */
    static boolean shapeOk(String kind, Bitmap art, boolean bannerWide) {
        float a = art.getWidth() / (float) art.getHeight();
        if (a >= 1.3f) return kind.equals("wide") || bannerWide;
        return a >= 0.8f && a <= 1.25f;
    }

    /** Full-bleed cover art card: the art fills the face (cover-cropped to the tile's shape), name on a soft shade. */
    static void drawArtCell(Canvas c, App app, Bitmap art, int x0, int y0) {
        int cw = CELL * (app.wide ? 2 : 1);
        float faceAspect = app.wide ? WIDE_ASPECT : 1f;          // the cell gets stretched onto this shape
        float aw = art.getWidth(), ah = art.getHeight();
        float sw = aw, sh = aw / faceAspect;                      // crop of the art with the face's aspect
        if (sh > ah) { sh = ah; sw = ah * faceAspect; }
        android.graphics.Rect src = new android.graphics.Rect((int) ((aw - sw) / 2), (int) ((ah - sh) / 2),
                (int) ((aw + sw) / 2), (int) ((ah + sh) / 2));
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        float off = (aw / ah) / faceAspect;
        if (off > 1.2f || off < 1 / 1.2f) {
            // art far off the tile's shape (e.g. a 3.3:1 banner on a 2.1:1 tile): cropping would cut the logo, so show
            // it whole over a blurred, dimmed, cover-cropped copy of itself
            Bitmap tiny = Bitmap.createScaledBitmap(Bitmap.createBitmap(art, src.left, src.top, src.width(), src.height()),
                    Math.max(2, Math.round(12 * faceAspect)), 12, true);
            c.drawBitmap(tiny, null, new RectF(x0, y0, x0 + cw, y0 + CELL), p);
            p.setColor(0x59000000);
            c.drawRect(x0, y0, x0 + cw, y0 + CELL, p);
            p.setColor(0xff000000);
            float dw, dh;
            if (aw / ah > faceAspect) { dw = cw; dh = CELL * faceAspect / (aw / ah); }
            else { dh = CELL; dw = cw * (aw / ah) / faceAspect; }
            c.drawBitmap(art, null, new RectF(x0 + (cw - dw) / 2, y0 + (CELL - dh) / 2, x0 + (cw + dw) / 2, y0 + (CELL + dh) / 2), p);
        } else {
            c.drawBitmap(art, src, new RectF(x0, y0, x0 + cw, y0 + CELL), p);
        }
        // tile tint = the art's average colour
        Bitmap s = Bitmap.createScaledBitmap(art, 8, 8, true);
        float r = 0, g = 0, b = 0;
        for (int y = 0; y < 8; y++) for (int x = 0; x < 8; x++) { int q = s.getPixel(x, y); r += Color.red(q); g += Color.green(q); b += Color.blue(q); }
        float[] hsv = new float[3];
        Color.RGBToHSV((int) (r / 64), (int) (g / 64), (int) (b / 64), hsv);
        hsv[1] = Math.min(1f, hsv[1] * 1.3f + 0.1f); hsv[2] = Math.max(0.55f, Math.min(0.95f, hsv[2] * 1.2f));
        app.color = Color.HSVToColor(hsv);
        // shade + name along the bottom
        p.setShader(new LinearGradient(x0, y0 + CELL * 0.62f, x0, y0 + CELL, 0x00000000, 0xcc000000, Shader.TileMode.CLAMP));
        c.drawRect(x0, y0 + CELL * 0.62f, x0 + cw, y0 + CELL, p);
        p.setShader(null);
        p.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        p.setTextAlign(Paint.Align.CENTER);
        float ts = CELL * 0.095f, maxW = cw * 0.86f;
        p.setTextSize(ts);
        android.text.TextPaint tp = new android.text.TextPaint(p);
        String name = TextUtils.ellipsize(app.label, tp, maxW, TextUtils.TruncateAt.END).toString();
        p.setColor(0xcc000000);
        c.drawText(name, x0 + cw / 2f + 1.5f, y0 + CELL * 0.90f + 2, p);
        p.setColor(0xfff4f2ff);
        c.drawText(name, x0 + cw / 2f, y0 + CELL * 0.90f, p);
        if (app.pinned) {
            p.setTextSize(CELL * 0.10f);
            p.setTextAlign(Paint.Align.RIGHT);
            p.setColor(0xffffd36b);
            c.drawText("\u2605", x0 + cw - CELL * 0.07f, y0 + CELL * 0.15f, p);
        }
    }

    /** The Store display name from Tidepool's OculusDB record cache (newest mapping file), or null. */
    static String storeName(java.io.File artRoot, String pkg) {
        try {
            java.io.File[] fs = new java.io.File(artRoot, pkg).listFiles((d, n) -> n.startsWith("oculusdb-2") && n.endsWith(".json"));
            if (fs == null || fs.length == 0) return null;
            java.util.Arrays.sort(fs, (x, y) -> y.getName().compareTo(x.getName()));   // names start with the date
            byte[] b = java.nio.file.Files.readAllBytes(fs[0].toPath());
            org.json.JSONObject o = new org.json.JSONObject(new String(b, "UTF-8"));
            String n = o.optString("displayName", o.optString("display_name", "")).trim();
            return n.isEmpty() ? null : n;
        } catch (Throwable t) { return null; }
    }
    static String squash(String s) { return s.replaceAll("[^\\p{L}\\p{N}]", "").toLowerCase(java.util.Locale.ROOT); }

    static boolean looksLikeClass(String s) {
        return s.isEmpty() || (s.indexOf('.') > 0 && s.indexOf(' ') < 0);
    }

    static int blend(int a, int b, float t) {
        return Color.rgb((int) (Color.red(a) * (1 - t) + Color.red(b) * t),
                (int) (Color.green(a) * (1 - t) + Color.green(b) * t),
                (int) (Color.blue(a) * (1 - t) + Color.blue(b) * t));
    }
}
