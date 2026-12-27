package io.github.phnx28.veilbridge;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.UnsupportedEncodingException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** Hotspot Shield partner backend API. */
final class PartnerApi {
    static final String TAG = "HssPartner";

    static final class PartnerError extends Exception {
        PartnerError(String msg) { super(msg); }
    }

    static final class HttpStatusError extends IOException {
        final int status;
        HttpStatusError(int status, String msg) { super(msg); this.status = status; }
    }

    final String baseUrl;
    final String proxyHost;
    final int proxyPort;
    final String deviceHash;

    PartnerApi(String baseUrl, String deviceHash, String proxyHost, int proxyPort) {
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.deviceHash = deviceHash;
        this.proxyHost = proxyHost;
        this.proxyPort = proxyPort;
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            throw new RuntimeException(e);
        }
    }

    private static Map<String, String> baseHeaders() {
        Map<String, String> h = new HashMap<>();
        h.put("attempt_id", UUID.randomUUID().toString());
        h.put("reason", "login");
        h.put("user_login_type", "logged_in");
        h.put("st", String.valueOf(System.currentTimeMillis()));
        h.put("device_name", "SM-G991B");
        h.put("language", "English");
        return h;
    }

    private static JSONObject json(Http.Response r, String what) throws Exception {
        if (r.status < 200 || r.status >= 300) {
            String detail = "";
            try {
                JSONObject err = new JSONObject(new String(r.body, StandardCharsets.UTF_8));
                String res = err.optString("result", "");
                String msg = err.optString("error", "");
                if (!res.isEmpty() || !msg.isEmpty()) detail = ": " + res + (msg.isEmpty() ? "" : " " + msg);
            } catch (Exception ignored) {}
            throw new HttpStatusError(r.status, what + " HTTP " + r.status + detail);
        }
        JSONObject o = new JSONObject(new String(r.body, StandardCharsets.UTF_8));
        String result = o.optString("result", "");
        if (!result.isEmpty() && !"OK".equals(result)) {
            throw new PartnerError(what + " " + result + ": " + o.optString("error"));
        }
        return o;
    }

    /** /user/login with auth_method=elite and the VPNAuth PARTNER JWT. */
    JSONObject login(String jwt, String authMethod, String deviceId) throws Exception {
        StringBuilder f = new StringBuilder();
        f.append("auth_method=").append(enc(authMethod));
        f.append("&access_token=").append(enc(jwt));
        f.append("&device_id=").append(enc(deviceId));
        f.append("&device_type=Android");
        f.append("&device_name=").append(enc("SM-G991B"));
        f.append("&country=US&locale=en&tz=").append(enc(java.util.TimeZone.getDefault().getID()));
        f.append("&carrier_id=").append(enc(EliteApi.CARRIER_ID));
        f.append("&app_version=").append(enc(EliteApi.APP_VERSION));
        f.append("&sdk_version=").append(enc(EliteApi.SDK_VERSION));
        f.append("&app=").append(enc(EliteApi.APP_PACKAGE));
        f.append("&signatures=").append(enc(EliteApi.SIGNATURE));
        f.append("&app_signatures=").append(enc(EliteApi.appSignatures(deviceId)));
        Map<String, String> h = baseHeaders();
        Http.Response r = Http.request("POST", baseUrl + "/user/login", h,
                f.toString().getBytes(StandardCharsets.UTF_8), proxyHost, proxyPort, 30000);
        return json(r, "login");
    }

    /** GET /user/locations — the server/location list the app shows to choose from. */
    JSONObject locations(String bearer) throws Exception {
        Map<String, String> h = baseHeaders();
        h.put("Authorization", "Bearer " + bearer);
        Http.Response r = Http.request("GET", baseUrl + "/user/locations", h, null, proxyHost, proxyPort, 30000);
        return json(r, "locations");
    }

    /** POST /user/provide type=wireguard (servers + username + password). */
    JSONObject provide(String bearer, String location) throws Exception {
        StringBuilder body = new StringBuilder();
        body.append("ipaddr=true&type=wireguard&app_version=").append(enc(EliteApi.APP_VERSION))
                .append("&sdk_version=").append(enc(EliteApi.SDK_VERSION));
        if (location != null && !location.isEmpty()) body.append("&location=").append(enc(location));
        Map<String, String> h = baseHeaders();
        h.put("Authorization", "Bearer " + bearer);
        Http.Response r = Http.request("POST", baseUrl + "/user/provide", h,
                body.toString().getBytes(StandardCharsets.UTF_8), proxyHost, proxyPort, 35000);
        return json(r, "provide");
    }

    /**
     * Validates that a server address from the /user/provide response is a
     * well-formed hostname or IPv4 literal before credentials are sent to it.
     * Prevents path/port/userinfo injection while allowing legitimate server
     * hostnames like "vpn.example.com".
     */
    private boolean isValidCredentialHost(String address) {
        if (address == null || address.isEmpty()) return false;
        if (address.contains("/") || address.contains(":") || address.contains("@")
                || address.contains("?") || address.contains("#")) return false;
        if (address.matches("[0-9.]+")) {
            try {
                return address.equals(InetAddress.getByName(address).getHostAddress());
            } catch (UnknownHostException e) {
                return false;
            }
        }
        if (address.length() > 253) return false;
        return address.matches("[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?(\\.[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?)*");
    }

    /** POST https://<server>/wireguard/connect; preferredAddress is tried first. */
    JSONObject wireguardConnect(JSONObject creds, String clientPublicKey, String preferredAddress) throws Exception {
        JSONArray servers = creds.optJSONArray("servers");
        if (servers == null || servers.length() == 0) throw new IOException("no wireguard servers");
        String username = creds.optString("username", "");
        String password = creds.optString("password", "");
        Exception last = null;
        int n = servers.length();
        int preferredIdx = -1;
        if (preferredAddress != null && !preferredAddress.isEmpty()) {
            for (int i = 0; i < n; i++) {
                JSONObject sv = servers.optJSONObject(i);
                if (sv != null && preferredAddress.equals(sv.optString("address", ""))) {
                    preferredIdx = i;
                    break;
                }
            }
        }
        for (int k = 0; k < n; k++) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("wireguard connect cancelled");
            int idx = (preferredIdx >= 0) ? ((preferredIdx + k) % n) : k;
            JSONObject server = servers.optJSONObject(idx);
            if (server == null) continue;
            String address = server.optString("address", server.optString("ipv4", ""));
            if (address.isEmpty()) continue;
            if (!isValidCredentialHost(address)) {
                throw new IOException("refusing to send WireGuard credentials to unvalidated server address: " + address);
            }
            try {
                JSONObject body = new JSONObject();
                body.put("client_public_key", clientPublicKey);
                body.put("username", username);
                body.put("password", password);
                Map<String, String> h = new HashMap<>();
                h.put("Content-Type", "application/json");
                h.put("Accept", "application/json");
                Http.Response r = Http.request("POST", "https://" + address + "/wireguard/connect", h,
                        body.toString().getBytes(StandardCharsets.UTF_8), proxyHost, proxyPort, 30000);
                JSONObject o = json(r, "wireguard/connect");
                if ("OK".equals(o.optString("result", "")) && o.optString("server_public_key", "").length() > 0) {
                    o.put("_server_address", address);
                    return o;
                }
                last = new IOException("server rejected key for " + address + ": " + o.optString("error", o.optString("result", "BAD_REQUEST")));
            } catch (Exception e) {
                last = e;
                Logx.w(TAG, "server " + address + " failed: " + e.getMessage());
            }
        }
        throw new IOException("no wireguard server accepted: " + last);
    }
}
