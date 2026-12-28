package io.github.phnx28.veilbridge;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/**
 * Hotspot Shield discovery, authentication, locations, and WireGuard session negotiation.
 * Pure JVM (no Android imports) so protocol and retry logic stay unit-testable.
 */
final class HssSession {
    private static final String TAG = "HssSession";

    interface ProgressCallback {
        void onProgress(String message);
    }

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

    static final class Auth {
        PartnerApi partner;
        String accessToken;
        String partnerBase;
    }

    private HssSession() {}

    static int refreshMillis(Session s) {
        int sec = Math.max(60, (s != null && s.ttl > 0 ? s.ttl : 900) - 90);
        return sec * 1000;
    }

    static String jwtSub(String jwt) throws Exception {
        if (jwt == null) throw new Exception("bad JWT");
        String[] parts = jwt.split("\\.");
        if (parts.length < 2) throw new Exception("bad JWT");
        byte[] raw = Base64.getUrlDecoder().decode(parts[1].replace("=", ""));
        JSONObject o = new JSONObject(new String(raw, StandardCharsets.UTF_8));
        return o.optString("sub", "");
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
            String m = String.valueOf(err.getMessage()).toUpperCase(Locale.US);
            return m.contains("UNAUTHORIZED") || m.contains("ACCESS_DENIED")
                    || m.contains("INVALID_TOKEN") || m.contains("TOKEN")
                    || m.contains("EXPIRED") || m.contains("AUTH")
                    || m.contains("LOGIN") || m.contains("SESSION");
        }
        return false;
    }

    static <T> T retry(int attempts, long backoffMs, Callable<T> task) throws Exception {
        Exception last = null;
        for (int attempt = 0; attempt < attempts; attempt++) {
            try {
                return task.call();
            } catch (InterruptedIOException e) {
                throw e;
            } catch (Exception e) {
                last = e;
            }
            try {
                Thread.sleep(backoffMs);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("retry cancelled");
            }
        }
        throw last == null ? new Exception("retry failed") : last;
    }

    static Session establishRetry(Prefs p, int socksPort, BooleanSupplier cancelled) throws Exception {
        final AtomicInteger attempt = new AtomicInteger();
        return retry(3, 2500, () -> {
            if (isCancelled(cancelled)) throw new InterruptedIOException("session attempt cancelled");
            try {
                return establish(p, "127.0.0.1", socksPort);
            } catch (Exception e) {
                if (isCancelled(cancelled)) throw new InterruptedIOException("session attempt cancelled");
                Logx.w(TAG, "establish attempt " + attempt.incrementAndGet() + " failed: " + e);
                throw e;
            }
        });
    }

    static Session establish(Prefs p, String proxyHost, int proxyPort) throws Exception {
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

    static JSONArray fetchLocations(Prefs p, int socksPort, BooleanSupplier cancelled,
                                    ProgressCallback progress) throws Exception {
        Auth saved = savedAuth(p, "127.0.0.1", socksPort);
        if (saved == null) throw new Exception("No saved HSS token; sign in on Account screen first");
        if (progress != null) progress.onProgress("Refreshing with saved sign-in…");
        JSONArray arr;
        try {
            arr = saved.partner.locations(saved.accessToken).optJSONArray("locations");
            if (arr == null) throw new Exception("no locations in response");
        } catch (Throwable tokenErr) {
            if (isAuthRejected(tokenErr)) {
                throw new Exception("Saved HSS token rejected; sign out and sign in again on Account screen", tokenErr);
            }
            throw tokenErr instanceof Exception ? (Exception) tokenErr : new Exception(String.valueOf(tokenErr));
        }
        if (isCancelled(cancelled)) throw new InterruptedIOException("locations cancelled");
        p.saveLocations(arr.toString());
        return arr;
    }

    static String signInOrUp(Prefs p, String email, String password, boolean signup,
                             int socksPort, BooleanSupplier cancelled,
                             ProgressCallback progress) throws Exception {
        String hash = p.deviceHash();
        if (progress != null) progress.onProgress("Fetching service discovery…");
        String[] dom = EliteApi.fetchDomains(hash, "127.0.0.1", socksPort);
        if (progress != null) {
            progress.onProgress(signup ? "Creating Hotspot Shield account…" : "Signing in to Hotspot Shield…");
        }
        int nElite = Integer.parseInt(dom[0]);
        final Exception[] last = new Exception[1];
        return retry(3, 2500, () -> {
            if (isCancelled(cancelled)) {
                throw new InterruptedIOException("account flow cancelled");
            }
            for (int i = 0; i < nElite; i++) {
                try {
                    EliteApi e = new EliteApi(dom[1 + i], hash, "127.0.0.1", socksPort);
                    if (signup) e.signup(email, password);
                    else e.signin(email, password);
                    String jwt = e.vpnAuth(2);
                    String sub = jwtSub(jwt);
                    if (progress != null) progress.onProgress("Signing in to the VPN backend…");
                    JSONObject login = null;
                    String partnerDomain = null;
                    Exception partnerErr = null;
                    for (int j = 1 + nElite; j < dom.length; j++) {
                        try {
                            PartnerApi pa = new PartnerApi(dom[j], hash, "127.0.0.1", socksPort);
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
                    if (isCancelled(cancelled)) {
                        throw new InterruptedIOException("account flow cancelled before save");
                    }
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

    private static boolean isCancelled(BooleanSupplier cancelled) {
        return Thread.currentThread().isInterrupted()
                || (cancelled != null && Boolean.TRUE.equals(cancelled.getAsBoolean()));
    }
}
