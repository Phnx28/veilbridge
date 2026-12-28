package io.github.phnx28.veilbridge;

import java.util.Base64;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Hotspot Shield account API client.
 *
 * https://<elite-domain>/api/1/o:<UUID>/<signup|signin|vpn-auth>
 * Body = AES-128-CBC/PKCS5(protobuf), key "fj8u0q43fbq0uvgb",
 * IV = md5(UUID)[5:21] ASCII, UUID = random upper-case hex (no dashes).
 */
final class EliteApi {
    private static final String TAG = "HssElite";
    // Wire-protocol mandate, not a security boundary. This AES-128-CBC layer uses a
    // hardcoded key and a deterministic IV because Hotspot Shield's own protocol
    // requires them. It is obfuscation only: anyone with this binary can recover the
    // key, and the envelope carries no integrity tag. TLS in Http.java, with hostname
    // verification, is the actual security layer for every request this class makes.
    static final String KEY = "fj8u0q43fbq0uvgb";
    static final String SIGNATURE = "Npxk7BPnMvLneLi5sa277KTKhi0=";
    static final String APP_PACKAGE = "hotspotshield.android.vpn";
    static final String APP_VERSION = "12.4.0";
    static final String SDK_VERSION = "6.1.1-RC2";
    static final String CARRIER_ID = "hss_unified";
    static final String DEFAULT_TIMEZONE = "UTC";
    static final String SDAPI = "https://d3sdizpx54za7n.cloudfront.net/v1/sdapi";
    private static final Pattern HOSTNAME = Pattern.compile(
            "^(?=.{1,253}$)([A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?[.])*[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?$");

    static final class ApiError extends Exception {
        final int code;
        ApiError(int code, String msg) { super("API error " + code + ": " + msg); this.code = code; }
    }

    final String domain;
    final String deviceHash;
    final String proxyHost;
    final int proxyPort;
    String eliteToken = "";
    String authMethod = "elite";

    EliteApi(String domain, String deviceHash, String proxyHost, int proxyPort) {
        this.domain = domain;
        this.deviceHash = deviceHash;
        this.proxyHost = proxyHost;
        this.proxyPort = proxyPort;
    }

    private static String randomHex(int bytes) {
        byte[] b = new byte[bytes];
        new SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format(Locale.US, "%02X", x));
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // device info / signature
    // ------------------------------------------------------------------
    static byte[] deviceInfo(String deviceHash, String eliteToken, String signature) {
        return Proto.concat(
                Proto.vint(1, 2),                       // platform = ANDROID
                Proto.str(2, deviceHash),               // hash
                Proto.str(3, APP_PACKAGE),              // package_name
                Proto.vint(4, 120400),                  // app_version
                Proto.str(5, "SM-G991B"),               // model
                Proto.str(6, "samsung"),                // make
                Proto.str(7, "Android 14"),             // os_name
                Proto.str(8, "en"),                     // language
                Proto.str(9, signature),                // app signature(s)
                Proto.str(10, eliteToken),              // elite token
                Proto.str(14, DEFAULT_TIMEZONE),                        // timezone
                Proto.str(15, "US"),                    // store_country
                Proto.str(16, "USD")                    // currency
        );
    }

    static String appSignatures(String deviceId) throws Exception {
        javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA512");
        mac.init(new SecretKeySpec(deviceId.getBytes(StandardCharsets.UTF_8), "HmacSHA512"));
        return Base64.getEncoder().encodeToString(mac.doFinal(SIGNATURE.getBytes(StandardCharsets.UTF_8)));
    }

    // ------------------------------------------------------------------
    // crypto envelope
    // ------------------------------------------------------------------
    private static byte[] ivFor(String uuidUpperNoDash) throws Exception {
        MessageDigest md5 = MessageDigest.getInstance("MD5");
        byte[] d = md5.digest(uuidUpperNoDash.getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder();
        for (byte b : d) hex.append(String.format(Locale.US, "%02x", b));
        return hex.substring(5, 21).getBytes(StandardCharsets.US_ASCII);
    }

    // Obfuscation only, not a security boundary (see KEY above). The hardcoded key and
    // deterministic IV are mandated by the wire protocol and cannot be changed
    // unilaterally. TLS is the layer that actually protects the credentials and tokens
    // this method encrypts.
    private static byte[] aes(boolean encrypt, byte[] data, String uuidUpperNoDash) throws Exception {
        Cipher c = Cipher.getInstance("AES/CBC/PKCS5Padding");
        c.init(encrypt ? Cipher.ENCRYPT_MODE : Cipher.DECRYPT_MODE,
                new SecretKeySpec(KEY.getBytes(StandardCharsets.UTF_8), "AES"),
                new IvParameterSpec(ivFor(uuidUpperNoDash)));
        return c.doFinal(data);
    }

    private byte[] command(String cmd, byte[] message) throws Exception {
        String id = randomHex(16);          // 32 hex chars, upper case
        byte[] ciphertext = aes(true, message, id);
        String url = domain + "/api/1/o:" + id + "/" + cmd;
        java.util.Map<String, String> headers = new java.util.HashMap<>();
        headers.put("Content-Type", "application/x-protobuf");
        Http.Response r = Http.request("POST", url, headers, ciphertext, proxyHost, proxyPort, 30000);
        if (r.status != 200) throw new java.io.IOException("HTTP " + r.status + " from " + cmd);
        return aes(false, r.body, id);
    }

    private static void checkStatus(byte[] plain) throws Exception {
        Map<Integer, List<Proto.Field>> m = Proto.parse(plain);
        byte[] st = Proto.getBytes(m, 1);
        if (st == null) return;
        Map<Integer, List<Proto.Field>> s = Proto.parse(st);
        long ok = Proto.getNum(s, 1, 0);
        long code = Proto.getNum(s, 2, 0);
        byte[] msg = Proto.getBytes(s, 3);
        if (ok == 0) {
            throw new ApiError((int) code, msg == null ? "" : new String(msg, StandardCharsets.UTF_8));
        }
    }

    private static String userEmail(byte[] plain) {
        try {
            Map<Integer, List<Proto.Field>> m = Proto.parse(plain);
            byte[] u = Proto.getBytes(m, 2);
            if (u == null) return "";
            Map<Integer, List<Proto.Field>> um = Proto.parse(u);
            byte[] e = Proto.getBytes(um, 3);
            return e == null ? "" : new String(e, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    // ------------------------------------------------------------------
    // commands
    // ------------------------------------------------------------------
    private String[] sign(String cmd, String email, String password) throws Exception {
        byte[] body = Proto.concat(
                Proto.msg(1, deviceInfo(deviceHash, "", SIGNATURE)),
                Proto.str(2, email),
                Proto.str(3, password));
        byte[] plain = command(cmd, body);
        checkStatus(plain);
        Map<Integer, List<Proto.Field>> m = Proto.parse(plain);
        byte[] tok = Proto.getBytes(m, 3);
        eliteToken = tok == null ? "" : new String(tok, StandardCharsets.UTF_8);
        return new String[]{eliteToken, userEmail(plain)};
    }

    String[] signin(String email, String password) throws Exception {
        return sign("signin", email, password);
    }

    String[] signup(String email, String password) throws Exception {
        return sign("signup", email, password);
    }

    /** tokenType: 1 = CONSUMER, 2 = PARTNER (the JWT used by the partner backend). */
    String vpnAuth(int tokenType) throws Exception {
        byte[] body = Proto.concat(
                Proto.msg(1, deviceInfo(deviceHash, eliteToken, SIGNATURE)),
                Proto.vint(2, tokenType));
        byte[] plain = command("vpn-auth", body);
        checkStatus(plain);
        Map<Integer, List<Proto.Field>> m = Proto.parse(plain);
        byte[] jwt = Proto.getBytes(m, 2);
        long method = Proto.getNum(m, 3, 1);
        authMethod = method == 1 ? "wireguard" : (method == 3 ? "elite_anonymous" : "elite");
        if (jwt == null || jwt.length == 0) throw new ApiError(0, "vpn-auth returned no JWT");
        return new String(jwt, StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------------
    // Hermes service discovery (elite + partner_api domains)
    // ------------------------------------------------------------------

    /** Rejects loopback, private, link-local, single-label, and numeric/hex IP literals. */
    static boolean isValidDomain(String d) {
        if (d == null || !HOSTNAME.matcher(d).matches()) return false;
        String lower = d.toLowerCase(Locale.US);
        if (lower.indexOf('.') < 0) return false;
        if (lower.equals("localhost") || lower.endsWith(".localhost")
                || lower.endsWith(".local") || lower.endsWith(".internal")
                || lower.endsWith(".lan") || lower.endsWith(".arpa")) return false;
        if (isNumericOrHexIp(lower)) return false;
        return true;
    }

    static boolean isNumericOrHexIp(String lower) {
        String[] labels = lower.split("\\.", -1);
        String last = labels[labels.length - 1];
        if (last.startsWith("0x") || last.matches("[0-9]+")) return true;
        return false;
    }

    static boolean isPublicIpv4(String address) {
        String[] parts = address.split("\\.", -1);
        if (parts.length != 4) return false;
        int[] o = new int[4];
        for (int i = 0; i < 4; i++) {
            if (parts[i].isEmpty() || parts[i].length() > 3) return false;
            if (parts[i].length() > 1 && parts[i].startsWith("0")) return false; // reject octal
            try { o[i] = Integer.parseInt(parts[i]); } catch (NumberFormatException e) { return false; }
            if (o[i] < 0 || o[i] > 255) return false;
        }
        if (o[0] == 0 || o[0] == 10 || o[0] == 127 || o[0] >= 224) return false;
        if (o[0] == 100 && o[1] >= 64 && o[1] <= 127) return false;
        if (o[0] == 169 && o[1] == 254) return false;
        if (o[0] == 172 && o[1] >= 16 && o[1] <= 31) return false;
        if (o[0] == 192 && o[1] == 168) return false;
        return true;
    }

    /** sdapi domains become credential destinations, so accept strict public hostnames only. */
    private static void requireValidDomain(String d) throws java.io.IOException {
        if (!isValidDomain(d)) {
            throw new java.io.IOException("sdapi returned an invalid domain: '" + d + "'");
        }
    }

    static String[] fetchDomains(String deviceHash, String proxyHost, int proxyPort) throws Exception {
        String q = "platform=android&brand=hss&version=" + APP_VERSION
                + "&hash=" + deviceHash + "&vl=US&package=" + APP_PACKAGE;
        JSONObject body = new JSONObject();
        body.put("elite", new JSONObject());
        body.put("partner_api", new JSONObject());
        Map<String, String> headers = new java.util.HashMap<>();
        headers.put("Content-Type", "application/json");
        Http.Response r = null;
        Exception last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                r = Http.request("POST", SDAPI + "?" + q, headers,
                        body.toString().getBytes(StandardCharsets.UTF_8), proxyHost, proxyPort, 30000);
                if (r.status == 200) { last = null; break; }
                last = new java.io.IOException("sdapi HTTP " + r.status);
            } catch (Exception e) {
                last = e;
                Logx.w(TAG, "sdapi attempt " + (attempt + 1) + " failed: " + e);
            }
            try { Thread.sleep(2000); } catch (InterruptedException ie) { break; }
        }
        if (last != null || r == null) throw new java.io.IOException("sdapi failed: " + last);
        JSONObject doc = new JSONObject(new String(r.body, StandardCharsets.UTF_8));
        JSONObject sections = doc.optJSONObject("sections");
        List<String> elite = new ArrayList<>();
        List<String> partner = new ArrayList<>();
        if (sections != null) {
            JSONObject e = sections.optJSONObject("elite");
            if (e != null) {
                JSONObject v = e.optJSONObject("value");
                if (v != null && v.optJSONArray("domains") != null) {
                    for (int i = 0; i < v.getJSONArray("domains").length(); i++) {
                        String d = v.getJSONArray("domains").getString(i).replaceAll("/+$", "")
                                .replaceFirst("^https?://", "");
                        requireValidDomain(d);
                        elite.add("https://" + d);
                    }
                }
            }
            JSONObject p = sections.optJSONObject("partner_api");
            if (p != null) {
                JSONObject v = p.optJSONObject("value");
                if (v != null && v.optJSONArray("domains") != null) {
                    for (int i = 0; i < v.getJSONArray("domains").length(); i++) {
                        String d = v.getJSONArray("domains").getString(i).replaceAll("/+$", "")
                                .replaceFirst("^https?://", "");
                        requireValidDomain(d);
                        partner.add("https://" + d);
                    }
                }
            }
        }
        if (elite.isEmpty() || partner.isEmpty()) throw new java.io.IOException("no elite/partner domains");
        String[] out = new String[1 + elite.size() + partner.size()];
        out[0] = String.valueOf(elite.size());
        for (int i = 0; i < elite.size(); i++) out[1 + i] = elite.get(i);
        for (int i = 0; i < partner.size(); i++) out[1 + elite.size() + i] = partner.get(i);
        Logx.i(TAG, "domains: elite=" + elite.size() + " partner=" + partner.size());
        return out;
    }
}
