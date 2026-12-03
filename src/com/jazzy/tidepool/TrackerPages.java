package com.jazzy.tidepool;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.Iterator;
import java.util.Locale;

/**
 * Tracker bits inside the gear-menu card: the "Calorie tracker" settings section and the first-run
 * welcome page (Launcher / Tracker / Both). The tracker's own screen is TrackerScreen. Settings go to
 * files/tracker/settings.json, which TrackerService (":tracker") reloads.
 */
final class TrackerPages {
    static final int PAGE_WELCOME = 4;   // (2/3 were the old in-menu tracker pages, now TrackerScreen)
    final SettingsMenu m;
    final LauncherActivity act;

    TrackerPages(SettingsMenu m) { this.m = m; this.act = m.act; }

    /** A rounded progress bar (fraction of a goal; a little glow past 100 %). */
    static final class Bar extends View {
        float f;
        int color;
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        Bar(android.content.Context c, int color) { super(c); this.color = color; }
        void set(float f) { this.f = f; invalidate(); }
        @Override protected void onDraw(Canvas c) {
            float h = getHeight(), w = getWidth(), r = h / 2;
            p.setColor(0x33ffffff);
            c.drawRoundRect(new RectF(0, 0, w, h), r, r, p);
            p.setColor(f >= 1 ? 0xffffd36b : color);
            float fw = Math.max(h, Math.min(1, f) * w);
            if (f > 0) c.drawRoundRect(new RectF(0, 0, fw, h), r, r, p);
        }
    }

    // ---------------------------------------------------------------- tracker settings (gear menu)
    /** Goals, weight, pop-ups, resting rule, pause, reset: the gear menu's "Calorie tracker" section. */
    void trackerSettings() {
        TrackerStore.Settings s = TrackerStore.Settings.load(act);
        stepper("Daily goal", "goal_kcal", s.goalKcal, 25, 25, 3000, "%.0f kcal");
        stepper("Active minutes goal", "goal_active_min", s.goalActiveMin, 5, 5, 600, "%.0f min");
        stepper("Your weight", "weight_kg", s.weightKg, 1, 25, 300, "%.0f kg");
        stepper("Pop-up every", "milestone_kcal", s.milestoneKcal, 5, 5, 500, "%.0f kcal");
        m.choice("Count resting calories", new String[]{"Only while active", "All the time"}, s.countResting ? 1 : 0,
                i -> TrackerStore.putSetting(act, "count_resting", i == 1));
        m.choice("Grace after midnight", new String[]{"Off", "On"}, s.grace ? 1 : 0,
                i -> TrackerStore.putSetting(act, "grace", i == 1));
        stepper("Grace ends after", "grace_min", s.graceMin, 1, 1, 30, "%.0f min resting");
        m.card.addView(m.text("With grace on, a workout that's still going at midnight keeps counting toward the day "
                + "before (only active time), until you've had that many minutes without active time. 🌙", 10, 0x80f4e8ff));
        m.choice("Tracking", new String[]{"Running", "Paused"}, s.paused ? 1 : 0,
                i -> TrackerStore.putSetting(act, "paused", i == 1));
        SettingsMenu.Flow rf = m.flow();
        final TextView reset = m.chip("Reset today", false);
        final boolean[] armed = {false};
        reset.setOnClickListener(v -> {
            if (!armed[0]) { armed[0] = true; reset.setText("Tap again to reset today"); return; }
            armed[0] = false;
            TrackerStore.putSetting(act, "reset_seq", TrackerStore.Settings.load(act).resetSeq + 1);
            reset.setText("Today reset");
        });
        rf.addView(reset);
        m.card.addView(rf);
        m.card.addView(m.text("Calories are estimated from your head's motion (the headset's own sensor), so arm-heavy "
                + "games may count low. Everything stays on the headset.", 10, 0x80f4e8ff));
    }

    /** A setting with − / + buttons (writes files/tracker/settings.json, which the tracker reloads). */
    void stepper(String label, String key, double value, double step, double min, double max, String fmt) {
        LinearLayout row = m.row();
        TextView l = m.text(label, 13, SettingsMenu.PINK);
        l.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        row.addView(l);
        final double[] v = {value};
        TextView val = m.text(String.format(Locale.US, fmt, value), 13, 0xffffffff);
        val.setPadding(m.dp(8), 0, m.dp(8), 0);
        TextView minus = m.chip("−", false), plus = m.chip("+", false);
        minus.setOnClickListener(x -> { v[0] = Math.max(min, v[0] - step); TrackerStore.putSetting(act, key, v[0]); val.setText(String.format(Locale.US, fmt, v[0])); });
        plus.setOnClickListener(x -> { v[0] = Math.min(max, v[0] + step); TrackerStore.putSetting(act, key, v[0]); val.setText(String.format(Locale.US, fmt, v[0])); });
        row.addView(minus); row.addView(val); row.addView(plus);
        m.card.addView(row);
    }

    // ---------------------------------------------------------------- first run
    void welcome() {
        m.card.addView(m.text("How would you like to use Tidepool?", 14, SettingsMenu.PINK));
        m.card.addView(m.text("You can change this any time in the gear menu.", 11, 0x90f4e8ff));
        big("🌊  Launcher", "Your apps as crystal tiles floating on the water", true, false);
        big("🔥  Calorie tracker", "Counts what you burn while you play, with pop-ups at milestones", false, true);
        big("✨  Both", "The launcher, with your calories one tap away", true, true);
    }

    void big(String title, String sub, boolean launcher, boolean tracking) {
        LinearLayout b = new LinearLayout(act);
        b.setOrientation(LinearLayout.VERTICAL);
        b.setPadding(m.dp(14), m.dp(10), m.dp(14), m.dp(12));
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setCornerRadius(m.dp(14)); g.setColor(0x33ffffff); g.setStroke(m.dp(1), 0x66ffb3d9);
        b.setBackground(g);
        b.addView(m.text(title, 16, 0xffffffff));
        b.addView(m.text(sub, 12, 0xc0f4e8ff));
        b.setClickable(true);
        b.setOnClickListener(v -> act.chooseFeatures(launcher, tracking));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(0, m.dp(10), 0, 0);
        m.card.addView(b, lp);
    }
}
