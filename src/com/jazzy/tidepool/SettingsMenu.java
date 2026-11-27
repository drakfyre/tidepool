package com.jazzy.tidepool;

import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

/**
 * The gear menu (top-right): a frosted card floating over the pool. Settings live in prefs "ui":
 * vol (0..1), mute, style, sort, wet, fish, galaxy, spatial (0 off, 1 gentle, 2 normal, 3 strong), def_w/def_h.
 * Tapping outside the card closes it.
 */
class SettingsMenu {
    static final int PINK = 0xfff4e8ff, ACCENT = 0xffffb3d9, AQUA = 0xff80e0ff;
    static final String[] SPATIAL_NAMES = {"Off", "Gentle", "Normal", "Strong"};
    static final float[] SPATIAL_K = {0, 0.8f, 1.3f, 2.0f};

    final LauncherActivity act;
    final FrameLayout scrim;
    LinearLayout card;
    TextView volLabel;
    final TrackerPages tp;   // (created in the constructor, after act is set)

    /** Live numbers on the tracker's Today page, once a second while it's open. */
    final Runnable trackerTick = new Runnable() {
        public void run() {
            if (shown() && page == TrackerPages.PAGE_TODAY) tp.refresh();
            scrim.postDelayed(this, 1000);
        }
    };

    SettingsMenu(LauncherActivity act, FrameLayout root) {
        this.act = act;
        tp = new TrackerPages(this);
        scrim = new FrameLayout(act);
        scrim.setBackgroundColor(0x55000814);
        scrim.setVisibility(View.GONE);
        scrim.setClickable(true);
        scrim.setOnClickListener(v -> hide());
        root.addView(scrim, new FrameLayout.LayoutParams(-1, -1));
        scrim.postDelayed(trackerTick, 1000);
        // the panel was resized while the menu is open: rebuild it to fit
        scrim.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (shown() && (r - l != or - ol || b - t != ob - ot)) v.post(this::show);
        });
    }

    /** Lays children out left to right, wrapping onto new lines when the width runs out. */
    static class Flow extends android.view.ViewGroup {
        final int gap;
        Flow(android.content.Context c, int gap) { super(c); this.gap = gap; }
        @Override protected void onMeasure(int ws, int hs) {
            int maxW = MeasureSpec.getSize(ws), x = 0, y = 0, lineH = 0;
            for (int i = 0; i < getChildCount(); i++) {
                View ch = getChildAt(i);
                ch.measure(MeasureSpec.makeMeasureSpec(maxW, MeasureSpec.AT_MOST), MeasureSpec.UNSPECIFIED);
                if (x > 0 && x + ch.getMeasuredWidth() > maxW) { x = 0; y += lineH + gap; lineH = 0; }
                x += ch.getMeasuredWidth() + gap; lineH = Math.max(lineH, ch.getMeasuredHeight());
            }
            setMeasuredDimension(maxW, y + lineH + getPaddingTop() + getPaddingBottom());
        }
        @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
            int maxW = r - l, x = 0, y = getPaddingTop(), lineH = 0;
            for (int i = 0; i < getChildCount(); i++) {
                View ch = getChildAt(i);
                if (x > 0 && x + ch.getMeasuredWidth() > maxW) { x = 0; y += lineH + gap; lineH = 0; }
                ch.layout(x, y, x + ch.getMeasuredWidth(), y + ch.getMeasuredHeight());
                x += ch.getMeasuredWidth() + gap; lineH = Math.max(lineH, ch.getMeasuredHeight());
            }
        }
    }

    Flow flow() { Flow f = new Flow(act, dp(6)); f.setPadding(0, dp(3), 0, dp(3)); return f; }

    SharedPreferences ui() { return act.getSharedPreferences("ui", android.content.Context.MODE_PRIVATE); }

    boolean shown() { return scrim.getVisibility() == View.VISIBLE; }

    void toggle() { if (shown()) hide(); else show(); }

    void hide() {
        // first run: the welcome page stays until a choice is made; launcher off: the tracker IS the home screen
        if (!Features.onboarded(act)) { openPage(TrackerPages.PAGE_WELCOME); return; }
        if (!Features.launcher(act)) { if (page != TrackerPages.PAGE_TODAY || !shown()) openPage(TrackerPages.PAGE_TODAY); return; }
        scrim.setVisibility(View.GONE); scrim.removeAllViews(); scroll = null; page = 0; shownPage = -1;
    }

    ScrollView scroll;
    /** 0 = main settings, 1 = wireless debugging guide (a subpage). */
    int page = 0, shownPage = -1;

    void openPage(int p) { page = p; show(); }

    void show() {
        // rebuilding while open (a setting tapped, resize, update status): keep the scroll position,
        // but start at the top when switching pages
        final int keepY = shown() && scroll != null && shownPage == page ? scroll.getScrollY() : 0;
        shownPage = page;
        scrim.removeAllViews();
        ScrollView sv = new ScrollView(act) {
            // the mouse wheel over the card belongs to the card, even at the end of the list
            // (otherwise Android passes it on to the tiles underneath and they start spinning)
            @Override public boolean dispatchGenericMotionEvent(android.view.MotionEvent e) {
                boolean used = super.dispatchGenericMotionEvent(e);
                return used || e.getActionMasked() == android.view.MotionEvent.ACTION_SCROLL;
            }
        };
        scroll = sv;
        if (keepY > 0) sv.post(() -> sv.scrollTo(0, keepY));
        card = new LinearLayout(act);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(18), dp(12), dp(18), dp(14));
        card.setClickable(true);   // taps on the card don't close it
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xe0221a3c); bg.setCornerRadius(dp(18)); bg.setStroke(dp(1), 0x99ffb3d9);
        sv.setBackground(bg);
        sv.addView(card);
        int avail = scrim.getWidth() > 0 ? scrim.getWidth() : act.getWindow().getDecorView().getWidth();
        int w = Math.max(dp(160), Math.min(dp(340), avail - dp(20)));   // fits a narrow panel
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, -2, Gravity.TOP | Gravity.END);
        lp.setMargins(0, dp(52), Math.min(dp(16), Math.max(0, (avail - w) / 2)), dp(12));
        scrim.addView(sv, lp);

        // title row
        LinearLayout tr = row();
        boolean home = page == TrackerPages.PAGE_TODAY && !Features.launcher(act);   // the tracker as the home screen
        int backTo = page == 1 ? 0 : page == TrackerPages.PAGE_HISTORY ? TrackerPages.PAGE_TODAY : -1;
        if (backTo >= 0) {
            TextView back = chip("‹ Back", false); back.setOnClickListener(v -> openPage(backTo)); tr.addView(back);
            TextView sp = text("", 4, PINK); sp.setLayoutParams(new LinearLayout.LayoutParams(dp(8), 1)); tr.addView(sp);
        }
        String[] titles = {"Tidepool settings", "Wireless debugging", "Calorie tracker", "History", "Welcome to Tidepool 🐉"};
        TextView title = text(titles[Math.max(0, Math.min(titles.length - 1, page))], 16, PINK); title.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        tr.addView(title);
        if (home) {   // tracker home: the gear goes to settings
            TextView gear = chip("⚙", false); gear.setOnClickListener(v -> openPage(0)); tr.addView(gear);
        } else if (page != TrackerPages.PAGE_WELCOME) {
            TextView close = chip("✕", false); close.setOnClickListener(v -> hide()); tr.addView(close);
        }
        card.addView(tr);
        if (page == 1) { adbGuide(); scrim.setVisibility(View.VISIBLE); return; }
        if (page == TrackerPages.PAGE_TODAY) { tp.today(); scrim.setVisibility(View.VISIBLE); return; }
        if (page == TrackerPages.PAGE_HISTORY) { tp.history(); scrim.setVisibility(View.VISIBLE); return; }
        if (page == TrackerPages.PAGE_WELCOME) { tp.welcome(); scrim.setVisibility(View.VISIBLE); return; }

        // features: two switches (onboarding sets them); at least one stays on
        section("Features");
        boolean fl = Features.launcher(act), ft = Features.tracking(act);
        choice("Launcher (app tiles)", new String[]{"On", "Off"}, fl ? 0 : 1, i -> act.setFeatures(i == 0, Features.tracking(act), true));
        choice("Calorie tracking", new String[]{"On", "Off"}, ft ? 0 : 1, i -> act.setFeatures(Features.launcher(act), i == 0, false));
        if (ft) {
            Flow tf = flow();
            TextView open = chip("🔥 Calorie tracker ›", false);
            open.setOnClickListener(v -> openPage(TrackerPages.PAGE_TODAY));
            tf.addView(open);
            card.addView(tf);
        }

        // sound
        section("Sound");
        LinearLayout vr = row();
        boolean mute = ui().getBoolean("mute", false);
        TextView muteBtn = chip(mute ? "🔇 Muted" : "🔊 On", mute);
        muteBtn.setOnClickListener(v -> { ui().edit().putBoolean("mute", !ui().getBoolean("mute", false)).apply(); act.applySettings(); show(); });
        vr.addView(muteBtn);
        SeekBar vol = new SeekBar(act);
        vol.setMax(100);
        vol.setProgress(Math.round(ui().getFloat("vol", 0.5f) * 100));
        vol.setLayoutParams(new LinearLayout.LayoutParams(0, dp(36), 1));
        volLabel = text("", 13, PINK);
        volLabel.setText(vol.getProgress() + "%");
        vol.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar s, int p, boolean user) {
                if (!user) return;
                volLabel.setText(p + "%");
                ui().edit().putFloat("vol", p / 100f).apply(); act.applySettings();
            }
            public void onStartTrackingTouch(SeekBar s) { }
            public void onStopTrackingTouch(SeekBar s) {   // a little plop at the new volume
                if (act.sounds != null && !ui().getBoolean("mute", false)) act.sounds.plop(new float[]{0, 1, 0});
            }
        });
        vr.addView(vol); vr.addView(volLabel);
        card.addView(vr);
        choice("Sound position", SPATIAL_NAMES, ui().getInt("spatial", 2), i -> { ui().edit().putInt("spatial", i).apply(); act.applySettings(); });

        // tiles
        section("Tiles");
        // Store art is always used (the Store art / Icons choice was removed, Jazzy 2026-11-27); only apps without it are a choice
        if (ArtCache.WIDE_SOURCE) choice("Art", new String[]{"Wide", "Square"}, act.style() == Apps.WIDE ? 0 : 1, i -> act.setStyle(i == 0 ? Apps.WIDE : Apps.SQUARE));
        choice("Apps without Store art", new String[]{"Fill", "Small icon"}, ui().getBoolean("icon_fill", true) ? 0 : 1,
                i -> { ui().edit().putBoolean("icon_fill", i == 0).commit(); act.reloadApps(); });
        choice("Sort", Apps.SORT_NAMES, ui().getInt("sort", Apps.SORT_AZ), i -> { ui().edit().putInt("sort", i).apply(); act.resort(); });

        // background tint: hue / strength / brightness, live
        section("Background tint");
        tintControls();

        // effects
        section("Effects");
        onOff("Wet tiles", "wet");
        onOff("Fish", "fish");
        onOff("Galaxy", "galaxy");

        // window
        section("Window size");
        Flow wr = flow();
        TextView save = chip("Save current size", false);
        save.setOnClickListener(v -> { act.saveDefaultSize(); show(); });
        TextView reset = chip("Reset to default", false);
        reset.setOnClickListener(v -> { act.resetDefaultSize(); show(); });
        wr.addView(save); wr.addView(reset);
        card.addView(wr);
        int dw = ui().getInt("def_w", 0), dh = ui().getInt("def_h", 0);
        card.addView(text(dw > 0 ? "Opens at " + dw + " × " + dh + " (saved)" : "Opens at the standard size", 12, 0xb0f4e8ff));

        // permissions: all grantable in the headset (popup or the real Android Settings page)
        section("Permissions");
        for (Permissions.Item it : Permissions.ITEMS) {
            boolean ok = it.check.ok(act);
            LinearLayout pr = row();
            LinearLayout col = new LinearLayout(act);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
            col.addView(text(it.name, 13, PINK));
            col.addView(text(it.why, 11, 0x90f4e8ff));
            pr.addView(col);
            TextView b = chip(ok ? "✓ On" : "Allow", !ok);
            if (!ok) b.setOnClickListener(v -> it.grant.open(act));   // menu refreshes when we come back
            else b.setClickable(false);
            pr.addView(b);
            card.addView(pr);
        }
        Flow gr = flow();
        TextView guide = chip("Wireless debugging guide ›", false);
        guide.setOnClickListener(v -> openPage(1));
        gr.addView(guide);
        card.addView(gr);

        // boot
        section("On headset startup");
        boolean tracking = Features.tracking(act);
        boolean bootBg = tracking || ui().getBoolean("boot_bg", true);
        choice("Start Tidepool background service\nOpen in notifications" + (tracking ? "\n(always on while calorie tracking is on)" : ""),
                new String[]{"On", "Off"}, bootBg ? 0 : 1, i -> act.setServiceEnabled(i == 0), !tracking);
        // the app only starts at boot together with the service: greyed out while the service is off
        choice("Start Tidepool app", new String[]{"On", "Off"}, ui().getBoolean("boot_panel", false) ? 0 : 1,
                i -> ui().edit().putBoolean("boot_panel", i == 0).apply(), bootBg);

        // updates
        section("Updates");
        choice("Auto-update from GitHub", new String[]{"On", "Off"}, Updater.auto(act) ? 0 : 1,
                i -> Updater.setAuto(act, i == 0));
        Flow ur = flow();
        TextView check = chip("Check now", false);
        check.setOnClickListener(v -> act.checkForUpdate());
        ur.addView(check);
        card.addView(ur);
        card.addView(text(Updater.describe(act), 12, 0xb0f4e8ff));

        // credits
        section("Thanks");
        card.addView(text("Store art and Store IDs: OculusDB (oculusdb.rui2015.me, by Kaiya), a free, open API.", 11, 0xb0f4e8ff));
        card.addView(text("Quest Games Optimizer and XR Native Android Settings by Anagan79: they showed us the way to "
                + "the wireless debugging port and the hidden Android Settings.", 11, 0xb0f4e8ff));
        card.addView(text("Sounds: CC0 recordings from OpenGameArt (see licenses/SOUNDS.md).", 11, 0xb0f4e8ff));

        TextView ver = text("Tidepool " + act.versionName(), 11, 0x80f4e8ff);
        ver.setPadding(0, dp(10), 0, 0);
        card.addView(ver);
        scrim.setVisibility(View.VISIBLE);
    }

    /** Subpage: how to set up wireless debugging, for grants only adb can give (Permissions.ADB_ONLY). */
    void adbGuide() {
        int muted = 0xb0f4e8ff;
        if (Permissions.ADB_ONLY.length == 0)
            card.addView(text("Good news: everything Tidepool uses right now can be allowed in the Permissions section, "
                    + "no computer needed. This guide is here for features that may need more later.", 12, AQUA));
        section("1. Developer Mode");
        card.addView(text("In the Meta Horizon phone app: Menu > Devices > your headset > Headset settings > Developer Mode "
                + "> On. (Needs a free Meta developer account.) Restart the headset if Developer options don't appear.", 12, muted));
        section("2. Wireless debugging");
        card.addView(text("Open Android's Developer options (the button below; Horizon's own Settings hides them), "
                + "scroll down to Wireless debugging, turn it on and allow your network.", 12, muted));
        Flow d = flow();
        TextView dev = chip("Open Developer options", false);
        dev.setOnClickListener(v -> Permissions.developerOptions(act));
        d.addView(dev);
        card.addView(d);
        section("3. Pair and connect");
        card.addView(text("Tap “Pair device with pairing code”. On a computer on the same Wi-Fi run "
                + "adb pair IP:PAIR-PORT and enter the 6-digit code, then adb connect IP:PORT (the port on the main "
                + "Wireless debugging screen, not the pairing one). Or stay in the headset with an on-device adb app "
                + "(Shizuku, LADB or Termux's adb), which pair the same way.", 12, muted));
        section("4. Grant");
        if (Permissions.ADB_ONLY.length == 0) card.addView(text("Nothing to grant over adb right now.", 12, muted));
        for (String[] g : Permissions.ADB_ONLY) {
            card.addView(text(g[0], 13, PINK));
            TextView cmd = text("adb shell " + g[1], 12, AQUA);
            cmd.setTextIsSelectable(true);
            card.addView(cmd);
        }
        card.addView(text("Wireless debugging turns itself off after a restart or a Wi-Fi change; grants stay.", 11, 0x80f4e8ff));
    }

    View swatch;
    TextView hueL, strL, briL;

    /** Hue (rainbow track), strength and brightness sliders for the background tint, applied while dragging. */
    void tintControls() {
        final float h0 = ui().getFloat("tint_h", Pool.DEF_TINT_HUE), s0 = ui().getFloat("tint_s", 1f), b0 = ui().getFloat("tint_b", 1f);
        LinearLayout top = row();
        swatch = new View(act);
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(dp(34), dp(34));
        sl.setMargins(0, 0, dp(10), 0);
        swatch.setLayoutParams(sl);
        top.addView(swatch);
        TextView hint = text("Tints the room or sea behind the water", 11, 0x90f4e8ff);
        hint.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        top.addView(hint);
        TextView reset = chip("Reset", false);
        reset.setOnClickListener(v -> {
            ui().edit().putFloat("tint_h", Pool.DEF_TINT_HUE).putFloat("tint_s", 1f).putFloat("tint_b", 1f).apply();
            act.applySettings(); show();
        });
        top.addView(reset);
        card.addView(top);

        hueL = text("", 12, 0xc0f4e8ff); card.addView(hueL);
        SeekBar hue = new SeekBar(act);
        hue.setMax(360); hue.setProgress(Math.round(h0));
        int[] rainbow = new int[7];
        for (int i = 0; i < 7; i++) rainbow[i] = Color.HSVToColor(new float[]{i * 60f, 1f, 1f});
        GradientDrawable track = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, rainbow);
        track.setCornerRadius(dp(5)); track.setSize(-1, dp(10));
        hue.setProgressDrawable(new android.graphics.drawable.InsetDrawable(track, 0, dp(12), 0, dp(12)));
        hue.setSplitTrack(false);
        card.addView(hue, new LinearLayout.LayoutParams(-1, dp(36)));

        strL = text("", 12, 0xc0f4e8ff); card.addView(strL);
        SeekBar str = new SeekBar(act);
        str.setMax(300); str.setProgress(Math.round(s0 * 100));
        card.addView(str, new LinearLayout.LayoutParams(-1, dp(36)));

        briL = text("", 12, 0xc0f4e8ff); card.addView(briL);
        SeekBar bri = new SeekBar(act);
        bri.setMax(100); bri.setProgress(Math.round((b0 - 0.5f) * 100));   // 50 % .. 150 %
        card.addView(bri, new LinearLayout.LayoutParams(-1, dp(36)));

        SeekBar.OnSeekBarChangeListener l = new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar s, int p, boolean user) {
                if (user) {
                    ui().edit().putFloat("tint_h", hue.getProgress()).putFloat("tint_s", str.getProgress() / 100f)
                            .putFloat("tint_b", 0.5f + bri.getProgress() / 100f).apply();
                    act.applySettings();
                }
                tintLabels(hue.getProgress(), str.getProgress() / 100f, 0.5f + bri.getProgress() / 100f);
            }
            public void onStartTrackingTouch(SeekBar s) { }
            public void onStopTrackingTouch(SeekBar s) { }
        };
        hue.setOnSeekBarChangeListener(l); str.setOnSeekBarChangeListener(l); bri.setOnSeekBarChangeListener(l);
        tintLabels(h0, s0, b0);
    }

    void tintLabels(float h, float s, float b) {
        hueL.setText("Colour");
        strL.setText(String.format("Strength  %d%%", Math.round(s * 100)) + (Math.abs(s - 1) < 0.005f && Math.abs(h - Pool.DEF_TINT_HUE) < 0.5f ? "  (original)" : s < 0.005f ? "  (no tint)" : ""));
        briL.setText(String.format("Brightness  %d%%", Math.round(b * 100)));
        // swatch: a mid-grey room seen through the tint (what the shader does), at this brightness
        float[] c = Pool.tintRgb(h);
        int[] o = new int[3];
        for (int i = 0; i < 3; i++) {
            float mul = 1 + (c[i] - 1) * 0.14f * s * 3, add = c[i] * 0.034f * s * 3;   // x3 so the swatch shows the hue clearly
            o[i] = Math.max(0, Math.min(255, Math.round((0.55f * mul + add) * b * 255)));
        }
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(8)); g.setColor(Color.rgb(o[0], o[1], o[2])); g.setStroke(dp(1), 0x88ffffff);
        swatch.setBackground(g);
    }

    interface Pick { void pick(int i); }

    void onOff(String label, String key) {
        choice(label, new String[]{"On", "Off"}, ui().getBoolean(key, true) ? 0 : 1, i -> { ui().edit().putBoolean(key, i == 0).apply(); act.applySettings(); });
    }

    /** A label + a row of segmented chips (wraps onto two lines when narrow). */
    void choice(String label, String[] names, int sel, Pick pick) { choice(label, names, sel, pick, true); }

    /** enabled = false: shown greyed out and not tappable. */
    void choice(String label, String[] names, int sel, Pick pick, boolean enabled) {
        TextView l = text(label, 12, 0xc0f4e8ff);
        card.addView(l);
        Flow f = flow();
        for (int i = 0; i < names.length; i++) {
            final int k = i;
            TextView c = chip(names[i], i == sel);
            if (enabled) c.setOnClickListener(v -> { pick.pick(k); show(); });
            else c.setClickable(false);
            f.addView(c);
        }
        if (!enabled) { l.setAlpha(0.4f); f.setAlpha(0.4f); }
        card.addView(f);
    }

    void section(String name) {
        TextView t = text(name.toUpperCase(), 11, AQUA);
        t.setLetterSpacing(0.12f);
        t.setPadding(0, dp(12), 0, dp(2));
        card.addView(t);
    }

    LinearLayout row() {
        LinearLayout r = new LinearLayout(act);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(0, dp(3), 0, dp(3));
        return r;
    }

    TextView text(String s, int sp, int color) {
        TextView t = new TextView(act);
        t.setText(s); t.setTextSize(sp); t.setTextColor(color);
        return t;
    }

    TextView chip(String s, boolean on) {
        TextView t = text(s, 13, on ? Color.WHITE : PINK);
        t.setPadding(dp(12), dp(6), dp(12), dp(7));
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(16));
        g.setColor(on ? 0xcc8a4fb8 : 0x33ffffff);
        g.setStroke(dp(1), on ? ACCENT : 0x55ffffff);
        t.setBackground(g);
        t.setClickable(true);
        return t;
    }

    int dp(float v) { return Math.round(v * act.getResources().getDisplayMetrics().density); }
}
