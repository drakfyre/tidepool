package com.jazzy.tidepool;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

/**
 * Background companion (like CalHUD's tracker): a foreground service whose only job is to keep an
 * ongoing "Tidepool" notification in the Quest notification list. Tapping it (or its Open action)
 * brings up the full launcher panel. Started after boot and whenever the panel opens/closes, so the
 * notification comes back even if it was swiped away (Android 14 lets users dismiss FGS notifications).
 * Needs POST_NOTIFICATIONS: pm grant com.jazzy.tidepool android.permission.POST_NOTIFICATIONS
 */
public class TidepoolService extends Service {
    static final String CHANNEL = "resident";
    static final int ID = 1;

    /** The background service setting (gear menu; prefs ui boot_bg, default on). Off = off entirely:
     *  no service at boot, on panel open or after updates (the panel then does the update checks). */
    static boolean enabled(Context c) {   // tracking on = a background service always runs (the tracker)
        return Features.tracking(c) || c.getSharedPreferences("ui", Context.MODE_PRIVATE).getBoolean("boot_bg", true);
    }

    static void stop(Context c) {
        c.stopService(new Intent(c, TidepoolService.class));   // also removes its notification
    }

    static void start(Context c) {
        if (Features.tracking(c)) { TrackerService.start(c); return; }   // the tracker is the background service then
        if (!enabled(c)) return;
        try {
            c.startForegroundService(new Intent(c, TidepoolService.class));
        } catch (Throwable t) {
            Log.w(LauncherActivity.TAG, "couldn't start resident service", t);
        }
    }

    final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
    boolean updatesScheduled;

    /** Update check 90 s after the service starts, then every 6 hours (Updater.java), if auto-update is on. */
    final Runnable updateTick = new Runnable() {
        public void run() {
            if (Updater.auto(TidepoolService.this))
                Updater.checkAsync(TidepoolService.this, () -> Updater.prefs(TidepoolService.this).edit()
                        .putBoolean("reopen", LauncherActivity.panelOpen).commit());
            main.postDelayed(this, Updater.PERIOD_MS);
        }
    };

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        Notification n = build();   // re-posting also brings it back if it was swiped away
        if (Build.VERSION.SDK_INT >= 34) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        else startForeground(ID, n);
        if (!updatesScheduled) { updatesScheduled = true; main.postDelayed(updateTick, 90_000); }
        return START_STICKY;
    }

    @SuppressWarnings("deprecation")
    private Notification build() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Tidepool shortcut", NotificationManager.IMPORTANCE_LOW));
        Intent open = new Intent(this, LauncherActivity.class)
                .setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this, CHANNEL)
                .setContentTitle("Tidepool")
                .setContentText("Tap to open your launcher")
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentIntent(pi)
                .addAction(new Notification.Action.Builder(android.R.drawable.ic_menu_view, "Open Tidepool", pi).build())
                .setCategory(Notification.CATEGORY_STATUS)
                .setOngoing(true)
                .setShowWhen(false)
                .setOnlyAlertOnce(true)
                .build();
    }

    @Override public void onDestroy() {   // turned off: its update timer lives on the main looper, so cancel it
        main.removeCallbacks(updateTick);
        updatesScheduled = false;
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent i) { return null; }
}
