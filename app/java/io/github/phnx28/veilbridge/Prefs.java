package io.github.phnx28.veilbridge;

import android.content.Context;
import android.content.SharedPreferences;

import com.wireguard.crypto.KeyPair;

import java.security.SecureRandom;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** Persistent settings + account state. Secrets encrypted with Android Keystore. */
public final class Prefs {
    private static final String NAME = "aether_hss";
    private static final String ENC_PREFIX = "ks1:";

    interface Cipher {
        String encrypt(String plain) throws Exception;
        String decrypt(String encoded) throws Exception;
    }

    private static volatile Cipher testCipher;
    private static volatile Cipher cachedCipher;
    private static volatile String cachedToken;
    private static volatile boolean tokenLoaded;
    private final SharedPreferences sp;
    private final Context appCtx;

    public Prefs(Context c) {
        appCtx = c.getApplicationContext();
        sp = appCtx.getSharedPreferences(NAME, Context.MODE_PRIVATE);
    }

    static void setCipherForTests(Cipher c) {
        testCipher = c;
        cachedToken = null;
        tokenLoaded = false;
    }

    private Cipher cipher() {
        if (testCipher != null) return testCipher;
        if (cachedCipher == null) cachedCipher = new KeystoreCipher();
        return cachedCipher;
    }

    public String get(String k, String def) { return sp.getString(k, def); }
    public void set(String k, String v) { sp.edit().putString(k, v).apply(); }
    public void remove(String k) { sp.edit().remove(k).apply(); }

    private String encryptValue(String plain) throws Exception {
        return plain == null || plain.isEmpty() ? "" : ENC_PREFIX + cipher().encrypt(plain);
    }

    private String getSecret(String k) {
        String raw = sp.getString(k, "");
        if (raw == null || raw.isEmpty()) return "";
        if (raw.startsWith(ENC_PREFIX)) {
            try { return cipher().decrypt(raw.substring(ENC_PREFIX.length())); }
            catch (Exception e) { Logx.w("HssPrefs", "secret decrypt failed for " + k); return ""; }
        }
        // Legacy plaintext value: transparently migrate to Keystore encryption on read.
        try { sp.edit().putString(k, encryptValue(raw)).apply(); } catch (Exception ignored) {}
        return raw;
    }

    public String email() { return get("email", ""); }
    public String password() { return ""; }
    public boolean hasAccount() { return !email().isEmpty() && !accessToken().isEmpty(); }

    public void saveAccount(String email, String password) {
        // The password is used only during sign-in; saveAuth persists the access token.
        sp.edit().putString("email", email).remove("password").apply();
    }

    public void clearAccount() {
        sp.edit().remove("email").remove("password").remove("access_token")
                .remove("partner_base").remove("subscriber").remove("locations_json")
                .remove("locations_at").remove("location").remove("location_label")
                .remove("preferred_server").remove("wg_private").remove("wg_public")
                .remove("device_hash").remove("device_id").remove("last_server")
                .remove("last_internal_ip").remove("active_mode").apply();
        cachedToken = null;
        tokenLoaded = true;
        Logx.deleteLogFiles(appCtx);
    }

    /** Migrates legacy plaintext secrets on startup and removes saved passwords. */
    public void migrateSecrets() {
        remove("password");
        accessToken();
        wgPrivate();
    }

    public String deviceHash() {
        String h = get("device_hash", "");
        if (h.isEmpty()) {
            byte[] b = new byte[16];
            new SecureRandom().nextBytes(b);
            StringBuilder sb = new StringBuilder();
            for (byte x : b) sb.append(String.format(Locale.US, "%02x", x));
            h = sb.toString();
            set("device_hash", h);
        }
        return h;
    }

    /**
     * WireGuard key pair. Stored as plaintext (same as the public key) so that
     * Android Keystore invalidation never silently regenerates the key and
     * breaks the server-side session ("Session already exists with different
     * public key"). The SharedPreferences file is app-sandboxed; Keystore
     * encryption here added a failure mode without meaningful benefit.
     * Legacy Keystore-encrypted values are migrated to plaintext on first read.
     */
    public String wgPrivate() {
        String k = get("wg_private", "");
        if (k.startsWith(ENC_PREFIX)) {
            try {
                k = cipher().decrypt(k.substring(ENC_PREFIX.length()));
                sp.edit().putString("wg_private", k).apply();
            } catch (Exception e) {
                Logx.w("HssPrefs", "wg key decrypt failed during plaintext migration");
                k = "";
            }
        }
        if (k.isEmpty()) {
            KeyPair kp = new KeyPair();
            k = kp.getPrivateKey().toBase64();
            String pubB64 = kp.getPublicKey().toBase64();
            sp.edit().putString("wg_private", k).putString("wg_public", pubB64).apply();
        }
        return k;
    }

    public String wgPublic() {
        wgPrivate();
        return get("wg_public", "");
    }

    // ----- Curated Aether bridge settings -----
    public String mode() { return get("mode", "h3"); }
    public String scan() { return get("scan", "balanced"); }
    public String noize() { return get("noize", ""); }
    public String exitLoc() { return get("exit_loc", ""); }
    public String sni() { return get("sni_name", "www.chatgpt.com"); }
    public boolean fragmentHello() { return sp.getBoolean("fragment_hello", false); }
    public String activeMode() { return get("active_mode", ""); }
    public String lastMasquePeer(String mode) {
        return get("h3".equals(mode) ? "last_masque_peer_h3" : "last_masque_peer_h2", "");
    }
    public void setLastMasquePeer(String mode, String peer) {
        set("h3".equals(mode) ? "last_masque_peer_h3" : "last_masque_peer_h2", peer == null ? "" : peer.trim());
    }

    public void saveBridge(String mode, String scan, String noize, String exitLoc, String sni, boolean fragment) {
        sp.edit().putString("mode", mode).putString("scan", scan).putString("noize", noize)
                .putString("exit_loc", exitLoc).putString("sni_name", sni)
                .putBoolean("fragment_hello", fragment).apply();
    }

    public void migrateCurated(Context app) {
        if (sp.getBoolean("curated_v2", false)) return;
        SharedPreferences.Editor e = sp.edit().putBoolean("curated_v2", true);
        String sc = scan();
        if ("thorough".equals(sc)) e.putString("scan", "balanced");
        String md = mode();
        if (!"h2".equals(md) && !"h3".equals(md) && !"auto".equals(md)) e.putString("mode", "h2");
        String sn = sni();
        if (sn == null || sn.isEmpty()) e.putString("sni_name", "www.chatgpt.com");
        e.remove("preferred_server");
        e.remove("extra");
        e.apply();
        try { app.getApplicationContext().deleteSharedPreferences("aether_advanced"); } catch (Throwable ignored) {}
    }

    public String subscriber() { return get("subscriber", ""); }
    public void setSubscriber(String s) { set("subscriber", s); }

    public String accessToken() {
        if (tokenLoaded) return cachedToken == null ? "" : cachedToken;
        String val = getSecret("access_token");
        cachedToken = val;
        tokenLoaded = true;
        return val;
    }

    public String partnerBase() { return get("partner_base", ""); }

    public boolean saveAuth(String token, String base) {
        String clean = token == null ? "" : token;
        try {
            sp.edit().putString("access_token", encryptValue(clean))
                    .putString("partner_base", base == null ? "" : base).apply();
            cachedToken = clean;
            tokenLoaded = true;
            return true;
        } catch (Exception e) {
            Logx.w("HssPrefs", "failed to encrypt token");
            return false;
        }
    }

    public String locationsJson() { return get("locations_json", ""); }
    public long locationsAt() { return sp.getLong("locations_at", 0L); }
    public void saveLocations(String json) {
        sp.edit().putString("locations_json", json == null ? "" : json)
                .putLong("locations_at", System.currentTimeMillis()).apply();
    }

    public String location() { return get("location", ""); }
    public String locationLabel() { return get("location_label", ""); }
    public void setLocation(String name, String label) {
        sp.edit().putString("location", name == null ? "" : name)
                .putString("location_label", label == null ? "" : label).apply();
    }
    public String preferredServer() { return get("preferred_server", ""); }

    // ----- Routing: Iran geo bypass & custom bypass apps -----
    public boolean bypassIran() { return sp.getBoolean("bypass_iran", false); }
    public void setBypassIran(boolean on) { sp.edit().putBoolean("bypass_iran", on).apply(); }
    public int geoRulesCount() { return (int) sp.getLong("geo_rules_count", 0L); }
    public long geoRulesAt() { return sp.getLong("geo_rules_at", 0L); }
    public void setGeoRulesMeta(int count, long atMs) {
        sp.edit().putLong("geo_rules_count", count).putLong("geo_rules_at", atMs).apply();
    }

    public Set<String> bypassApps() {
        Set<String> raw = sp.getStringSet("bypass_apps", null);
        return raw == null ? new HashSet<>() : new HashSet<>(raw);
    }

    public void setBypassApps(Set<String> pkgs) {
        sp.edit().putStringSet("bypass_apps", pkgs == null ? new HashSet<>() : new HashSet<>(pkgs)).apply();
    }
}
