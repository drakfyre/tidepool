package com.jazzy.tidepool;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;

/**
 * The calorie tracker's own screen (Jazzy, 2026-11-27): the tiles sink into the water and this rises from
 * where they were. Views carried over from CalHUD's Godot UI:
 *  - Today: kcal + active-minute progress, this week's strip, today's apps
 *  - Calendar: the month, each day coloured by how close it got to the goal (purple -> amber -> green,
 *    a star well past it); tap a day to open it
 *  - Day: a time-of-day histogram (10-minute bars stacked by the app in front) + time / active / kcal per app
 * Reads files/tracker/ (live.json, history.json, timeline/<day>.csv) written by TrackerService.
 * Settings for the tracker live in the gear menu.
 */
final class TrackerScreen {
    static final int TODAY = 0, CALENDAR = 1, DAY = 2;
    static final int PINK = SettingsMenu.PINK, AQUA = SettingsMenu.AQUA, DIM = 0xa0f4e8ff, GOLD = 0xffffd36b;
    static final String[] MONTHS = {"January", "February", "March", "April", "May", "June", "July",
            "August", "September", "October", "November", "December"};

    final LauncherActivity act;
    final FrameLayout root;       // full-panel layer over the water
    final LinearLayout body;      // the glass card
    final LinearLayout content;
    TextView[] tabs = new TextView[3];
    TextView back;
    int view = TODAY;
    String dayKey;                // Day view
    int calYear, calMonth;        // Calendar view
    int chartMode = 0;            // Day chart: 0 calories, 1 time on your head, 2 active time
    static final String[] CHART_MODES = {"Calories", "Time", "Active time"};
    boolean open;

    TrackerScreen(LauncherActivity act, FrameLayout parent) {
        this.act = act;
        root = new FrameLayout(act);
        root.setVisibility(View.GONE);
        root.setClickable(true);   // the tiles underneath don't get touches while it's up
        body = new LinearLayout(act);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(16), dp(10), dp(16), dp(12));
        GradientDrawable g = new GradientDrawable();
        g.setColor(0xc81a1530); g.setCornerRadius(dp(22)); g.setStroke(dp(1), 0x88ff7fbf);
        body.setBackground(g);
        // header: ‹ Apps   Today  Calendar  Day
        LinearLayout head = new LinearLayout(act);
        head.setGravity(Gravity.CENTER_VERTICAL);
        back = chip("‹ Apps", false);
        back.setOnClickListener(v -> act.closeTracker());
        head.addView(back);
        View sp = new View(act);
        head.addView(sp, new LinearLayout.LayoutParams(0, 1, 1));
        String[] names = {"Today", "Calendar", "Day"};
        for (int i = 0; i < 3; i++) {
            final int k = i;
            tabs[i] = chip(names[i], false);
            tabs[i].setOnClickListener(v -> { if (k == DAY && dayKey == null) dayKey = today(); show(k); });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.setMargins(dp(6), 0, 0, 0);
            head.addView(tabs[i], lp);
        }
        body.addView(head);
        ScrollView sv = new ScrollView(act) {
            @Override public boolean dispatchGenericMotionEvent(MotionEvent e) {   // the wheel stays here
                boolean used = super.dispatchGenericMotionEvent(e);
                return used || e.getActionMasked() == MotionEvent.ACTION_SCROLL;
            }
        };
        content = new LinearLayout(act);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(0, dp(8), 0, 0);
        sv.addView(content);
        body.addView(sv, new LinearLayout.LayoutParams(-1, 0, 1));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-1, -1);
        lp.setMargins(dp(26), dp(64), dp(26), dp(22));
        root.addView(body, lp);
        parent.addView(root, new FrameLayout.LayoutParams(-1, -1));
        Calendar c = Calendar.getInstance();
        calYear = c.get(Calendar.YEAR); calMonth = c.get(Calendar.MONTH);
        root.postDelayed(tick, 1000);
    }

    /** Rise from the water (after the tiles have sunk). */
    void open(boolean animate) {
        open = true;
        back.setVisibility(Features.launcher(act) ? View.VISIBLE : View.GONE);
        show(view);
        root.setVisibility(View.VISIBLE);
        root.animate().cancel();
        if (animate) {
            root.setAlpha(0); root.setTranslationY(dp(70)); root.setScaleX(0.96f); root.setScaleY(0.96f);
            root.animate().alpha(1).translationY(0).scaleX(1).scaleY(1).setStartDelay(380).setDuration(650)
                    .setInterpolator(new android.view.animation.DecelerateInterpolator(2f)).start();
        } else { root.setAlpha(1); root.setTranslationY(0); root.setScaleX(1); root.setScaleY(1); }
    }

    /** Sink back into the water (the tiles rise again). */
    void close() {
        open = false;
        root.animate().cancel();
        root.animate().alpha(0).translationY(dp(60)).setStartDelay(0).setDuration(380)
                .withEndAction(() -> { if (!open) root.setVisibility(View.GONE); }).start();
    }

    final Runnable tick = new Runnable() {   // live numbers on Today / today's Day view
        public void run() {
            if (open && (view == TODAY || (view == DAY && (today().equals(dayKey) || liveDay().equals(dayKey))))) show(view);
            root.postDelayed(this, view == TODAY ? 2000 : 15000);
        }
    };

    void show(int v) {
        view = v;
        for (int i = 0; i < 3; i++) style(tabs[i], i == v);
        content.removeAllViews();
        if (v == TODAY) todayView();
        else if (v == CALENDAR) calendarView();
        else dayView();
    }

    // ---------------------------------------------------------------- data
    static String today() { return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new java.util.Date()); }

    JSONObject live() { return TrackerStore.read(act, TrackerStore.LIVE); }
    JSONObject history() { return TrackerStore.read(act, TrackerStore.HISTORY); }

    /** The day the tracker is counting: today, or yesterday during grace after midnight. */
    String liveDay() { return live().optString("day", today()); }

    /** A day's totals: the counted day's from live.json (fresher), others from history.json. */
    JSONObject dayData(String key) {
        JSONObject l = live();
        if (key.equals(l.optString("day", today())) && l.length() > 0) return l;
        JSONObject days = history().optJSONObject("days");
        JSONObject d = days != null ? days.optJSONObject(key) : null;
        return d != null ? d : new JSONObject();
    }

    String label(String pkg) {
        if ("home".equals(pkg)) return "Menus";
        if ("unknown".equals(pkg)) return "Unknown app";
        JSONObject l = live().optJSONObject("labels");
        if (l != null && l.has(pkg)) return l.optString(pkg);
        l = history().optJSONObject("labels");
        if (l != null && l.has(pkg)) return l.optString(pkg);
        return pkg;
    }

    /** A steady colour per app (pastel on the dark glass; Menus grey). */
    static int appColor(String pkg) {
        if ("home".equals(pkg)) return 0xff8a8fa8;
        float h = ((pkg.hashCode() * 0x9E3779B1L) >>> 8) % 360;
        return Color.HSVToColor(new float[]{h, 0.45f, 1f});
    }

    double goalOf(JSONObject d) {
        double g = d.optDouble("goal_kcal", 0);
        return g > 0 ? g : TrackerStore.Settings.load(act).goalKcal;
    }

    // ---------------------------------------------------------------- Today
    void todayView() {
        JSONObject l = live();
        TrackerStore.Settings s = TrackerStore.Settings.load(act);
        double kcal = l.optDouble("kcal", 0), goal = goalOf(l);
        long actS = l.optLong("active_s", 0);
        double goalMin = l.optDouble("goal_active_min", s.goalActiveMin);
        TextView big = text(String.format(Locale.US, "🔥 %.0f", kcal), 34, 0xffffffff);
        boolean grace = l.optBoolean("in_grace", false);
        String forDay = grace ? "for " + TrackerService.weekday(l.optString("day")) : "today";
        TextView of = text(String.format(Locale.US, "  of %.0f kcal %s", goal, forDay) + (kcal >= goal ? "  ✨ goal reached!" : ""), 15, PINK);
        LinearLayout r = new LinearLayout(act);
        r.setGravity(Gravity.BOTTOM);
        r.addView(big); r.addView(of);
        content.addView(r);
        bar(kcal / Math.max(1, goal), 0xffff7fbf, 12);
        if (grace) {
            long left = l.optLong("grace_left_s", 0);
            TextView g = text(String.format(Locale.US, "🌙 Grace time: you were still going at midnight, so this still counts for %s. "
                    + "It ends after %.0f min without active time (%d:%02d left if you stop now).",
                    TrackerService.weekday(l.optString("day")), s.graceMin, left / 60, left % 60), 13, 0xffc9b8ff);
            GradientDrawable gb = new GradientDrawable();
            gb.setCornerRadius(dp(12)); gb.setColor(0x334a3a9a); gb.setStroke(dp(1), 0x66c9b8ff);
            g.setBackground(gb);
            g.setPadding(dp(10), dp(6), dp(10), dp(7));
            LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(-1, -2);
            glp.setMargins(0, dp(8), 0, 0);
            content.addView(g, glp);
        }
        content.addView(pad(text(String.format(Locale.US, "⏱ %d of %.0f active minutes", actS / 60, goalMin), 15, PINK), 10));
        bar(actS / 60.0 / Math.max(1, goalMin), AQUA, 8);
        long upd = l.optLong("updated_ms", 0);
        String st = l.optString("state", "");
        String state = !Features.tracking(act) ? "Calorie tracking is off (gear menu > Features)"
                : TrackerService.unavailable(st) ? "⚠ Motion sensor not available"
                : System.currentTimeMillis() - upd > 15_000 ? "Starting the tracker…"
                : ("tracking".equals(st) ? (l.optBoolean("active", false) ? "Tracking · you're moving" : "Tracking") : st.replace('_', ' '))
                  + (s.paused ? " (paused)" : "") + "  ·  now: " + l.optString("app_label", "");
        content.addView(pad(text(state, 11, DIM), 6));
        if (Features.tracking(act) && TrackerService.unavailable(st))
            content.addView(pad(text("Tidepool can't count calories on this headset: it couldn't find the headset's "
                    + "motion sensor, which the tracker needs. The launcher still works normally. If you think this "
                    + "headset should be supported, please let us know on GitHub (drakfyre/tidepool).", 13, 0xffffc27a), 8));

        content.addView(section("This week"));
        content.addView(new WeekStrip(act, week()), new LinearLayout.LayoutParams(-1, dp(92)));

        content.addView(section(grace ? TrackerService.weekday(l.optString("day")) + "'s apps" : "Today's apps"));
        appTable(l);
        TextView more = chip(grace ? "Timeline (" + TrackerService.weekday(l.optString("day")) + ") ›" : "Today's timeline ›", false);
        more.setOnClickListener(v -> { dayKey = grace ? l.optString("day") : today(); show(DAY); });
        content.addView(pad(more, 8));
        if (!Permissions.usageAccess(act)) {
            TextView allow = chip("Allow Usage access to see calories per app", true);
            allow.setOnClickListener(v -> Permissions.ITEMS[3].grant.open(act));
            content.addView(pad(allow, 6));
        }
    }

    /** This week Mon..Sun: {label, kcal, goal, isToday}. */
    ArrayList<Object[]> week() {
        ArrayList<Object[]> w = new ArrayList<>();
        Calendar c = Calendar.getInstance();
        int dow = (c.get(Calendar.DAY_OF_WEEK) + 5) % 7;   // Mon = 0
        c.add(Calendar.DAY_OF_MONTH, -dow);
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        String[] letters = {"M", "T", "W", "T", "F", "S", "S"};
        String t = today();
        for (int i = 0; i < 7; i++) {
            String k = f.format(c.getTime());
            JSONObject d = dayData(k);
            w.add(new Object[]{letters[i], d.optDouble("kcal", 0), goalOf(d), k.equals(t), k});
            c.add(Calendar.DAY_OF_MONTH, 1);
        }
        return w;
    }

    /** Per-app table for a day: app, time, active, kcal (biggest kcal first). */
    void appTable(JSONObject d) {
        JSONObject apps = d.optJSONObject("apps");
        ArrayList<String> keys = new ArrayList<>();
        if (apps != null) for (Iterator<String> it = apps.keys(); it.hasNext(); ) keys.add(it.next());
        if (keys.isEmpty()) { content.addView(text("Nothing logged yet.", 12, DIM)); return; }
        final JSONObject a = apps;
        Collections.sort(keys, (x, y) -> Double.compare(a.optJSONObject(y).optDouble("kcal", 0), a.optJSONObject(x).optDouble("kcal", 0)));
        LinearLayout hdr = row();
        hdr.addView(cell("App", 11, DIM, 1)); hdr.addView(cell("Time", 11, DIM, 0)); hdr.addView(cell("Active", 11, DIM, 0)); hdr.addView(cell("kcal", 11, DIM, 0));
        content.addView(hdr);
        for (int i = 0; i < Math.min(12, keys.size()); i++) {
            String k = keys.get(i);
            JSONObject e = a.optJSONObject(k);
            LinearLayout r = row();
            TextView n = cell("● " + label(k), 13, appColor(k), 1);
            r.addView(n);
            r.addView(cell(min(e.optDouble("s", 0)), 13, PINK, 0));
            r.addView(cell(min(e.optDouble("active_s", 0)), 13, PINK, 0));
            r.addView(cell(String.format(Locale.US, "%.0f", e.optDouble("kcal", 0)), 13, 0xffff9fd0, 0));
            content.addView(r);
        }
    }

    static String min(double s) {
        long m = Math.round(s / 60);
        return m >= 60 ? (m / 60) + "h " + (m % 60) + "m" : m + "m";
    }

    // ---------------------------------------------------------------- Calendar
    void calendarView() {
        LinearLayout nav = row();
        TextView prev = chip("‹", false), next = chip("›", false);
        prev.setOnClickListener(v -> { calMonth--; if (calMonth < 0) { calMonth = 11; calYear--; } show(CALENDAR); });
        next.setOnClickListener(v -> { calMonth++; if (calMonth > 11) { calMonth = 0; calYear++; } show(CALENDAR); });
        TextView title = text(MONTHS[calMonth] + " " + calYear, 18, 0xffffffff);
        title.setGravity(Gravity.CENTER);
        nav.addView(prev);
        nav.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        nav.addView(next);
        content.addView(nav);
        MonthGrid g = new MonthGrid(act, calYear, calMonth);
        content.addView(g, new LinearLayout.LayoutParams(-1, dp(300)));
        content.addView(pad(text("Purple → amber as a day gets close to its goal, green when it's met, a star well past it, 🌙 if it got grace time after midnight. Tap a day to open it.", 11, DIM), 6));
        // month summary
        int days = 0, hits = 0; double sum = 0;
        for (Object[] c : g.cells) if (c != null && (Double) c[1] > 0) { days++; sum += (Double) c[1]; if ((Double) c[1] >= (Double) c[2]) hits++; }
        if (days > 0) content.addView(pad(text(String.format(Locale.US, "%d days tracked · %d at goal · %.0f kcal in all · %.0f a day", days, hits, sum, sum / days), 12, PINK), 6));
    }

    /** Purple (0) -> amber (near the goal) -> green (met) -> bright green (well past). */
    static int goalColor(double f) {
        if (f <= 0) return 0x22ffffff;
        if (f >= 1.5) return 0xff3ee68a;
        if (f >= 1) return 0xff2fb86e;
        float[] a = {275, 0.55f, 0.55f}, b = {38, 0.85f, 0.95f};
        float t = (float) Math.pow(f, 1.3);
        return Color.HSVToColor(new float[]{a[0] + (b[0] + 360 - a[0]) * t, a[1] + (b[1] - a[1]) * t, a[2] + (b[2] - a[2]) * t});
    }

    final class MonthGrid extends View {
        final Object[][] cells = new Object[42][];   // {day number, kcal, goal, key}
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        MonthGrid(Context c, int y, int m) {
            super(c);
            Calendar cal = Calendar.getInstance();
            cal.set(y, m, 1);
            int first = (cal.get(Calendar.DAY_OF_WEEK) + 5) % 7, n = cal.getActualMaximum(Calendar.DAY_OF_MONTH);
            for (int d = 1; d <= n; d++) {
                String k = String.format(Locale.US, "%04d-%02d-%02d", y, m + 1, d);
                JSONObject j = dayData(k);
                cells[first + d - 1] = new Object[]{d, j.optDouble("kcal", 0), goalOf(j), k, graceKcal(j) > 0};
            }
        }
        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), cw = w / 7, top = dp(22), ch = (getHeight() - top) / 6;
            p.setTextAlign(Paint.Align.CENTER);
            p.setTextSize(dp(11)); p.setColor(DIM);
            String[] wd = {"Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"};
            for (int i = 0; i < 7; i++) c.drawText(wd[i], cw * i + cw / 2, dp(14), p);
            String t = today();
            for (int i = 0; i < 42; i++) {
                Object[] e = cells[i];
                if (e == null) continue;
                float x = cw * (i % 7), y = top + ch * (i / 7);
                RectF r = new RectF(x + dp(3), y + dp(3), x + cw - dp(3), y + ch - dp(3));
                double f = (Double) e[1] / Math.max(1, (Double) e[2]);
                p.setColor(goalColor(f));
                c.drawRoundRect(r, dp(8), dp(8), p);
                if (e[3].equals(t)) { p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(dp(2)); p.setColor(0xffffffff); c.drawRoundRect(r, dp(8), dp(8), p); p.setStyle(Paint.Style.FILL); }
                p.setColor((Double) e[1] > 0 ? 0xffffffff : DIM);
                p.setTextSize(dp(12));
                c.drawText(String.valueOf(e[0]) + (f >= 1.5 ? " ★" : "") + ((Boolean) e[4] ? " 🌙" : ""), r.centerX(), r.top + dp(15), p);
                if ((Double) e[1] > 0) { p.setTextSize(dp(10)); p.setColor(0xe0ffffff); c.drawText(String.format(Locale.US, "%.0f", (Double) e[1]), r.centerX(), r.bottom - dp(6), p); }
            }
        }
        @Override public boolean onTouchEvent(MotionEvent ev) {
            if (ev.getActionMasked() != MotionEvent.ACTION_UP) return true;
            float cw = getWidth() / 7f, top = dp(22), ch = (getHeight() - top) / 6;
            int col = (int) (ev.getX() / cw), rw = (int) ((ev.getY() - top) / ch);
            int i = rw * 7 + col;
            if (rw >= 0 && i >= 0 && i < 42 && cells[i] != null) { dayKey = (String) cells[i][3]; show(DAY); }
            return true;
        }
    }

    // ---------------------------------------------------------------- Day
    void dayView() {
        if (dayKey == null) dayKey = today();
        LinearLayout nav = row();
        TextView prev = chip("‹", false), next = chip("›", false);
        prev.setOnClickListener(v -> step(-1));
        next.setOnClickListener(v -> step(1));
        String title;
        try {
            java.util.Date d = new SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(dayKey);
            title = today().equals(dayKey) ? "Today" : new SimpleDateFormat("EEEE d MMMM", Locale.US).format(d);
        } catch (Exception e) { title = dayKey; }
        TextView t = text(title, 18, 0xffffffff);
        t.setGravity(Gravity.CENTER);
        nav.addView(prev);
        nav.addView(t, new LinearLayout.LayoutParams(0, -2, 1));
        if (!today().equals(dayKey)) nav.addView(next);
        content.addView(nav);
        JSONObject d = dayData(dayKey);
        content.addView(pad(text(String.format(Locale.US, "%.0f / %.0f kcal · %s active · %s on your head", d.optDouble("kcal", 0), goalOf(d),
                min(d.optDouble("active_s", 0)), min(d.optDouble("worn_s", 0))), 13, PINK), 4));
        // Grace: this day's own (columns past midnight), and the part of this day that went to the day before.
        JSONObject g = d.optJSONObject("grace");
        boolean graceNow = d.optBoolean("in_grace", false);
        if (g != null && (graceNow || g.optDouble("kcal", 0) > 0 || g.optInt("end_min", 0) > 0))
            content.addView(pad(text(String.format(Locale.US, "🌙 +%.0f kcal, %s active in grace after midnight%s",
                    g.optDouble("kcal", 0), min(g.optDouble("active_s", 0)),
                    graceNow ? " (still going)" : g.optInt("end_min", 0) > 0 ? " (until " + hm(g.optInt("end_min")) + ")" : ""), 12, 0xffc9b8ff), 2));
        int handedBack = 0;   // minutes after midnight that counted for the day before
        JSONObject pd = dayData(shift(dayKey, -1)), pg = pd.optJSONObject("grace");
        if (pg != null && pg.optInt("end_min", 0) > 1440) {
            handedBack = pg.optInt("end_min") - 1440;
            content.addView(pad(text(String.format(Locale.US, "🌙 0:00–%s counted for %s (grace): %.0f kcal",
                    hm(pg.optInt("end_min")), TrackerService.weekday(shift(dayKey, -1)), pg.optDouble("kcal", 0)), 12, 0xffc9b8ff), 2));
        }
        Map<String, double[]>[] bins = timeline(dayKey);
        boolean any = false, anyActive = false;
        for (Map<String, double[]> b : bins) if (b != null) for (double[] v : b.values()) { any = true; if (v[3] > 0) anyActive = true; }
        LinearLayout modes = row();
        for (int i = 0; i < 3; i++) {
            final int k = i;
            TextView c = chip(CHART_MODES[i], i == chartMode);
            c.setOnClickListener(v -> { chartMode = k; show(DAY); });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.setMargins(0, dp(6), dp(6), dp(2));
            modes.addView(c, lp);
        }
        content.addView(modes);
        if (!any && handedBack > 0) any = true;   // still draw the band that went to the day before
        if (!any) content.addView(pad(text("No timeline for this day.", 12, DIM), 8));
        else if (chartMode == 2 && !anyActive) content.addView(pad(text("No active-time data for this day.", 12, DIM), 8));
        else {
            DayChart dc = new DayChart(act, bins, chartMode, handedBack);
            content.addView(dc, new LinearLayout.LayoutParams(-1, dp(190)));
            dc.post(() -> { int[] xy = new int[2]; dc.getLocationInWindow(xy); act.log("CHART at " + xy[0] + "," + xy[1] + " size " + dc.getWidth() + "x" + dc.getHeight() + " bins " + dc.lo + ".." + dc.hi + " mode " + chartMode); });
            content.addView(text("Point at a bar (or touch it) to see what's in it.", 10, 0x80f4e8ff));
        }
        content.addView(section("Apps"));
        appTable(d);
    }

    /** "0:23" for a minute of the day (past 1440 = after midnight). */
    static String hm(int minute) { return String.format(Locale.US, "%d:%02d", (minute / 60) % 24, minute % 60); }

    /** The yyyy-MM-dd dd days from key. */
    static String shift(String key, int dd) {
        try {
            SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
            Calendar c = Calendar.getInstance();
            c.setTime(f.parse(key));
            c.add(Calendar.DAY_OF_MONTH, dd);
            return f.format(c.getTime());
        } catch (Exception e) { return key; }
    }

    static double graceKcal(JSONObject d) {
        JSONObject g = d.optJSONObject("grace");
        return g == null ? 0 : Math.max(g.optDouble("kcal", 0), d.optBoolean("in_grace", false) ? 0.001 : 0);
    }

    void step(int dd) {
        try {
            SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
            Calendar c = Calendar.getInstance();
            c.setTime(f.parse(dayKey));
            c.add(Calendar.DAY_OF_MONTH, dd);
            String k = f.format(c.getTime());
            if (k.compareTo(today()) <= 0) { dayKey = k; show(DAY); }
        } catch (Exception ignored) { }
    }

    /** Ten-minute bins: app -> {kcal, seconds, active seconds (or 0), has-active flag}, from timeline/<day>.csv
     *  ("minute,pkg,kcal,seconds[,active_seconds]"; the 5th column is newer) + the counted day's unwritten minutes.
     *  Bins 0..143 are the day itself; 144+ are grace after its midnight (minutes 1440+). */
    static final int BINS = 144 + TrackerService.GRACE_MAX_MIN / 10 + 1;

    @SuppressWarnings("unchecked")
    Map<String, double[]>[] timeline(String key) {
        Map<String, double[]>[] bins = new HashMap[BINS];
        File f = new File(new File(TrackerStore.dir(act), "timeline"), key + ".csv");
        if (f.exists()) try (BufferedReader r = new BufferedReader(new FileReader(f))) {
            String line;
            while ((line = r.readLine()) != null) {
                String[] v = line.split(",");
                if (v.length < 4) continue;
                try { add(bins, Integer.parseInt(v[0]), v[1], Double.parseDouble(v[2]), Double.parseDouble(v[3]), v.length > 4 ? Double.parseDouble(v[4]) : -1); } catch (Exception ignored) { }
            }
        } catch (Exception ignored) { }
        if (key.equals(liveDay())) {
            JSONArray rec = live().optJSONArray("recent");
            if (rec != null) for (int i = 0; i < rec.length(); i++) {
                JSONArray e = rec.optJSONArray(i);
                if (e != null) add(bins, e.optInt(0), e.optString(1), e.optDouble(2), e.optDouble(3), e.length() > 4 ? e.optDouble(4) : -1);
            }
        }
        return bins;
    }

    /** activeS < 0 = this row has no active-time column (older files). v = {kcal, seconds, active seconds, has active}. */
    static void add(Map<String, double[]>[] bins, int minute, String pkg, double kcal, double s, double activeS) {
        int b = Math.max(0, Math.min(BINS - 1, minute / 10));
        if (bins[b] == null) bins[b] = new HashMap<>();
        double[] v = bins[b].get(pkg);
        if (v == null) bins[b].put(pkg, v = new double[4]);
        v[0] += kcal; v[1] += s;
        if (activeS >= 0) { v[2] += activeS; v[3] = 1; }
    }

    /** The day as 10-minute bars stacked by app, in calories / minutes on your head / active minutes.
     *  Hover (mouse) or touch a bar: a read-out with the slot, its total and each app's part. */
    final class DayChart extends View {
        final Map<String, double[]>[] bins;
        final int mode;               // 0 kcal, 1 time, 2 active time
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        int lo = BINS - 1, hi = 0, sel = -1;
        final int handedBackBins;     // bins at the start that counted for the day before (grace)
        final int handedBackMin;
        double max = 0.5;
        DayChart(Context c, Map<String, double[]>[] bins, int mode, int handedBackMin) {
            super(c);
            this.bins = bins; this.mode = mode;
            this.handedBackMin = handedBackMin;
            handedBackBins = (handedBackMin + 9) / 10;
            if (handedBackBins > 0) { lo = 0; hi = Math.max(hi, handedBackBins - 1); }
            for (int i = 0; i < BINS; i++) if (bins[i] != null && !bins[i].isEmpty()) {
                lo = Math.min(lo, i); hi = Math.max(hi, i);
                double s = 0; for (double[] v : bins[i].values()) s += val(v);
                max = Math.max(max, s);
            }
            if (mode != 0) max = Math.max(max, 60);   // time modes: at least a full minute scale
            if (lo > hi) lo = hi = 0;
            lo = Math.max(0, (lo / 6) * 6); hi = Math.min(BINS - 1, ((hi / 6) + 1) * 6 - 1);   // whole hours
            setFocusable(true);
        }
        /** This app-bin's value in the chart's unit (kcal or seconds). */
        double val(double[] v) { return mode == 0 ? v[0] : mode == 1 ? v[1] : v[2]; }
        String fmt(double x) {
            if (mode == 0) return String.format(Locale.US, x < 10 ? "%.1f kcal" : "%.0f kcal", x);
            long sec = Math.round(x);
            return sec >= 60 ? (sec / 60) + " min" + (sec % 60 > 0 ? " " + (sec % 60) + " s" : "") : sec + " s";
        }
        float barW() { return getWidth() / (float) (hi - lo + 1); }
        int binAt(float x) { int i = lo + (int) (x / barW()); return i < lo || i > hi ? -1 : i; }
        @Override public boolean onHoverEvent(MotionEvent e) {
            int a = e.getActionMasked();
            int s2 = a == MotionEvent.ACTION_HOVER_EXIT ? -1 : binAt(e.getX());
            if (s2 != sel) { sel = s2; invalidate(); }
            return true;
        }
        @Override public boolean onTouchEvent(MotionEvent e) {
            int a = e.getActionMasked();
            if (a == MotionEvent.ACTION_DOWN || a == MotionEvent.ACTION_MOVE) { getParent().requestDisallowInterceptTouchEvent(true); int s2 = binAt(e.getX()); if (s2 != sel) { sel = s2; invalidate(); } }
            return true;
        }
        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight() - dp(18);
            int n = hi - lo + 1;
            float bw = w / n;
            // Grace: a moonlit band past midnight (this day's extra columns) and over the start of a day
            // whose first minutes went to the day before, split by a dashed midnight line.
            p.setColor(0x223f2f8f);
            if (hi >= 144) c.drawRect((144 - lo) * bw, 0, w, h, p);
            if (handedBackBins > 0 && lo == 0) c.drawRect(0, 0, handedBackMin / 10f * bw, h, p);
            if (hi >= 144 && lo < 144) {
                p.setColor(0x99c9b8ff);
                float mx = (144 - lo) * bw;
                for (float y = 0; y < h; y += dp(8)) c.drawRect(mx - 1, y, mx + 1, Math.min(h, y + dp(4)), p);
            }
            p.setTextSize(dp(10)); p.setColor(0xccc9b8ff);
            if (hi >= 144) { p.setTextAlign(Paint.Align.LEFT); c.drawText("🌙 grace", (144 - lo) * bw + dp(4), dp(12), p); }
            if (handedBackBins > 0 && lo == 0) { p.setTextAlign(Paint.Align.LEFT); c.drawText("🌙 ← counted for the day before", dp(4), dp(12), p); }
            for (int i = lo; i <= hi; i++) {
                if (bins[i] == null) continue;
                float y = h;
                if (i == sel) { p.setColor(0x22ffffff); c.drawRect((i - lo) * bw, 0, (i - lo + 1) * bw, h, p); }
                for (Map.Entry<String, double[]> e : bins[i].entrySet()) {   // stacked by app
                    float bh = (float) (val(e.getValue()) / max * (h - dp(4)));
                    if (bh < 0.5f) continue;
                    p.setColor(appColor(e.getKey()));
                    if (sel >= 0 && i != sel) p.setAlpha(150);
                    c.drawRect((i - lo) * bw + 1, y - bh, (i - lo + 1) * bw - 1, y, p);
                    y -= bh;
                }
            }
            p.setAlpha(255);
            p.setColor(0x44ffffff);
            c.drawRect(0, h, w, h + 1, p);
            p.setTextSize(dp(10)); p.setColor(DIM);
            int step = n > 72 ? 18 : n > 36 ? 12 : 6;   // label every 3 / 2 / 1 hours
            for (int i = lo; i <= hi + 1; i += step) {   // edge labels hug the edges so they aren't clipped
                float x = (i - lo) * bw;
                p.setTextAlign(x < dp(16) ? Paint.Align.LEFT : x > w - dp(16) ? Paint.Align.RIGHT : Paint.Align.CENTER);
                c.drawText(((i / 6) % 24) + ":00", x, h + dp(14), p);
            }
            if (sel >= 0) tooltip(c, sel, bw, w);
        }
        /** "19:20–19:30 · 8.4 kcal" then one line per app, biggest first, in the app's colour. */
        void tooltip(Canvas c, int b, float bw, float w) {
            ArrayList<Map.Entry<String, double[]>> parts = new ArrayList<>();
            double total = 0;
            if (bins[b] != null) for (Map.Entry<String, double[]> e : bins[b].entrySet()) if (val(e.getValue()) > 0.0001) { parts.add(e); total += val(e.getValue()); }
            Collections.sort(parts, (x, y) -> Double.compare(val(y.getValue()), val(x.getValue())));
            String head = hm(b * 10) + "–" + hm((b + 1) * 10) + (b >= 144 ? " 🌙 grace" : b < handedBackBins ? " 🌙 counted for the day before" : "") + "  ·  " + (parts.isEmpty() ? "nothing" : fmt(total));
            float ts = dp(11), lh = dp(15), padx = dp(8);
            p.setTextSize(ts); p.setTextAlign(Paint.Align.LEFT);
            float tw = p.measureText(head);
            int shown = Math.min(5, parts.size());
            String[] lines = new String[shown];
            for (int k = 0; k < shown; k++) {
                lines[k] = "● " + label(parts.get(k).getKey()) + "  " + fmt(val(parts.get(k).getValue()));
                tw = Math.max(tw, p.measureText(lines[k]));
            }
            float bwid = tw + padx * 2, bh = lh * (shown + 1) + dp(8);
            float cx = (b - lo + 0.5f) * bw;
            float x0 = Math.max(0, Math.min(w - bwid, cx - bwid / 2)), y0 = dp(2);
            p.setColor(0xee141026);
            c.drawRoundRect(new RectF(x0, y0, x0 + bwid, y0 + bh), dp(8), dp(8), p);
            p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(dp(1)); p.setColor(0x99ff9fd0);
            c.drawRoundRect(new RectF(x0, y0, x0 + bwid, y0 + bh), dp(8), dp(8), p);
            p.setStyle(Paint.Style.FILL);
            p.setColor(0xffffffff);
            c.drawText(head, x0 + padx, y0 + lh, p);
            for (int k = 0; k < shown; k++) {
                p.setColor(appColor(parts.get(k).getKey()));
                c.drawText(lines[k], x0 + padx, y0 + lh * (k + 2), p);
            }
        }
    }

    // ---------------------------------------------------------------- week strip
    final class WeekStrip extends View {
        final ArrayList<Object[]> w;
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        WeekStrip(Context c, ArrayList<Object[]> w) { super(c); this.w = w; }
        @Override protected void onDraw(Canvas c) {
            float cw = getWidth() / 7f, h = getHeight() - dp(32);
            double max = 1;
            for (Object[] d : w) max = Math.max(max, Math.max((Double) d[1], (Double) d[2]));
            p.setTextAlign(Paint.Align.CENTER);
            for (int i = 0; i < 7; i++) {
                Object[] d = w.get(i);
                double k = (Double) d[1], g = (Double) d[2];
                float x = cw * i + cw / 2, bw = cw * 0.42f;
                p.setColor(0x22ffffff);
                c.drawRoundRect(new RectF(x - bw / 2, dp(14), x + bw / 2, dp(14) + h), dp(5), dp(5), p);
                float bh = (float) (k / max * h);
                p.setColor(goalColor(k / Math.max(1, g)));
                if (bh > 1) c.drawRoundRect(new RectF(x - bw / 2, dp(14) + h - bh, x + bw / 2, dp(14) + h), dp(5), dp(5), p);
                float gy = dp(14) + h - (float) (g / max * h);   // goal line
                p.setColor(0x88ffffff);
                c.drawRect(x - bw / 2 - dp(2), gy, x + bw / 2 + dp(2), gy + dp(1), p);
                p.setTextSize(dp(10)); p.setColor(k > 0 ? 0xe0ffffff : DIM);
                c.drawText(k > 0 ? String.format(Locale.US, "%.0f", k) : "", x, dp(11), p);
                p.setTextSize(dp(12)); p.setColor((Boolean) d[3] ? 0xffffffff : DIM);
                c.drawText((String) d[0], x, getHeight() - dp(4), p);
            }
        }
        @Override public boolean onTouchEvent(MotionEvent ev) {
            if (ev.getActionMasked() == MotionEvent.ACTION_UP) {
                int i = Math.max(0, Math.min(6, (int) (ev.getX() / (getWidth() / 7f))));
                String k = (String) w.get(i)[4];
                if (k.compareTo(today()) <= 0) { dayKey = k; show(DAY); }
            }
            return true;
        }
    }

    // ---------------------------------------------------------------- little helpers
    void bar(double f, int color, int hdp) {
        TrackerPages.Bar b = new TrackerPages.Bar(act, color);
        b.set((float) f);
        content.addView(b, new LinearLayout.LayoutParams(-1, dp(hdp)));
    }

    TextView section(String s) {
        TextView t = text(s.toUpperCase(Locale.US), 11, AQUA);
        t.setLetterSpacing(0.12f);
        t.setPadding(0, dp(14), 0, dp(4));
        return t;
    }

    LinearLayout row() {
        LinearLayout r = new LinearLayout(act);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(0, dp(2), 0, dp(2));
        return r;
    }

    TextView cell(String s, int sp, int color, int weight) {
        TextView t = text(s, sp, color);
        t.setSingleLine(true);
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams lp = weight > 0 ? new LinearLayout.LayoutParams(0, -2, weight) : new LinearLayout.LayoutParams(dp(64), -2);
        if (weight == 0) t.setGravity(Gravity.END);
        t.setLayoutParams(lp);
        return t;
    }

    View pad(View v, int topDp) { v.setPadding(v.getPaddingLeft(), dp(topDp), v.getPaddingRight(), v.getPaddingBottom()); return v; }

    TextView text(String s, int sp, int color) {
        TextView t = new TextView(act);
        t.setText(s); t.setTextSize(sp); t.setTextColor(color);
        return t;
    }

    TextView chip(String s, boolean on) {
        TextView t = text(s, 13, on ? Color.WHITE : PINK);
        t.setPadding(dp(8), dp(6), dp(8), dp(7));
        style(t, on);
        t.setClickable(true);
        return t;
    }

    void style(TextView t, boolean on) {
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(16));
        g.setColor(on ? 0xccb04f8a : 0x33ffffff);
        g.setStroke(dp(1), on ? 0xffff9fd0 : 0x55ffffff);
        t.setBackground(g);
        t.setTextColor(on ? Color.WHITE : PINK);
    }

    int dp(float v) { return Math.round(v * act.getResources().getDisplayMetrics().density); }
}
