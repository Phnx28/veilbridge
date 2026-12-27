package io.github.phnx28.veilbridge;

import android.content.Context;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.InterruptedIOException;
import java.io.OutputStreamWriter;
import java.io.RandomAccessFile;
import java.io.Writer;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Runs ONE shared Aether engine child per app process for all flows (WireGuard, account/API).
 * Never adopts unknown loopback listeners and never kills sibling children after process startup.
 */
final class AetherProcess {
    private static final String TAG = "HssAether";
    static final String HOST = "127.0.0.1";
    static final int PORT = 1819;
    private static final long PINNED_PEER_WAIT_MS = 25000L;
    private static final Pattern MASQUE_TRANSPORT_PEER = Pattern.compile(
            "MASQUE transport:\\s+HTTP/(?:2|3)\\s+\\([^)]*\\)\\s+to\\s+(\\d{1,3}(?:\\.\\d{1,3}){3}:\\d{1,5})\\b");
    private static final Pattern MASQUE_GATEWAY_PEER = Pattern.compile(
            "\\[\\+\\]\\s+(?:selected MASQUE gateway|best gateway|cached gateway|cached endpoint|using forced peer)\\s+(\\d{1,3}(?:\\.\\d{1,3}){3}:\\d{1,5})\\b");

    private static AetherProcess sharedInstance;

    private final Context ctx;
    private final Object lock = new Object();
    private final Object bringUpLock = new Object();
    private volatile Process proc;
    private volatile String runningArgsKey;
    private volatile String activeMode = "";
    private int epoch;
    private final Set<String> owners = new HashSet<>();
    private final int socksPort;
    private final Object logLock = new Object();

    static synchronized AetherProcess shared(Context ctx) {
        if (sharedInstance == null) {
            sharedInstance = new AetherProcess(ctx.getApplicationContext());
            sharedInstance.reapOldStraysOnce();
        }
        return sharedInstance;
    }

    AetherProcess(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        this.socksPort = freeLoopbackPort(PORT);
    }

    int socksPort() { return socksPort; }
    String activeMode() { return activeMode; }
    boolean childAlive() { Process p = proc; return p != null && p.isAlive(); }

    private static int freeLoopbackPort(int fallback) {
        try (ServerSocket ss = new ServerSocket(0)) {
            ss.setReuseAddress(true);
            return ss.getLocalPort();
        } catch (IOException e) {
            return fallback;
        }
    }

    static boolean socksReady(int port, int timeoutMs) {
        if (port <= 0) return false;
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(HOST, port), timeoutMs);
            s.setSoTimeout(timeoutMs);
            s.getOutputStream().write(new byte[]{5, 1, 0});
            byte[] r = new byte[2];
            int n = 0;
            while (n < 2) {
                int k = s.getInputStream().read(r, n, 2 - n);
                if (k < 0) return false;
                n += k;
            }
            return r[0] == 5 && r[1] == 0;
        } catch (IOException e) {
            return false;
        }
    }

    boolean awaitSocks(long waitMs) {
        long end = System.currentTimeMillis() + waitMs;
        while (System.currentTimeMillis() < end) {
            if (Thread.currentThread().isInterrupted()) return false;
            if (socksReady(socksPort, 600)) return true;
            try { Thread.sleep(400); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    private String binary() throws IOException {
        File f = new File(ctx.getApplicationInfo().nativeLibraryDir, "libaether.so");
        if (f.exists()) return f.getAbsolutePath();
        throw new IOException("bundled Aether binary missing at " + f);
    }

    private File aetherLog() {
        return new File(ctx.getFilesDir(), "aether.log");
    }

    private String logTail() {
        File f = aetherLog();
        if (!f.isFile()) return "(aether.log missing)";
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            long len = raf.length();
            long start = Math.max(0, len - 8192);
            raf.seek(start);
            byte[] b = new byte[(int) (len - start)];
            raf.readFully(b);
            return new String(b, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "(cannot read aether.log: " + e + ")";
        }
    }

    /** Clean curated argv: bridge transport, SNI, search depth, optional pinned peer and knobs. */
    static List<String> buildArgsForMode(String mode, Prefs p, int socksPort) {
        return buildArgsForMode(mode, p, socksPort, null);
    }

    static List<String> buildArgsForMode(String mode, Prefs p, int socksPort, String pinnedPeer) {
        List<String> a = new ArrayList<>();
        if ("h3".equals(mode)) a.addAll(Arrays.asList("--masque", "--h3"));
        else a.addAll(Arrays.asList("--masque", "--h2"));
        String sc = p.scan();
        if (!"turbo".equals(sc) && !"verified".equals(sc) && !"thorough".equals(sc)) sc = "balanced";
        a.add("--" + sc);
        a.add("-4");
        a.add("--quick-reconnect");
        if (isValidIpv4Port(pinnedPeer)) {
            a.add("h3".equals(mode) ? "--peer" : "--h2-peer");
            a.add(pinnedPeer.trim());
        }
        String sni = p.sni();
        if (sni != null && !sni.trim().isEmpty()) {
            a.add("--masque-sni");
            a.add(sni.trim());
        }
        if ("h3".equals(mode) && p.noize() != null && !p.noize().isEmpty()) {
            a.add("--noize");
            a.add(p.noize());
        }
        if (p.exitLoc() != null && !p.exitLoc().isEmpty()) {
            a.add("--exit-loc");
            a.add(p.exitLoc());
        }
        if ("h2".equals(mode) && p.fragmentHello()) a.add("--fragment");
        a.add("--bind");
        a.add(HOST + ":" + socksPort);
        return a;
    }

    static List<String> candidateModes(Prefs p) {
        List<String> s = new ArrayList<>();
        String m = p.mode();
        if ("h2".equals(m)) s.add("h2"); // pinned H2
        else if ("auto".equals(m)) { s.add("h3"); s.add("h2"); }
        else s.add("h3"); // default and pinned H3
        return s;
    }

    /**
     * Ensures one shared Aether bridge is ready and registers {@code owner} as an active user.
     * Reuses healthy matching child, restarts on settings change, and aborts immediately if
     * cancelled becomes true. Returns active mode ("h2" or "h3").
     */
    String ensureBridge(String owner, Prefs p, BooleanSupplier cancelled, long perModeWaitMs) throws IOException {
        synchronized (bringUpLock) {
            synchronized (lock) {
                owners.add(owner);
                if (!"client".equals(owner) && !"warm".equals(owner)) owners.remove("warm");
            }
            String key = joinKey(baseProfileArgs(p));
            IOException last = null;
            for (String m : candidateModes(p)) {
                if (isCancelled(cancelled)) {
                    releaseOwnerFlag(owner);
                    throw new InterruptedIOException("bridge start cancelled");
                }
                String modeKey = key + "|mode=" + m;
                String savedPeer = p.lastMasquePeer(m);
                boolean tryPinned = isValidIpv4Port(savedPeer) && !isHealthyMatching(modeKey);
                if (tryPinned) {
                    List<String> pinnedArgs = new ArrayList<>();
                    pinnedArgs.add(binary());
                    pinnedArgs.addAll(buildArgsForMode(m, p, socksPort, savedPeer));
                    try {
                        Logx.i(TAG, "reconnecting to saved MASQUE " + m + " peer " + savedPeer);
                        ensureMode(pinnedArgs, modeKey, m, cancelled, Math.min(perModeWaitMs, PINNED_PEER_WAIT_MS), p);
                        activeMode = m;
                        try { p.set("active_mode", m); } catch (Throwable ignored) {}
                        return m;
                    } catch (InterruptedIOException ie) {
                        releaseOwnerFlag(owner);
                        throw ie;
                    } catch (IOException e) {
                        Logx.w(TAG, "saved MASQUE " + m + " peer " + savedPeer + " failed; clearing and scanning fresh: " + firstLine(e.getMessage()));
                        try { p.setLastMasquePeer(m, ""); } catch (Throwable ignored) {}
                        if (isCancelled(cancelled)) {
                            releaseOwnerFlag(owner);
                            throw e;
                        }
                    }
                }
                List<String> args = new ArrayList<>();
                args.add(binary());
                args.addAll(buildArgsForMode(m, p, socksPort));
                try {
                    ensureMode(args, modeKey, m, cancelled, perModeWaitMs, p);
                    activeMode = m;
                    try { p.set("active_mode", m); } catch (Throwable ignored) {}
                    return m;
                } catch (InterruptedIOException ie) {
                    releaseOwnerFlag(owner);
                    throw ie;
                } catch (IOException e) {
                    last = e;
                    Logx.w(TAG, "bridge carrier " + m + " failed: " + firstLine(e.getMessage()));
                    if (isDeterministicArgError(e.getMessage()) || isCancelled(cancelled)) {
                        releaseOwnerFlag(owner);
                        throw e;
                    }
                }
            }
            releaseOwnerFlag(owner);
            throw last != null ? last : new IOException("bridge failed to start");
        }
    }

    private void releaseOwnerFlag(String owner) {
        synchronized (lock) { owners.remove(owner); }
    }

    int ownerCount() {
        synchronized (lock) { return owners.size(); }
    }

    boolean hasOwner(String owner) {
        synchronized (lock) { return owners.contains(owner); }
    }

    /** Marks an already-running bridge as used by {@code owner} without restarting it. */
    boolean acquireIfAlive(String owner) {
        synchronized (lock) {
            if (!childAlive()) return false;
            owners.add(owner);
            return true;
        }
    }

    private List<String> baseProfileArgs(Prefs p) {
        // Exclude transport flag when comparing profile options; per-mode key adds transport explicitly.
        List<String> all = buildArgsForMode("h2", p, socksPort);
        List<String> out = new ArrayList<>();
        for (int i = 0; i < all.size(); i++) {
            String s = all.get(i);
            if ("--h2".equals(s) || "--h3".equals(s)) continue;
            out.add(s);
        }
        return out;
    }

    private static boolean isDeterministicArgError(String msg) {
        if (msg == null) return false;
        String l = msg.toLowerCase(java.util.Locale.US);
        return l.contains("unknown option") || l.contains("unknown argument")
                || l.contains("not combine") || l.contains("cannot be used");
    }

    private boolean isHealthyMatching(String modeKey) {
        boolean matches;
        synchronized (lock) {
            Process cur = proc;
            matches = cur != null && cur.isAlive() && modeKey.equals(runningArgsKey);
        }
        return matches && socksReady(socksPort, 800);
    }

    static boolean isValidIpv4Port(String peer) {
        if (peer == null) return false;
        String t = peer.trim();
        int colon = t.lastIndexOf(':');
        if (colon <= 0 || colon >= t.length() - 1) return false;
        String ip = t.substring(0, colon);
        if (ip.indexOf(':') >= 0 || !Socks5.looksLikeIp(ip)) return false;
        try {
            int port = Integer.parseInt(t.substring(colon + 1));
            return port >= 1 && port <= 65535;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    static String parseMasquePeer(String logText) {
        if (logText == null || logText.isEmpty()) return "";
        String found = "";
        Matcher mt = MASQUE_TRANSPORT_PEER.matcher(logText);
        while (mt.find()) {
            String cand = mt.group(1);
            if (isValidIpv4Port(cand)) found = cand;
        }
        if (!found.isEmpty()) return found;
        Matcher mg = MASQUE_GATEWAY_PEER.matcher(logText);
        while (mg.find()) {
            String cand = mg.group(1);
            if (isValidIpv4Port(cand)) found = cand;
        }
        return found;
    }

    private void appendAetherLogLine(File stateDir, File log, String line) {
        String safe = Logx.redact(line);
        synchronized (logLock) {
            try {
                if (log.length() > 512 * 1024) {
                    File old = new File(stateDir, "aether.prev.log");
                    if (old.exists()) old.delete();
                    log.renameTo(old);
                }
                try (Writer w = new OutputStreamWriter(new FileOutputStream(log, true), StandardCharsets.UTF_8)) {
                    w.write(safe);
                    w.write('\n');
                }
            } catch (IOException ignored) {}
        }
    }

    private void ensureMode(List<String> args, String modeKey, String mode, BooleanSupplier cancelled,
                            long waitMs, Prefs p) throws IOException {
        Process mine;
        Process curToReuse;
        synchronized (lock) {
            if (isCancelled(cancelled)) throw new InterruptedIOException("bridge start cancelled");
            curToReuse = proc;
            boolean sameRunning = curToReuse != null && curToReuse.isAlive() && modeKey.equals(runningArgsKey);
            if (!sameRunning) curToReuse = null;
        }
        // Probe SOCKS5 outside lock so concurrent stop()/release() never stalls.
        if (curToReuse != null && socksReady(socksPort, 800)) {
            Logx.i(TAG, "reusing healthy Aether on " + HOST + ":" + socksPort + " mode=" + mode);
            return;
        }
        synchronized (lock) {
            if (isCancelled(cancelled)) throw new InterruptedIOException("bridge start cancelled");
            Process cur = proc;
            proc = null;
            runningArgsKey = null;
            if (cur != null) stopProcess(cur);
        }

        File stateDir = new File(ctx.getFilesDir(), "aether");
        if (!stateDir.exists() && !stateDir.mkdirs()) throw new IOException("cannot create " + stateDir);
        File log = aetherLog();
        synchronized (logLock) {
            if (log.length() > 512 * 1024) {
                File old = new File(stateDir, "aether.prev.log");
                if (old.exists()) old.delete();
                log.renameTo(old);
            }
        }
        ProcessBuilder pb = new ProcessBuilder(args);
        pb.directory(stateDir);
        pb.redirectErrorStream(true);
        File nativeDir = new File(ctx.getApplicationInfo().nativeLibraryDir);
        File tmpDir = ctx.getCacheDir();
        if (!tmpDir.isDirectory()) tmpDir.mkdirs();
        pb.environment().put("HOME", ctx.getFilesDir().getAbsolutePath());
        pb.environment().put("TMPDIR", tmpDir.getAbsolutePath());
        pb.environment().put("AETHER_CONFIG_DIR", stateDir.getAbsolutePath());
        pb.environment().put("XDG_CONFIG_HOME", stateDir.getAbsolutePath());
        pb.environment().put("XDG_DATA_HOME", stateDir.getAbsolutePath());
        pb.environment().put("XDG_STATE_HOME", stateDir.getAbsolutePath());
        pb.environment().put("XDG_CACHE_HOME", tmpDir.getAbsolutePath());
        pb.environment().put("AETHER_QUICK_RECONNECT", "1");
        pb.environment().put("AETHER_NATIVE_LIB_DIR", nativeDir.getAbsolutePath());
        // Curated keys never hold secrets; plain args logging is safe.
        Logx.i(TAG, "starting: " + args);

        int myEpoch;
        synchronized (lock) {
            if (isCancelled(cancelled)) throw new InterruptedIOException("bridge start cancelled");
            myEpoch = epoch;
            try {
                mine = pb.start();
            } catch (IOException e) {
                throw new IOException("cannot execute Aether: " + e.getMessage());
            }
            proc = mine;
            runningArgsKey = modeKey;
        }

        // Pipe engine output through memory to capture peer endpoints and redact before touching disk.
        final AtomicReference<String> discoveredPeer = new AtomicReference<>("");
        final Process readerTarget = mine;
        Thread logReader = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(readerTarget.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    String peer = parseMasquePeer(line);
                    if (!peer.isEmpty()) discoveredPeer.set(peer);
                    appendAetherLogLine(stateDir, log, line);
                }
            } catch (IOException ignored) {}
        }, "aether-log-pipe");
        logReader.setDaemon(true);
        logReader.start();

        final Process target = mine;
        long deadline = System.currentTimeMillis() + waitMs;
        try {
            while (System.currentTimeMillis() < deadline) {
                if (isCancelled(cancelled)) throw new InterruptedIOException("bridge start cancelled");
                synchronized (lock) {
                    if (proc != target || epoch != myEpoch) throw new IOException("Aether process stopped during startup");
                }
                if (!target.isAlive()) {
                    int code = target.exitValue();
                    try { logReader.join(500); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                    cleanupTarget(target);
                    throw new IOException("Aether exited early (code " + code + ").\n" + logTail());
                }
                if (socksReady(socksPort, 800)) {
                    synchronized (lock) {
                        if (proc != target || epoch != myEpoch) throw new InterruptedIOException("bridge stopped");
                    }
                    String discovered = discoveredPeer.get();
                    if (!discovered.isEmpty() && p != null) {
                        try { p.setLastMasquePeer(mode, discovered); } catch (Throwable ignored) {}
                        Logx.i(TAG, "saved MASQUE " + mode + " peer " + discovered);
                    }
                    Logx.i(TAG, "Aether SOCKS5 ready on " + HOST + ":" + socksPort + " mode=" + mode);
                    return;
                }
                Thread.sleep(400);
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            cleanupTarget(target);
            throw new InterruptedIOException("bridge start interrupted");
        } catch (IOException e) {
            cleanupTarget(target);
            throw e;
        }
        cleanupTarget(target);
        throw new IOException("timed out waiting for Aether SOCKS5.\n" + logTail());
    }

    private static String joinKey(List<String> args) {
        StringBuilder sb = new StringBuilder();
        for (String s : args) sb.append(s.length()).append(':').append(s).append('\n');
        return sb.toString();
    }

    private static String firstLine(String s) {
        if (s == null) return "";
        int nl = s.indexOf('\n');
        return nl >= 0 ? s.substring(0, nl) : s;
    }

    private void cleanupTarget(Process target) {
        boolean mine;
        synchronized (lock) {
            mine = (proc == target);
            if (mine) { proc = null; runningArgsKey = null; }
        }
        if (mine) stopProcess(target);
    }

    private static boolean isCancelled(BooleanSupplier cancelled) {
        return Thread.currentThread().isInterrupted()
                || (cancelled != null && Boolean.TRUE.equals(cancelled.getAsBoolean()));
    }

    /** Runs once per app process when shared bridge is first created; never runs during normal restarts. */
    private void reapOldStraysOnce() {
        try {
            String binPath = binary();
            int myUid = android.os.Process.myUid();
            int myPid = android.os.Process.myPid();
            File[] dirs = new File("/proc").listFiles();
            if (dirs == null) return;
            for (File dir : dirs) {
                String name = dir.getName();
                if (!name.matches("\\d+")) continue;
                int pid;
                try { pid = Integer.parseInt(name); } catch (NumberFormatException e) { continue; }
                if (pid == myPid) continue;
                try {
                    byte[] raw = Files.readAllBytes(new File(dir, "cmdline").toPath());
                    int nul = 0;
                    while (nul < raw.length && raw[nul] != 0) nul++;
                    String argv0 = new String(raw, 0, nul, StandardCharsets.UTF_8);
                    if (!binPath.equals(argv0)) continue;
                    String status = new String(Files.readAllBytes(new File(dir, "status").toPath()), StandardCharsets.UTF_8);
                    int uid = -1;
                    for (String line : status.split("\n")) {
                        if (line.startsWith("Uid:")) {
                            uid = Integer.parseInt(line.trim().split("\\s+")[1]);
                            break;
                        }
                    }
                    if (uid == myUid) {
                        Logx.i(TAG, "killing leftover Aether from earlier process pid " + pid);
                        android.os.Process.killProcess(pid);
                    }
                } catch (Exception ignored) {}
            }
        } catch (Exception e) {
            Logx.w(TAG, "stray scan skipped: " + e.getMessage());
        }
    }

    private static void stopProcess(Process p) {
        if (p == null) return;
        try {
            if (p.isAlive()) {
                p.destroy();
                if (!p.waitFor(5, TimeUnit.SECONDS)) {
                    p.destroyForcibly();
                    p.waitFor(2, TimeUnit.SECONDS);
                }
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            p.destroyForcibly();
        }
    }

    /** Releases {@code owner}'s claim; stops the child only when no other owner remains. */
    void release(String owner) {
        boolean lastOwner;
        synchronized (lock) {
            owners.remove(owner);
            lastOwner = owners.isEmpty();
            if (lastOwner) epoch++;
        }
        if (!lastOwner) return;
        synchronized (bringUpLock) {
            Process p;
            synchronized (lock) {
                if (!owners.isEmpty()) return; // another owner started while waiting for bringUpLock
                p = proc;
                proc = null;
                runningArgsKey = null;
                activeMode = "";
            }
            stopProcess(p);
        }
    }

    /** Unconditionally stops the shared Aether child (e.g., on sign-out). */
    void stop() {
        synchronized (lock) {
            owners.clear();
            epoch++; // cancels in-flight ensure polling without blocking on bringUpLock
        }
        synchronized (bringUpLock) {
            Process p;
            synchronized (lock) {
                p = proc;
                proc = null;
                runningArgsKey = null;
                activeMode = "";
            }
            stopProcess(p);
        }
    }
}
