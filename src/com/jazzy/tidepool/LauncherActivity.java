package com.jazzy.tidepool;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Color;
import android.opengl.GLSurfaceView;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.example.stereowindow.HeadTracker;

/**
 * Tidepool: a stereo launcher panel. Taps launch, drag or thumbstick scrolls the rolodex,
 * holding a tile turns it over (favorite button + app info). Debug: am broadcast -a com.jazzy.tidepool.TUNE -p com.jazzy.tidepool
 *   --ez debug true|false   --ez shot true   --ef tap_x F --ef tap_y F [--ez dry true]
 *   --ef hover_x F --ef hover_y F   --ef scroll F (rows)   --ez reload true
 */
public class LauncherActivity extends Activity {
    static final String TAG = "Tidepool";
    static final String ACTION = "com.jazzy.tidepool.TUNE";

    // Meta's runtime telemetry thread (OVR::RuntimeTel) in our process unbinds a service through the
    // PREVIOUS activity when the OpenXR instance is rebuilt for a new one; that context is already
    // destroyed, so unbindService throws and the whole app died (close panel -> reopen = crash,
    // also the boot-start test). Let just that thread end instead.
    static {
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((th, e) -> {
            if (th.getName().startsWith("OVR::") && e instanceof IllegalArgumentException
                    && String.valueOf(e.getMessage()).startsWith("Service not registered")) {
                Log.w(TAG, "ignored runtime telemetry crash on " + th.getName() + ": " + e.getMessage());
                return;
            }
            if (prev != null) prev.uncaughtException(th, e);
        });
    }

    GLSurfaceView gl;
    Pool pool;
    TextView status;
    volatile boolean resumed = false;
    boolean debug = false;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        log("onCreate " + getIntent());
        Device.applyDefaults(this);   // Quest 2: Effects start Off (once)
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        gl = new GLSurfaceView(this);
        gl.setEGLContextClientVersion(3);
        gl.setEGLConfigChooser(8, 8, 8, 8, 24, 0);
        gl.setPreserveEGLContextOnPause(true);
        pool = new Pool();
        pool.act = this;
        sounds = new Sounds(this);
        applySettings();
        gl.setRenderer(pool);
        root.addView(gl);
        tracker = new TrackerScreen(this, root);   // over the water, under the top buttons and the gear menu
        status = new TextView(this);
        status.setTextColor(0xffffffff);
        status.setTextSize(12);
        status.setBackgroundColor(0x88000000);
        status.setPadding(12, 6, 12, 6);
        status.setVisibility(View.GONE);
        root.addView(status, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        // tile style switch, top-right corner: Wide art -> Square art -> Icons
        styleBtn = new TextView(this);
        styleBtn.setTextColor(0xfff4e8ff);
        styleBtn.setTextSize(13);
        styleBtn.setPadding(13, 8, 13, 10);
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setColor(0x6633264f); bg.setCornerRadius(40); bg.setStroke(2, 0x99ffb3d9);
        styleBtn.setBackground(bg);
        styleBtn.setOnClickListener(v -> menu.toggle());   // the gear: settings menu (art style lives in there now)
        FrameLayout.LayoutParams sl = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT, android.view.Gravity.TOP | android.view.Gravity.END);
        sl.setMargins(0, 44, 48, 0);
        root.addView(styleBtn, sl);
        updateStyleBtn();
        // background switch, top-left corner: Auto (sea unless Fathom is in passthrough) -> Room -> Sea
        bgBtn = new TextView(this);
        bgBtn.setTextColor(0xfff4e8ff);
        bgBtn.setTextSize(13);
        bgBtn.setPadding(13, 8, 13, 10);
        android.graphics.drawable.GradientDrawable bg2 = new android.graphics.drawable.GradientDrawable();
        bg2.setColor(0x6624405f); bg2.setCornerRadius(40); bg2.setStroke(2, 0x9980e0ff);
        bgBtn.setBackground(bg2);
        bgBtn.setOnClickListener(v -> setBg((bgMode() + 1) % 3));
        FrameLayout.LayoutParams bl = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT, android.view.Gravity.TOP | android.view.Gravity.START);
        bl.setMargins(48, 44, 0, 0);
        root.addView(bgBtn, bl);
        // calorie pill, top centre (launcher + tracking): today's kcal, opens the tracker
        kcalBtn = new TextView(this);
        kcalBtn.setTextColor(0xfff4e8ff);
        kcalBtn.setTextSize(13);
        kcalBtn.setPadding(13, 8, 13, 10);
        android.graphics.drawable.GradientDrawable bg3 = new android.graphics.drawable.GradientDrawable();
        bg3.setColor(0x664f2640); bg3.setCornerRadius(40); bg3.setStroke(2, 0x99ff7fbf);
        kcalBtn.setBackground(bg3);
        kcalBtn.setOnClickListener(v -> { if (tracker.open) closeTracker(); else openTracker(); });
        FrameLayout.LayoutParams kl = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT, android.view.Gravity.TOP | android.view.Gravity.CENTER_HORIZONTAL);
        kl.setMargins(0, 44, 0, 0);
        root.addView(kcalBtn, kl);
        kcalBtn.post(kcalTick);
        updateBgBtn();
        menu = new SettingsMenu(this, root);
        buildSortBar(root);
        setContentView(root);

        if (!Device.roomView(this)) bgBtn.setVisibility(View.GONE);   // Quest 2: sea only, no Auto/Room/Sea button
        else if (checkSelfPermission("android.permission.CAMERA") != 0
                || checkSelfPermission("horizonos.permission.HEADSET_CAMERA") != 0)
            requestPermissions(new String[]{"android.permission.CAMERA", "horizonos.permission.HEADSET_CAMERA"}, 1);

        gl.getHolder().addCallback(new SurfaceHolder.Callback() {
            public void surfaceCreated(SurfaceHolder h) { applyStereo(); }
            public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) { }
            public void surfaceDestroyed(SurfaceHolder h) { }
        });
        applyStereo();
        gl.setOnTouchListener(touch);
        gl.setOnHoverListener((v, e) -> {
            if (evLog) logEv("hover", e);
            int a = e.getActionMasked();
            if (a == MotionEvent.ACTION_HOVER_EXIT) { pool.hoverFx = -1; return true; }
            pool.hoverFy = e.getY() / Math.max(1, v.getHeight());
            pool.hoverFx = e.getX() / Math.max(1, v.getWidth());
            return true;
        });
        gl.setOnGenericMotionListener((v, e) -> {   // thumbstick / wheel = scroll the rolodex
            if (evLog) logEv("generic", e);
            if (e.getActionMasked() != MotionEvent.ACTION_SCROLL) return false;
            final float d = e.getAxisValue(MotionEvent.AXIS_VSCROLL);
            if (d == 0) return false;
            gl.queueEvent(() -> pool.wheel(d));
            return true;
        });
        reloadApps();
        IntentFilter pf = new IntentFilter();
        pf.addAction(Intent.ACTION_PACKAGE_ADDED);
        pf.addAction(Intent.ACTION_PACKAGE_REMOVED);
        // (not PACKAGE_CHANGED: system services toggle components about once a minute)
        pf.addDataScheme("package");
        registerReceiver(pkgs, pf);
        registerReceiver(tune, new IntentFilter(ACTION), Context.RECEIVER_EXPORTED);
        HeadTracker.start(this);
        gl.postDelayed(statusTick, 500);
        // open at the saved default size (gear menu: save / reset). The old auto-remembered size becomes it once.
        final View decor = getWindow().getDecorView();
        decor.post(() -> {
            android.content.SharedPreferences ui = getSharedPreferences("ui", MODE_PRIVATE);
            if (!ui.contains("def_w") && ui.getInt("win_w", 0) > 0)
                ui.edit().putInt("def_w", ui.getInt("win_w", 0)).putInt("def_h", ui.getInt("win_h", 0)).remove("win_w").remove("win_h").apply();
            int sw = ui.getInt("def_w", 0), sh = ui.getInt("def_h", 0);
            log("SIZE at start " + decor.getWidth() + "x" + decor.getHeight() + (sw > 0 ? ", saved " + sw + "x" + sh : ", none saved"));
            if (sw > 200 && sh > 200 && (Math.abs(decor.getWidth() - sw) > 4 || Math.abs(decor.getHeight() - sh) > 4))
                requestResize(sw, sh);
            decor.postDelayed(() -> sizeWatch = true, 2500);   // ignore the launch/restore settling
        });
        decor.addOnLayoutChangeListener((v, l, t2, r, b2, ol, ot, or, ob) -> {
            if (!sizeWatch || (r - l == or - ol && b2 - t2 == ob - ot)) return;
            decor.removeCallbacks(saveSize);
            // (no auto-save any more: "Save current size" in the gear menu)
        });
    }

    // ---------------------------------------------------------------- touch: tap / drag / long-press
    final View.OnTouchListener touch = new View.OnTouchListener() {
        float sx, sy, ly; boolean moved; long t0;
        // recent (time, y) samples for the fling: velocity from the events' own timestamps, NOT per rendered frame
        // (several events can land in one frame), and the last 35 ms before lift-off ignored (a hand pulling away
        // from the panel can slip). Suspected cause of the "settles on completely different tiles" jump.
        final long[] st = new long[48]; final float[] sy2 = new float[48]; int sn = 0;
        void sample(MotionEvent e) {
            for (int h = 0; h < e.getHistorySize(); h++) put(e.getHistoricalEventTime(h), e.getHistoricalY(h));
            put(e.getEventTime(), e.getY());
        }
        void put(long t, float y) { st[sn % 48] = t; sy2[sn % 48] = y; sn++; }
        /** px per second over ~[up-135 ms, up-35 ms]; 0 if not enough samples. */
        float flingV(long up) {
            int a = -1, b = -1;
            for (int k = sn - 1; k >= Math.max(0, sn - 48); k--) {
                long t = st[k % 48];
                if (a < 0 && up - t >= 35) a = k;
                if (a >= 0 && st[a % 48] - t >= 100) { b = k; break; }
                if (a >= 0) b = k;
            }
            if (a < 0 || b < 0 || a == b) return 0;
            long dt = st[a % 48] - st[b % 48];
            return dt < 20 ? 0 : (sy2[a % 48] - sy2[b % 48]) * 1000f / dt;
        }
        public boolean onTouch(View v, MotionEvent e) {
            if (evLog) logEv("touch", e);
            final float fx = e.getX() / Math.max(1, v.getWidth()), fy = e.getY() / Math.max(1, v.getHeight());
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    sx = e.getX(); sy = ly = e.getY(); moved = false; t0 = e.getEventTime(); sn = 0; sample(e);
                    pool.hoverFx = -1;
                    gl.queueEvent(() -> pool.press(fx, fy));
                    v.postDelayed(longPress, 650);
                    return true;
                case MotionEvent.ACTION_MOVE:
                    sample(e);
                    if (longFired && pool.card >= 0) return true;   // still holding the tile it just turned over: a shaky hand isn't a drag
                    if (!moved && Math.hypot(e.getX() - sx, e.getY() - sy) > 14) {
                        moved = true;
                        v.removeCallbacks(longPress);
                        gl.queueEvent(() -> { pool.dragging = true; pool.release(false); });
                    }
                    if (moved) {
                        final float dy = (e.getY() - ly) / Math.max(1, v.getHeight());
                        gl.queueEvent(() -> pool.dragBy(dy));
                    }
                    ly = e.getY();
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    v.removeCallbacks(longPress);
                    final boolean tap = !moved && !longFired && e.getActionMasked() == MotionEvent.ACTION_UP;
                    longFired = false;
                    if (moved) {
                        final float vy = e.getActionMasked() == MotionEvent.ACTION_UP ? flingV(e.getEventTime()) / Math.max(1, v.getHeight()) : 0;
                        gl.queueEvent(() -> pool.dragEnd(vy));
                    }
                    else gl.queueEvent(() -> pool.release(tap));
                    return true;
            }
            return false;
        }
    };
    boolean longFired = false;
    volatile boolean evLog = false;   // --ez evlog true: log every input event (debugging hand / direct touch)

    void logEv(String kind, MotionEvent e) {
        StringBuilder sb = new StringBuilder("EV ").append(kind).append(' ').append(MotionEvent.actionToString(e.getAction()))
                .append(" src=0x").append(Integer.toHexString(e.getSource())).append(" dev=").append(e.getDeviceId())
                .append(" n=").append(e.getPointerCount()).append(" btn=").append(e.getButtonState());
        for (int k = 0; k < e.getPointerCount(); k++)
            sb.append(String.format(" [id%d tool%d %.0f,%.0f p%.2f]", e.getPointerId(k), e.getToolType(k), e.getX(k), e.getY(k), e.getPressure(k)));
        if (e.getActionMasked() == MotionEvent.ACTION_SCROLL) sb.append(" vs=").append(e.getAxisValue(MotionEvent.AXIS_VSCROLL));
        sb.append(" t=").append(e.getEventTime() % 100000);
        Log.i(TAG, sb.toString());
    }

    /** Hold a tile: it spins around to its back (Favorite button + version etc., TileBack). */
    final Runnable longPress = () -> {
        if (pool.card >= 0) return;   // already turned over: a slow press there is still a tap
        longFired = true;
        gl.queueEvent(() -> pool.openCard(pool.pressed));
    };

    void setPinned(Apps.App app, boolean pin) {
        String key = app.pkg + "/" + app.cls;
        getSharedPreferences("pins", MODE_PRIVATE).edit().putBoolean(key, pin).apply();
        log((pin ? "PIN " : "UNPIN ") + key);
        reloadApps();
    }

    // ---------------------------------------------------------------- apps
    Thread loader;

    void reloadApps() {
        if (!Features.launcher(this)) { pool.pending = new Apps(); return; }   // launcher off: no tiles, no app scan
        if (loader != null && loader.isAlive()) { reloadAgain = true; return; }
        loader = new Thread(() -> {
            do {
                reloadAgain = false;
                try { pool.pending = Apps.load(this); }
                catch (Throwable t) { Log.e(TAG, "APPS load failed", t); }
            } while (reloadAgain);
        }, "apps");
        loader.start();
    }
    volatile boolean reloadAgain = false;

    final BroadcastReceiver pkgs = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            log("PKG " + i.getAction() + " " + i.getData());
            gl.removeCallbacks(reloadSoon);          // system apps change in bursts: reload once
            gl.postDelayed(reloadSoon, 1500);
        }
    };

    final Runnable reloadSoon = this::reloadApps;

    // ---------------------------------------------------------------- tile style + cover art
    TextView styleBtn;
    static final String[] STYLE_NAMES = {"\u25AD  Wide art", "\u25A2  Square art", "\u25C7  Icons"};

    int style() {
        int s = getSharedPreferences("ui", MODE_PRIVATE).getInt("style", Apps.SQUARE);
        if (s == Apps.ICONS) return Apps.SQUARE;   // Icons-only mode was removed
        return s == Apps.WIDE && !ArtCache.WIDE_SOURCE ? Apps.SQUARE : s;   // no wide art source for now
    }

    void setStyle(int st) {
        getSharedPreferences("ui", MODE_PRIVATE).edit().putInt("style", st).commit();
        updateStyleBtn();
        log("STYLE " + STYLE_NAMES[st]);
        gl.queueEvent(pool::holdForReload);   // sink and stay under until the reload lands   // sink, then rise in the new style
        reloadApps();
    }

    void updateStyleBtn() { styleBtn.setText("\u2699"); styleBtn.setTextSize(17); }

    // ---------------------------------------------------------------- background: room or sea
    // Fathom's own passthrough state: MrSystemService's dump has "[color:passthrough] ... Running:1" while
    // the home is in passthrough and Running:0 in a virtual environment (verified 2026-11-26 both ways, and
    // not affected by our own Camera2 use). SurfaceFlinger's ovrState says the same but needs DUMP.
    TextView bgBtn;
    static final String[] BG_NAMES = {"Auto", "\u25D0  Room", "\uD83D\uDC20  Sea"};
    volatile int ptState = -1;       // debounced: 1 passthrough, 0 virtual environment, -1 unknown
    volatile int fakePt = -2;        // test: pretend the reading is this (-2 = real)
    volatile boolean ptRun = false;
    Thread ptThread;
    String ptErr = null;

    int bgMode() { return Device.roomView(this) ? getSharedPreferences("ui", MODE_PRIVATE).getInt("bg", 0) : 2; }   // Quest 2: sea only

    void setBg(int m) {
        getSharedPreferences("ui", MODE_PRIVATE).edit().putInt("bg", m).commit();
        log("BG " + BG_NAMES[m]);
        applyBg();
    }

    boolean seaNow() { int m = bgMode(); return m == 2 || (m == 0 && ptState == 0); }

    void updateBgBtn() {
        int m = bgMode();
        bgBtn.setText(m == 0 ? (seaNow() ? "\uD83D\uDC20  Auto" : "\u25D0  Auto") : BG_NAMES[m]);
    }

    /** Sea or room, and hold the passthrough camera only while the room is showing. */
    void applyBg() {
        boolean sea = seaNow();
        pool.aquaTarget = sea ? 1 : 0;
        updateBgBtn();
        if (pool.cam == null || !resumed) return;
        if (sea || !Device.roomView(this)) gl.queueEvent(() -> { pool.cam.stop(); pool.camValid = false; });
        else pool.cam.start(this);
    }

    static int readPassthrough() throws Exception {
        Process pr = new ProcessBuilder("/system/bin/dumpsys", "MrSystemService").redirectErrorStream(true).start();
        int r = -1;
        try (java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(pr.getInputStream()))) {
            for (String l; (l = br.readLine()) != null; ) {
                if (!l.contains("[color:passthrough]")) continue;
                int i = l.indexOf("Running:");
                if (i >= 0 && i + 8 < l.length()) r = l.charAt(i + 8) == '1' ? 1 : 0;
            }
        }
        pr.waitFor();
        return r;
    }

    void startPtWatch() {
        if (ptRun || !Device.roomView(this)) return;   // no room view (Quest 2): nothing to watch
        ptRun = true;
        ptThread = new Thread(() -> {
            int last = -3;
            while (ptRun) {
                int r;
                try { r = fakePt != -2 ? fakePt : readPassthrough(); }
                catch (Throwable e) { r = -1; if (ptErr == null) { ptErr = String.valueOf(e); log("PT read failed: " + e); } }
                if (r == last && r != ptState) {      // two readings in a row
                    ptState = r;
                    log("PASSTHROUGH " + (r == 1 ? "on" : r == 0 ? "off (virtual environment)" : "unknown"));
                    runOnUiThread(this::applyBg);
                }
                last = r;
                try { Thread.sleep(1000); } catch (InterruptedException e) { break; }
            }
        }, "ptwatch");
        ptThread.setPriority(Thread.MIN_PRIORITY);
        ptThread.start();
    }

    void stopPtWatch() { ptRun = false; if (ptThread != null) ptThread.interrupt(); }

    Thread artThread;
    long lastArtSweep = 0;

    /** Fetch/refresh cover art in the background (each app at most daily); reload tiles if any changed. */
    void artSweep() {
        if (!Features.launcher(this)) return;
        long now = System.currentTimeMillis();
        if (now - lastArtSweep < 3 * 3600_000L || (artThread != null && artThread.isAlive())) return;
        lastArtSweep = now;
        final Apps a = pool.apps != null ? pool.apps : pool.pending;
        if (a == null) { lastArtSweep = 0; gl.postDelayed(this::artSweep, 3000); return; }
        artThread = new Thread(() -> {
            java.io.File root = ArtCache.root(this);
            int changed = 0;
            for (Apps.App app : a.list) for (String kind : ArtCache.KINDS) {
                if (ArtCache.refresh(root, app.pkg, kind)) changed++;
            }
            log("ART sweep done: " + changed + " new images in " + root);
            if (changed > 0) runOnUiThread(this::reloadApps);
        }, "art");
        artThread.setPriority(Thread.MIN_PRIORITY);
        artThread.start();
    }

    void launch(Apps.App app) {
        Intent i = new Intent(Intent.ACTION_MAIN).setComponent(app.comp())
                .addCategory(app.cat != null ? app.cat : app.vr ? "com.oculus.intent.category.VR" : Intent.CATEGORY_LAUNCHER)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        Apps.recordLaunch(this, app);
        launchedSinceSort = true;
        if (dryLaunch) { log("LAUNCH (dry) " + app.comp().flattenToShortString()); gl.postDelayed(() -> gl.queueEvent(pool::resurface), 1500); return; }
        try {
            startActivity(i);
            log("LAUNCH " + app.comp().flattenToShortString());
        } catch (Throwable t) {
            log("LAUNCH failed " + app.comp().flattenToShortString() + ": " + t);
            gl.queueEvent(pool::resurface);
        }
        // a 2D app opens beside us and we never pause: bring the tile back up anyway
        gl.postDelayed(() -> { if (resumed) gl.queueEvent(pool::resurface); }, 2500);
    }
    boolean dryLaunch = false;
    Sounds sounds;
    SettingsMenu menu;
    boolean launchedSinceSort = false;

    // ---------------------------------------------------------------- settings (gear menu; prefs "ui")
    void applySettings() {
        android.content.SharedPreferences ui = getSharedPreferences("ui", MODE_PRIVATE);
        if (sounds != null) sounds.volume = ui.getBoolean("mute", false) ? 0 : ui.getFloat("vol", 0.5f);
        final boolean wet = ui.getBoolean("wet", true), fish = ui.getBoolean("fish", true), galaxy = ui.getBoolean("galaxy", true);
        final int sp = Math.max(0, Math.min(3, ui.getInt("spatial", 2)));
        pool.wetFx = wet; pool.fishOn = fish; pool.galaxyOn = galaxy;   // volatile fields: safe from the UI thread, even before the GL thread exists
        pool.spatialOn = sp > 0; pool.spatialK = SettingsMenu.SPATIAL_K[sp];
        pool.tintHue = ui.getFloat("tint_h", Pool.DEF_TINT_HUE);
        pool.tintStrength = ui.getFloat("tint_s", 1f);
        pool.tintBright = ui.getFloat("tint_b", 1f);
    }

    /** New sort order: tiles sink and rise again in the new order. */
    // ---------------------------------------------------------------- sort bar (bottom of the panel)
    FlowRow sortBar;
    final TextView[] sortChips = new TextView[Apps.SORT_NAMES.length];   // indexed by sort mode
    /** Left-to-right order of the buttons (Jazzy: Most used on the far right of the usual ones; the 🔥 calorie sorts after, tracker only). */
    static final int[] SORT_BAR_ORDER = {Apps.SORT_AZ, Apps.SORT_RECENT, Apps.SORT_UPDATED, Apps.SORT_INSTALLED, Apps.SORT_MOST,
            Apps.SORT_KCAL, Apps.SORT_RATE};

    /** The sort buttons along the bottom (under the gear menu's scrim); they wrap onto extra centred lines on a narrow panel. */
    void buildSortBar(FrameLayout root) {
        sortBar = new FlowRow(this, 12, 10);
        for (int k : SORT_BAR_ORDER) {
            TextView c = new TextView(this);
            c.setText(Apps.SORT_NAMES[k]);
            c.setTextSize(12);
            c.setSingleLine(true);
            c.setPadding(13, 8, 13, 10);
            c.setOnClickListener(v -> setSort(k));
            sortBar.addView(c);
            sortChips[k] = c;
        }
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT, android.view.Gravity.BOTTOM);
        lp.setMargins(44, 0, 44, 40);
        root.addView(sortBar, root.indexOfChild(menu.scrim), lp);   // below the menu
        updateSortBar();
    }

    /** Lays children out left to right, wrapping to a new line when the next one won't fit; each line is centred. */
    static class FlowRow extends android.view.ViewGroup {
        final int hGap, vGap;
        FlowRow(android.content.Context c, int hGap, int vGap) { super(c); this.hGap = hGap; this.vGap = vGap; }

        @Override protected void onMeasure(int wSpec, int hSpec) {
            int maxW = MeasureSpec.getSize(wSpec);
            int lineW = 0, lineH = 0, total = 0, widest = 0;
            for (int i = 0; i < getChildCount(); i++) {
                View c = getChildAt(i);
                if (c.getVisibility() == GONE) continue;
                c.measure(MeasureSpec.makeMeasureSpec(maxW, MeasureSpec.AT_MOST), MeasureSpec.UNSPECIFIED);
                int w = c.getMeasuredWidth(), h = c.getMeasuredHeight();
                if (lineW > 0 && lineW + hGap + w > maxW) {   // wrap
                    total += lineH + vGap; widest = Math.max(widest, lineW); lineW = 0; lineH = 0;
                }
                lineW += (lineW > 0 ? hGap : 0) + w;
                lineH = Math.max(lineH, h);
            }
            total += lineH; widest = Math.max(widest, lineW);
            int outW = MeasureSpec.getMode(wSpec) == MeasureSpec.EXACTLY ? maxW : Math.min(maxW, widest);
            setMeasuredDimension(outW, resolveSize(total, hSpec));
        }

        @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
            int maxW = r - l, y = 0, i = 0, n = getChildCount();
            while (i < n) {   // gather one line, then place it centred
                int j = i, lineW = 0, lineH = 0;
                while (j < n) {
                    View c = getChildAt(j);
                    if (c.getVisibility() == GONE) { j++; continue; }
                    int w = c.getMeasuredWidth();
                    if (lineW > 0 && lineW + hGap + w > maxW) break;
                    lineW += (lineW > 0 ? hGap : 0) + w;
                    lineH = Math.max(lineH, c.getMeasuredHeight());
                    j++;
                }
                int x = (maxW - lineW) / 2;
                for (int k = i; k < j; k++) {
                    View c = getChildAt(k);
                    if (c.getVisibility() == GONE) continue;
                    c.layout(x, y, x + c.getMeasuredWidth(), y + c.getMeasuredHeight());
                    x += c.getMeasuredWidth() + hGap;
                }
                y += lineH + vGap;
                i = j;
            }
        }
    }

    void setSort(int mode) {
        if (mode == getSharedPreferences("ui", MODE_PRIVATE).getInt("sort", Apps.SORT_AZ)) return;
        getSharedPreferences("ui", MODE_PRIVATE).edit().putInt("sort", mode).apply();
        updateSortBar();
        resort();
    }

    /** Highlight the current sort; hidden when there are no tiles to sort (tracker screen up / launcher off). */
    void updateSortBar() {
        if (sortBar == null) return;
        int cur = getSharedPreferences("ui", MODE_PRIVATE).getInt("sort", Apps.SORT_AZ);
        for (int i = 0; i < sortChips.length; i++) {
            boolean on = i == cur;
            android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
            g.setCornerRadius(40);
            g.setColor(on ? 0xcc8a4fb8 : 0x6633264f);
            g.setStroke(2, on ? 0xffffb3d9 : 0x99ffb3d9);
            sortChips[i].setBackground(g);
            sortChips[i].setTextColor(on ? 0xffffffff : 0xfff4e8ff);
        }
        // 🔥 sorts only with the calorie tracker on (they still work from saved history if it was on and is now off)
        int fire = Features.tracking(this) ? View.VISIBLE : View.GONE;
        sortChips[Apps.SORT_KCAL].setVisibility(fire);
        sortChips[Apps.SORT_RATE].setVisibility(fire);
        boolean show = Features.launcher(this) && (tracker == null || !tracker.open);
        if (show && sortBar.getVisibility() != View.VISIBLE) {
            sortBar.setAlpha(0); sortBar.setVisibility(View.VISIBLE);
            sortBar.animate().alpha(1).setStartDelay(500).setDuration(400).start();
        } else if (!show && sortBar.getVisibility() == View.VISIBLE) {
            sortBar.animate().alpha(0).setStartDelay(0).setDuration(250).withEndAction(() -> sortBar.setVisibility(View.GONE)).start();
        }
    }

    void resort() {
        log("SORT " + Apps.SORT_NAMES[getSharedPreferences("ui", MODE_PRIVATE).getInt("sort", 0)]);
        gl.queueEvent(pool::holdForReload);   // sink and stay under until the reload lands
        reloadApps();
    }

    String versionName() {
        try { return getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (Exception e) { return "?"; }
    }

    // window size: the panel opens at a saved default (gear menu), else the manifest's standard 720 x 560 dp (900 x 700 px on Quest 3)
    void saveDefaultSize() {
        View d = getWindow().getDecorView();
        if (d.getWidth() < 200 || d.getHeight() < 200) return;
        getSharedPreferences("ui", MODE_PRIVATE).edit().putInt("def_w", d.getWidth()).putInt("def_h", d.getHeight()).apply();
        log("SIZE default saved " + d.getWidth() + "x" + d.getHeight());
    }

    void resetDefaultSize() {
        getSharedPreferences("ui", MODE_PRIVATE).edit().remove("def_w").remove("def_h").apply();
        float dn = getResources().getDisplayMetrics().density;
        requestResize(Math.round(720 * dn), Math.round(560 * dn));
        log("SIZE default reset");
    }

    // ---------------------------------------------------------------- debug broadcast
    final BroadcastReceiver tune = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent in) {
            if (in.hasExtra("debug")) { debug = in.getBooleanExtra("debug", true); status.setVisibility(debug ? View.VISIBLE : View.GONE); }
            if (in.hasExtra("dry")) dryLaunch = in.getBooleanExtra("dry", true);
            if (in.hasExtra("reload")) reloadApps();
            if (in.hasExtra("finish")) { finish(); return; }
            if (in.hasExtra("style")) setStyle(in.getIntExtra("style", 0));
            if (in.hasExtra("bg")) setBg(in.getIntExtra("bg", 0));            // 0 auto, 1 room, 2 sea
            if (in.hasExtra("fake_pt")) fakePt = in.getIntExtra("fake_pt", -2);   // -2 = real reading
            if (in.hasExtra("dump_vw")) dumpVw();
            if (in.hasExtra("resize_w")) requestResize(in.getIntExtra("resize_w", 0), in.getIntExtra("resize_h", 0));
            if (in.hasExtra("art_sweep")) { lastArtSweep = 0; artSweep(); }
            if (in.hasExtra("shot_ms")) gl.postDelayed(() -> gl.queueEvent(() -> pool.shot = true), in.getIntExtra("shot_ms", 400));
            final Intent i = in;
            gl.queueEvent(() -> {
                if (i.hasExtra("shot")) pool.shot = true;
                if (i.hasExtra("scroll")) pool.vel = 0;
                if (i.hasExtra("scroll")) pool.scroll = i.getFloatExtra("scroll", 0);
                if (i.hasExtra("scroll")) {
                    log("SCROLL set " + pool.scroll + " lo " + pool.lo + " hi " + pool.hi + " rows " + pool.rows);
                    gl.postDelayed(() -> log("SCROLL now " + pool.scroll + " vel " + pool.vel + " dragging " + pool.dragging), 1500);
                }
                if (i.hasExtra("wheel")) pool.wheel(i.getFloatExtra("wheel", 1));
                if (i.hasExtra("dump_atlas") && pool.apps != null) new Thread(() -> {   // debug: atlas pages -> files/atlas-N.png
                    for (int k = 0; k < pool.apps.pages.size(); k++)
                        try (java.io.FileOutputStream fo = new java.io.FileOutputStream(new java.io.File(getFilesDir(), "atlas-" + k + ".png"))) {
                            pool.apps.pages.get(k).compress(android.graphics.Bitmap.CompressFormat.PNG, 100, fo);
                        } catch (Exception e) { log("atlas dump: " + e); }
                    log("ATLAS dumped " + pool.apps.pages.size());
                }).start();
                if (i.hasExtra("hide_mode")) { int hm = i.getIntExtra("hide_mode", -1); android.content.SharedPreferences.Editor ed = getSharedPreferences("ui", MODE_PRIVATE).edit(); if (hm < 0) ed.remove("hide_mode"); else ed.putInt("hide_mode", hm); ed.commit(); runOnUiThread(LauncherActivity.this::reloadApps); }   // debug: -1 = unset
                if (i.hasExtra("launch_service")) runOnUiThread(() -> {   // debug: startService(action, component) from Tidepool
                    String ac = i.getStringExtra("launch_service"), cn = i.getStringExtra("launch_to");
                    Intent si = new Intent(ac).setComponent(android.content.ComponentName.unflattenFromString(cn));
                    try { log("LAUNCHTEST service " + startService(si)); }
                    catch (Throwable t) { log("LAUNCHTEST fail service " + t); }
                });
                if (i.hasExtra("launch_action")) runOnUiThread(() -> {   // debug: start an action (+ optional component) from Tidepool
                    String ac = i.getStringExtra("launch_action"), cn = i.getStringExtra("launch_to");
                    Intent li = new Intent(ac).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    if (cn != null) li.setComponent(android.content.ComponentName.unflattenFromString(cn));
                    try { startActivity(li); log("LAUNCHTEST ok " + ac + " " + cn); }
                    catch (Throwable t) { log("LAUNCHTEST fail " + ac + " " + t); }
                });
                if (i.hasExtra("launch_comp")) runOnUiThread(() -> {   // debug: can Tidepool itself start this component?
                    String cn = i.getStringExtra("launch_comp");
                    try { startActivity(new Intent(Intent.ACTION_MAIN).setComponent(android.content.ComponentName.unflattenFromString(cn)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); log("LAUNCHTEST ok " + cn); }
                    catch (Throwable t) { log("LAUNCHTEST fail " + cn + " " + t); }
                });
                if (i.hasExtra("banner_wide")) { getSharedPreferences("ui", MODE_PRIVATE).edit().putBoolean("banner_wide", i.getBooleanExtra("banner_wide", false)).commit(); runOnUiThread(LauncherActivity.this::reloadApps); }   // debug: odd-shaped OculusDB art -> wide tiles (fitted)
                if (i.hasExtra("rate_head")) { getSharedPreferences("ui", MODE_PRIVATE).edit().putBoolean("rate_head", i.getBooleanExtra("rate_head", true)).commit(); runOnUiThread(LauncherActivity.this::reloadApps); }   // 🔥 Rate per head (true) / active (false) minute
                if (i.hasExtra("fake_q2")) getSharedPreferences("ui", MODE_PRIVATE).edit().putBoolean("fake_q2", i.getBooleanExtra("fake_q2", false)).remove("q2_defaults").commit();   // debug: act like a Quest 2 (next start)
                if (i.hasExtra("hover_x")) { pool.hoverFx = i.getFloatExtra("hover_x", -1); pool.hoverFy = i.getFloatExtra("hover_y", 0.5f); }
                if (i.hasExtra("resurface")) pool.resurface();
                if (i.hasExtra("tint")) pool.waterTint = i.getFloatExtra("tint", 1);
                if (i.hasExtra("amp")) pool.camAmp = i.getFloatExtra("amp", 0.5f);
                if (i.hasExtra("fish_refr")) pool.aquarium.refr = i.getFloatExtra("fish_refr", 0.065f);
                if (i.hasExtra("chrome")) pool.chrome = i.getFloatExtra("chrome", 1);
                if (i.hasExtra("glow")) pool.bevelGlow = i.getFloatExtra("glow", 1);
                if (i.hasExtra("menu")) runOnUiThread(() -> menu.toggle());
                if (i.hasExtra("evbench")) {   // debug: cost of the input logger per event (synthetic MOVE events)
                    int n = i.getIntExtra("evbench", 2000);
                    MotionEvent me = MotionEvent.obtain(0, 0, MotionEvent.ACTION_MOVE, 400, 300, 0);
                    long t0 = System.nanoTime();
                    for (int k = 0; k < n; k++) logEv("bench", me);
                    long t1 = System.nanoTime();
                    for (int k = 0; k < n; k++) { if (evLog && k < 0) logEv("bench", me); }   // logger off: the same check, no log
                    long t2 = System.nanoTime();
                    me.recycle();
                    Log.i(TAG, String.format("EVBENCH %d events: logger on %.1f us/event, off %.3f us/event", n, (t1 - t0) / 1e3 / n, (t2 - t1) / 1e3 / n));
                }
                if (i.hasExtra("uishot")) runOnUiThread(() -> {   // debug: the Android UI layer (menu, buttons) -> files/ui.png
                    View r = getWindow().getDecorView();
                    android.graphics.Bitmap bm = android.graphics.Bitmap.createBitmap(r.getWidth(), r.getHeight(), android.graphics.Bitmap.Config.ARGB_8888);
                    r.draw(new android.graphics.Canvas(bm));
                    try (java.io.FileOutputStream o = new java.io.FileOutputStream(new java.io.File(getFilesDir(), "ui.png"))) {
                        bm.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, o); log("UISHOT saved");
                    } catch (Exception ex) { log("UISHOT failed " + ex); }
                });
                if (i.hasExtra("sort")) runOnUiThread(() -> setSort(i.getIntExtra("sort", 0)));
                if (i.hasExtra("evlog")) evLog = i.getBooleanExtra("evlog", false);
                if (i.hasExtra("rawfix")) { rawFix = i.getBooleanExtra("rawfix", true); log("RAWSPACE fix " + (rawFix ? "on" : "off") + " " + rawSpace.info()); }
                if (i.hasExtra("rawinfo")) log("RAWSPACE " + rawSpace.info());
                if (i.hasExtra("update_url")) Updater.prefs(LauncherActivity.this).edit().putString("url_override", i.getStringExtra("update_url")).apply();
                if (i.hasExtra("update_check")) checkForUpdate();
                if (i.hasExtra("service")) runOnUiThread(() -> setServiceEnabled(i.getBooleanExtra("service", true)));
                if (i.hasExtra("perm")) runOnUiThread(() -> Permissions.ITEMS[i.getIntExtra("perm", 0)].grant.open(LauncherActivity.this));   // debug: = tapping Allow
                if (i.hasExtra("devopts")) runOnUiThread(() -> Permissions.developerOptions(LauncherActivity.this));
                if (i.hasExtra("fake_win_w")) {   // debug: feed a (placeholder-sized) window width as if Horizon reported it
                    float fw = i.getFloatExtra("fake_win_w", 0.0007f);
                    pool.setWindow(pool.realWin.clone(), fw, fw);
                    pool.widthM = fw; pool.lastW = fw;
                    log("FAKE window width " + fw + " -> realW " + pool.realW + " pitch " + pool.pitch);
                }
                if (i.hasExtra("wheel_x")) runOnUiThread(() -> {   // debug: a real mouse-wheel event at (x, y) px through the window
                    MotionEvent.PointerProperties[] pp = {new MotionEvent.PointerProperties()};
                    pp[0].id = 0; pp[0].toolType = MotionEvent.TOOL_TYPE_MOUSE;
                    MotionEvent.PointerCoords[] pc = {new MotionEvent.PointerCoords()};
                    pc[0].x = i.getFloatExtra("wheel_x", 0); pc[0].y = i.getFloatExtra("wheel_y", 0);
                    pc[0].setAxisValue(MotionEvent.AXIS_VSCROLL, i.getFloatExtra("wheel_v", -1));
                    long now = android.os.SystemClock.uptimeMillis();
                    MotionEvent ev = MotionEvent.obtain(now, now, MotionEvent.ACTION_SCROLL, 1, pp, pc, 0, 0, 1, 1, 0, 0,
                            android.view.InputDevice.SOURCE_MOUSE, 0);
                    boolean used = getWindow().getDecorView().dispatchGenericMotionEvent(ev);
                    ev.recycle();
                    log("WHEEL at " + pc[0].x + "," + pc[0].y + " used=" + used);
                });
                if (i.hasExtra("tint_h") || i.hasExtra("tint_s") || i.hasExtra("tint_b")) runOnUiThread(() -> {   // debug: = the tint sliders
                    android.content.SharedPreferences.Editor e = getSharedPreferences("ui", MODE_PRIVATE).edit();
                    if (i.hasExtra("tint_h")) e.putFloat("tint_h", i.getFloatExtra("tint_h", Pool.DEF_TINT_HUE));
                    if (i.hasExtra("tint_s")) e.putFloat("tint_s", i.getFloatExtra("tint_s", 1f));
                    if (i.hasExtra("tint_b")) e.putFloat("tint_b", i.getFloatExtra("tint_b", 1f));
                    e.commit(); applySettings(); if (menu.shown()) menu.show();
                    log("TINT h " + pool.tintHue + " s " + pool.tintStrength + " b " + pool.tintBright);
                });
                if (i.hasExtra("feat_tracking") || i.hasExtra("feat_launcher")) runOnUiThread(() ->   // debug: = the Features switches
                        setFeatures(i.getBooleanExtra("feat_launcher", Features.launcher(LauncherActivity.this)), i.getBooleanExtra("feat_tracking", Features.tracking(LauncherActivity.this)), true));
                if (i.hasExtra("reonboard")) runOnUiThread(() -> {   // debug: show the first-run welcome page again
                    getSharedPreferences("ui", MODE_PRIVATE).edit().putBoolean("onboarded", false).commit();
                    menu.openPage(TrackerPages.PAGE_WELCOME);
                });
                if (i.hasExtra("hover_px")) runOnUiThread(() -> {   // debug: a real mouse-hover event at (x, y) px through the window
                    MotionEvent.PointerProperties[] pp = {new MotionEvent.PointerProperties()};
                    pp[0].id = 0; pp[0].toolType = MotionEvent.TOOL_TYPE_MOUSE;
                    MotionEvent.PointerCoords[] pc = {new MotionEvent.PointerCoords()};
                    pc[0].x = i.getFloatExtra("hover_px", 0); pc[0].y = i.getFloatExtra("hover_py", 0);
                    long now = android.os.SystemClock.uptimeMillis();
                    MotionEvent ev = MotionEvent.obtain(now, now, MotionEvent.ACTION_HOVER_MOVE, 1, pp, pc, 0, 0, 1, 1, 0, 0, android.view.InputDevice.SOURCE_MOUSE, 0);
                    getWindow().getDecorView().dispatchGenericMotionEvent(ev);
                    ev.recycle();
                });
                if (i.hasExtra("tracker")) runOnUiThread(() -> { if (i.getBooleanExtra("tracker", true)) openTracker(); else closeTracker(); });   // debug: = the pill
                if (i.hasExtra("chart_mode")) runOnUiThread(() -> { tracker.chartMode = i.getIntExtra("chart_mode", 0); tracker.show(TrackerScreen.DAY); });
                if (i.hasExtra("tracker_view")) runOnUiThread(() -> { tracker.dayKey = i.hasExtra("tracker_day") ? i.getStringExtra("tracker_day") : tracker.dayKey; tracker.show(i.getIntExtra("tracker_view", 0)); });
                if (i.hasExtra("menu_page")) runOnUiThread(() -> { if (!menu.shown()) menu.show(); menu.openPage(i.getIntExtra("menu_page", 0)); });
                if (i.hasExtra("menu_scroll")) runOnUiThread(() -> {   // debug: set (>= 0) or just report the gear menu's scroll
                    int y = i.getIntExtra("menu_scroll", -1);
                    if (menu.scroll != null && y >= 0) menu.scroll.scrollTo(0, y);
                    gl.postDelayed(() -> log("MENU scrollY " + (menu.scroll != null ? menu.scroll.getScrollY() : -1) + " shown " + menu.shown() + String.format(" tiles scroll %.2f", pool.scroll)), 200);
                });
                if (i.hasExtra("spaceprobe")) new Thread(LauncherActivity.this::spaceProbe).start();
                if (i.hasExtra("skip")) pool.skip = i.getIntExtra("skip", 0);
                if (i.hasExtra("wet")) pool.wetFx = i.getBooleanExtra("wet", true);
                if (i.hasExtra("tap_amp")) pool.tapStrength = i.getFloatExtra("tap_amp", 2f);
                if (i.hasExtra("tap_scale")) pool.tapScale = i.getFloatExtra("tap_scale", 1.7f);
                if (i.hasExtra("sound") && sounds != null) sounds.volume = i.getFloatExtra("sound", 0.5f);
                if (i.hasExtra("spatial")) pool.spatialOn = i.getBooleanExtra("spatial", true);
                if (i.hasExtra("spatial_k")) pool.spatialK = i.getFloatExtra("spatial_k", 1.3f);
                if (i.hasExtra("elev_k") && sounds != null) sounds.elevK = i.getFloatExtra("elev_k", 2f);
                if (i.hasExtra("sound_dump") && sounds != null) sounds.dumpSeconds(i.getFloatExtra("sound_dump", 2f));
                if (i.hasExtra("snd_x") && sounds != null) {   // debug: a plop (or --ez snd_dive) at a panel spot, no ripple
                    float[] sp = pool.spatial((i.getFloatExtra("snd_x", 0.5f) - 0.5f) * pool.lastW, (0.5f - i.getFloatExtra("snd_y", 0.5f)) * pool.lastH, 0);
                    if (i.getBooleanExtra("snd_dive", false)) sounds.dive(sp); else sounds.plop(sp);
                }
                if (i.hasExtra("row_sound") && sounds != null) sounds.rowVolume = i.getFloatExtra("row_sound", 0.08f);
                if (i.hasExtra("gputime")) pool.gpu.on = i.getBooleanExtra("gputime", false);
                if (i.hasExtra("hold_x")) {   // debug: = holding a tile
                    pool.press(i.getFloatExtra("hold_x", 0.5f), i.getFloatExtra("hold_y", 0.5f));
                    pool.openCard(pool.pressed);
                    pool.release(false);
                }
                if (i.hasExtra("hold_pkg") && pool.apps != null)   // debug: = holding this app's tile (first match; scrolls to it)
                    for (int k = 0; k < pool.apps.list.size(); k++) if (pool.apps.list.get(k).pkg.equals(i.getStringExtra("hold_pkg"))) {
                        if (pool.card < 0 && k < pool.tPos.length) { pool.scroll = pool.tPos[k]; pool.openCard(k); }
                        break;
                    }
                if (i.hasExtra("tap_x")) {
                    float x = i.getFloatExtra("tap_x", 0.5f), y = i.getFloatExtra("tap_y", 0.5f);
                    pool.press(x, y);
                    log("TAP test (" + x + ", " + y + ") -> card " + pool.card + " hit " + pool.cardPress + ", tile " + pool.pressed
                            + (pool.pressed >= 0 && pool.apps != null ? " " + pool.apps.list.get(pool.pressed).label : ""));
                    pool.release(true);
                }
            });
        }
    };

    final Runnable statusTick = new Runnable() {
        public void run() {
            if (debug) status.setText(String.format("Tidepool  %d apps  cols %d rows %d  scroll %.2f  hovered %d\n%s  %s\n%s\n%s",
                    pool.apps == null ? 0 : pool.apps.list.size(), pool.cols, pool.rows, pool.scroll, pool.hovered,
                    pool.headInfo, pool.camTiming, (pool.cam != null ? pool.cam.info : "") + "  passthrough " + ptState
                    + (ptErr != null ? " (" + ptErr + ")" : "") + " sea " + String.format("%.2f", pool.aqua), HeadTracker.status() + "\n" + (rawFix ? "" : "[fix OFF] ") + rawSpace.info()));
            gl.postDelayed(this, 500);
        }
    };

    /** Log + persist (logcat rolls over fast on Horizon). */
    void log(String s) {
        Log.i(TAG, s);
        try (java.io.FileWriter fw = new java.io.FileWriter(new java.io.File(getFilesDir(), "log.txt"), true)) {
            fw.write(new java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US).format(new java.util.Date()) + " " + s + "\n");
        } catch (Exception ignored) { }
    }

    // ---------------------------------------------------------------- side-by-side stereo
    void applyStereo() {
        for (String cls : new String[]{"metavr.view.SurfaceViewExt", "horizonos.view.SurfaceViewExt"}) {
            try {
                Class.forName(cls).getMethod("setStereoComposition", SurfaceView.class, int.class).invoke(null, gl, 1);
                return;
            } catch (Throwable t) { Log.i(TAG, "STEREO " + cls + ": " + t); }
        }
    }

    /** Debug: Horizon SpaceManager reference spaces (types 0..5) located in RAW (= the window-pose space),
     *  next to the OpenXR head pose, to find how RAW relates to OpenXR's spaces. -> log.txt */
    void spaceProbe() {
        log("SPACEPROBE hidden-api exempt: " + HiddenApi.exempt("Lhorizonos/app/volumetricwindow/spaces/"));
        try {
            Class<?> c = Class.forName("horizonos.app.volumetricwindow.spaces.SpaceManagerClient");
            Class<?> sp = Class.forName("horizonos.app.volumetricwindow.spaces.SpaceManagerClient$Space");
            Class<?> rs = Class.forName("horizonos.app.volumetricwindow.spaces.SpaceManagerClient$ReferenceSpace");
            Object raw = c.getMethod("createRawReferenceSpace").invoke(null);
            java.lang.reflect.Field h = c.getDeclaredField("sNativeHandle"); h.setAccessible(true);
            long nh = h.getLong(null);
            java.lang.reflect.Method cr = c.getDeclaredMethod("nativeSpaceCreateReference", long.class, int.class); cr.setAccessible(true);
            java.lang.reflect.Constructor<?> k = rs.getDeclaredConstructor(long.class, int.class); k.setAccessible(true);
            java.lang.reflect.Method gp = c.getMethod("getPose", sp, sp, long.class);
            Object[] refs = new Object[6];
            for (int t = 1; t < 6; t++) { long p = (Long) cr.invoke(null, nh, t); if (p != 0) refs[t] = k.newInstance(p, t); }
            float[] hp = new float[28];
            for (int n = 0; n < 3; n++) {
                long now = System.nanoTime();
                int f = com.example.stereowindow.HeadTracker.get(hp);
                StringBuilder sb = new StringBuilder("SPACEPROBE flags=" + f + String.format(" xrStat p(%.3f %.3f %.3f) q(%.3f %.3f %.3f %.3f) xrStage p(%.3f %.3f %.3f)",
                        hp[25], hp[26], hp[27], hp[21], hp[22], hp[23], hp[24], hp[11], hp[12], hp[13]));
                for (int t = 1; t < 6; t++) if (refs[t] != null) {
                    try { sb.append(" | t").append(t).append(' ').append(gp.invoke(null, refs[t], raw, now)); }
                    catch (Throwable e) { sb.append(" | t").append(t).append(" err ").append(e.getCause()); }
                }
                log(sb.toString().replace("orientation = Vector4f", "q").replace("position = Vector3f", "p"));
                Thread.sleep(700);
            }
        } catch (Throwable t) { log("SPACEPROBE failed: " + t); }
    }

    // ---------------------------------------------------------------- window pose, every display frame
    Object vwmObj, winTok;
    java.lang.reflect.Method mInfo, mPose, mPos, mOri, mBounds, mW, mH;
    final java.lang.reflect.Method[] mXyzw = new java.lang.reflect.Method[4], mPxyz = new java.lang.reflect.Method[3];
    boolean posePollOk = true, poseRunning = false;

    /** The panel is open (resumed): after a self-update, UpdateReceiver reopens it. */
    static volatile boolean panelOpen;

    /** With the background service off, the open panel does the automatic update checks itself:
     *  10 s after opening if the last check is over 6 h old, then every 6 h while it stays open. */
    final Runnable panelUpdateTick = new Runnable() {
        public void run() {
            if (!resumed) return;
            if (!TidepoolService.enabled(LauncherActivity.this) && Updater.auto(LauncherActivity.this)
                    && System.currentTimeMillis() - Updater.prefs(LauncherActivity.this).getLong("checked_ms", 0) > Updater.PERIOD_MS)
                checkForUpdate();
            gl.postDelayed(this, 10 * 60_000L);   // look again every 10 min (the 6 h test above decides)
        }
    };

    /** Gear menu switch: the background service on/off, effective right away (off = off entirely). */
    void setServiceEnabled(boolean on) {
        if (!on && Features.tracking(this)) return;   // the tracker needs it (the switch is locked on)
        android.content.SharedPreferences.Editor e = getSharedPreferences("ui", MODE_PRIVATE).edit().putBoolean("boot_bg", on);
        if (!on) e.putBoolean("boot_panel", false);   // "Start Tidepool app" switches off with it (and is greyed out)
        e.commit();
        if (on) TidepoolService.start(this); else TidepoolService.stop(this);
        log("SERVICE " + (on ? "on" : "off"));
    }

    TextView kcalBtn;
    TrackerScreen tracker;

    /** The tiles sink into the water and the tracker screen rises from where they were. */
    void openTracker() {
        if (!Features.tracking(this) || tracker.open) return;
        pool.tilesDown = true;
        if (menu.shown()) menu.hide();
        tracker.open(Features.launcher(this));   // (launcher off: it's simply there)
        updateSortBar();
        log("TRACKER screen open");
    }

    /** Back to the tiles (they rise again). With the launcher off the tracker IS home, so it stays. */
    void closeTracker() {
        if (!tracker.open || !Features.launcher(this)) return;
        tracker.close();
        pool.tilesDown = false;
        gl.queueEvent(() -> pool.riseT0 = pool.t);
        updateSortBar();
        log("TRACKER screen closed");
    }

    /** Make the screen match the switches (after onboarding / a Features change / resume). */
    void syncTrackerScreen() {
        if (Features.tracking(this) && !Features.launcher(this)) { if (!tracker.open) { pool.tilesDown = true; tracker.open(false); } }
        else if (!Features.tracking(this) && tracker.open) { tracker.close(); pool.tilesDown = false; }
        else if (tracker.open) tracker.open(false);   // refresh (e.g. the ‹ Apps button after the launcher came back)
        updateSortBar();
    }

    /** Refreshes the calorie pill every 2 s (shown when both the launcher and tracking are on). */
    final Runnable kcalTick = new Runnable() {
        public void run() {
            boolean on = Features.tracking(LauncherActivity.this) && Features.launcher(LauncherActivity.this);
            kcalBtn.setVisibility(on ? View.VISIBLE : View.GONE);
            if (on) {
                org.json.JSONObject o = TrackerStore.read(LauncherActivity.this, TrackerStore.LIVE);
                double kcal = o.optDouble("kcal", 0), goal = o.optDouble("goal_kcal", 300);
                if (TrackerService.unavailable(o.optString("state", ""))) kcalBtn.setText("🔥 ⚠ No sensor");
                else kcalBtn.setText((o.optBoolean("in_grace", false) ? "🌙 " : "") + String.format(java.util.Locale.US, "🔥 %.0f / %.0f", kcal, goal) + (kcal >= goal ? "  ✨" : ""));
            }
            kcalBtn.postDelayed(this, 2000);
        }
    };

    /** Gear menu > Features switches (at least one stays on; says so if it had to turn one on). */
    void setFeatures(boolean launcher, boolean tracking, boolean fromLauncherSwitch) {
        String note = Features.set(this, launcher, tracking, fromLauncherSwitch);
        if (note != null) android.widget.Toast.makeText(this, note, android.widget.Toast.LENGTH_LONG).show();
        afterFeatures();
        syncTrackerScreen();
        menu.show();
    }

    /** Onboarding: Launcher / Tracker / Both. */
    void chooseFeatures(boolean launcher, boolean tracking) {
        log("ONBOARDING launcher=" + launcher + " tracking=" + tracking);
        Features.set(this, launcher, tracking, true);
        afterFeatures();
        menu.hide();
        if (tracking && !launcher) syncTrackerScreen();
        else if (tracking) gl.postDelayed(this::openTracker, 900);   // Both: show the tracker once, the ‹ Apps button takes you to the tiles
    }

    void afterFeatures() {
        // the tracker's milestone pop-ups are notifications: ask now if we can't post them yet
        if (Features.tracking(this) && !Permissions.granted(this, "android.permission.POST_NOTIFICATIONS"))
            Permissions.request(this, Permissions.REQ_NOTIFY, "android.permission.POST_NOTIFICATIONS");
        gl.queueEvent(pool::holdForReload);   // sink and stay under until the reload lands
        reloadApps();
    }

    void checkForUpdate() {
        Updater.checkAsync(this, () -> Updater.prefs(this).edit().putBoolean("reopen", panelOpen).commit());
    }

    // ---------------------------------------------------------------- RAW (window) space vs XR head space
    final RawSpace rawSpace = new RawSpace();
    volatile boolean rawFix = true;
    android.os.Handler rawHandler;
    boolean rawLoggedValid;
    int rawLoggedJumps;
    final Runnable rawTick = new Runnable() {
        public void run() {
            if (!resumed) return;
            if (rawSpace.init()) {
                rawSpace.sample();
                if (rawSpace.valid && !rawLoggedValid) { rawLoggedValid = true; log("RAWSPACE first " + rawSpace.info()); }
                if (rawSpace.jumps != rawLoggedJumps) { rawLoggedJumps = rawSpace.jumps; log("RAWSPACE re-anchored " + rawSpace.info()); }
                rawHandler.postDelayed(this, 250);
            } else if (!rawLoggedValid) { rawLoggedValid = true; log("RAWSPACE unavailable: " + rawSpace.why); }
        }
    };

    void startRawSpace() {
        if (rawHandler == null) {
            android.os.HandlerThread ht = new android.os.HandlerThread("rawspace");
            ht.start();
            rawHandler = new android.os.Handler(ht.getLooper());
        }
        rawHandler.removeCallbacks(rawTick);
        rawHandler.post(rawTick);
    }
    int posePollTries;

    boolean initPosePoll() {
        try {
            Class<?> vwm = Class.forName("horizonos.app.volumetricwindow.VolumetricWindowManager");
            vwmObj = getSystemService(vwm);
            winTok = Class.forName("horizonos.view.WindowExt")
                    .getMethod("getVolumetricWindowToken", android.view.Window.class).invoke(null, getWindow());
            mInfo = vwm.getMethod("getWindowInfo", winTok.getClass());
            Object info = mInfo.invoke(vwmObj, winTok);
            mPose = info.getClass().getMethod("getPose");
            mBounds = info.getClass().getMethod("getBounds");
            Object pose = mPose.invoke(info);
            mPos = pose.getClass().getMethod("getPosition");
            mOri = pose.getClass().getMethod("getOrientation");
            Object ori = mOri.invoke(pose);
            String[] n = {"getX", "getY", "getZ", "getW"};
            for (int k = 0; k < 4; k++) mXyzw[k] = ori.getClass().getMethod(n[k]);
            Object pos = mPos.invoke(pose);
            for (int k = 0; k < 3; k++) mPxyz[k] = pos.getClass().getMethod(n[k]);
            Object ext = mBounds.invoke(info);
            mW = ext.getClass().getMethod("getWidth");
            mH = ext.getClass().getMethod("getHeight");
            return true;
        } catch (Throwable t) {
            if (posePollTries % 8 == 0) Log.i(TAG, "pose poll init failed (try " + posePollTries + "): " + t);
            return false;
        }
    }

    final android.view.Choreographer.FrameCallback posePoll = new android.view.Choreographer.FrameCallback() {
        @Override public void doFrame(long frameNs) {
            if (!poseRunning) return;
            try {
                Object info = mInfo.invoke(vwmObj, winTok);
                Object pose = mPose.invoke(info), pos = mPos.invoke(pose), ori = mOri.invoke(pose);
                Object ext = mBounds.invoke(info);
                final float[] p7 = new float[7];
                for (int k = 0; k < 3; k++) p7[k] = (Float) mPxyz[k].invoke(pos);
                for (int k = 0; k < 4; k++) p7[3 + k] = (Float) mXyzw[k].invoke(ori);
                if (rawFix) rawSpace.toStationary(p7);   // Horizon's RAW space -> the XR head's space
                final float ww = (Float) mW.invoke(ext), wh = (Float) mH.invoke(ext);
                gl.queueEvent(() -> pool.setWindow(p7, ww, wh));
            } catch (Throwable t) {
                Log.i(TAG, "pose poll failed: " + t);
                poseRunning = false;
                return;
            }
            android.view.Choreographer.getInstance().postFrameCallback(this);
        }
    };

    boolean sizeWatch = false;
    final Runnable saveSize = () -> {
        View d = getWindow().getDecorView();
        if (d.getWidth() < 200 || d.getHeight() < 200) return;
        getSharedPreferences("ui", MODE_PRIVATE).edit().putInt("win_w", d.getWidth()).putInt("win_h", d.getHeight()).apply();
        log("SIZE saved " + d.getWidth() + "x" + d.getHeight());
    };

    void requestResize(int w, int h) {
        View d = getWindow().getDecorView();
        log("RESIZE request " + w + "x" + h + " (now " + d.getWidth() + "x" + d.getHeight() + ")");
        try {
            Class.forName("horizonos.view.WindowExt").getMethod("requestWindowResize", android.view.Window.class, int.class, int.class)
                    .invoke(null, getWindow(), w, h);
        } catch (Throwable t) { log("RESIZE failed: " + t); }
        d.postDelayed(() -> log("RESIZE after: " + d.getWidth() + "x" + d.getHeight()), 1500);
    }

    /** Debug: list Horizon window APIs (methods + signatures) into files/vw.txt. */
    void dumpVw() {
        StringBuilder sb = new StringBuilder();
        for (String cn : new String[]{"horizonos.app.volumetricwindow.VolumetricWindowManager", "horizonos.view.WindowExt",
                "horizonos.app.volumetricwindow.VolumetricWindowInfo", "horizonos.view.SurfaceViewExt", "metavr.view.WindowExt",
                "horizonos.app.ActivityOptionsExt", "metavr.app.ActivityOptionsExt", "horizonos.view.WindowManagerExt",
                "horizonos.app.volumetricwindow.VolumetricWindowOptions", "horizonos.app.ActivityExt"}) {
            try {
                Class<?> c = Class.forName(cn);
                sb.append("== ").append(cn).append('\n');
                for (java.lang.reflect.Method m : c.getDeclaredMethods()) sb.append("  ").append(m.toGenericString()).append('\n');
            } catch (Throwable t) { sb.append("-- ").append(cn).append(": ").append(t).append('\n'); }
        }
        try (java.io.FileWriter fw = new java.io.FileWriter(new java.io.File(getFilesDir(), "vw.txt"))) { fw.write(sb.toString()); }
        catch (Exception ignored) { }
        log("VW dumped");
    }

    void startPosePoll() {
        if (poseRunning || !posePollOk || !resumed) return;
        if (mInfo == null && !initPosePoll()) {
            mInfo = null;
            if (++posePollTries < 40) gl.postDelayed(this::startPosePoll, 250); else posePollOk = false;
            return;
        }
        poseRunning = true;
        android.view.Choreographer.getInstance().postFrameCallback(posePoll);
    }

    // ---------------------------------------------------------------- lifecycle
    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        if (menu != null && menu.shown()) menu.show();   // Permissions section: show the new state
        gl.queueEvent(() -> { if (pool.cam != null) pool.cam.stop(); });
        gl.postDelayed(() -> { if (pool.cam != null && resumed) applyBg(); }, 300);
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        panelOpen = true;
        new FilePrefs(this, "panel").edit().putBoolean("open", true).commit();   // for the ":tracker" process
        if (menu != null && menu.shown()) menu.show();   // back from a Settings page: refresh Permissions
        // first run: the welcome page; launcher off: the calorie tracker screen is home
        if (menu != null && !Features.onboarded(this) && !menu.shown()) gl.post(() -> menu.hide());   // hide() routes to the welcome page
        if (tracker != null && Features.onboarded(this)) syncTrackerScreen();
        Updater.listener = () -> runOnUiThread(() -> { if (menu != null && menu.shown()) menu.show(); });
        TidepoolService.start(this);  // resident notification (if the service is on); re-posted if it was swiped away
        gl.removeCallbacks(panelUpdateTick);
        gl.postDelayed(panelUpdateTick, 10_000);
        gl.onResume();
        HeadTracker.start(this);     // no-op if running; revives a lost session
        startPosePoll();
        startRawSpace();
        startPtWatch();
        applyBg();
        gl.queueEvent(pool::resurface);
        if (launchedSinceSort && getSharedPreferences("ui", MODE_PRIVATE).getInt("sort", 0) != Apps.SORT_AZ) { launchedSinceSort = false; reloadApps(); }
        gl.postDelayed(this::artSweep, 4000);
        log("onResume");
    }

    @Override
    protected void onPause() {
        resumed = false;
        panelOpen = false;
        new FilePrefs(this, "panel").edit().putBoolean("open", false).commit();
        Updater.listener = null;
        gl.removeCallbacks(panelUpdateTick);
        poseRunning = false;
        stopPtWatch();
        // a resident launcher must let go of the passthrough camera and the tracker for the app it opened
        if (pool.cam != null) pool.cam.stop();
        HeadTracker.stop(this);
        gl.onPause();
        log("onPause");
        super.onPause();
    }

    @Override
    protected void onNewIntent(Intent i) {   // launcher icon pressed again while we're open
        super.onNewIntent(i);
        gl.queueEvent(pool::resurface);
    }

    @Override
    protected void onDestroy() {
        if (pool.cam != null) pool.cam.stop();
        HeadTracker.stop(this);
        unregisterReceiver(tune);
        unregisterReceiver(pkgs);
        if (sounds != null) sounds.release();
        super.onDestroy();
    }
}
