package io.github.phnx28.veilbridge;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.IpPrefix;
import android.net.VpnService;
import android.os.Build;
import android.os.ParcelFileDescriptor;

import com.wireguard.android.backend.GoBackend;
import com.wireguard.android.backend.Statistics;
import com.wireguard.android.backend.Tunnel;
import com.wireguard.config.Config;
import com.wireguard.config.InetEndpoint;
import com.wireguard.config.InetNetwork;
import com.wireguard.config.Interface;
import com.wireguard.config.Peer;
import com.wireguard.crypto.Key;
import com.wireguard.crypto.KeyPair;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * Owns GoBackend (single-threaded), WireGuard config building, peer statistics,
 * the IPv6-safe Iran-bypass builder path, and teardown-before-bringup ordering
 * so a dying GoBackend$VpnService cannot destroy a newly established tunnel.
 */
final class WgBackendController {
    private static final String TAG = "HssWg";
    private static final long SERVICE_DESTROY_WAIT_MS = 3_000L;
    private static final long SERVICE_DESTROY_POLL_MS = 25L;

    static final class PeerStatsSnapshot {
        final long latestHandshakeMs;
        final long txBytes;
        final long rxBytes;

        PeerStatsSnapshot(long latestHandshakeMs, long txBytes, long rxBytes) {
            this.latestHandshakeMs = latestHandshakeMs;
            this.txBytes = txBytes;
            this.rxBytes = rxBytes;
        }
    }

    private final ExecutorService exec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "wg-backend");
        t.setDaemon(true);
        return t;
    });
    private final WgTunnel tunnel;
    private volatile GoBackend backend;
    private volatile Object awaitingDestroyService;
    private volatile Key activePeerKey;

    WgBackendController(WgTunnel tunnel) {
        this.tunnel = tunnel;
    }

    /** Pure helper: true while GoBackend's static future still points to the dying service instance. */
    static boolean isSameCompletedService(Object currentFutureValue, Object dyingService) {
        return dyingService != null && currentFutureValue == dyingService;
    }

    private <T> T runOnBackend(Callable<T> c) throws Exception {
        Future<T> f = exec.submit(c);
        try {
            return f.get(200, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            Throwable t = e.getCause();
            if (t instanceof Exception) throw (Exception) t;
            throw new Exception(String.valueOf(t));
        }
    }

    private static Field requiredField(String name) throws Exception {
        try {
            Field f = GoBackend.class.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (NoSuchFieldException e) {
            throw new Exception("incompatible tunnel.aar: missing GoBackend." + name, e);
        }
    }

    private static Method requiredMethod(String name, Class<?>... params) throws Exception {
        try {
            Method m = GoBackend.class.getDeclaredMethod(name, params);
            m.setAccessible(true);
            return m;
        } catch (NoSuchMethodException e) {
            throw new Exception("incompatible tunnel.aar: missing GoBackend." + name, e);
        }
    }

    @SuppressWarnings("unchecked")
    private static CompletableFuture<GoBackend.VpnService> vpnServiceFuture() throws Exception {
        Field svcField = requiredField("vpnService");
        return (CompletableFuture<GoBackend.VpnService>) svcField.get(null);
    }

    private static Object completedVpnServiceOrNull() {
        try {
            CompletableFuture<GoBackend.VpnService> fut = vpnServiceFuture();
            if (fut != null && fut.isDone() && !fut.isCompletedExceptionally()) {
                return fut.getNow(null);
            }
        } catch (Exception ignored) {}
        return null;
    }

    /**
     * Waits until GoBackend$VpnService.onDestroy() swaps the static vpnService future
     * so bringing up a new tunnel cannot attach to a dying service instance.
     */
    private void awaitServiceDestroyed(BooleanSupplier stale) {
        Object dying = awaitingDestroyService;
        if (dying == null) return;
        long deadline = System.currentTimeMillis() + SERVICE_DESTROY_WAIT_MS;
        while (System.currentTimeMillis() < deadline) {
            if (stale != null && stale.getAsBoolean()) return;
            Object cur = completedVpnServiceOrNull();
            if (!isSameCompletedService(cur, dying)) {
                awaitingDestroyService = null;
                return;
            }
            try {
                Thread.sleep(SERVICE_DESTROY_POLL_MS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        Logx.w(TAG, "timed out waiting for previous VpnService.onDestroy()");
        awaitingDestroyService = null;
    }

    private void downInternal(GoBackend b) throws Exception {
        if (b == null) return;
        Object dying = null;
        if (b.getState(tunnel) == Tunnel.State.UP) {
            dying = completedVpnServiceOrNull();
        }
        b.setState(tunnel, Tunnel.State.DOWN, null);
        if (dying != null) {
            awaitingDestroyService = dying;
        }
    }

    void down(BooleanSupplier stale) throws Exception {
        runOnBackend(() -> {
            if (stale != null && stale.getAsBoolean()) return null;
            GoBackend b = backend;
            if (b != null) downInternal(b);
            return null;
        });
    }

    void downAsync() {
        final GoBackend b = backend;
        if (b == null) return;
        exec.submit(() -> {
            try {
                downInternal(b);
            } catch (Exception e) {
                Logx.w(TAG, "down: " + e.getMessage());
            }
            backend = null;
            activePeerKey = null;
        });
    }

    PeerStatsSnapshot peerStats() {
        GoBackend b = backend;
        Key peer = activePeerKey;
        if (b == null) return new PeerStatsSnapshot(0L, 0L, 0L);
        try {
            return runOnBackend(() -> {
                Statistics stats = b.getStatistics(tunnel);
                if (stats == null) return new PeerStatsSnapshot(0L, 0L, 0L);
                long hs = 0L;
                if (peer != null) {
                    Statistics.PeerStats ps = stats.peer(peer);
                    if (ps != null) hs = ps.latestHandshakeEpochMillis();
                } else {
                    for (Key k : stats.peers()) {
                        Statistics.PeerStats ps = stats.peer(k);
                        if (ps != null && ps.latestHandshakeEpochMillis() > hs) {
                            hs = ps.latestHandshakeEpochMillis();
                        }
                    }
                }
                return new PeerStatsSnapshot(hs, stats.totalTx(), stats.totalRx());
            });
        } catch (Exception e) {
            return new PeerStatsSnapshot(0L, 0L, 0L);
        }
    }

    static Config buildConfig(Prefs p, HssSession.Session s, String packageName,
                              Set<String> validBypassApps, int relayPort) throws Exception {
        KeyPair kp = new KeyPair(Key.fromBase64(p.wgPrivate()));
        Interface.Builder ib = new Interface.Builder();
        ib.setKeyPair(kp);
        ib.excludeApplication(packageName); // the app (and its Aether child) must bypass the VPN
        if (validBypassApps != null) {
            for (String pkg : validBypassApps) {
                if (pkg == null || pkg.isEmpty() || packageName.equals(pkg)) continue;
                try { ib.excludeApplication(pkg); } catch (Exception ignored) {}
            }
        }
        ib.addAddress(InetNetwork.parse(s.internalIp + "/" + s.internalIpLen));
        String dns = s.dns != null && s.dns.matches("\\d+\\.\\d+\\.\\d+\\.\\d+") ? s.dns : "1.1.1.1";
        ib.addDnsServer(InetAddress.getByName(dns));
        ib.setMtu(1120);
        Peer.Builder pb = new Peer.Builder();
        pb.setPublicKey(Key.fromBase64(s.serverPublicKey));
        pb.setEndpoint(InetEndpoint.parse("127.0.0.1:" + relayPort));
        pb.addAllowedIp(InetNetwork.parse("0.0.0.0/0"));
        pb.setPersistentKeepalive(25);
        return new Config.Builder().setInterface(ib.build()).addPeer(pb.build()).build();
    }

    void bringUp(Context app, Config cfg, List<String> excludedCidrs, BooleanSupplier stale) throws Exception {
        runOnBackend(() -> {
            if (stale != null && stale.getAsBoolean()) return null;
            if (backend == null) backend = new GoBackend(app);
            awaitServiceDestroyed(stale);
            if (stale != null && stale.getAsBoolean()) return null;
            bringUpTunnel(app, cfg, excludedCidrs, stale);
            if (!cfg.getPeers().isEmpty()) {
                activePeerKey = cfg.getPeers().get(0).getPublicKey();
            }
            return null;
        });
    }

    void waitUp(BooleanSupplier stale) throws Exception {
        runOnBackend(() -> {
            GoBackend b = backend;
            if (b == null) throw new Exception("WireGuard backend unavailable");
            long end = System.currentTimeMillis() + 15000;
            Tunnel.State st = b.getState(tunnel);
            while (st != Tunnel.State.UP && System.currentTimeMillis() < end
                    && (stale == null || !stale.getAsBoolean())) {
                Thread.sleep(300);
                st = b.getState(tunnel);
            }
            if (st != Tunnel.State.UP) throw new Exception("WireGuard backend did not come up (" + st + ")");
            return null;
        });
    }

    /**
     * Brings up the WireGuard tunnel. When Iran IPv4 exclusions are active, builds
     * VpnService.Builder directly without calling allowFamily(AF_INET6) so Android
     * keeps ::/0 unreachable instead of leaking IPv6 outside the VPN (GoBackend calls
     * allowFamily(AF_INET6) whenever no /0 route is passed). On API 33+, uses native
     * excludeRoute() with 0.0.0.0/0; on API 29-32, adds complement IPv4 routes.
     */
    private void bringUpTunnel(Context app, Config cfg, List<String> excludedCidrs,
                               BooleanSupplier stale) throws Exception {
        if (excludedCidrs == null || excludedCidrs.isEmpty()) {
            backend.setState(tunnel, Tunnel.State.UP, cfg);
            return;
        }
        if (GoBackend.VpnService.prepare(app) != null) {
            throw new Exception("VPN permission not granted");
        }
        downInternal(backend);
        awaitServiceDestroyed(stale);
        if (stale != null && stale.getAsBoolean()) return;

        CompletableFuture<GoBackend.VpnService> fut = vpnServiceFuture();
        if (!fut.isDone()) {
            app.startService(new Intent(app, GoBackend.VpnService.class));
        }
        GoBackend.VpnService svc = fut.get(5, TimeUnit.SECONDS);
        svc.setOwner(backend);

        VpnService.Builder b = svc.getBuilder();
        b.setSession(tunnel.getName());
        Interface iface = cfg.getInterface();
        for (String pkg : iface.getExcludedApplications()) {
            try {
                b.addDisallowedApplication(pkg);
            } catch (PackageManager.NameNotFoundException e) {
                Logx.w(TAG, "skipping missing bypassed app: " + pkg);
            }
        }
        for (InetNetwork addr : iface.getAddresses()) {
            b.addAddress(addr.getAddress(), addr.getMask());
        }
        for (InetAddress dns : iface.getDnsServers()) {
            b.addDnsServer(dns.getHostAddress());
        }
        if (Build.VERSION.SDK_INT >= 33) {
            b.addRoute("0.0.0.0", 0);
            for (String cidr : excludedCidrs) {
                int slash = cidr.indexOf('/');
                b.excludeRoute(new IpPrefix(
                        InetAddress.getByName(cidr.substring(0, slash)),
                        Integer.parseInt(cidr.substring(slash + 1))));
            }
        } else {
            for (String cidr : GeoRules.excludeCidrs(excludedCidrs)) {
                int slash = cidr.indexOf('/');
                b.addRoute(
                        InetAddress.getByName(cidr.substring(0, slash)),
                        Integer.parseInt(cidr.substring(slash + 1)));
            }
        }
        b.setMtu(iface.getMtu().orElse(1120));
        b.setMetered(false);
        svc.setUnderlyingNetworks(null);
        b.setBlocking(true);

        int handle;
        try (ParcelFileDescriptor pfd = b.establish()) {
            if (pfd == null) {
                throw new Exception("VpnService.Builder.establish() returned null");
            }
            Method wgTurnOn = requiredMethod("wgTurnOn", String.class, int.class, String.class);
            handle = (Integer) wgTurnOn.invoke(null, tunnel.getName(), pfd.detachFd(), cfg.toWgUserspaceString());
        }
        if (handle < 0) {
            throw new Exception("WireGuard activation error (" + handle + ")");
        }

        requiredField("currentTunnelHandle").setInt(backend, handle);
        requiredField("currentTunnel").set(backend, tunnel);
        requiredField("currentConfig").set(backend, cfg);
        tunnel.onStateChange(Tunnel.State.UP);
    }
}
