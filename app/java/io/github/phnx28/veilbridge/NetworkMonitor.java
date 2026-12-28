package io.github.phnx28.veilbridge;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;

/**
 * Watches underlying non-VPN physical networks (Wi-Fi / cellular) and notifies
 * the tunnel worker when the active network handle switches.
 */
final class NetworkMonitor {
    private static final String TAG = "HssNet";
    static final long DEBOUNCE_MS = 1_500L;

    interface Listener {
        void onNetworkChanged();
    }

    private final ConnectivityManager cm;
    private final Listener listener;
    private ConnectivityManager.NetworkCallback callback;
    private long lastNetId = -1L;
    private long lastTriggerMs;

    NetworkMonitor(Context ctx, Listener listener) {
        this.cm = (ConnectivityManager) ctx.getApplicationContext().getSystemService(Context.CONNECTIVITY_SERVICE);
        this.listener = listener;
    }

    /** Pure decision helper for network-switch callbacks (ignores initial network and debounces flaps). */
    static boolean shouldTriggerChange(long prevNetId, long newNetId, long lastTriggerMs,
                                       long nowMs, long debounceMs) {
        if (newNetId == -1L || prevNetId == -1L) return false;
        if (newNetId == prevNetId) return false;
        return lastTriggerMs == 0L || (nowMs - lastTriggerMs) >= debounceMs;
    }

    synchronized void start() {
        if (cm == null || callback != null) return;
        lastNetId = -1L;
        lastTriggerMs = 0L;
        NetworkRequest req = new NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build();
        ConnectivityManager.NetworkCallback cb = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                long id = network.getNetworkHandle();
                long now = System.currentTimeMillis();
                boolean fire;
                synchronized (NetworkMonitor.this) {
                    if (lastNetId == -1L) {
                        lastNetId = id;
                        return;
                    }
                    fire = shouldTriggerChange(lastNetId, id, lastTriggerMs, now, DEBOUNCE_MS);
                    lastNetId = id;
                    if (fire) lastTriggerMs = now;
                }
                if (fire) {
                    Logx.i(TAG, "underlying network changed");
                    try { listener.onNetworkChanged(); } catch (Throwable ignored) {}
                }
            }
        };
        try {
            cm.registerNetworkCallback(req, cb);
            callback = cb;
        } catch (Throwable e) {
            Logx.w(TAG, "registerNetworkCallback failed: " + e.getMessage());
        }
    }

    synchronized void stop() {
        ConnectivityManager.NetworkCallback cb = callback;
        callback = null;
        lastNetId = -1L;
        if (cm != null && cb != null) {
            try { cm.unregisterNetworkCallback(cb); } catch (Throwable ignored) {}
        }
    }
}
