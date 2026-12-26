package com.litfoxy.cast;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

/** Foreground service required before MediaProjection on Android 14+. */
public class CastService extends Service {
    public static volatile boolean started = false;
    @Override public IBinder onBind(Intent intent) { return null; }
    @Override public void onDestroy() { started = false; super.onDestroy(); }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && nm != null) {
            nm.createNotificationChannel(new NotificationChannel(
                    "foxycast", "FoxyCast", NotificationManager.IMPORTANCE_LOW));
        }
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, "foxycast")
                : new Notification.Builder(this);
        Notification n = b.setContentTitle("FoxyCast")
                .setContentText("Sharing your screen to the TV")
                .setSmallIcon(android.R.drawable.presence_video_online)
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(1, n);
        }
        started = true;
        return START_STICKY;
    }
}
