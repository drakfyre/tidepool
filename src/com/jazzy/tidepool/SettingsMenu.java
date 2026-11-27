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

    SettingsMenu(LauncherActivity act, FrameLayout root) {
        this.act = act;
        scrim = new FrameLayout(act);
        scrim.setBackgroundColor(0x55000814);
        scrim.setVisibility(View.GONE);
        scrim.setClickable(true);
        scrim.setOnClickListener(v -> hide());
        root.addView(scrim, new FrameLayout.LayoutParams(-1, -1));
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

    void hide() { scrim.setVisibility(View.GONE); scrim.removeAllViews(); scroll = null; }

    ScrollView scroll;

    void show() {
        // rebuilding while open (a setting tapped, resize, update status): keep the scroll position
        final int keepY = shown() && scroll != null ? scroll.getScrollY() : 0;
        scrim.removeAllViews();
        ScrollView sv = new ScrollView(act);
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
        TextView title = text("Tidepool settings", 16, PINK); title.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        tr.addView(title);
        TextView close = chip("✕", false); close.setOnClickListener(v -> hide()); tr.addView(close);
        card.addView(tr);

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
        choice("Art", new String[]{"Wide", "Square", "Icons"}, act.style(), i -> act.setStyle(i));
        choice("Sort", Apps.SORT_NAMES, ui().getInt("sort", Apps.SORT_AZ), i -> { ui().edit().putInt("sort", i).apply(); act.resort(); });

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

        // boot
        section("On headset startup");
        boolean bootBg = ui().getBoolean("boot_bg", true);
        choice("Start Tidepool service in background (Open in Notifications)", new String[]{"On", "Off"}, bootBg ? 0 : 1,
                i -> ui().edit().putBoolean("boot_bg", i == 0).apply());
        // the app only starts at boot together with the service: greyed out while the service is off
        choice("Start Tidepool app", new String[]{"On", "Off"}, ui().getBoolean("boot_panel", false) ? 0 : 1,
                i -> ui().edit().putBoolean("boot_panel", i == 0).apply(), bootBg);

        // updates
        section("Updates");
        choice("Auto-update from GitHub", new String[]{"On", "Off"}, Updater.auto(act) ? 0 : 1,
                i -> ui().edit().putBoolean("autoupdate", i == 0).apply());
        Flow ur = flow();
        TextView check = chip("Check now", false);
        check.setOnClickListener(v -> act.checkForUpdate());
        ur.addView(check);
        card.addView(ur);
        card.addView(text(Updater.describe(act), 12, 0xb0f4e8ff));

        TextView ver = text("Tidepool " + act.versionName(), 11, 0x80f4e8ff);
        ver.setPadding(0, dp(10), 0, 0);
        card.addView(ver);
        scrim.setVisibility(View.VISIBLE);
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
