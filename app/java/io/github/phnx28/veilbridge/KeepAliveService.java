package io.github.phnx28.veilbridge;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.VpnService;
import android.os.Build;
import android.os.IBinder;

/**
 * Foreground service used while Aether is starting, warming, connecting, or connected.
 * Shows live status/location and Connect, Disconnect, Cancel, or Stop actions.
 */
public final class KeepAliveService extends Service {
    static final String ACTION_STOP = "io.github.phnx28.veilbridge.KEEPALIVE_STOP";
    static final String ACTION_DISCONNECT = "io.github.phnx28.veilbridge.NOTIF_DISCONNECT";
    static final String ACTION_CANCEL = "io.github.phnx28.veilbridge.NOTIF_CANCEL";
    static final String ACTION_CONNECT = "io.github.phnx28.veilbridge.NOTIF_CONNECT";

    private static final String CHANNEL = "hss_status";
    private static final int NOTIF_ID = 1001;
    private static final int NOTIF_DISCONNECTED_ID = 1002;

    public static void start(Context ctx, String text) {
        start(ctx, "VeilBridge", text, null, null);
    }

    public static void start(Context ctx, String text, boolean showStop) {
        start(ctx, "VeilBridge", text, showStop ? "Stop" : null, showStop ? ACTION_STOP : null);
    }

    public static void showConnecting(Context ctx, String stepText) {
        start(ctx, "VeilBridge · Connecting…", stepText, "Cancel", ACTION_CANCEL);
    }

    public static void showConnected(Context ctx, String locationLabel) {
        String loc = (locationLabel == null || locationLabel.isEmpty()) ? "Automatic" : locationLabel;
        start(ctx, "VeilBridge · Protected", loc, "Disconnect", ACTION_DISCONNECT);
    }

    private static void start(Context ctx, String title, String text, String actionLabel, String actionName) {
        try {
            cancelDisconnected(ctx);
            Intent i = new Intent(ctx, KeepAliveService.class);
            i.putExtra("title", title);
            i.putExtra("text", text);
            if (actionLabel != null && actionName != null) {
                i.putExtra("actionLabel", actionLabel);
                i.putExtra("actionName", actionName);
            }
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

    private static void ensureChannel(NotificationManager nm) {
        if (nm != null && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL,
                    "Connection status", NotificationManager.IMPORTANCE_LOW));
        }
    }

    public static void cancelDisconnected(Context ctx) {
        try {
            NotificationManager nm = ctx.getSystemService(NotificationManager.class);
            if (nm != null) nm.cancel(NOTIF_DISCONNECTED_ID);
        } catch (Throwable ignored) {}
    }

    /** Posts a lightweight, swipeable Disconnected notification with a Connect button (no FGS). */
    public static void showDisconnected(Context ctx, String locationLabel) {
        try {
            Context app = ctx.getApplicationContext();
            Prefs p = new Prefs(app);
            if (!p.hasAccount()) {
                cancelDisconnected(app);
                return;
            }
            NotificationManager nm = app.getSystemService(NotificationManager.class);
            if (nm == null) return;
            ensureChannel(nm);
            String loc = (locationLabel == null || locationLabel.isEmpty()) ? "Automatic" : locationLabel;
            Notification.Builder b = new Notification.Builder(app, CHANNEL)
                    .setSmallIcon(R.drawable.ic_shield)
                    .setContentTitle("VeilBridge · Disconnected")
                    .setContentText("Tap Connect to start (" + loc + ")")
                    .setAutoCancel(false)
                    .setOngoing(false);
            Intent open = new Intent(app, MainActivity.class);
            open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
            b.setContentIntent(PendingIntent.getActivity(app, 0, open,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
            Intent connectIntent = new Intent(app, KeepAliveService.class).setAction(ACTION_CONNECT);
            PendingIntent connectPi = PendingIntent.getService(app, 2, connectIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            b.addAction(new Notification.Action.Builder(null, "Connect", connectPi).build());
            nm.notify(NOTIF_DISCONNECTED_ID, b.build());
        } catch (Throwable e) {
            Logx.w("HssKeep", "showDisconnected failed: " + e);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String act = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(act)) {
            TunnelManager.get().stopIdleBridge();
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (ACTION_DISCONNECT.equals(act) || ACTION_CANCEL.equals(act)) {
            Prefs p = new Prefs(this);
            String loc = p.locationLabel().isEmpty() ? p.location() : p.locationLabel();
            TunnelManager.get().stop();
            stopSelf(startId);
            showDisconnected(this, loc);
            return START_NOT_STICKY;
        }
        if (ACTION_CONNECT.equals(act)) {
            cancelDisconnected(this);
            Prefs p = new Prefs(this);
            if (!p.hasAccount() || VpnService.prepare(this) != null) {
                try {
                    Intent open = new Intent(this, MainActivity.class);
                    open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                    startActivity(open);
                } catch (Throwable ignored) {}
                stopSelf(startId);
                return START_NOT_STICKY;
            }
            // Promote to foreground immediately as required by startForegroundService, then start tunnel.
            postForeground("VeilBridge · Connecting…", "Starting Aether engine", "Cancel", ACTION_CANCEL, startId);
            TunnelManager.get().start(getApplicationContext());
            return START_NOT_STICKY;
        }
        String title = intent == null ? "VeilBridge" : intent.getStringExtra("title");
        String text = intent == null ? "Connecting…" : intent.getStringExtra("text");
        String actionLabel = intent == null ? null : intent.getStringExtra("actionLabel");
        String actionName = intent == null ? null : intent.getStringExtra("actionName");
        if (title == null) title = "VeilBridge";
        if (text == null) text = "Connecting…";
        postForeground(title, text, actionLabel, actionName, startId);
        return START_NOT_STICKY;
    }

    private void postForeground(String title, String text, String actionLabel, String actionName, int startId) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        ensureChannel(nm);
        Notification.Builder b = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_shield)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(true);
        try {
            Intent open = new Intent(this, MainActivity.class);
            open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
            b.setContentIntent(PendingIntent.getActivity(this, 0, open,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
        } catch (Throwable ignored) {}
        if (actionLabel != null && actionName != null) {
            try {
                Intent actIntent = new Intent(this, KeepAliveService.class).setAction(actionName);
                PendingIntent actPi = PendingIntent.getService(this, actionName.hashCode() & 0xffff, actIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                b.addAction(new Notification.Action.Builder(null, actionLabel, actPi).build());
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
        }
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
