package io.github.phnx28.veilbridge;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import com.wireguard.android.backend.Tunnel;
import com.wireguard.config.Config;

import org.json.JSONArray;

import java.io.InterruptedIOException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Coordinates the connection lifecycle: Aether engine process -> HssSession ->
 * WireGuard UDP relay -> WgBackendController, with health recovery and network monitoring.
 */
public final class TunnelManager {
    private static final String OWNER_WG = "wg";
    private static final String OWNER_CLIENT = "client";
    private static final String OWNER_WARM = "warm";
    private static final long WARM_IDLE_MS = 120_000L;
    private static final long RECOVERY_BACKOFF_MS = 5_000L;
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
        void onDone(boolean ok, String message, JSONArray locations);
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
    private final UdpRelay.Slot<UdpRelay> relaySlot = new UdpRelay.Slot<>(r -> async("relay-stop", r::stop));
    private final WgTunnel tunnel = new WgTunnel();
    private final WgBackendController wg = new WgBackendController(tunnel);
    private NetworkMonitor networkMonitor;
    private volatile String info = "";
    private Context appCtx;
    private final AtomicInteger generation = new AtomicInteger(1);
    private final Object bridgeLock = new Object();
    private final Object loopWake = new Object();
    private volatile boolean networkChanged;
    private volatile boolean intentionalDown;

    private TunnelManager() {
        tunnel.onDown = () -> {
            if (!intentionalDown && state == State.CONNECTED) {
                Thread t = worker;
                if (t != null) t.interrupt();
                wakeLoop();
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

    private void wakeLoop() {
        synchronized (loopWake) {
            loopWake.notifyAll();
        }
    }

    private void sleepLoop(long ms) throws InterruptedException {
        synchronized (loopWake) {
            loopWake.wait(ms);
        }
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

    private boolean staleGen(int gen) {
        return gen != generation.get();
    }

    private boolean stale(int gen) {
        return Thread.currentThread().isInterrupted() || staleGen(gen);
    }

    private static void async(String name, Runnable r) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        t.start();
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
        networkChanged = false;
        stopNetworkMonitor();
        relaySlot.clear();
        Thread old = worker;
        if (old != null && old.isAlive()) old.interrupt();
        wakeLoop();
        Thread w = new Thread(() -> run(app, gen), "hss-tunnel");
        worker = w;
        w.start();
    }

    public synchronized void stop() {
        generation.incrementAndGet();
        intentionalDown = true;
        networkChanged = false;
        stopNetworkMonitor();
        wg.downAsync();
        relaySlot.clear();
        final AetherProcess a = aether;
        aether = null;
        if (a != null) async("aether-stop", () -> a.release(OWNER_WG));
        Thread t = worker;
        if (t != null) t.interrupt();
        wakeLoop();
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

    private void startNetworkMonitor(Context app, final int gen) {
        synchronized (this) {
            if (staleGen(gen)) return;
            stopNetworkMonitor();
            networkMonitor = new NetworkMonitor(app, () -> {
                if (staleGen(gen)) return;
                networkChanged = true;
                wakeLoop();
            });
            networkMonitor.start();
        }
    }

    private void stopNetworkMonitor() {
        NetworkMonitor nm;
        synchronized (this) {
            nm = networkMonitor;
            networkMonitor = null;
        }
        if (nm != null) nm.stop();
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
            if (stale(gen)) throw new InterruptedIOException("connection attempt stopped");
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
            if (stale(flowGen)) throw new InterruptedIOException("flow cancelled");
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
                a.release(OWNER_CLIENT);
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

    private int startRelay(HssSession.Session s, int socksPort, int gen) throws Exception {
        UdpRelay r = new UdpRelay("127.0.0.1", socksPort, s.connectIp, s.connectPort, 0);
        r.start();
        if (stale(gen)) {
            r.stop();
            throw new InterruptedIOException("stopped");
        }
        relaySlot.replace(r);
        return r.localPort();
    }

    private void bringUpSession(Context app, Prefs p, HssSession.Session s, int relayPort, int gen) throws Exception {
        Set<String> validApps = BypassPackages.pruneUninstalled(app, p);
        activeBypassApps = new HashSet<>(validApps);
        List<String> excludedCidrs = GeoRules.loadExcludedCidrs(app, p.bypassIran());
        Config cfg = WgBackendController.buildConfig(p, s, app.getPackageName(), validApps, relayPort);
        wg.bringUp(app, cfg, excludedCidrs, () -> staleGen(gen));
        wg.waitUp(() -> staleGen(gen));
    }

    private void publishConnected(Context app, int gen, HssSession.Session s) {
        intentionalDown = false;
        info = "Aether exit → Hotspot Shield " + s.serverAddress + " · tunnel IP " + s.internalIp;
        setStateIfCurrent(gen, State.CONNECTED, "Connected",
                "HS exit via " + s.serverAddress + " · " + s.internalIp);
        try { KeepAliveService.showConnected(app, locationDisplay(activeLocation, activeLocationLabel)); } catch (Throwable ignored) {}
    }

    private void run(Context app, final int gen) {
        Prefs p = new Prefs(app);
        TunnelHealth health = new TunnelHealth();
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
            int socksPort = ap.socksPort();
            if (stale(gen)) { finish(gen); return; }
            Logx.i(TAG, "Aether ready");
            appCtx = app;
            setStateIfCurrent(gen, State.CONNECTING, "Connecting…", "Aether bridge ready");
            setStateIfCurrent(gen, State.CONNECTING, "Connecting…", "Signing in to Hotspot Shield");
            try { KeepAliveService.showConnecting(app, "Signing in to Hotspot Shield"); } catch (Throwable ignored) {}
            HssSession.Session s = HssSession.establishRetry(p, socksPort, () -> stale(gen));
            if (stale(gen)) { finish(gen); return; }
            Logx.i(TAG, "session ok server=" + s.serverAddress + " peer=" + s.connectIp + ":" + s.connectPort + " ip=" + s.internalIp);
            setStateIfCurrent(gen, State.CONNECTING, "Connecting…", "Negotiating WireGuard session");
            try { KeepAliveService.showConnecting(app, "Negotiating WireGuard session"); } catch (Throwable ignored) {}
            int relayPort = startRelay(s, socksPort, gen);
            if (stale(gen)) { finish(gen); return; }
            setStateIfCurrent(gen, State.CONNECTING, "Connecting…", "Opening the tunnel");
            try { KeepAliveService.showConnecting(app, "Opening the tunnel"); } catch (Throwable ignored) {}
            bringUpSession(app, p, s, relayPort, gen);
            if (stale(gen)) { finish(gen); return; }
            health.onTunnelUp(System.currentTimeMillis());
            publishConnected(app, gen, s);
            startNetworkMonitor(app, gen);
            long nextRefresh = System.currentTimeMillis() + HssSession.refreshMillis(s);

            while (!stale(gen)) {
                try {
                    sleepLoop(1000);
                } catch (InterruptedException ie) {
                    if (stale(gen)) break;
                    continue;
                }
                if (stale(gen)) break;
                if (tunnel.state() != Tunnel.State.UP) {
                    throw new Exception("VPN tunnel stopped or was revoked by the system");
                }
                if (networkChanged) {
                    networkChanged = false;
                    UdpRelay r = relaySlot.current();
                    if (r != null) {
                        Logx.i(TAG, "network changed; re-associating UDP relay");
                        r.requestReassociate();
                    }
                }
                long now = System.currentTimeMillis();
                WgBackendController.PeerStatsSnapshot stats = wg.peerStats();
                TunnelHealth.Status hs = health.check(
                        ap.childAlive(), stats.latestHandshakeMs, stats.txBytes, stats.rxBytes, now);
                if (hs != TunnelHealth.Status.OK) {
                    int attempt = health.recordRecoveryAttempt();
                    if (attempt > TunnelHealth.MAX_CONSECUTIVE_RECOVERIES) {
                        throw new Exception(hs == TunnelHealth.Status.DEAD_AETHER
                                ? "Aether engine stopped repeatedly"
                                : "WireGuard handshake timed out repeatedly");
                    }
                    Logx.w(TAG, "health check failed (" + hs + "), recovery " + attempt
                            + "/" + TunnelHealth.MAX_CONSECUTIVE_RECOVERIES);
                    boolean tornDown = false;
                    try {
                        setStateIfCurrent(gen, State.CONNECTING, "Reconnecting…",
                                hs == TunnelHealth.Status.DEAD_AETHER
                                        ? "Restarting Aether engine"
                                        : "Refreshing tunnel handshake");
                        if (hs == TunnelHealth.Status.DEAD_AETHER) {
                            ap = ensureAether(app, p, gen, OWNER_WG);
                            socksPort = ap.socksPort();
                        }
                        HssSession.Session ns = HssSession.establishRetry(p, socksPort, () -> stale(gen));
                        if (stale(gen)) break;
                        intentionalDown = true;
                        wg.down(() -> staleGen(gen));
                        tornDown = true;
                        relaySlot.clear();
                        int rp = startRelay(ns, socksPort, gen);
                        if (stale(gen)) { finish(gen); return; }
                        bringUpSession(app, p, ns, rp, gen);
                        if (stale(gen)) { finish(gen); return; }
                        s = ns;
                        tornDown = false;
                        health.onTunnelUp(System.currentTimeMillis());
                        publishConnected(app, gen, ns);
                        nextRefresh = System.currentTimeMillis() + HssSession.refreshMillis(ns);
                    } catch (Exception e) {
                        Logx.w(TAG, "recovery failed: " + e.getMessage());
                        if (stale(gen)) break;
                        if (tornDown) throw e;
                        if (!health.canRecover()) {
                            throw new Exception("Connection lost and recovery failed: " + e.getMessage(), e);
                        }
                        try { sleepLoop(RECOVERY_BACKOFF_MS); } catch (InterruptedException ie) {
                            if (stale(gen)) break;
                        }
                    }
                    continue;
                }
                if (now >= nextRefresh) {
                    boolean tornDown = false;
                    try {
                        HssSession.Session ns = HssSession.establishRetry(p, socksPort, () -> stale(gen));
                        if (stale(gen)) break;
                        setStateIfCurrent(gen, State.CONNECTING, "Reconnecting…", "Negotiating WireGuard session");
                        intentionalDown = true;
                        wg.down(() -> staleGen(gen));
                        tornDown = true;
                        relaySlot.clear();
                        int rp = startRelay(ns, socksPort, gen);
                        if (stale(gen)) { finish(gen); return; }
                        bringUpSession(app, p, ns, rp, gen);
                        if (stale(gen)) { finish(gen); return; }
                        s = ns;
                        tornDown = false;
                        health.onTunnelUp(System.currentTimeMillis());
                        publishConnected(app, gen, ns);
                        nextRefresh = System.currentTimeMillis() + HssSession.refreshMillis(ns);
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

    private void finish(int gen) {
        finishState(gen, State.DISCONNECTED, "Disconnected", "");
    }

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

    private void cleanup(int gen) {
        AetherProcess a;
        synchronized (this) {
            if (gen != generation.get()) return;
            intentionalDown = true;
            stopNetworkMonitor();
            a = aether;
            aether = null;
            wg.downAsync();
        }
        relaySlot.clear();
        try { if (a != null) a.release(OWNER_WG); } catch (Exception ignored) {}
    }

    private void accountProgress(final AccountListener cb, final String msg) {
        if (cb == null) return;
        main.post(() -> {
            try { cb.onProgress(msg); } catch (Throwable ignored) {}
        });
    }

    private void postProgress(final LocationsListener cb, final String msg) {
        if (cb == null) return;
        main.post(() -> {
            try { cb.onProgress(msg); } catch (Throwable ignored) {}
        });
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
            JSONArray arr = null;
            int sp = 0;
            Prefs p = new Prefs(app);
            try {
                AetherProcess ap = ensureAetherForClient(app, p, flowGen);
                sp = ap.socksPort();
                arr = HssSession.fetchLocations(p, sp, () -> stale(flowGen), msg1 -> postProgress(cb, msg1));
                ok = true;
                msg = arr.length() + " locations";
            } catch (Throwable e) {
                Logx.w(TAG, "locations ended: " + e.getMessage());
                msg = "Failed: " + e;
            }
            afterClientFlow(app, ok, sp);
            final String fm = msg;
            final boolean fok = ok;
            final JSONArray fa = arr;
            main.post(() -> {
                try { cb.onDone(fok, fm, fa); } catch (Throwable ignored) {}
            });
        }, "hss-locations").start();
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
                msg = HssSession.signInOrUp(p, email, password, signup, sp,
                        () -> stale(flowGen), m -> accountProgress(cb, m));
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
}
