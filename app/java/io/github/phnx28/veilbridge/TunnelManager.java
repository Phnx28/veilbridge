package io.github.phnx28.veilbridge;

import android.content.Context;
import android.content.Intent;
import android.net.IpPrefix;
import android.net.VpnService;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.util.Base64;

import com.wireguard.android.backend.GoBackend;
import com.wireguard.android.backend.Tunnel;
import com.wireguard.config.Config;
import com.wireguard.config.InetEndpoint;
import com.wireguard.config.InetNetwork;
import com.wireguard.config.Interface;
import com.wireguard.config.Peer;
import com.wireguard.crypto.Key;
import com.wireguard.crypto.KeyPair;

import org.json.JSONObject;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Owns the whole connection: Aether engine process -> Hotspot Shield API ->
 * WireGuard UDP relay -> WireGuard GoBackend (VpnService).
 */
public final class TunnelManager {
    private static final String OWNER_WG = "wg";
    private static final String OWNER_CLIENT = "client";
    private static final String OWNER_WARM = "warm";
    private static final long WARM_IDLE_MS = 120_000L;
    private static final String TAG = "HssTunnel";

    public enum State { DISCONNECTED, CONNECTING, CONNECTED, ERROR }

    public interface Listener {
        void onState(State state, String main, String detail);
    }

    public interface AccountListener {
        default void onProgress(String message) {}
        void onDone(boolean ok, String message);
    }

    public interface LocationsListener {
        default void onProgress(String message) {}
        void onDone(boolean ok, String message, org.json.JSONArray locations);
    }

    public interface GeoRulesListener {
        void onDone(boolean ok, String message, int count);
    }

    private static TunnelManager INSTANCE;

    public static synchronized TunnelManager get() {
        if (INSTANCE == null) INSTANCE = new TunnelManager();
        return INSTANCE;
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    /** Every call into GoBackend goes through this single thread (it is not thread-safe). */
    private final ExecutorService backendExec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "wg-backend");
        t.setDaemon(true);
        return t;
    });
    private final ScheduledExecutorService idleExec = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "aether-idle-timer");
        t.setDaemon(true);
        return t;
    });
    private ScheduledFuture<?> warmTimer;
    private volatile State state = State.DISCONNECTED;
    private volatile String message = "Disconnected";
    private volatile String detail = "";
    private volatile String activeModeSnap = "";
    private volatile String activeSni = "";
    private volatile String activeScan = "";
    private volatile String activeNoize = "";
    private volatile boolean activeFragment;
    private volatile String activeExitLoc = "";
    private volatile String activeLocation = "";
    private volatile String activeLocationLabel = "";
    private volatile boolean activeBypassIran;
    private volatile Set<String> activeBypassApps = new HashSet<>();
    private volatile Listener listener;
    private volatile Thread worker;
    private volatile AetherProcess aether;
    private volatile UdpRelay relay;
    private volatile GoBackend backend;
    private final WgTunnel tunnel = new WgTunnel();
    private volatile String info = "";
    private Context appCtx;
    private final AtomicInteger generation = new AtomicInteger(1);
    private final Object bridgeLock = new Object();
    private volatile boolean intentionalDown;

    private TunnelManager() {
        tunnel.onDown = () -> {
            if (!intentionalDown && state == State.CONNECTED) {
                Thread t = worker;
                if (t != null) t.interrupt();
            }
        };
    }

    public State state() { return state; }
    public String message() { return message; }
    public String detail() { return detail; }
    public String info() { return info; }
    public String activeModeSnap() { return activeModeSnap; }
    public String activeSni() { return activeSni; }
    public String activeScan() { return activeScan; }
    public String activeNoize() { return activeNoize; }
    public boolean activeFragment() { return activeFragment; }
    public String activeExitLoc() { return activeExitLoc; }
    public String activeLocation() { return activeLocation; }
    public String activeLocationLabel() { return activeLocationLabel; }
    public boolean activeBypassIran() { return activeBypassIran; }
    public Set<String> activeBypassApps() { return new HashSet<>(activeBypassApps); }

    private static String locationDisplay(String raw, String label) {
        if (label != null && !label.isEmpty()) return label;
        return (raw == null || raw.isEmpty()) ? "Automatic" : raw;
    }

    private void cancelWarmTimer() {
        synchronized (idleExec) {
            if (warmTimer != null) {
                warmTimer.cancel(false);
                warmTimer = null;
            }
        }
    }

    private void scheduleWarmTimer(Context app) {
        synchronized (idleExec) {
            if (warmTimer != null) warmTimer.cancel(false);
            warmTimer = idleExec.schedule(this::stopIdleBridge, WARM_IDLE_MS, TimeUnit.MILLISECONDS);
        }
    }

    /** Releases the idle warm Aether bridge without interrupting an active VPN tunnel. */
    public void stopIdleBridge() {
        cancelWarmTimer();
        if (isActive()) return;
        Context app = appCtx;
        if (app != null) {
            try { KeepAliveService.stop(app); } catch (Throwable ignored) {}
            final AetherProcess a = AetherProcess.shared(app);
            async("warm-aether-stop", () -> a.release(OWNER_WARM));
        }
    }

    public void setListener(Listener l) {
        listener = l;
        if (l != null) l.onState(state, message, detail);
    }

    private void setState(State s, String m, String d) {
        state = s;
        message = m;
        detail = d == null ? "" : d;
        final Listener l = listener;
        if (l != null) {
            main.post(() -> {
                if (listener == l) l.onState(state, message, detail);
            });
        }
    }

    private boolean setStateIfCurrent(int gen, State s, String m, String d) {
        synchronized (this) {
            if (gen != generation.get()) return false;
            setState(s, m, d);
            return true;
        }
    }

    /** Pure cross-thread generation check, safe on pooled executor threads. */
    private boolean staleGen(int gen) {
        return gen != generation.get();
    }

    /** Check on the caller's own thread (interrupt flag belongs to calling thread). */
    private boolean stale(int gen) {
        return Thread.currentThread().isInterrupted() || staleGen(gen);
    }

    private static void async(String name, Runnable r) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        t.start();
    }

    private <T> T bg(Callable<T> c) throws Exception {
        Future<T> f = backendExec.submit(c);
        try {
            return f.get(200, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            Throwable t = e.getCause();
            if (t instanceof Exception) throw (Exception) t;
            throw new Exception(String.valueOf(t));
        }
    }

    private static <T> T retry(int attempts, long backoffMs, Callable<T> task) throws Exception {
        Exception last = null;
        for (int attempt = 0; attempt < attempts; attempt++) {
            try {
                return task.call();
            } catch (java.io.InterruptedIOException e) {
                throw e;
            } catch (Exception e) {
                last = e;
            }
            try {
                Thread.sleep(backoffMs);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new java.io.InterruptedIOException("retry cancelled");
            }
        }
        throw last == null ? new Exception("retry failed") : last;
    }

    // ------------------------------------------------------------------
    // start / stop
    // ------------------------------------------------------------------
    public synchronized void start(final Context ctx) {
        final int gen = generation.incrementAndGet();
        final Context app = ctx.getApplicationContext();
        appCtx = app;
        cancelWarmTimer();
        intentionalDown = true;
        Thread old = worker;
        if (old != null && old.isAlive()) old.interrupt();
        Thread w = new Thread(() -> run(app, gen), "hss-tunnel");
        worker = w;
        w.start();
    }

    public synchronized void stop() {
        generation.incrementAndGet();
        final GoBackend b = backend;
        intentionalDown = true;
        if (b != null) {
            backendExec.submit(() -> {
                try { b.setState(tunnel, Tunnel.State.DOWN, null); } catch (Exception e) {
                    Logx.w(TAG, "down: " + e.getMessage());
                }
                backend = null;
            });
        }
        final UdpRelay r = relay; relay = null;
        final AetherProcess a = aether; aether = null;
        if (r != null) async("relay-stop", r::stop);
        if (a != null) async("aether-stop", () -> a.release(OWNER_WG));
        Thread t = worker;
        if (t != null) t.interrupt();
        try {
            if (appCtx != null) {
                KeepAliveService.stop(appCtx);
                Prefs p = new Prefs(appCtx);
                KeepAliveService.showDisconnected(appCtx, locationDisplay(p.location(), p.locationLabel()));
            }
        } catch (Throwable ignored) {}
        setState(State.DISCONNECTED, "Disconnected", "");
        info = "";
        clearActiveSnapshot();
    }

    private void clearActiveSnapshot() {
        activeModeSnap = "";
        activeSni = "";
        activeScan = "";
        activeNoize = "";
        activeFragment = false;
        activeExitLoc = "";
        activeLocation = "";
        activeLocationLabel = "";
        activeBypassIran = false;
        activeBypassApps = new HashSet<>();
    }

    public boolean isRunning() {
        return worker != null && worker.isAlive();
    }

    public boolean isActive() {
        State s = state;
        return s == State.CONNECTED || s == State.CONNECTING || isRunning();
    }

    private long perModeWait(Prefs p) {
        return "thorough".equals(p.scan()) ? 180000L : 95000L;
    }

    private AetherProcess ensureAether(Context app, Prefs p, int gen, String owner) throws Exception {
        synchronized (bridgeLock) {
            if (stale(gen)) throw new java.io.InterruptedIOException("connection attempt stopped");
            cancelWarmTimer();
            AetherProcess ap = AetherProcess.shared(app);
            String active = ap.ensureBridge(owner, p, () -> stale(gen), perModeWait(p));
            aether = ap;
            appCtx = app;
            Logx.i(TAG, "shared Aether bridge ready activeMode=" + active + " owner=" + owner);
            if (OWNER_WG.equals(owner)) {
                try { KeepAliveService.showConnecting(app, "Aether bridge ready"); } catch (Throwable ignored) {}
            } else {
                try { KeepAliveService.start(app, "Aether bridge active"); } catch (Throwable ignored) {}
            }
            return ap;
        }
    }

    /** Starts or reuses Aether for non-VPN account/location flows without killing a live bridge. */
    private AetherProcess ensureAetherForClient(Context app, Prefs p, int flowGen) throws Exception {
        synchronized (bridgeLock) {
            if (stale(flowGen)) throw new java.io.InterruptedIOException("flow cancelled");
            appCtx = app;
            try { KeepAliveService.start(app, "Aether bridge active"); } catch (Throwable ignored) {}
            AetherProcess shared = AetherProcess.shared(app);
            aether = shared;
            if (isActive() && shared.childAlive() && shared.awaitSocks(15000)) {
                shared.acquireIfAlive(OWNER_CLIENT);
                return shared;
            }
            if (!isActive() && shared.childAlive() && shared.awaitSocks(5000)) {
                shared.acquireIfAlive(OWNER_CLIENT);
                return shared;
            }
            return ensureAether(app, p, flowGen, OWNER_CLIENT);
        }
    }

    /** Keeps bridge and its FGS consistent after non-VPN account/locations flows. */
    private void afterClientFlow(Context app, boolean ok, int port) {
        try {
            AetherProcess a = AetherProcess.shared(app);
            if (isActive()) {
                a.release(OWNER_CLIENT); // VPN still holds its own lease
                return;
            }
            if (ok && AetherProcess.socksReady(port, 600)) {
                a.acquireIfAlive(OWNER_WARM);
                a.release(OWNER_CLIENT);
                KeepAliveService.start(app, "Aether bridge ready (stops after 2 min idle)", true);
                scheduleWarmTimer(app);
                return;
            }
            cancelWarmTimer();
            KeepAliveService.stop(app);
            async("client-aether-stop", () -> a.release(OWNER_CLIENT));
        } catch (Throwable ignored) {}
    }

    private static int refreshMillis(Session s) {
        int sec = Math.max(60, (s.ttl > 0 ? s.ttl : 900) - 90);
        return sec * 1000;
    }

    private void run(Context app, final int gen) {
        Prefs p = new Prefs(app);
        try {
            if (!p.hasAccount()) {
                setStateIfCurrent(gen, State.ERROR, "No account", "Open Account and sign in");
                return;
            }
            setStateIfCurrent(gen, State.CONNECTING, "Connecting…", "Starting Aether engine");
            activeModeSnap = p.mode();
            activeSni = p.sni();
            activeScan = p.scan();
            activeNoize = p.noize();
            activeFragment = p.fragmentHello();
            activeExitLoc = p.exitLoc();
            activeLocation = p.location();
            activeLocationLabel = p.locationLabel();
            activeBypassIran = p.bypassIran();
            activeBypassApps = p.bypassApps();
            try { KeepAliveService.showConnecting(app, "Starting Aether engine"); } catch (Throwable ignored) {}
            Logx.i(TAG, "starting Aether");
            AetherProcess ap = ensureAether(app, p, gen, OWNER_WG);
            final int socksPort = ap.socksPort();
            if (stale(gen)) { finish(gen); return; }
            Logx.i(TAG, "Aether ready");
            appCtx = app;
            setStateIfCurrent(gen, State.CONNECTING, "Connecting…", "Aether bridge ready");
            setStateIfCurrent(gen, State.CONNECTING, "Connecting…", "Signing in to Hotspot Shield");
            try { KeepAliveService.showConnecting(app, "Signing in to Hotspot Shield"); } catch (Throwable ignored) {}
            Session s = establishRetry(p, socksPort, gen);
            if (stale(gen)) { finish(gen); return; }
            Logx.i(TAG, "session ok server=" + s.serverAddress + " peer=" + s.connectIp + ":" + s.connectPort + " ip=" + s.internalIp);
            setStateIfCurrent(gen, State.CONNECTING, "Connecting…", "Negotiating WireGuard session");
            try { KeepAliveService.showConnecting(app, "Negotiating WireGuard session"); } catch (Throwable ignored) {}
            final int relayPort = startRelay(s, socksPort, gen);
            if (stale(gen)) { finish(gen); return; }
            setStateIfCurrent(gen, State.CONNECTING, "Connecting…", "Opening the tunnel");
            try { KeepAliveService.showConnecting(app, "Opening the tunnel"); } catch (Throwable ignored) {}
            final List<String> excludedCidrs = GeoRules.loadExcludedCidrs(app, p.bypassIran());
            final Config cfg = buildConfig(p, s, app.getPackageName(), relayPort);
            bg(() -> {
                if (staleGen(gen)) return null;
                if (backend == null) backend = new GoBackend(app);
                bringUpTunnel(app, cfg, excludedCidrs);
                return null;
            });
            waitUp(gen);
            if (stale(gen)) { finish(gen); return; }
            intentionalDown = false;
            info = "Aether exit → Hotspot Shield " + s.serverAddress + " · tunnel IP " + s.internalIp;
            setStateIfCurrent(gen, State.CONNECTED, "Connected",
                    "HS exit via " + s.serverAddress + " · " + s.internalIp);
            try { KeepAliveService.showConnected(app, locationDisplay(activeLocation, activeLocationLabel)); } catch (Throwable ignored) {}
            long nextRefresh = System.currentTimeMillis() + refreshMillis(s);
            while (!stale(gen)) {
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException ie) {
                    if (stale(gen)) break;
                    continue;
                }
                if (stale(gen)) break;
                if (tunnel.state() != Tunnel.State.UP) {
                    throw new Exception("VPN tunnel stopped or was revoked by the system");
                }
                if (System.currentTimeMillis() >= nextRefresh) {
                    boolean tornDown = false;
                    try {
                        Session ns = establishRetry(p, socksPort, gen);
                        if (stale(gen)) break;
                        setStateIfCurrent(gen, State.CONNECTING, "Reconnecting…", "Negotiating WireGuard session");
                        intentionalDown = true;
                        bg(() -> {
                            if (staleGen(gen)) return null;
                            backend.setState(tunnel, Tunnel.State.DOWN, null);
                            return null;
                        });
                        tornDown = true;
                        if (relay != null) { relay.stop(); relay = null; }
                        final int rp = startRelay(ns, socksPort, gen);
                        if (stale(gen)) { finish(gen); return; }
                        final List<String> nExcluded = GeoRules.loadExcludedCidrs(app, p.bypassIran());
                        final Config ncfg = buildConfig(p, ns, app.getPackageName(), rp);
                        bg(() -> {
                            if (staleGen(gen)) return null;
                            bringUpTunnel(app, ncfg, nExcluded);
                            return null;
                        });
                        waitUp(gen);
                        if (stale(gen)) { finish(gen); return; }
                        s = ns;
                        tornDown = false;
                        intentionalDown = false;
                        info = "Aether exit → Hotspot Shield " + s.serverAddress + " · tunnel IP " + s.internalIp;
                        setStateIfCurrent(gen, State.CONNECTED, "Connected",
                                "HS exit via " + s.serverAddress + " · " + s.internalIp);
                        nextRefresh = System.currentTimeMillis() + refreshMillis(ns);
                    } catch (Exception e) {
                        Logx.w(TAG, "refresh failed: " + e.getMessage());
                        if (stale(gen)) break;
                        if (tornDown) throw e;
                        nextRefresh = System.currentTimeMillis() + 30000L;
                    }
                }
            }
            finish(gen);
        } catch (Throwable e) {
            if (staleGen(gen)) {
                finish(gen);
            } else {
                Logx.e(TAG, "tunnel failed", e);
                finishState(gen, State.ERROR, "Connection failed", String.valueOf(e.getMessage()));
            }
        } finally {
            synchronized (TunnelManager.this) {
                if (worker == Thread.currentThread()) worker = null;
            }
        }
    }

    /** Orderly shutdown at the end of the worker. */
    private void finish(int gen) {
        finishState(gen, State.DISCONNECTED, "Disconnected", "");
    }

    /** Cleans up and publishes terminal state atomically against current generation. */
    private void finishState(int gen, State target, String msg, String detail) {
        cleanup(gen);
        synchronized (this) {
            if (gen != generation.get()) return;
            intentionalDown = true;
            try {
                if (appCtx != null) {
                    KeepAliveService.stop(appCtx);
                    Prefs p = new Prefs(appCtx);
                    KeepAliveService.showDisconnected(appCtx, locationDisplay(p.location(), p.locationLabel()));
                }
            } catch (Throwable ignored) {}
            info = "";
            clearActiveSnapshot();
            if (worker == Thread.currentThread()) worker = null;
            setState(target, msg, detail);
        }
    }

    /** Atomically detaches resources under lock so a newer worker is never touched by an old worker. */
    private void cleanup(int gen) {
        UdpRelay r;
        AetherProcess a;
        GoBackend b;
        synchronized (this) {
            if (gen != generation.get()) return;
            intentionalDown = true;
            r = relay; relay = null;
            a = aether; aether = null;
            b = backend;
            if (b != null) {
                backendExec.submit(() -> {
                    try { b.setState(tunnel, Tunnel.State.DOWN, null); } catch (Exception e) {
                        Logx.w(TAG, "cleanup down: " + e.getMessage());
                    }
                    backend = null;
                });
            }
        }
        try { if (r != null) r.stop(); } catch (Exception ignored) {}
        try { if (a != null) a.release(OWNER_WG); } catch (Exception ignored) {}
    }

    private void accountProgress(final AccountListener cb, final String msg) {
        if (cb == null) return;
        main.post(() -> {
            try { cb.onProgress(msg); } catch (Throwable ignored) {}
        });
    }

    private int startRelay(Session s, int socksPort, int gen) throws Exception {
        UdpRelay r = new UdpRelay("127.0.0.1", socksPort, s.connectIp, s.connectPort, 0);
        r.start();
        if (stale(gen)) { r.stop(); throw new java.io.InterruptedIOException("stopped"); }
        relay = r;
        return r.localPort();
    }

    private void waitUp(int gen) throws Exception {
        try {
            bg(() -> {
                long end = System.currentTimeMillis() + 15000;
                Tunnel.State st = backend.getState(tunnel);
                while (st != Tunnel.State.UP && System.currentTimeMillis() < end
                        && !staleGen(gen)) {
                    Thread.sleep(300);
                    st = backend.getState(tunnel);
                }
                if (st != Tunnel.State.UP) throw new Exception("WireGuard backend did not come up (" + st + ")");
                return null;
            });
        } catch (Exception e) {
            throw e;
        }
    }

    /**
     * Brings up the WireGuard tunnel. When Iran IPv4 exclusions are active, builds
     * VpnService.Builder directly without calling allowFamily(AF_INET6) so Android
     * keeps ::/0 unreachable instead of leaking IPv6 outside the VPN (GoBackend calls
     * allowFamily(AF_INET6) whenever no /0 route is passed). On API 33+, uses native
     * excludeRoute() with 0.0.0.0/0; on API 29-32, adds complement IPv4 routes.
     */
    @SuppressWarnings("unchecked")
    private void bringUpTunnel(Context app, Config cfg, List<String> excludedCidrs) throws Exception {
        if (excludedCidrs == null || excludedCidrs.isEmpty()) {
            backend.setState(tunnel, Tunnel.State.UP, cfg);
            return;
        }
        if (GoBackend.VpnService.prepare(app) != null) {
            throw new Exception("VPN permission not granted");
        }
        backend.setState(tunnel, Tunnel.State.DOWN, null);

        Field svcField = GoBackend.class.getDeclaredField("vpnService");
        svcField.setAccessible(true);
        CompletableFuture<GoBackend.VpnService> fut =
                (CompletableFuture<GoBackend.VpnService>) svcField.get(null);
        if (!fut.isDone()) {
            app.startService(new Intent(app, GoBackend.VpnService.class));
        }
        GoBackend.VpnService svc = fut.get(5, TimeUnit.SECONDS);
        svc.setOwner(backend);

        VpnService.Builder b = svc.getBuilder();
        b.setSession(tunnel.getName());
        Interface iface = cfg.getInterface();
        for (String pkg : iface.getExcludedApplications()) {
            b.addDisallowedApplication(pkg);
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
            Method wgTurnOn = GoBackend.class.getDeclaredMethod("wgTurnOn", String.class, int.class, String.class);
            wgTurnOn.setAccessible(true);
            handle = (Integer) wgTurnOn.invoke(null, tunnel.getName(), pfd.detachFd(), cfg.toWgUserspaceString());
        }
        if (handle < 0) {
            throw new Exception("WireGuard activation error (" + handle + ")");
        }

        Field handleField = GoBackend.class.getDeclaredField("currentTunnelHandle");
        handleField.setAccessible(true);
        handleField.setInt(backend, handle);
        Field tunField = GoBackend.class.getDeclaredField("currentTunnel");
        tunField.setAccessible(true);
        tunField.set(backend, tunnel);
        Field cfgField = GoBackend.class.getDeclaredField("currentConfig");
        cfgField.setAccessible(true);
        cfgField.set(backend, cfg);
        tunnel.onStateChange(Tunnel.State.UP);
    }

    // ------------------------------------------------------------------
    // WireGuard config
    // ------------------------------------------------------------------
    private Config buildConfig(Prefs p, Session s, String packageName, int relayPort) throws Exception {
        KeyPair kp = new KeyPair(Key.fromBase64(p.wgPrivate()));
        Interface.Builder ib = new Interface.Builder();
        ib.setKeyPair(kp);
        ib.excludeApplication(packageName);   // the app (and its Aether child) must bypass the VPN
        for (String pkg : p.bypassApps()) {
            if (pkg == null || pkg.isEmpty() || packageName.equals(pkg)) continue;
            try { ib.excludeApplication(pkg); } catch (Exception ignored) {}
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

    // ------------------------------------------------------------------
    // Hotspot Shield API (all via Aether SOCKS5 on random loopback port)
    // ------------------------------------------------------------------
    static final class Session {
        String internalIp = "";
        int internalIpLen = 32;
        String serverPublicKey = "";
        String connectIp = "";
        int connectPort = 51820;
        String dns = "";
        int ttl = 900;
        String serverAddress = "";
    }

    private static String jwtSub(String jwt) throws Exception {
        String[] parts = jwt.split("\\.");
        if (parts.length < 2) throw new Exception("bad JWT");
        String b64 = parts[1].replace("=", "");
        byte[] raw = Base64.decode(b64, Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
        JSONObject o = new JSONObject(new String(raw, StandardCharsets.UTF_8));
        return o.optString("sub", "");
    }

    static final class Auth {
        PartnerApi partner;
        String accessToken;
        String partnerBase;
    }

    private Session establishRetry(Prefs p, int socksPort, int gen) throws Exception {
        final AtomicInteger attempt = new AtomicInteger();
        return retry(3, 2500, () -> {
            if (stale(gen)) throw new java.io.InterruptedIOException("session attempt cancelled");
            try {
                return establish(p, "127.0.0.1", socksPort);
            } catch (Exception e) {
                if (stale(gen)) throw new java.io.InterruptedIOException("session attempt cancelled");
                Logx.w(TAG, "establish attempt " + attempt.incrementAndGet() + " failed: " + e);
                throw e;
            }
        });
    }

    static Auth savedAuth(Prefs p, String proxyHost, int proxyPort) {
        String token = p.accessToken();
        String base = p.partnerBase();
        if (token == null || token.isEmpty() || base == null || base.isEmpty()) return null;
        Auth a = new Auth();
        a.partner = new PartnerApi(base, p.deviceHash(), proxyHost, proxyPort);
        a.accessToken = token;
        a.partnerBase = base;
        return a;
    }

    static boolean isAuthRejected(Throwable err) {
        if (err instanceof PartnerApi.HttpStatusError) {
            int st = ((PartnerApi.HttpStatusError) err).status;
            return st == 401 || st == 403;
        }
        if (err instanceof PartnerApi.PartnerError) {
            String m = String.valueOf(err.getMessage()).toUpperCase(java.util.Locale.US);
            return m.contains("UNAUTHORIZED") || m.contains("ACCESS_DENIED")
                    || m.contains("INVALID_TOKEN") || m.contains("TOKEN")
                    || m.contains("EXPIRED") || m.contains("AUTH")
                    || m.contains("LOGIN") || m.contains("SESSION");
        }
        return false;
    }

    private static Session establish(Prefs p, String proxyHost, int proxyPort) throws Exception {
        String loc = p.location();
        Logx.i(TAG, "HS location=" + (loc.isEmpty() ? "(auto)" : loc));
        Auth a = savedAuth(p, proxyHost, proxyPort);
        if (a == null) throw new Exception("No saved HSS token; sign in on Account screen first");
        JSONObject creds;
        try {
            Logx.i(TAG, "reusing saved HSS token");
            creds = a.partner.provide(a.accessToken, loc);
        } catch (Exception e) {
            if (isAuthRejected(e)) {
                throw new Exception("Saved HSS token rejected; sign out and sign in again on Account screen", e);
            }
            throw e;
        }
        JSONObject wg = a.partner.wireguardConnect(creds, p.wgPublic(), p.preferredServer());

        Session s = new Session();
        s.internalIp = wg.optString("internal_ip", "");
        s.internalIpLen = wg.optInt("internal_ip_len", 32);
        s.serverPublicKey = wg.optString("server_public_key", "");
        s.connectIp = wg.optString("connect_ip", "");
        s.connectPort = wg.optInt("connect_port", 51820);
        s.dns = wg.optString("dns", "");
        s.ttl = wg.optInt("ttl", 900);
        s.serverAddress = wg.optString("_server_address", "");
        if (s.internalIp.isEmpty() || s.serverPublicKey.isEmpty() || s.connectIp.isEmpty()) {
            throw new Exception("incomplete wireguard session");
        }
        p.set("last_server", s.serverAddress);
        p.set("last_internal_ip", s.internalIp);
        return s;
    }

    // ------------------------------------------------------------------
    // Iran IPv4 geo rules updater (tries direct first, then Aether SOCKS5)
    // ------------------------------------------------------------------
    public void updateGeoRules(final Context ctx, final GeoRulesListener cb) {
        final Context app = ctx.getApplicationContext();
        appCtx = app;
        final int flowGen = generation.get();
        new Thread(() -> {
            boolean ok = false;
            int count = 0;
            String msg = "Failed";
            try {
                try {
                    count = GeoRules.downloadLatest(app, null, 0);
                    ok = true;
                    msg = count + " Iran IPv4 ranges updated";
                } catch (Exception directErr) {
                    Logx.w(TAG, "direct geo rules fetch failed, trying Aether: " + directErr.getMessage());
                    Prefs p = new Prefs(app);
                    int sp = 0;
                    try {
                        AetherProcess ap = ensureAetherForClient(app, p, flowGen);
                        sp = ap.socksPort();
                        count = GeoRules.downloadLatest(app, "127.0.0.1", sp);
                        ok = true;
                        msg = count + " Iran IPv4 ranges updated";
                    } finally {
                        if (sp > 0) afterClientFlow(app, ok, sp);
                    }
                }
            } catch (Throwable e) {
                Logx.w(TAG, "geo rules update failed: " + e.getMessage());
                msg = "Failed: " + ConnectionText.firstLine(e.getMessage());
            }
            final boolean fok = ok;
            final String fm = msg;
            final int fcount = count;
            main.post(() -> {
                try { cb.onDone(fok, fm, fcount); } catch (Throwable ignored) {}
            });
        }, "geo-rules-update").start();
    }

    // ------------------------------------------------------------------
    // server location list (/user/locations) for the Servers screen
    // ------------------------------------------------------------------
    public void listLocations(final Context ctx, final LocationsListener cb) {
        final Context app = ctx.getApplicationContext();
        appCtx = app;
        final int flowGen = generation.get();
        new Thread(() -> {
            String msg = "Failed";
            boolean ok = false;
            org.json.JSONArray arr = null;
            int sp = 0;
            Prefs p = new Prefs(app);
            try {
                AetherProcess ap = ensureAetherForClient(app, p, flowGen);
                sp = ap.socksPort();
                Auth saved = savedAuth(p, "127.0.0.1", sp);
                if (saved == null) throw new Exception("No saved HSS token; sign in on Account screen first");
                postProgress(cb, "Refreshing with saved sign-in…");
                try {
                    arr = saved.partner.locations(saved.accessToken).optJSONArray("locations");
                    if (arr == null) throw new Exception("no locations in response");
                    ok = true;
                } catch (Throwable tokenErr) {
                    if (isAuthRejected(tokenErr)) {
                        throw new Exception("Saved HSS token rejected; sign out and sign in again on Account screen", tokenErr);
                    }
                    throw tokenErr;
                }
                if (stale(flowGen)) throw new java.io.InterruptedIOException("locations cancelled");
                if (arr != null) { p.saveLocations(arr.toString()); msg = arr.length() + " locations"; }
            } catch (Throwable e) {
                Logx.w(TAG, "locations ended: " + e.getMessage());
                msg = "Failed: " + e;
            }
            afterClientFlow(app, ok, sp);
            final String fm = msg;
            final boolean fok = ok;
            final org.json.JSONArray fa = arr;
            main.post(() -> {
                try { cb.onDone(fok, fm, fa); } catch (Throwable ignored) {}
            });
        }, "hss-locations").start();
    }

    private void postProgress(final LocationsListener cb, final String msg) {
        if (cb == null) return;
        main.post(() -> {
            try { cb.onProgress(msg); } catch (Throwable ignored) {}
        });
    }

    // ------------------------------------------------------------------
    // account sign in / sign up (through Aether bridge)
    // ------------------------------------------------------------------
    public void account(final Context ctx, final String email, final String password,
                        final boolean signup, final AccountListener cb) {
        final Context app = ctx.getApplicationContext();
        appCtx = app;
        final int flowGen = generation.get();
        Logx.i(TAG, "account flow start signup=" + signup);
        new Thread(() -> {
            String msg = "Failed";
            boolean ok = false;
            Prefs p = new Prefs(app);
            int sp = 0;
            try {
                accountProgress(cb, "Starting Aether bridge…");
                AetherProcess ap = ensureAetherForClient(app, p, flowGen);
                sp = ap.socksPort();
                msg = doAccount(p, email, password, signup, cb, sp, flowGen);
                ok = true;
            } catch (Throwable ex) {
                Logx.w(TAG, "account flow ended: " + ex.getMessage());
                msg = "Failed: " + ex;
            }
            Logx.i(TAG, "account flow done ok=" + ok);
            afterClientFlow(app, ok, sp);
            final String fm = msg;
            final boolean fok = ok;
            main.post(() -> {
                try { cb.onDone(fok, fm); } catch (Throwable ignored) {}
            });
        }, "hss-account").start();
    }

    private String doAccount(Prefs p, String email, String password, boolean signup,
                             AccountListener cb, int sp, int flowGen) throws Exception {
        String hash = p.deviceHash();
        accountProgress(cb, "Fetching service discovery…");
        String[] dom = EliteApi.fetchDomains(hash, "127.0.0.1", sp);
        accountProgress(cb, signup ? "Creating Hotspot Shield account…" : "Signing in to Hotspot Shield…");
        int nElite = Integer.parseInt(dom[0]);
        final Exception[] last = new Exception[1];
        return retry(3, 2500, () -> {
            if (Thread.currentThread().isInterrupted() || flowGen != generation.get()) {
                throw new java.io.InterruptedIOException("account flow cancelled");
            }
            for (int i = 0; i < nElite; i++) {
                try {
                    EliteApi e = new EliteApi(dom[1 + i], hash, "127.0.0.1", sp);
                    if (signup) e.signup(email, password);
                    else e.signin(email, password);
                    String jwt = e.vpnAuth(2);
                    String sub = jwtSub(jwt);
                    accountProgress(cb, "Signing in to the VPN backend…");
                    JSONObject login = null;
                    String partnerDomain = null;
                    Exception partnerErr = null;
                    for (int j = 1 + nElite; j < dom.length; j++) {
                        try {
                            PartnerApi pa = new PartnerApi(dom[j], hash, "127.0.0.1", sp);
                            JSONObject cand = pa.login(jwt, e.authMethod, sub);
                            if (cand.optString("access_token", "").isEmpty()) throw new Exception("no access_token");
                            login = cand;
                            partnerDomain = dom[j];
                            break;
                        } catch (Throwable ex) {
                            partnerErr = ex instanceof Exception ? (Exception) ex : new Exception(String.valueOf(ex));
                        }
                    }
                    if (login == null) {
                        last[0] = partnerErr;
                        Logx.w(TAG, "partner login failed: " + partnerErr);
                        continue;
                    }
                    JSONObject subscriber = login.optJSONObject("subscriber");
                    String who = subscriber == null ? email
                            : subscriber.optString("name", email) + " (id " + subscriber.optString("id", "") + ")";
                    if (flowGen != generation.get()) throw new java.io.InterruptedIOException("account flow cancelled before save");
                    if (!email.equals(p.email())) p.remove("preferred_server");
                    p.saveAccount(email, password);
                    if (!p.saveAuth(login.optString("access_token", ""), partnerDomain)) {
                        throw new Exception("Could not securely store login token in Android Keystore");
                    }
                    p.set("device_id", sub);
                    p.setSubscriber(who);
                    return (signup ? "Account created: " : "Signed in: ") + who;
                } catch (Throwable ex) {
                    last[0] = ex instanceof Exception ? (Exception) ex : new Exception(String.valueOf(ex));
                    Logx.w(TAG, "elite attempt failed: " + ex);
                }
            }
            throw (last[0] == null ? new Exception("no elite domain") : last[0]);
        });
    }
}
