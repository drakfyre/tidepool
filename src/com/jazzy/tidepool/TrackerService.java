package com.jazzy.tidepool;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;
import java.io.File;
import java.io.FileWriter;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Tidepool's calorie tracker (ported from CalHUD's CalorieService, 2026-11-27). A foreground service
 * in its own ":tracker" process, so a stuck or closed panel never stops it: reads the headset IMU,
 * estimates calories, keeps daily history (files/tracker/), and posts in-VR pop-ups at milestones and
 * when the daily goal is reached. While tracking is on this is THE background service: its
 * notification replaces the resident "Tap to open" one, and it runs the periodic update checks.
 * Started/stopped by Features (main process); it never reads the panel's SharedPreferences.
 * Test hook (debuggable builds): am broadcast -a com.jazzy.tidepool.TRACKER_TEST -p com.jazzy.tidepool
 *   --ei epochs N --ef enmo MG --ef jitter RAD_S [--ez screen true] [--ez reset true] [--ez flush true]
 */
public class TrackerService extends Service implements SensorEventListener, MotionEstimator.EpochListener {
    static final String TAG = "Tidepool";
    static final String TEST_ACTION = "com.jazzy.tidepool.TRACKER_TEST";
    static final String CHANNEL = "tracker", POPUP_CHANNEL = "milestones";
    /** Quest 3 HMD IMU (oculus.sensor.hmd_imu.2). values: [0]=temp C, [1..3]=accel m/s^2, [4..6]=gyro rad/s. */
    static final int HMD_IMU_TYPE = 65537;
    static final int STATUS_ID = 2, POPUP_ID = 4;   // (1 = TidepoolService, 3 = Updater)
    /**
     * Active time: starts with a second at or above the active MET (setting "active_met",
     * default {@link TrackerStore.Settings#DEFAULT_ACTIVE_MET}) and stays on until ACTIVE_GAP_S
     * seconds pass without one. Quiet seconds inside the gap are only added once activity resumes,
     * so a trailing quiet minute never counts and the live number never jumps backwards.
     */
    static final int ACTIVE_GAP_S = 60;
    /**
     * Grace (setting "grace", Jazzy 2026-12-03): if you were active within the last "grace_min" minutes
     * when the date changes, the day doesn't roll over yet: everything keeps counting toward yesterday
     * (timeline minutes 1440+, i.e. "24:10"), so a workout that runs past midnight can still make
     * yesterday's goal. Grace ends once grace_min minutes pass (wall clock) without active time, whatever
     * happens meanwhile (a break with the headset off counts nothing but doesn't end it early), when grace
     * is turned off, or GRACE_MAX_MIN after midnight.
     * While in grace only active time earns kcal, even with count_resting on.
     */
    static final int GRACE_MAX_MIN = 360;

    private final Handler main = new Handler(Looper.getMainLooper());
    private SensorManager sm;
    private PowerManager pm;
    private MotionEstimator estimator;
    private final WearDetector wear = new WearDetector();
    private AppTracker apps;
    private String app = AppTracker.UNKNOWN;
    /** Per app today: [on-head seconds, kcal, active seconds]. */
    private final Map<String, double[]> appsToday = new HashMap<>();
    /** What the current still run added per app, taken back with the rest if it's off-head. */
    private final Map<String, double[]> stillApps = new HashMap<>();
    /** Timeline minutes not yet appended to timeline/<day>.csv: minute of day -> app -> [kcal, s]. */
    private final TreeMap<Integer, Map<String, double[]>> pendingMinutes = new TreeMap<>();
    /**
     * Quiet seconds inside an active stretch, not counted yet: [minute of day, kcal] per second,
     * with the app. When activity resumes they're credited (like the active seconds themselves);
     * if the gap runs out they're dropped.
     */
    private final java.util.ArrayList<Object[]> gapKcal = new java.util.ArrayList<>();
    private TrackerStore.Settings settings;
    private long settingsMtime = -1;

    // Today's state (main thread only)
    private String day;
    private double kcalToday;
    private long activeSecondsToday, movingSecondsToday, wornSecondsToday;
    private double headTravelToday, headTurnToday;  // metres, degrees
    private boolean active;
    private int quietSeconds;  // seconds since the last second at or above the active MET, while active
    private int lastMilestone;
    private boolean goalAnnounced;
    /** Clock time of the last counted second at or above the active MET (0 = none since the tracker started). */
    private long lastActiveMs;
    private boolean inGrace;
    /** This day's grace after its midnight: kcal and active seconds credited, and the minute it ended (1440+). */
    private double graceKcal;
    private long graceActiveS;
    private int graceEndMin;
    private double lastMet;
    private String state = "starting";
    /** What the current still run has added so far; taken back if it turns out to be off-head. */
    private double stillKcal, stillTravel, stillTurn;
    private long stillWorn;

    // Per-minute log accumulation
    private double minEnmoSum, minMetSum, minKcal, minJitterSum, minJitterMin = Double.MAX_VALUE, minTravel, minTurn;
    private int minN, minWornN, minActiveN;
    private long epochCount;

    @Override public void onCreate() {
        super.onCreate();
        pm = getSystemService(PowerManager.class);
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Calorie tracker", NotificationManager.IMPORTANCE_LOW));
        reloadSettings();
        apps = new AppTracker(this);
        loadDay();
        Notification n = statusNotification();
        if (Build.VERSION.SDK_INT >= 34) startForeground(STATUS_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        else startForeground(STATUS_ID, n);

        sm = getSystemService(SensorManager.class);
        Sensor imu = sm.getDefaultSensor(HMD_IMU_TYPE);
        if (imu == null) { noSensor("no_sensor"); return; }
        estimator = new MotionEstimator(this);
        // Sensor callbacks on the main looper; per-sample work is a few adds.
        boolean ok = sm.registerListener(this, imu, 20000, main);
        main.postDelayed(updateTick, 90_000);
        registerTestHook();
        if (!ok) { noSensor("sensor_failed"); return; }
        state = "tracking";
        writeLive();
        Log.i(TAG, "service started: " + state);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        getSystemService(NotificationManager.class).notify(STATUS_ID, statusNotification());   // back if it was swiped away
        return START_STICKY;
    }

    static void start(android.content.Context c) {
        try { c.startForegroundService(new Intent(c, TrackerService.class)); }
        catch (Throwable t) { Log.w(TAG, "couldn't start the tracker", t); }
    }

    static void stop(android.content.Context c) { c.stopService(new Intent(c, TrackerService.class)); }

    /** Update check 90 s after the tracker starts, then every 6 hours (Updater.java), if auto-update is on. */
    private final Runnable updateTick = new Runnable() {
        @Override public void run() {
            if (Updater.auto(TrackerService.this)) checkForUpdate();
            main.postDelayed(this, Updater.PERIOD_MS);
        }
    };

    void checkForUpdate() {
        // Installing an update kills this process without onDestroy, so save today first (on the main thread).
        Updater.checkAsync(this, () -> {
            Updater.prefs(this).edit().putBoolean("reopen", Updater.panelOpen(this)).commit();
            java.util.concurrent.CountDownLatch saved = new java.util.concurrent.CountDownLatch(1);
            main.post(() -> {
                try { flushTimeline(true); saveDay(); } finally { saved.countDown(); }
            });
            try { saved.await(5, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
        });
    }

    @Override public void onDestroy() {
        main.removeCallbacks(updateTick);
        try { unregisterReceiver(testHook); } catch (Throwable ignored) { }
        if (sm != null) sm.unregisterListener(this);
        flushTimeline(true);
        saveDay();
        state = "stopped";
        writeLive();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onAccuracyChanged(Sensor s, int a) {}

    /** Multiplier to get nanoseconds from SensorEvent.timestamp; 0 until detected. */
    private long tsScale;

    @Override public void onSensorChanged(SensorEvent e) {
        if (tsScale == 0) {
            // The HMD IMU reports microseconds (Android convention is nanoseconds). Pick whichever
            // scale lands closer to the boot-time clock so either convention works.
            long now = android.os.SystemClock.elapsedRealtimeNanos();
            tsScale = Math.abs(e.timestamp * 1000 - now) < Math.abs(e.timestamp - now) ? 1000 : 1;
            Log.i(TAG, "IMU timestamp scale x" + tsScale);
        }
        float[] v = e.values;
        if (v.length >= 7) estimator.addSample(e.timestamp * tsScale, v[1], v[2], v[3], v[4], v[5], v[6]);
        else if (v.length >= 4) estimator.addSample(e.timestamp * tsScale, v[1], v[2], v[3], 1, 1, 1);
    }

    /** Called once per second of IMU data. */
    @Override public void onEpoch(double enmoMg, double met, double jitter, double turnDeg, double travelM) {
        if (testClockMs != 0 && !testEpoch) return;   // a test is driving a virtual clock: ignore the real IMU
        reloadSettings();
        rolloverIfNewDay();

        WearDetector.Change change = wear.epoch(enmoMg, jitter);
        if (change == WearDetector.Change.TOOK_OFF) {
            // The last minute was the headset lying still: replace what it counted with 0.
            kcalToday = Math.max(0, kcalToday - stillKcal);
            wornSecondsToday = Math.max(0, wornSecondsToday - stillWorn);
            headTravelToday = Math.max(0, headTravelToday - stillTravel);
            headTurnToday = Math.max(0, headTurnToday - stillTurn);
            takeBackApps();
            gapKcal.clear();
            Log.i(TAG, String.format(Locale.US, "off head: took back %.2f kcal, %d s", stillKcal, stillWorn));
        }
        if (wear.stillRun() <= 1) clearStill();

        app = apps.current();
        boolean screenOn = pm.isInteractive() || testScreen;
        boolean counting = screenOn && wear.onHead() && !settings.paused && !testOff;
        if (counting && met >= settings.activeMet) lastActiveMs = now();
        // Grace ends here (after any take-back above, so that comes off yesterday). This second then counts for the new day.
        if (inGrace && (sinceActiveMs() >= graceGapS() * 1000L || !settings.grace || clockMinute() >= GRACE_MAX_MIN)) endGrace();
        // This second's burn estimate. By default it only counts inside active time (setting
        // "count_resting" = true counts every on-head second, the pre-0.4.2 behaviour).
        double kcal = counting ? MotionEstimator.kcalPerSecond(met, settings.weightKg) : 0;
        if (counting) {
            boolean still = wear.stillRun() > 0;
            int minute = minute();
            wornSecondsToday++;
            headTravelToday += travelM;
            headTurnToday += turnDeg;
            if (still) { stillWorn++; stillTravel += travelM; stillTurn += turnDeg; }
            int activeAdd = 0;
            if (met >= settings.activeMet) {
                movingSecondsToday++;
                activeAdd = active ? quietSeconds + 1 : 1;
                activeSecondsToday += activeAdd;
                minActiveN += activeAdd;
                if (inGrace) graceActiveS += activeAdd;
                active = true;
                quietSeconds = 0;
                for (Object[] g : gapKcal) credit((Integer) g[0], (String) g[1], (Double) g[2], false);
                gapKcal.clear();
                credit(minute, app, kcal, still);
            } else if (settings.countResting && !inGrace) {
                credit(minute, app, kcal, still);
                if (active && ++quietSeconds >= ACTIVE_GAP_S) { active = false; quietSeconds = 0; }
            } else if (active) {
                gapKcal.add(new Object[] {minute, app, kcal});
                if (++quietSeconds >= ACTIVE_GAP_S) { active = false; quietSeconds = 0; gapKcal.clear(); }
            }
            addAppTime(app, minute, activeAdd);
        } else {
            active = false;
            quietSeconds = 0;
            gapKcal.clear();
        }
        lastMet = counting ? met : 0;
        state = settings.paused ? "paused" : !screenOn ? "screen_off" : !wear.onHead() ? "off_head" : "tracking";

        minEnmoSum += enmoMg; minMetSum += met; minN++;
        minJitterSum += jitter; minJitterMin = Math.min(minJitterMin, jitter);
        if (counting) { minWornN++; minTravel += travelM; minTurn += turnDeg; }
        epochCount++;

        if (counting) checkPopups();

        if (epochCount % 2 == 0) writeLive();
        if (epochCount % 15 == 0) getSystemService(NotificationManager.class).notify(STATUS_ID, statusNotification());
        flushTimeline(false);
        if (minN >= 60) { writeMinuteLog(); saveDay(); }
    }

    private void checkPopups() {
        String forDay = inGrace ? "  🌙 for " + weekday(day) : "";
        if (!goalAnnounced && kcalToday >= settings.goalKcal) {
            goalAnnounced = true;
            lastMilestone = (int) (kcalToday / settings.milestoneKcal);
            postPopup(String.format(Locale.US, "Goal reached! %.0f kcal · %d active min  ✨", kcalToday, activeSecondsToday / 60) + forDay);
            return;
        }
        int milestone = (int) (kcalToday / settings.milestoneKcal);
        if (milestone > lastMilestone) {
            lastMilestone = milestone;
            int pct = (int) Math.round(100 * kcalToday / settings.goalKcal);
            postPopup(String.format(Locale.US, "%.0f / %.0f kcal (%d%%) · %d active min",
                kcalToday, settings.goalKcal, pct, activeSecondsToday / 60) + forDay);
        }
    }

    /** An in-VR pop-up: PRIORITY_MAX on a high-importance channel is what makes Horizon show it over games. */
    @SuppressWarnings("deprecation")
    private void postPopup(String text) {
        if (testClockMs != 0) { Log.i(TAG, "TRACKER test popup (not shown): " + text); return; }
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(POPUP_CHANNEL, "Calorie milestones", NotificationManager.IMPORTANCE_HIGH));
        nm.notify(POPUP_ID, new Notification.Builder(this, POPUP_CHANNEL)
            .setContentTitle("Tidepool")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .setCategory(Notification.CATEGORY_STATUS)
            .setAutoCancel(true)
            .setPriority(Notification.PRIORITY_MAX)
            .build());
        Log.i(TAG, "TRACKER popup: " + text);
    }

    // ---------- test hook: fake 1 s epochs, so the rules can be tested without moving ----------
    private boolean testScreen, testOff, testEpoch;
    /** Debug: a virtual wall clock (0 = real time) that moves 1 s per fake epoch, so midnight can be crossed in a test. */
    private long testClockMs;
    private final android.content.BroadcastReceiver testHook = new android.content.BroadcastReceiver() {
        @Override public void onReceive(android.content.Context c, Intent in) {
            if ((getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) == 0) return;
            if (in.hasExtra("clock")) {   // --el clock <epoch ms> (0 = back to real time)
                testClockMs = in.getLongExtra("clock", 0);
                lastActiveMs = 0;
                if (testClockMs == 0) testScreen = testOff = false;
            }
            if (in.hasExtra("forget")) forgetDay(in.getStringExtra("forget"));   // --es forget yyyy-MM-dd (test days only!)
            testOff = in.getBooleanExtra("off", testOff);   // --ez off true: as if off-head
            if (in.hasExtra("undo_app")) {   // take back fake active seconds that hit a real day: --es undo_app PKG --ef undo_kcal K --ei undo_s S
                double k = in.getFloatExtra("undo_kcal", 0); int sec = in.getIntExtra("undo_s", 0);
                kcalToday = Math.max(0, kcalToday - k);
                activeSecondsToday = Math.max(0, activeSecondsToday - sec);
                movingSecondsToday = Math.max(0, movingSecondsToday - sec);
                wornSecondsToday = Math.max(0, wornSecondsToday - sec);
                double[] a = appsToday.get(in.getStringExtra("undo_app"));
                if (a != null) { a[0] = Math.max(0, a[0] - sec); a[1] = Math.max(0, a[1] - k); a[2] = Math.max(0, a[2] - sec); }
                saveDay(); writeLive();
                Log.i(TAG, String.format(Locale.US, "TRACKER test: took back %.2f kcal, %d s from %s", k, sec, in.getStringExtra("undo_app")));
            }
            if (in.getBooleanExtra("reset", false)) resetToday();
            if (in.hasExtra("no_sensor")) {   // debug: act as if the headset had no motion sensor (until the tracker restarts)
                if (sm != null) sm.unregisterListener(TrackerService.this);
                noSensor("no_sensor");
                return;
            }
            testScreen = in.getBooleanExtra("screen", testScreen);
            int n = in.getIntExtra("epochs", 0);
            double enmo = in.getFloatExtra("enmo", 0), jitter = in.getFloatExtra("jitter", 0.01f);
            testEpoch = true;
            try {
                for (int k = 0; k < n; k++) {
                    if (testClockMs != 0) testClockMs += 1000;
                    onEpoch(enmo, MotionEstimator.metFor(enmo), jitter, 0, 0);
                }
            } finally { testEpoch = false; }
            if (in.hasExtra("clock") && n == 0) rolloverIfNewDay();
            if (in.getBooleanExtra("flush", false) || n > 0) { flushTimeline(true); saveDay(); writeLive(); }
            Log.i(TAG, String.format(Locale.US, "TRACKER test: %d epochs enmo %.1f -> day %s kcal %.2f active %d s worn %d s state %s grace %b (%.2f kcal, %d s, end %d)%s",
                n, enmo, day, kcalToday, activeSecondsToday, wornSecondsToday, state, inGrace, graceKcal, graceActiveS, graceEndMin,
                testClockMs != 0 ? " clock " + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date(testClockMs)) : ""));
        }
    };

    /** No usable motion sensor (another headset, or Horizon changed it): say so instead of sitting at 0. */
    private void noSensor(String why) {
        state = why;
        writeLive();
        getSystemService(NotificationManager.class).notify(STATUS_ID, statusNotification());
        registerTestHook();
        Log.w(TAG, "service started without a motion sensor: " + why);
    }

    static boolean unavailable(String state) { return "no_sensor".equals(state) || "sensor_failed".equals(state); }

    private void registerTestHook() {
        android.content.IntentFilter f = new android.content.IntentFilter(TEST_ACTION);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(testHook, f, android.content.Context.RECEIVER_EXPORTED);
        else registerReceiver(testHook, f);
    }

    private void reloadSettings() {
        File f = TrackerStore.file(this, TrackerStore.SETTINGS);
        long m = f.lastModified();
        if (settings != null && m == settingsMtime) return;
        settingsMtime = m;
        long oldReset = settings == null ? -1 : settings.resetSeq;
        settings = TrackerStore.Settings.load(this);
        if (oldReset >= 0 && settings.resetSeq != oldReset) resetToday();
        if (day != null) {
            lastMilestone = Math.max(lastMilestone, (int) (kcalToday / settings.milestoneKcal));
            goalAnnounced = kcalToday >= settings.goalKcal;
        }
    }

    private android.app.PendingIntent openApp;

    /** Opens Tidepool (the status notification's tap and its "Open" button). */
    private android.app.PendingIntent openApp() {
        if (openApp == null) {
            Intent i = new Intent(this, LauncherActivity.class).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            openApp = android.app.PendingIntent.getActivity(this, 0, i,
                android.app.PendingIntent.FLAG_IMMUTABLE | android.app.PendingIntent.FLAG_UPDATE_CURRENT);
        }
        return openApp;
    }

    @SuppressWarnings("deprecation")
    private Notification statusNotification() {
        android.app.PendingIntent open = openApp();
        Notification.Builder b = new Notification.Builder(this, CHANNEL);
        if (open != null) {
            b.setContentIntent(open);
            b.addAction(new Notification.Action.Builder(android.R.drawable.ic_menu_view, "Open Tidepool", open).build());
        }
        if (unavailable(state)) b.setContentTitle("Tidepool: calorie tracking unavailable")
            .setContentText("This headset's motion sensor isn't available to Tidepool · tap to open");
        else b
            .setContentTitle(String.format(Locale.US, "Tidepool: %s%.0f / %.0f kcal %s", inGrace ? "🌙 " : "", kcalToday, settings.goalKcal,
                inGrace ? "for " + weekday(day) + " (grace)" : "today"))
            .setContentText(String.format(Locale.US, "%d / %.0f active min · %s · tap to open Tidepool", activeSecondsToday / 60, settings.goalActiveMin, state.replace('_', ' ')));
        return b
            .setCategory(Notification.CATEGORY_STATUS)
            .setShowWhen(false)
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build();
    }

    private long now() { return testClockMs != 0 ? testClockMs : System.currentTimeMillis(); }

    private String today() { return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date(now())); }

    /** "Tuesday" for a yyyy-MM-dd key. */
    static String weekday(String key) {
        try { return new SimpleDateFormat("EEEE", Locale.US).format(new SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(key)); }
        catch (Exception e) { return key; }
    }

    /** The yyyy-MM-dd after this one. */
    static String nextDay(String key) {
        try {
            SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
            Calendar c = Calendar.getInstance();
            c.setTime(f.parse(key));
            c.add(Calendar.DAY_OF_MONTH, 1);
            return f.format(c.getTime());
        } catch (Exception e) { return ""; }
    }

    private int graceGapS() { return (int) Math.round(settings.graceMin * 60); }

    private long sinceActiveMs() { return lastActiveMs == 0 ? Long.MAX_VALUE : now() - lastActiveMs; }

    private void loadDay() {
        day = today();
        JSONObject e = TrackerStore.read(this, TrackerStore.HISTORY).optJSONObject("days");
        e = e == null ? null : e.optJSONObject(day);
        kcalToday = e == null ? 0 : e.optDouble("kcal", 0);
        activeSecondsToday = e == null ? 0 : e.optLong("active_s", 0);
        movingSecondsToday = e == null ? 0 : e.optLong("moving_s", 0);
        wornSecondsToday = e == null ? 0 : e.optLong("worn_s", 0);
        headTravelToday = e == null ? 0 : e.optDouble("head_m", 0);
        headTurnToday = e == null ? 0 : e.optDouble("head_turn_deg", 0);
        JSONObject g = e == null ? null : e.optJSONObject("grace");
        graceKcal = g == null ? 0 : g.optDouble("kcal", 0);
        graceActiveS = g == null ? 0 : g.optLong("active_s", 0);
        graceEndMin = g == null ? 0 : g.optInt("end_min", 0);
        inGrace = false;
        active = false; quietSeconds = 0;
        appsToday.clear();
        pendingMinutes.clear();
        JSONObject ap = e == null ? null : e.optJSONObject("apps");
        if (ap != null) for (Iterator<String> it = ap.keys(); it.hasNext(); ) {
            String k = it.next();
            JSONObject a = ap.optJSONObject(k);
            if (a != null) appsToday.put(k, new double[] {a.optDouble("s", 0), a.optDouble("kcal", 0), a.optDouble("active_s", 0)});
        }
        lastMilestone = (int) (kcalToday / settings.milestoneKcal);
        goalAnnounced = kcalToday >= settings.goalKcal;
    }

    private void rolloverIfNewDay() {
        if (inGrace || today().equals(day)) return;
        if (settings.grace && day != null && sinceActiveMs() < graceGapS() * 1000L && today().equals(nextDay(day)) && clockMinute() < GRACE_MAX_MIN) {
            // Still mid-workout at midnight: keep counting toward yesterday (the active-gap state carries on too).
            inGrace = true;
            Log.i(TAG, "grace: midnight while active, still counting for " + day);
            writeLive();
            return;
        }
        flushTimeline(true); saveDay(); gapKcal.clear(); loadDay(); clearStill();
    }

    /** Grace is over: close yesterday (with its grace stats) and start the new day. */
    private void endGrace() {
        graceEndMin = minute();
        inGrace = false;
        Log.i(TAG, String.format(Locale.US, "grace over at %d:%02d: %.2f kcal, %d active s went to %s",
            (graceEndMin / 60) % 24, graceEndMin % 60, graceKcal, graceActiveS, day));
        flushTimeline(true); saveDay(); gapKcal.clear(); loadDay(); clearStill();
    }
    private void clearStill() { stillKcal = stillTravel = stillTurn = 0; stillWorn = 0; stillApps.clear(); }

    // ---------- per-app time and the day's timeline ----------

    private static double[] slot(Map<String, double[]> m, String k, int n) {
        double[] v = m.get(k);
        if (v == null) { v = new double[n]; m.put(k, v); }
        return v;
    }

    /** The clock's minute of its own day. */
    private int clockMinute() {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(now());
        return c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE);
    }

    /** Minute of the day being counted: past 1440 during grace (00:10 after its midnight = 1450). */
    private int minute() { return clockMinute() + (inGrace ? 1440 : 0); }

    private double[] timelineSlot(int minute, String pkg) {
        Map<String, double[]> m = pendingMinutes.get(minute);
        if (m == null) { m = new HashMap<>(); pendingMinutes.put(minute, m); }
        return slot(m, pkg, 3);   // [kcal, on-head seconds, active seconds]
    }

    /** One on-head second for an app (time columns only; kcal goes through {@link #credit}). */
    private void addAppTime(String pkg, int minute, int activeAdd) {
        double[] a = slot(appsToday, pkg, 3);
        a[0]++; a[2] += activeAdd;
        if (wear.stillRun() > 0) slot(stillApps, pkg, 3)[0]++;
        double[] t = timelineSlot(minute, pkg);
        t[1]++; t[2] += activeAdd;
    }

    /** Counts kcal toward today, the app, and the timeline minute it was burned in. */
    private void credit(int minute, String pkg, double kcal, boolean still) {
        kcalToday += kcal;
        minKcal += kcal;
        if (inGrace) graceKcal += kcal;
        slot(appsToday, pkg, 3)[1] += kcal;
        timelineSlot(minute, pkg)[0] += kcal;
        if (still) { stillKcal += kcal; slot(stillApps, pkg, 3)[1] += kcal; }
    }

    /** Off-head: remove the still run from the per-app totals and the unwritten timeline minutes. */
    private void takeBackApps() {
        for (Map.Entry<String, double[]> en : stillApps.entrySet()) {
            double[] a = appsToday.get(en.getKey());
            if (a != null) { a[0] = Math.max(0, a[0] - en.getValue()[0]); a[1] = Math.max(0, a[1] - en.getValue()[1]); }
            double s = en.getValue()[0], k = en.getValue()[1];
            for (Map<String, double[]> m : pendingMinutes.descendingMap().values()) {
                double[] t = m.get(en.getKey());
                if (t == null) continue;
                double ds = Math.min(s, t[1]), dk = Math.min(k, t[0]);
                t[1] -= ds; t[0] -= dk; s -= ds; k -= dk;
                if (t[1] <= 0) m.remove(en.getKey());
            }
        }
    }

    /**
     * Appends finished minutes to files/timeline/<day>.csv ("minute,package,kcal,seconds,active_seconds").
     * The last two minutes stay in memory so an off-head take-back can still reach them.
     */
    private void flushTimeline(boolean all) {
        if (pendingMinutes.isEmpty() || day == null) return;
        int keepFrom = all ? Integer.MAX_VALUE : minute() - 1;
        if (pendingMinutes.firstKey() >= keepFrom) return;
        File dir = new File(TrackerStore.dir(this), "timeline");
        dir.mkdirs();
        try (FileWriter w = new FileWriter(new File(dir, day + ".csv"), true)) {
            for (Iterator<Map.Entry<Integer, Map<String, double[]>>> it = pendingMinutes.entrySet().iterator(); it.hasNext(); ) {
                Map.Entry<Integer, Map<String, double[]>> en = it.next();
                if (en.getKey() >= keepFrom) break;
                for (Map.Entry<String, double[]> a : en.getValue().entrySet())
                    if (a.getValue()[1] > 0 || a.getValue()[0] > 0)
                        w.write(String.format(Locale.US, "%d,%s,%.3f,%d,%d\n", en.getKey(), a.getKey(), a.getValue()[0], (int) a.getValue()[1], (int) a.getValue()[2]));
                it.remove();
            }
        } catch (Exception ex) { Log.w(TAG, "timeline write", ex); }
    }

    private JSONObject appsJson() throws org.json.JSONException {
        JSONObject o = new JSONObject();
        for (Map.Entry<String, double[]> en : appsToday.entrySet()) {
            double[] a = en.getValue();
            if (a[0] < 1) continue;
            JSONObject e = new JSONObject();
            e.put("s", (long) a[0]);
            e.put("kcal", Math.round(a[1] * 100) / 100.0);
            e.put("active_s", (long) a[2]);
            o.put(en.getKey(), e);
        }
        return o;
    }

    /** Today's totals, shared by history.json and live.json. */
    private void putTotals(JSONObject e) throws org.json.JSONException {
        e.put("kcal", Math.round(kcalToday * 100) / 100.0);
        e.put("active_s", activeSecondsToday);
        e.put("moving_s", movingSecondsToday);
        e.put("worn_s", wornSecondsToday);
        e.put("head_m", Math.round(headTravelToday * 10) / 10.0);
        e.put("head_turn_deg", Math.round(headTurnToday));
        e.put("goal_kcal", settings.goalKcal);
        e.put("goal_active_min", settings.goalActiveMin);
        e.put("active_met", settings.activeMet);
        e.put("kcal_rule", settings.countResting ? "all" : "active");
        if (inGrace || graceEndMin > 0 || graceKcal > 0) {
            JSONObject g = new JSONObject();
            g.put("kcal", Math.round(graceKcal * 100) / 100.0);
            g.put("active_s", graceActiveS);
            if (graceEndMin > 0) g.put("end_min", graceEndMin);
            e.put("grace", g);
        }
        e.put("apps", appsJson());
    }

    /** Writes today's totals (with today's goals) into history.json. */
    private void saveDay() {
        if (day == null) return;
        try {
            JSONObject h = TrackerStore.read(this, TrackerStore.HISTORY);
            JSONObject days = h.optJSONObject("days");
            if (days == null) { days = new JSONObject(); h.put("days", days); }
            JSONObject e = new JSONObject();
            putTotals(e);
            days.put(day, e);
            JSONObject labels = h.optJSONObject("labels");
            if (labels == null) { labels = new JSONObject(); h.put("labels", labels); }
            for (String pkg : appsToday.keySet()) labels.put(pkg, apps.label(pkg));
            TrackerStore.write(this, TrackerStore.HISTORY, h);
        } catch (Exception ex) { Log.w(TAG, "saveDay", ex); }
    }

    private void writeLive() {
        try {
            JSONObject o = new JSONObject();
            o.put("day", day);
            putTotals(o);
            o.put("met", Math.round(lastMet * 100) / 100.0);
            o.put("active", active);
            o.put("in_grace", inGrace);
            if (inGrace) o.put("grace_left_s", Math.max(0, graceGapS() - sinceActiveMs() / 1000));
            o.put("state", state);
            o.put("app", app);
            o.put("app_label", apps == null ? app : apps.label(app));
            JSONObject labels = new JSONObject();
            for (String pkg : appsToday.keySet()) labels.put(pkg, apps.label(pkg));
            o.put("labels", labels);
            // Timeline minutes not yet in the CSV, same columns: [minute, package, kcal, seconds, active seconds]
            JSONArray recent = new JSONArray();
            for (Map.Entry<Integer, Map<String, double[]>> en : pendingMinutes.entrySet())
                for (Map.Entry<String, double[]> a : en.getValue().entrySet())
                    if (a.getValue()[1] > 0 || a.getValue()[0] > 0)
                        recent.put(new JSONArray().put(en.getKey()).put(a.getKey()).put(Math.round(a.getValue()[0] * 1000) / 1000.0).put((int) a.getValue()[1]).put((int) a.getValue()[2]));
            o.put("recent", recent);
            o.put("updated_ms", System.currentTimeMillis());
            if (testClockMs != 0) o.put("test_clock_ms", testClockMs);
            TrackerStore.write(this, TrackerStore.LIVE, o);
        } catch (Exception ex) { Log.w(TAG, "writeLive", ex); }
    }

    /** Resets today's total (UI "reset today" or adb). */
    void resetToday() {
        kcalToday = 0; activeSecondsToday = 0; movingSecondsToday = 0; wornSecondsToday = 0; lastMilestone = 0; goalAnnounced = false;
        headTravelToday = headTurnToday = 0; active = false; quietSeconds = 0;
        graceKcal = 0; graceActiveS = 0; graceEndMin = 0;
        clearStill();
        appsToday.clear();
        pendingMinutes.clear();
        gapKcal.clear();
        new File(new File(TrackerStore.dir(this), "timeline"), day + ".csv").delete();
        saveDay();
        writeLive();
        Log.i(TAG, "today reset");
    }

    /** Debug (test hook): drop a day from history.json and its timeline/minute logs, for days a test made up. */
    private void forgetDay(String key) {
        if (key == null || key.equals(day)) { Log.w(TAG, "TRACKER test: won't forget " + key); return; }
        JSONObject h = TrackerStore.read(this, TrackerStore.HISTORY);
        JSONObject days = h.optJSONObject("days");
        if (days != null) days.remove(key);
        TrackerStore.write(this, TrackerStore.HISTORY, h);
        new File(new File(TrackerStore.dir(this), "timeline"), key + ".csv").delete();
        File ext = getExternalFilesDir(null);
        if (ext != null) new File(ext, "tracker-" + key + ".csv").delete();
        Log.i(TAG, "TRACKER test: forgot " + key);
    }

    /** One CSV row per minute, for tuning: Android/data/com.jazzy.tidepool/files/tracker-<day>.csv */
    private void writeMinuteLog() {
        File dir = getExternalFilesDir(null);
        if (dir != null) {
            File f = new File(dir, "tracker-" + day + ".csv");
            // A v0.2 file from earlier today has fewer columns: move it aside rather than mix formats.
            if (f.exists() && !hasCurrentHeader(f)) f.renameTo(new File(dir, "tracker-" + day + "." + System.currentTimeMillis() + ".old.csv"));
            boolean header = !f.exists();
            try (FileWriter w = new FileWriter(f, true)) {
                if (header) w.write("time,mean_enmo_mg,mean_met,worn_seconds,active_seconds,kcal_minute,kcal_today,mean_gyro_jitter,min_gyro_jitter,head_m,head_turn_deg,state\n");
                w.write(String.format(Locale.US, "%s,%.1f,%.2f,%d,%d,%.3f,%.2f,%.5f,%.5f,%.2f,%.0f,%s\n",
                    new SimpleDateFormat("HH:mm", Locale.US).format(new Date()),
                    minEnmoSum / minN, minMetSum / minN, minWornN, minActiveN, minKcal, kcalToday,
                    minJitterSum / minN, minJitterMin, minTravel, minTurn, state));
            } catch (Exception ex) { Log.w(TAG, "log write failed", ex); }
        }
        minEnmoSum = minMetSum = minKcal = minJitterSum = minTravel = minTurn = 0; minJitterMin = Double.MAX_VALUE;
        minN = minWornN = minActiveN = 0;
    }

    private static boolean hasCurrentHeader(File f) {
        try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(f))) {
            String h = r.readLine();
            return h != null && h.contains("head_turn_deg");
        } catch (Exception e) { return true; }
    }
}
