package io.github.phnx28.veilbridge;

import android.content.Context;
import android.util.Log;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.RandomAccessFile;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Logcat + persistent file log (filesDir/app.log). Redacts IPs, emails and tokens before output. */
public final class Logx {
    private static File logFile;
    private static final long MAX_SIZE = 384 * 1024;
    private static final SimpleDateFormat FMT = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US);
    private static final Pattern IPV4 = Pattern.compile("\\b\\d{1,3}(?:\\.\\d{1,3}){3}\\b");
    private static final Pattern EMAIL = Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");
    private static final Pattern JWT = Pattern.compile("eyJ[A-Za-z0-9_-]{15,}(?:\\.[A-Za-z0-9_-]+)*");
    private static final Pattern IPV6 = Pattern.compile(
            "(?<![0-9A-Za-z_:.])(?=[0-9A-Fa-f:.]*::|(?:[0-9A-Fa-f:.]*:){7})[0-9A-Fa-f:.]+(?![0-9A-Za-z_:.])");
    private static final Pattern WG_KEY = Pattern.compile(
            "(?<![A-Za-z0-9+/])[A-Za-z0-9+/]{43}=(?![A-Za-z0-9+/=])");
    private static final Pattern KV_SECRET = Pattern.compile(
            "(?i)\\b(access_token|refresh_token|client_secret|password|passwd|hash|bearer|authorization|token|secret)\\s*([:=])\\s*([^\\s&\"',;]+)");
    private static final Pattern LONG_TOKEN = Pattern.compile(
            "(?<![A-Za-z0-9+/_-])[A-Za-z0-9+/_-]{32,}={0,2}(?![A-Za-z0-9+/_-])");
    private static final Pattern LOG_LINE = Pattern.compile(
            "^(\\d{2}-\\d{2}) (\\d{2}:\\d{2}):\\d{2} [IWEF]/([A-Za-z0-9_]+): (.*)$");
    private static final Pattern AETHER_LINE = Pattern.compile(
            "^\\[([^]]+) (?:INFO|WARN|ERROR|DEBUG) ([^]]+)\\] (.*)$");
    private static final ExecutorService WRITER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "logx-writer");
        t.setDaemon(true);
        return t;
    });
    private static Writer openWriter;
    private static File openWriterFile;
    private static volatile int logEpoch;

    private Logx() {}

    public static void init(Context c) {
        logFile = new File(c.getApplicationContext().getFilesDir(), "app.log");
    }

    private static boolean isLikelyIpv6(String s) {
        if (s == null || s.indexOf(':') < 0) return false;
        if ("::1".equals(s)) return false;
        boolean hasDigit = false;
        int colons = 0;
        String[] parts = s.split(":", -1);
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i];
            if (p.length() > 4) return false;
            for (int j = 0; j < p.length(); j++) {
                char c = p.charAt(j);
                if (c >= '0' && c <= '9') hasDigit = true;
                else if (!((c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F') || c == '.')) return false;
            }
        }
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) == ':') colons++;
        return hasDigit || colons >= 7 || "::".equals(s);
    }

    static String redact(String msg) {
        if (msg == null) return "";
        String s = EMAIL.matcher(msg).replaceAll("<email>");
        s = JWT.matcher(s).replaceAll("<token>");
        s = WG_KEY.matcher(s).replaceAll("<wg-key>");
        s = KV_SECRET.matcher(s).replaceAll("$1$2<token>");
        s = LONG_TOKEN.matcher(s).replaceAll("<token>");
        Matcher m = IPV4.matcher(s);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String ip = m.group();
            m.appendReplacement(sb, "127.0.0.1".equals(ip) ? ip : "<ip>");
        }
        m.appendTail(sb);

        m = IPV6.matcher(sb.toString());
        StringBuffer out = new StringBuffer();
        while (m.find()) {
            String ip = m.group();
            m.appendReplacement(out, isLikelyIpv6(ip) ? "<ip>" : Matcher.quoteReplacement(ip));
        }
        m.appendTail(out);
        return out.toString();
    }

    private static void closeWriterLocked() {
        if (openWriter != null) {
            try { openWriter.close(); } catch (Exception ignored) {}
            openWriter = null;
            openWriterFile = null;
        }
    }

    private static synchronized void append(int epoch, String level, String tag, String msg) {
        if (epoch != logEpoch) return;
        File f = logFile;
        if (f == null) return;
        try {
            if (f.length() > MAX_SIZE) {
                closeWriterLocked();
                File old = new File(f.getParentFile(), "app.old.log");
                if (old.exists()) old.delete();
                f.renameTo(old);
            }
            if (openWriter == null || !f.equals(openWriterFile)) {
                closeWriterLocked();
                openWriter = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(f, true), StandardCharsets.UTF_8));
                openWriterFile = f;
            }
            String line = FMT.format(new Date()) + ' ' + level + '/' + tag + ": " + msg;
            openWriter.write(line.replace("\r", "").replace("\n", "") + "\n");
            openWriter.flush();
        } catch (Exception ignored) {
            closeWriterLocked();
        }
    }

    public static void i(String tag, String msg) {
        final String safe = redact(msg);
        final int ep = logEpoch;
        Log.i(tag, safe);
        WRITER.execute(() -> append(ep, "I", tag, safe));
    }

    public static void w(String tag, String msg) {
        final String safe = redact(msg);
        final int ep = logEpoch;
        Log.w(tag, safe);
        WRITER.execute(() -> append(ep, "W", tag, safe));
    }

    public static void e(String tag, String msg, Throwable t) {
        String safe = redact(msg);
        String stack = t == null ? "" : redact(Log.getStackTraceString(t));
        String full = stack.isEmpty() ? safe : safe + ": " + stack;
        Log.e(tag, full);
        // Write errors synchronously so uncaught crash details survive process death.
        append(logEpoch, "E", tag, full);
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) {
                for (File k : kids) deleteRecursive(k);
            }
        }
        f.delete();
    }

    public static void deleteLogFiles(Context c) {
        try {
            Context app = c.getApplicationContext();
            File dir = app.getFilesDir();
            synchronized (Logx.class) {
                logEpoch++;
                closeWriterLocked();
                for (String name : new String[]{"app.log", "app.old.log", "aether.log"}) {
                    File f = new File(dir, name);
                    if (f.exists()) f.delete();
                }
                deleteRecursive(new File(dir, "aether"));
                File cache = app.getCacheDir();
                if (cache != null && cache.isDirectory()) {
                    File[] kids = cache.listFiles();
                    if (kids != null) {
                        for (File k : kids) deleteRecursive(k);
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    public static String tail(Context c, int lines) {
        File dir = c.getApplicationContext().getFilesDir();
        StringBuilder sb = new StringBuilder();
        sb.append("== app.log ==\n").append(tailFile(new File(dir, "app.log"), lines));
        sb.append("\n== aether.log ==\n").append(tailFile(new File(dir, "aether.log"), lines));
        return redact(sb.toString());
    }

    /**
     * Returns a user-friendly version of the logs for display in the app.
     * Strips logcat metadata, translates technical messages to plain language,
     * and deduplicates repetitive entries. Raw file format is unchanged.
     */
    public static String tailFriendly(Context c, int lines) {
        String raw = tail(c, lines);
        return formatFriendly(raw);
    }

    static String formatFriendly(String raw) {
        if (raw == null || raw.isEmpty()) return "(no logs yet)";
        final java.util.Map<String, String> tagNames = new java.util.HashMap<>();
        tagNames.put("HssTunnel", "");
        tagNames.put("HssRelay", "");
        tagNames.put("HssPartner", "Server");
        tagNames.put("HssAether", "Bridge");
        tagNames.put("HssElite", "Sign-in");
        tagNames.put("HssPrefs", "");
        tagNames.put("HssApp", "");
        tagNames.put("HssCrash", "Crash");
        tagNames.put("HssKeep", "");
        final java.util.Set<String> skipPatterns = new java.util.HashSet<>();
        skipPatterns.add("UDP associate");
        skipPatterns.add("relay loop: Read timed out");
        skipPatterns.add("relay loop: null");
        skipPatterns.add("TCP-to-SOCKS5 relay on");
        skipPatterns.add("TCP-to-SOCKS5 relay stopped");
        skipPatterns.add("hdr event=");
        String[] allLines = raw.split("\\n");
        StringBuilder out = new StringBuilder();
        String lastMsg = null;
        int dupCount = 0;
        for (String line : allLines) {
            if (line.isEmpty()) continue;
            if (line.startsWith("== ")) {
                if (lastMsg != null) {
                    out.append(lastMsg);
                    if (dupCount > 1) out.append("  (x").append(dupCount).append(")");
                    out.append("\n");
                    dupCount = 0; lastMsg = null;
                }
                continue;
            }
            Matcher m = LOG_LINE.matcher(line);
            String time, tag, msg;
            if (m.matches()) {
                time = m.group(2);
                tag = m.group(3);
                msg = m.group(4);
            } else {
                Matcher am = AETHER_LINE.matcher(line);
                if (!am.matches()) continue;
                String ts = am.group(1);
                time = ts.length() >= 16 ? ts.substring(11, 16) : ts;
                tag = "Bridge";
                msg = translateAether(am.group(3));
                if (msg == null) continue;
            }
            boolean skip = false;
            for (String pat : skipPatterns) {
                if (msg.contains(pat)) { skip = true; break; }
            }
            if (skip) continue;
            if (!"Bridge".equals(tag)) {
                msg = translateMessage(msg, tag);
                if (msg == null || msg.isEmpty()) continue;
            }
            String displayTag = tagNames.containsKey(tag) ? tagNames.get(tag) : tag;
            String displayLine = (displayTag != null && !displayTag.isEmpty())
                    ? time + "  " + displayTag + ": " + msg
                    : time + "  " + msg;
            if (displayLine.equals(lastMsg)) { dupCount++; continue; }
            if (lastMsg != null) {
                out.append(lastMsg);
                if (dupCount > 1) out.append("  (x").append(dupCount).append(")");
                out.append("\n");
            }
            lastMsg = displayLine;
            dupCount = 1;
        }
        if (lastMsg != null) {
            out.append(lastMsg);
            if (dupCount > 1) out.append("  (x").append(dupCount).append(")");
            out.append("\n");
        }
        String result = out.toString().trim();
        return result.isEmpty() ? "(no recent activity)" : result;
    }

    private static String translateAether(String msg) {
        if (msg.contains("masque tunnel validated")) return "Secure tunnel established";
        if (msg.contains("socks5 server listening")) return null;
        if (msg.contains("http proxy listening")) return null;
        if (msg.contains("quic handshake established")) return "Connecting to bridge server";
        if (msg.contains("connect-ip status: 200")) return null;
        if (msg.contains("MASQUE tunnel closed")) return "Bridge tunnel closed, reconnecting";
        if (msg.contains("data-plane validation timed out")) return "Bridge server not responding, retrying";
        if (msg.contains("tunnel startup timed out")) return "Bridge connection timed out, retrying";
        if (msg.contains("retrying last known-good")) return null;
        if (msg.contains("rescanning")) return null;
        if (msg.contains("using forced peer")) return null;
        if (msg.contains("using cloudflare edge")) return null;
        if (msg.contains("obfuscation profile")) return null;
        if (msg.contains("MASQUE transport:")) return null;
        if (msg.contains("performance profile")) return null;
        if (msg.contains("identity ready")) return null;
        if (msg.contains("loaded existing")) return null;
        if (msg.contains("ECH off")) return null;
        if (msg.contains("tls verification")) return null;
        if (msg.contains("Aether v")) return "Bridge engine started";
        if (msg.contains("masque exit:")) return "Connected through bridge";
        if (msg.contains("validating masque")) return "Verifying bridge connection";
        if (msg.contains("connect-ip request sent")) return null;
        if (msg.contains("connection closed")) return null;
        if (msg.contains("the next try goes")) return null;
        if (msg.length() > 100) return msg.substring(0, 97) + "...";
        return msg;
    }

    private static String translateMessage(String msg, String tag) {
        if (msg.startsWith("HS location=")) {
            String loc = msg.substring("HS location=".length());
            return loc.equals("(auto)") ? "Choosing best server" : "Server: " + loc;
        }
        if (msg.equals("reusing saved HSS token")) return "Signing in";
        if (msg.startsWith("session ok")) return "Connected";
        if (msg.startsWith("starting Aether")) return "Starting secure bridge";
        if (msg.contains("Aether ready")) return "Secure bridge ready";
        if (msg.contains("shared Aether bridge ready")) return "Secure bridge ready";
        if (msg.contains("shared Aether ready")) return "Secure bridge ready";
        if (msg.startsWith("establish attempt")) return null;
        if (msg.startsWith("saved HSS token rejected")) return "Sign-in expired, please sign in again";
        if (msg.startsWith("no wireguard server accepted")) return "No server available, try another location";
        if (msg.contains("SOCKS5 CONNECT failed")) return "Bridge connection failed";
        if (msg.contains("HTTP 401")) return "Sign-in required";
        if (msg.contains("HTTP 403")) return "Sign-in required";
        if (msg.contains("HTTP 5")) return "Server error, retrying";
        if (msg.contains("secret decrypt failed")) return null;
        if (msg.contains("failed to store")) return null;
        if (msg.contains("failed to encrypt")) return null;
        if (msg.contains("wireguard/connect HTTP 400")) {
            if (msg.contains("Session already exists")) return "Server busy, retrying";
            return "Server rejected connection";
        }
        if (msg.startsWith("server ") && msg.contains(" failed: ")) return null;
        msg = msg.replace("<ip>", "[hidden IP]")
                 .replace("<email>", "[hidden email]")
                 .replace("<token>", "[hidden]")
                 .replace("<wg-key>", "[hidden key]");
        if (msg.length() > 120) msg = msg.substring(0, 117) + "...";
        return msg;
    }

    private static String tailFile(File f, int lines) {
        if (f == null || !f.isFile()) return "(none)\n";
        List<String> out = new ArrayList<>();
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            long len = raf.length();
            long start = Math.max(0, len - 96 * 1024);
            raf.seek(start);
            byte[] b = new byte[(int) (len - start)];
            raf.readFully(b);
            String text = new String(b, StandardCharsets.UTF_8);
            String[] parts = text.split("\n");
            int from = Math.max(0, parts.length - lines);
            for (int i = from; i < parts.length; i++) out.add(parts[i]);
        } catch (Exception e) {
            return "(read error: " + e.getMessage() + ")\n";
        }
        StringBuilder sb = new StringBuilder();
        for (String s : out) sb.append(s).append('\n');
        if (sb.length() == 0) sb.append("(empty)\n");
        return sb.toString();
    }
}
