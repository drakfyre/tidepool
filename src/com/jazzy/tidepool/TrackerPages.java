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
 * The calorie tracker's pages inside the gear-menu card (SettingsMenu pages): Today (live), History,
 * and the first-run onboarding (Launcher / Tracker / Both). Reads files/tracker/live.json and
 * history.json written by TrackerService in ":tracker"; settings go to files/tracker/settings.json.
 */
final class TrackerPages {
    static final int PAGE_TODAY = 2, PAGE_HISTORY = 3, PAGE_WELCOME = 4;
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

    // ---------------------------------------------------------------- Today
    TextView kcalT, actT, stateT, appT;
    Bar kcalBar, actBar;
    LinearLayout appsBox;
    TextView resetBtn;
    boolean resetArmed;

    void today() {
        LinearLayout big = new LinearLayout(act);
        big.setOrientation(LinearLayout.VERTICAL);
        kcalT = m.text("", 22, SettingsMenu.PINK);
        big.addView(kcalT);
        kcalBar = new Bar(act, 0xffff7fbf);
        big.addView(kcalBar, new LinearLayout.LayoutParams(-1, m.dp(10)));
        actT = m.text("", 15, SettingsMenu.PINK);
        actT.setPadding(0, m.dp(10), 0, 0);
        big.addView(actT);
        actBar = new Bar(act, SettingsMenu.AQUA);
        big.addView(actBar, new LinearLayout.LayoutParams(-1, m.dp(8)));
        stateT = m.text("", 11, 0x90f4e8ff);
        stateT.setPadding(0, m.dp(8), 0, 0);
        big.addView(stateT);
        m.card.addView(big);

        m.section("Today by app");
        appT = m.text("", 11, 0x90f4e8ff);
        m.card.addView(appT);
        appsBox = new LinearLayout(act);
        appsBox.setOrientation(LinearLayout.VERTICAL);
        m.card.addView(appsBox);
        if (!Permissions.usageAccess(act)) {
            SettingsMenu.Flow f = m.flow();
            TextView allow = m.chip("Allow Usage access", true);
            allow.setOnClickListener(v -> Permissions.ITEMS[3].grant.open(act));
            f.addView(allow);
            m.card.addView(f);
        }

        SettingsMenu.Flow nav = m.flow();
        TextView hist = m.chip("History ›", false);
        hist.setOnClickListener(v -> m.openPage(PAGE_HISTORY));
        nav.addView(hist);
        TrackerStore.Settings s = TrackerStore.Settings.load(act);
        TextView pause = m.chip(s.paused ? "▶ Resume" : "⏸ Pause", s.paused);
        pause.setOnClickListener(v -> { TrackerStore.putSetting(act, "paused", !TrackerStore.Settings.load(act).paused); m.show(); });
        nav.addView(pause);
        m.card.addView(nav);

        m.section("Goals + you");
        stepper("Daily goal", "goal_kcal", s.goalKcal, 25, 25, 3000, "%.0f kcal");
        stepper("Active minutes goal", "goal_active_min", s.goalActiveMin, 5, 5, 600, "%.0f min");
        stepper("Your weight", "weight_kg", s.weightKg, 1, 25, 300, "%.0f kg");
        stepper("Pop-up every", "milestone_kcal", s.milestoneKcal, 5, 5, 500, "%.0f kcal");
        m.choice("Count resting calories", new String[]{"Only while active", "All the time"}, s.countResting ? 1 : 0,
                i -> TrackerStore.putSetting(act, "count_resting", i == 1));
        SettingsMenu.Flow rf = m.flow();
        resetBtn = m.chip("Reset today", false);
        resetBtn.setOnClickListener(v -> {
            if (!resetArmed) { resetArmed = true; resetBtn.setText("Tap again to reset today"); return; }
            resetArmed = false;
            TrackerStore.putSetting(act, "reset_seq", TrackerStore.Settings.load(act).resetSeq + 1);
            m.show();
        });
        rf.addView(resetBtn);
        m.card.addView(rf);
        m.card.addView(m.text("Calories are estimated from your head's motion (the headset's own sensor), so arm-heavy "
                + "games may count low. Everything stays on the headset.", 10, 0x80f4e8ff));
        refresh();
    }

    /** Fills the live numbers (called every second while the Today page is open). */
    void refresh() {
        if (kcalT == null) return;
        JSONObject o = TrackerStore.read(act, TrackerStore.LIVE);
        TrackerStore.Settings s = TrackerStore.Settings.load(act);
        double kcal = o.optDouble("kcal", 0), goal = o.optDouble("goal_kcal", s.goalKcal);
        long act_s = o.optLong("active_s", 0);
        double goalMin = o.optDouble("goal_active_min", s.goalActiveMin);
        kcalT.setText(String.format(Locale.US, "🔥 %.0f / %.0f kcal", kcal, goal));
        kcalBar.set((float) (kcal / Math.max(1, goal)));
        actT.setText(String.format(Locale.US, "⏱ %d / %.0f active min", act_s / 60, goalMin));
        actBar.set((float) (act_s / 60.0 / Math.max(1, goalMin)));
        long upd = o.optLong("updated_ms", 0);
        boolean stale = System.currentTimeMillis() - upd > 15_000;
        String st = o.optString("state", "");
        stateT.setText(!Features.tracking(act) ? "Calorie tracking is off (gear menu > Features)"
                : stale ? "Starting the tracker…"
                : ("tracking".equals(st) ? (o.optBoolean("active", false) ? "Tracking · moving" : "Tracking")
                   : st.replace('_', ' ')) + "  ·  now: " + o.optString("app_label", ""));
        // per-app list, biggest first
        appsBox.removeAllViews();
        JSONObject apps = o.optJSONObject("apps"), labels = o.optJSONObject("labels");
        ArrayList<Object[]> rows = new ArrayList<>();
        if (apps != null) for (Iterator<String> it = apps.keys(); it.hasNext(); ) {
            String k = it.next();
            JSONObject a = apps.optJSONObject(k);
            if (a == null) continue;
            rows.add(new Object[]{labels != null ? labels.optString(k, k) : k, a.optDouble("kcal", 0), a.optLong("s", 0)});
        }
        Collections.sort(rows, (x, y) -> Double.compare((Double) y[1], (Double) x[1]));
        appT.setText(rows.isEmpty() ? "Nothing yet today." : "");
        for (int i = 0; i < Math.min(8, rows.size()); i++) {
            Object[] r = rows.get(i);
            LinearLayout row = m.row();
            TextView n = m.text((String) r[0], 13, SettingsMenu.PINK);
            n.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
            n.setSingleLine(true);
            n.setEllipsize(android.text.TextUtils.TruncateAt.END);
            row.addView(n);
            row.addView(m.text(String.format(Locale.US, "%.0f kcal · %d min", (Double) r[1], (Long) r[2] / 60), 12, 0xc0f4e8ff));
            appsBox.addView(row);
        }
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
        minus.setOnClickListener(x -> { v[0] = Math.max(min, v[0] - step); TrackerStore.putSetting(act, key, v[0]); val.setText(String.format(Locale.US, fmt, v[0])); refresh(); });
        plus.setOnClickListener(x -> { v[0] = Math.min(max, v[0] + step); TrackerStore.putSetting(act, key, v[0]); val.setText(String.format(Locale.US, fmt, v[0])); refresh(); });
        row.addView(minus); row.addView(val); row.addView(plus);
        m.card.addView(row);
    }

    // ---------------------------------------------------------------- History
    void history() {
        JSONObject days = TrackerStore.read(act, TrackerStore.HISTORY).optJSONObject("days");
        ArrayList<String> keys = new ArrayList<>();
        if (days != null) for (Iterator<String> it = days.keys(); it.hasNext(); ) keys.add(it.next());
        Collections.sort(keys, Collections.reverseOrder());
        if (keys.isEmpty()) m.card.addView(m.text("No days yet. Your first day shows up here tonight.", 12, 0xb0f4e8ff));
        SimpleDateFormat in = new SimpleDateFormat("yyyy-MM-dd", Locale.US), out = new SimpleDateFormat("EEE d MMM", Locale.US);
        int goals = 0;
        for (int i = 0; i < Math.min(90, keys.size()); i++) {
            JSONObject d = days.optJSONObject(keys.get(i));
            if (d == null) continue;
            double kcal = d.optDouble("kcal", 0), goal = d.optDouble("goal_kcal", 300);
            boolean hit = kcal >= goal;
            if (hit) goals++;
            String date;
            try { Date dt = in.parse(keys.get(i)); date = out.format(dt); } catch (Exception e) { date = keys.get(i); }
            LinearLayout row = m.row();
            TextView l = m.text((hit ? "✓ " : "   ") + date, 13, hit ? 0xffffd36b : SettingsMenu.PINK);
            l.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
            row.addView(l);
            row.addView(m.text(String.format(Locale.US, "%.0f / %.0f kcal · %d min", kcal, goal, d.optLong("active_s", 0) / 60), 12, 0xc0f4e8ff));
            m.card.addView(row);
            Bar b = new Bar(act, 0xffff7fbf);
            b.set((float) (kcal / Math.max(1, goal)));
            m.card.addView(b, new LinearLayout.LayoutParams(-1, m.dp(4)));
        }
        if (!keys.isEmpty()) m.card.addView(m.text(goals + " of " + Math.min(90, keys.size()) + " days at goal", 11, 0x90f4e8ff));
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
