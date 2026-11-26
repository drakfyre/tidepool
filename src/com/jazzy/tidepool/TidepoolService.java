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

    static void start(Context c) {
        try {
            c.startForegroundService(new Intent(c, TidepoolService.class));
        } catch (Throwable t) {
            Log.w(LauncherActivity.TAG, "couldn't start resident service", t);
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        Notification n = build();   // re-posting also brings it back if it was swiped away
        if (Build.VERSION.SDK_INT >= 34) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        else startForeground(ID, n);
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

    @Override public IBinder onBind(Intent i) { return null; }
}
