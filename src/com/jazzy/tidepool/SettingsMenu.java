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
 * vol (0..1), mute, style, sort, wet, fish, spatial (0 off, 1 gentle, 2 normal, 3 strong), def_w/def_h.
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
    }

    SharedPreferences ui() { return act.getSharedPreferences("ui", android.content.Context.MODE_PRIVATE); }

    boolean shown() { return scrim.getVisibility() == View.VISIBLE; }

    void toggle() { if (shown()) hide(); else show(); }

    void hide() { scrim.setVisibility(View.GONE); scrim.removeAllViews(); }

    void show() {
        scrim.removeAllViews();
        ScrollView sv = new ScrollView(act);
        card = new LinearLayout(act);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(18), dp(12), dp(18), dp(14));
        card.setClickable(true);   // taps on the card don't close it
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xe0221a3c); bg.setCornerRadius(dp(18)); bg.setStroke(dp(1), 0x99ffb3d9);
        sv.setBackground(bg);
        sv.addView(card);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(340), -2, Gravity.TOP | Gravity.END);
        lp.setMargins(0, dp(52), dp(16), dp(12));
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
        choice("Wet tiles", new String[]{"On", "Off"}, ui().getBoolean("wet", true) ? 0 : 1, i -> { ui().edit().putBoolean("wet", i == 0).apply(); act.applySettings(); });

        // the sea
        section("The sea");
        choice("Fish", new String[]{"On", "Off"}, ui().getBoolean("fish", true) ? 0 : 1, i -> { ui().edit().putBoolean("fish", i == 0).apply(); act.applySettings(); });

        // window
        section("Window size");
        LinearLayout wr = row();
        TextView save = chip("Save current size", false);
        save.setOnClickListener(v -> { act.saveDefaultSize(); show(); });
        TextView reset = chip("Reset to default", false);
        reset.setOnClickListener(v -> { act.resetDefaultSize(); show(); });
        wr.addView(save); wr.addView(reset);
        card.addView(wr);
        int dw = ui().getInt("def_w", 0), dh = ui().getInt("def_h", 0);
        card.addView(text(dw > 0 ? "Opens at " + dw + " × " + dh + " (saved)" : "Opens at the standard size", 12, 0xb0f4e8ff));

        TextView ver = text("Tidepool " + act.versionName(), 11, 0x80f4e8ff);
        ver.setPadding(0, dp(10), 0, 0);
        card.addView(ver);
        scrim.setVisibility(View.VISIBLE);
    }

    interface Pick { void pick(int i); }

    /** A label + a row of segmented chips (wraps onto two lines when narrow). */
    void choice(String label, String[] names, int sel, Pick pick) {
        card.addView(text(label, 12, 0xc0f4e8ff));
        LinearLayout r = row();
        LinearLayout r2 = null;
        int chars = 0; for (String n : names) chars += n.length();
        final boolean wrap = names.length > 3 && chars > 24;   // long names (sort): two lines; short ones stay on one
        for (int i = 0; i < names.length; i++) {
            final int k = i;
            TextView c = chip(names[i], i == sel);
            c.setOnClickListener(v -> { pick.pick(k); show(); });
            if (wrap && i >= 2) { if (r2 == null) r2 = row(); r2.addView(c); } else r.addView(c);
        }
        card.addView(r);
        if (r2 != null) card.addView(r2);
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
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.setMargins(0, 0, dp(6), 0);
        t.setLayoutParams(lp);
        t.setClickable(true);
        return t;
    }

    int dp(float v) { return Math.round(v * act.getResources().getDisplayMetrics().density); }
}
