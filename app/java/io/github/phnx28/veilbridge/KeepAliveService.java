package io.github.phnx28.veilbridge;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.Context;
import android.os.IBinder;

/**
 * Foreground service used while Aether is starting / signing in / connecting.
 * Keeps the app process (and the Aether child process) out of the cached/frozen
 * state while the tunnel is being established.
 */
public final class KeepAliveService extends Service {
    private static final String CHANNEL = "hss_status";
    private static final int NOTIF_ID = 1001;

    public static void start(Context ctx, String text) {
        try {
            Intent i = new Intent(ctx, KeepAliveService.class);
            i.putExtra("text", text);
            ctx.startForegroundService(i);
        } catch (Throwable e) {
            Logx.w("HssKeep", "start failed: " + e);
        }
    }

    public static void stop(Context ctx) {
        try {
            ctx.stopService(new Intent(ctx, KeepAliveService.class));
        } catch (Throwable ignored) {}
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String text = intent == null ? "Connecting…" : intent.getStringExtra("text");
        if (text == null) text = "Connecting…";
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL,
                    "Connection status", NotificationManager.IMPORTANCE_LOW));
        }
        Notification n = null;
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            Notification.Builder b = new Notification.Builder(this, CHANNEL)
                    .setSmallIcon(R.drawable.ic_shield)
                    .setContentTitle("VeilBridge")
                    .setContentText(text)
                    .setOngoing(true);
            try {
                Intent open = new Intent(this, MainActivity.class);
                open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
                b.setContentIntent(android.app.PendingIntent.getActivity(this, 0, open,
                        android.app.PendingIntent.FLAG_UPDATE_CURRENT | android.app.PendingIntent.FLAG_IMMUTABLE));
            } catch (Throwable ignored) {}
            n = b.build();
        } else {
            Notification.Builder b = new Notification.Builder(this)
                    .setSmallIcon(R.drawable.ic_shield)
                    .setContentTitle("VeilBridge")
                    .setContentText(text)
                    .setOngoing(true);
            try {
                Intent open = new Intent(this, MainActivity.class);
                open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
                b.setContentIntent(android.app.PendingIntent.getActivity(this, 0, open,
                        android.app.PendingIntent.FLAG_UPDATE_CURRENT | android.app.PendingIntent.FLAG_IMMUTABLE));
            } catch (Throwable ignored) {}
            n = b.build();
        }
        try {
            if (android.os.Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIF_ID, n);
            }
        } catch (Throwable e) {
            Logx.w("HssKeep", "startForeground failed: " + e);
            try { stopSelf(startId); } catch (Throwable ignored) {}
            return START_NOT_STICKY;
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        try { stopForeground(true); } catch (Throwable ignored) {}
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
