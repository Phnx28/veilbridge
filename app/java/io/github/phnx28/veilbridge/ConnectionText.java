package io.github.phnx28.veilbridge;

/** Turns engine exceptions and phase details into short, truthful UI copy. */
final class ConnectionText {
    private ConnectionText() {}

    static String firstLine(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        int nl = s.indexOf('\n');
        if (nl >= 0) s = s.substring(0, nl).trim();
        if (s.length() > 180) s = s.substring(0, 177).trim() + "…";
        return s;
    }

    static String friendlyError(String raw) {
        String s = raw == null ? "" : raw;
        String l = s.toLowerCase(java.util.Locale.US);
        String engineErr = engineErrorLine(s);
        if (engineErr != null && (l.contains("exited early") || l.contains("unknown option")
                || l.contains("cannot be used") || l.contains("not combine"))) {
            return engineErr;
        }
        if (l.contains("unknown option") || l.contains("unexpected argument")
                || l.contains("usage:") || l.contains("requires a value")) {
            return "The Aether engine rejected its options. Check Settings (Bridge transport, SNI disguise, or Gateway search), then try again.";
        }
        if (l.contains("timed out waiting for aether") || l.contains("socks5")) {
            return "Aether took too long to find a route. Try again or switch carrier in Aether settings.";
        }
        if (l.contains("login failed") || l.contains("http 401") || l.contains("http 403")
                || l.contains("signin") && l.contains("failed")) {
            return "Hotspot Shield could not sign in with the saved account. Check your account and try again.";
        }
        if ((l.contains("password") || l.contains("credential")) && l.contains("invalid")) {
            return "Hotspot Shield rejected the saved credentials. Update them in Account.";
        }
        if (l.contains("wireguard backend") || l.contains("did not come up")) {
            return "The tunnel was opened but WireGuard did not become ready. Try again.";
        }
        if (l.contains("vpn permission")) return "Android denied VPN permission. Allow it when you tap Connect.";
        if (l.contains("incomplete wireguard") || l.contains("no wireguard server")) {
            return "Hotspot Shield did not return a usable tunnel. Try another server or try again.";
        }
        String line = firstLine(s);
        if (line.isEmpty()) return "The connection could not be established. Try again.";
        return line;
    }

    /** Extracts Rust "Error: ..." line from captured engine log tail so users see the real cause. */
    private static String engineErrorLine(String raw) {
        if (raw == null) return null;
        for (String ln : raw.split("\n")) {
            String t = ln.trim();
            if (t.startsWith("Error: ") && t.length() > 7) return firstLine(t);
        }
        return null;
    }

    static String messageOf(String msg) {
        if (msg == null || msg.equals("null")) return "Timed out waiting for the tunnel";
        return msg;
    }

    static boolean isOptionError(String raw) {
        String l = raw == null ? "" : raw.toLowerCase(java.util.Locale.US);
        return l.contains("unknown option") || l.contains("unexpected argument")
                || l.contains("requires a value") || l.contains("usage:");
    }

    /** One line for the small info area; never expands the layout with a stack trace. */
    static String compactDetail(String raw) {
        String line = firstLine(raw);
        if (line.length() > 100) line = line.substring(0, 97).trim() + "…";
        return line;
    }
}
