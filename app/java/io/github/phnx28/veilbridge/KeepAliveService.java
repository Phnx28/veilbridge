package io.github.phnx28.veilbridge;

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

/**
 * Foreground service used while Aether is starting / signing in / connecting.
 * Keeps the app process (and the Aether child process) out of the cached/frozen
 * state while the tunnel is being established or warmed.
 */
public final class KeepAliveService extends Service {
    static final String ACTION_STOP = "io.github.phnx28.veilbridge.KEEPALIVE_STOP";
    private static final String CHANNEL = "hss_status";
    private static final int NOTIF_ID = 1001;

    public static void start(Context ctx, String text) {
        start(ctx, text, false);
    }

    public static void start(Context ctx, String text, boolean showStop) {
        try {
            Intent i = new Intent(ctx, KeepAliveService.class);
            i.putExtra("text", text);
            i.putExtra("showStop", showStop);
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
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            TunnelManager.get().stopIdleBridge();
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        String text = intent == null ? "Connecting…" : intent.getStringExtra("text");
        if (text == null) text = "Connecting…";
        boolean showStop = intent != null && intent.getBooleanExtra("showStop", false);

        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL,
                    "Connection status", NotificationManager.IMPORTANCE_LOW));
        }
        Notification.Builder b = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_shield)
                .setContentTitle("VeilBridge")
                .setContentText(text)
                .setOngoing(true);
        try {
            Intent open = new Intent(this, MainActivity.class);
            open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
            b.setContentIntent(PendingIntent.getActivity(this, 0, open,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
        } catch (Throwable ignored) {}
        if (showStop) {
            try {
                Intent stopIntent = new Intent(this, KeepAliveService.class).setAction(ACTION_STOP);
                PendingIntent stopPi = PendingIntent.getService(this, 1, stopIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                b.addAction(new Notification.Action.Builder(null, "Stop", stopPi).build());
            } catch (Throwable ignored) {}
        }
        Notification n = b.build();
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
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
        try { stopForeground(STOP_FOREGROUND_REMOVE); } catch (Throwable ignored) {}
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
