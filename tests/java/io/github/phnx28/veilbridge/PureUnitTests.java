package io.github.phnx28.veilbridge;

import android.content.Context;
import java.nio.charset.StandardCharsets;
import java.util.*;

public class PureUnitTests {
    private static int passed = 0;

    static void check(boolean cond, String name) {
        if (!cond) throw new AssertionError("FAIL: " + name);
        passed++;
        System.out.println("PASS " + name);
    }

    static void expectIAE(Runnable r, String name) {
        try { r.run(); } catch (IllegalArgumentException e) { check(true, name); return; }
        catch (Throwable t) { throw new AssertionError("FAIL: " + name + " threw wrong type " + t.getClass(), t); }
        throw new AssertionError("FAIL: " + name + " did not throw");
    }

    static void expectIOE(IORunnable r, String name, String msgPart) throws Exception {
        try { r.run(); } catch (java.io.IOException e) {
            if (msgPart != null && !String.valueOf(e.getMessage()).contains(msgPart)) {
                throw new AssertionError("FAIL: " + name + " message '" + e.getMessage() + "' missing '" + msgPart + "'");
            }
            check(true, name); return;
        } catch (Throwable t) {
            throw new AssertionError("FAIL: " + name + " threw wrong type " + t.getClass(), t);
        }
        throw new AssertionError("FAIL: " + name + " did not throw");
    }

    interface IORunnable { void run() throws Exception; }

    public static void main(String[] args) throws Exception {
        // 1. Proto varint and overflow bounds
        byte[] enc = Proto.concat(Proto.vint(1, 300), Proto.str(2, "hello"), Proto.vint(3, -1L));
        Map<Integer, List<Proto.Field>> parsed = Proto.parse(enc);
        check(Proto.getNum(parsed, 1, 0) == 300L, "Proto roundtrip varint 300");
        check("hello".equals(new String(Proto.getBytes(parsed, 2), StandardCharsets.UTF_8)), "Proto roundtrip string");
        check(Proto.getNum(parsed, 3, 0) == -1L, "Proto negative int64 varint roundtrip");

        byte[] runaway = new byte[14];
        Arrays.fill(runaway, (byte) 0x80);
        expectIAE(() -> Proto.parse(runaway), "Proto rejects runaway varint without hanging");

        // Field 1 key 0x08 then 10-byte varint where 10th byte is 0x02 (overflows unsigned 64-bit)
        byte[] over10 = new byte[] {0x08, (byte)0x80,(byte)0x80,(byte)0x80,(byte)0x80,(byte)0x80,(byte)0x80,(byte)0x80,(byte)0x80,(byte)0x80, 0x02};
        expectIAE(() -> Proto.parse(over10), "Proto rejects 10th-byte varint bit overflow (no mod-64 wrap)");

        // Length = Long.MAX_VALUE encoded as 0xff x9 + 0x7f with key 0x0a (wire type 2)
        byte[] bigLen = new byte[] {0x0a, (byte)0xff,(byte)0xff,(byte)0xff,(byte)0xff,(byte)0xff,(byte)0xff,(byte)0xff,(byte)0xff,(byte)0xff, 0x7f};
        expectIAE(() -> Proto.parse(bigLen), "Proto Long.MAX_VALUE length fails IllegalArgumentException not NegativeArraySize");

        // 2. Http response / chunked / CRLF
        byte[] ok = "HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nhello".getBytes(StandardCharsets.US_ASCII);
        check("hello".equals(new String(Http.parseResponse(ok).body, StandardCharsets.UTF_8)), "Http valid Content-Length body");

        expectIOE(() -> Http.parseResponse("HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\nabc".getBytes(StandardCharsets.US_ASCII)),
                "Http truncated Content-Length rejected", "truncated");
        expectIOE(() -> Http.parseResponse("GARBAGE\r\n\r\n".getBytes(StandardCharsets.US_ASCII)),
                "Http bad status line IOException", null);
        expectIOE(() -> Http.parseResponse("HTTP/1.1\r\n\r\n".getBytes(StandardCharsets.US_ASCII)),
                "Http missing status code IOException", null);
        expectIOE(() -> Http.parseResponse("HTTP/1.1 abc OK\r\n\r\n".getBytes(StandardCharsets.US_ASCII)),
                "Http non-numeric status IOException", null);

        byte[] teCl = ("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nContent-Length: 5\r\n\r\n" +
                "4;ext=1\r\nWiki\r\n6\r\npedia!\r\n0\r\n\r\nEXTRA").getBytes(StandardCharsets.US_ASCII);
        check("Wikipedia!".equals(new String(Http.parseResponse(teCl).body, StandardCharsets.UTF_8)),
                "Http Transfer-Encoding chunked takes precedence over Content-Length");

        expectIOE(() -> Http.parseResponse("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\nZZ\r\n".getBytes(StandardCharsets.US_ASCII)),
                "Http non-hex chunk size IOException", null);
        expectIOE(() -> Http.parseResponse("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n-1\r\na\r\n".getBytes(StandardCharsets.US_ASCII)),
                "Http negative chunk size IOException", null);
        expectIOE(() -> Http.parseResponse("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\nffffffffffffffff\r\n".getBytes(StandardCharsets.US_ASCII)),
                "Http overflowing hex chunk size IOException", null);
        expectIOE(() -> Http.parseResponse("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n4\r\nWiki\r\n".getBytes(StandardCharsets.US_ASCII)),
                "Http unterminated chunked body IOException", null);

        final Map<String, String> badHdr = new HashMap<>();
        badHdr.put("X-Custom", "value\r\nX-Injected: evil");
        expectIOE(() -> Http.request("GET", "https://127.0.0.1:1/x", badHdr, null, null, 0, 2000),
                "Http rejects CRLF header injection before opening socket", "CR/LF");

        // 3. Socks5 target encoding exact domain length (v1.3 NUL byte regression)
        byte[] t1 = Socks5.encodeTarget("example.com", 443);
        check(t1.length == 4 + 11 && t1[0] == 3 && (t1[1] & 0xff) == 11 && t1[t1.length - 2] == 1 && (t1[t1.length - 1] & 0xff) == 187,
                "Socks5 domain target exact length without trailing NUL");
        char[] c255 = new char[255]; Arrays.fill(c255, 'a');
        byte[] t255 = Socks5.encodeTarget(new String(c255), 80);
        check(t255.length == 4 + 255 && (t255[1] & 0xff) == 255, "Socks5 max 255-byte domain accepted");
        char[] c256 = new char[256]; Arrays.fill(c256, 'a');
        expectIOE(() -> Socks5.encodeTarget(new String(c256), 80), "Socks5 rejects >255 domain length", null);

        // 4. Prefs secret encryption, migration, atomic WG keypair and clearAccount wipe
        Context ctx = new Context();
        Prefs.setCipherForTests(new Prefs.Cipher() {
            public String encrypt(String p) { return Base64.getEncoder().encodeToString(p.getBytes(StandardCharsets.UTF_8)); }
            public String decrypt(String s) { return new String(Base64.getDecoder().decode(s), StandardCharsets.UTF_8); }
        });
        Prefs p = new Prefs(ctx);
        p.saveAccount("user@example.test", "topSecretPw");
        Map<String, Object> raw = ctx.stores.get("aether_hss");
        check(raw.get("password") == null && p.password().isEmpty() && !p.hasAccount(),
                "password is neither stored nor returned and cannot satisfy account state");

        p.set("password", "legacyPlain");
        p.migrateSecrets();
        check(raw.get("password") == null && p.password().isEmpty(),
                "legacy plaintext password is removed during secret migration");
        p.saveAuth("tokenSecret123", "https://partner.example.test");
        check(String.valueOf(raw.get("access_token")).startsWith("ks1:")
                && "tokenSecret123".equals(p.accessToken()) && p.hasAccount(),
                "access token is encrypted, decrypted, and sufficient for account state");

        String w1 = p.wgPrivate(), w1b = p.wgPrivate();
        check(!w1.isEmpty() && w1.equals(w1b) && !String.valueOf(raw.get("wg_private")).startsWith("ks1:"), "wg private key plaintext and stable (Keystore-independent)");
        p.set("device_id", "dev123"); p.set("last_server", "1.2.3.4");
        p.clearAccount();
        check(raw.get("wg_private") == null && raw.get("wg_public") == null && raw.get("device_hash") == null
                && raw.get("device_id") == null && raw.get("password") == null && raw.get("access_token") == null, "clearAccount wipes keys, tokens and device IDs");
        Prefs.setCipherForTests(null);

        // 5. Curated bridge args & carrier pinning (default h3, mode-filtered flags, no http-proxy)
        Prefs p2 = new Prefs(ctx);
        p2.remove("mode");
        check("h3".equals(p2.mode()), "Prefs defaults bridge mode to h3");
        p2.saveBridge("h2", "balanced", "", "", "www.chatgpt.com", false);
        check(AetherProcess.candidateModes(p2).equals(Arrays.asList("h2")), "explicit H2 candidateModes is pinned to [h2]");
        p2.saveBridge("h3", "balanced", "", "", "www.chatgpt.com", false);
        check(AetherProcess.candidateModes(p2).equals(Arrays.asList("h3")), "explicit H3 candidateModes is pinned to [h3]");
        p2.saveBridge("auto", "balanced", "", "", "www.chatgpt.com", false);
        check(AetherProcess.candidateModes(p2).equals(Arrays.asList("h3", "h2")), "Auto candidateModes tries H3 then H2");

        p2.saveBridge("h2", "balanced", "firewall", "", "www.chatgpt.com", true);
        List<String> argsH2 = AetherProcess.buildArgsForMode("h2", p2, 23456);
        check(argsH2.contains("--masque") && argsH2.contains("--h2") && !argsH2.contains("--h3")
                && argsH2.contains("--masque-sni") && argsH2.contains("www.chatgpt.com")
                && argsH2.contains("--quick-reconnect") && argsH2.contains("127.0.0.1:23456")
                && !argsH2.contains("--http-proxy") && !argsH2.contains("--noize") && argsH2.contains("--fragment"),
                "buildArgsForMode H2 drops http-proxy and --noize, keeps --fragment");

        List<String> argsH3 = AetherProcess.buildArgsForMode("h3", p2, 23456);
        check(argsH3.contains("--h3") && argsH3.contains("--noize") && !argsH3.contains("--fragment")
                && !argsH3.contains("--http-proxy"),
                "buildArgsForMode H3 drops http-proxy and --fragment, keeps --noize");

        // 6. Log redaction and ConnectionText
        String wgKey = Base64.getEncoder().encodeToString(new byte[32]);
        String longToken = Base64.getEncoder().encodeToString(new byte[24]);
        String hexToken = "0123456789abcdef0123456789abcdef";
        String red = Logx.redact("peer 192.168.1.44 v6 2001:db8::1 "
                + "full 2001:0db8:0000:0000:0000:0000:0000:0001 loop ::1 time 12:34:56 "
                + "socks 127.0.0.1 mail me@example.com token eyJhbGciOiJIUzI1NiJ9.payload.sig "
                + "wg " + wgKey + " long " + longToken + " hex " + hexToken);
        check(!red.contains("192.168.1.44") && red.contains("127.0.0.1") && !red.contains("me@example.com") && !red.contains("eyJhbGci"), "Logx redacts public IPs, emails and JWTs");
        check(!red.contains("db8")
                && red.contains("::1") && red.contains("12:34:56"), "Logx redacts IPv6 addresses without matching loopback or times");
        check(!red.contains(wgKey) && !red.contains(longToken) && !red.contains(hexToken),
                "Logx redacts WireGuard keys and long base64 or hex tokens");
        check(ConnectionText.friendlyError("Aether exited early (code 1).\ninfo\nError: unknown option '--x'").contains("unknown option"),
                "ConnectionText surfaces engine Error line");
        check(!ConnectionText.messageOf("null").equals("null") && ConnectionText.messageOf("null") != null, "ConnectionText maps literal null message");

        // 7. Regression checks: Socks5 IPv4 validation, Http slice parsing, Logx.e redaction, AetherProcess leases
        check(Socks5.looksLikeIp("127.0.0.1") && Socks5.looksLikeIp("192.0.2.1") && Socks5.looksLikeIp("::1"), "Socks5 accepts valid IPv4/IPv6");
        check(!Socks5.looksLikeIp("999.999.999.999") && !Socks5.looksLikeIp("256.0.0.1") && !Socks5.looksLikeIp("example.com"), "Socks5 rejects invalid IPv4 octets and domains");

        byte[] padded = "HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nhelloGARBAGE_TRAILING".getBytes(StandardCharsets.US_ASCII);
        Http.Response sliced = Http.parseResponse(padded, "HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nhello".length());
        check("hello".equals(new String(sliced.body, StandardCharsets.UTF_8)), "Http.parseResponse honors explicit dataLen without extra copy");

        byte[] chunkSlice = "XX4\r\nTest\r\n0\r\n\r\nYY".getBytes(StandardCharsets.US_ASCII);
        check("Test".equals(new String(Http.decodeChunked(chunkSlice, 2, chunkSlice.length - 4), StandardCharsets.UTF_8)), "Http.decodeChunked honors offset and length");

        AetherProcess apTest = new AetherProcess(ctx);
        check(apTest.ownerCount() == 0 && !apTest.acquireIfAlive("wg"), "AetherProcess starts unowned and rejects acquireIfAlive when dead");
        apTest.release("wg");
        check(apTest.ownerCount() == 0, "AetherProcess release on unowned state is safe");

        java.nio.file.Path logDir = java.nio.file.Files.createTempDirectory("veilbridge-logtest-");
        Context logCtx = new Context();
        logCtx.filesDir = logDir.toString();
        Logx.init(logCtx);
        Logx.e("Test\r\nForged", "boom\nforged", new RuntimeException("bad peer 203.0.113.7 mail a@b.com eyJhbGciOiJIUzI1NiJ9.payload.sig"));
        String onDisk = new String(java.nio.file.Files.readAllBytes(logDir.resolve("app.log")), StandardCharsets.UTF_8);
        check(!onDisk.contains("203.0.113.7") && !onDisk.contains("a@b.com") && !onDisk.contains("eyJhbGci"), "Logx.e redacts exception stack traces on disk");
        check(onDisk.indexOf('\r') < 0 && onDisk.indexOf('\n') == onDisk.length() - 1,
                "Logx.e strips CR and LF from file entries");
        Logx.deleteLogFiles(logCtx);
        java.nio.file.Files.deleteIfExists(logDir);

        // 9. MASQUE endpoint persistence and flag selection
        check(AetherProcess.isValidIpv4Port("192.0.2.1:443") && !AetherProcess.isValidIpv4Port("192.0.2.1:0")
                && !AetherProcess.isValidIpv4Port("999.0.0.1:443") && !AetherProcess.isValidIpv4Port("[::1]:443"),
                "AetherProcess validates IPv4:port strictly");

        List<String> pinnedH2 = AetherProcess.buildArgsForMode("h2", p2, 23456, "192.0.2.1:443");
        int h2Idx = pinnedH2.indexOf("--h2-peer");
        check(h2Idx >= 0 && "192.0.2.1:443".equals(pinnedH2.get(h2Idx + 1)) && !pinnedH2.contains("--peer"),
                "AetherProcess passes --h2-peer for HTTP/2 pinned endpoint");

        List<String> pinnedH3 = AetherProcess.buildArgsForMode("h3", p2, 23456, "198.51.100.1:2408");
        int h3Idx = pinnedH3.indexOf("--peer");
        check(h3Idx >= 0 && "198.51.100.1:2408".equals(pinnedH3.get(h3Idx + 1)) && !pinnedH3.contains("--h2-peer"),
                "AetherProcess passes --peer for HTTP/3 pinned endpoint");

        List<String> badPinned = AetherProcess.buildArgsForMode("h2", p2, 23456, "bad:host");
        check(!badPinned.contains("--h2-peer") && !badPinned.contains("--peer"),
                "AetherProcess ignores invalid pinned peer");

        String sampleLog = "[+] best gateway 203.0.113.1:443 rtt=42ms\n"
                + "[+] [h2] MASQUE transport: HTTP/2 (TCP) to 192.0.2.2:443 (inner mtu 1280)\n";
        check("192.0.2.2:443".equals(AetherProcess.parseMasquePeer(sampleLog)),
                "AetherProcess prefers MASQUE transport endpoint from fresh log");
        check("203.0.113.5:500".equals(AetherProcess.parseMasquePeer("[+] selected MASQUE gateway 203.0.113.5:500 (rtt 31ms)")),
                "AetherProcess parses selected MASQUE gateway fallback");
        check("203.0.113.9:2408".equals(AetherProcess.parseMasquePeer("[+] cached gateway 203.0.113.9:2408 still works; skipping scan")),
                "AetherProcess parses cached gateway reuse line");

        Prefs.setCipherForTests(new Prefs.Cipher() {
            public String encrypt(String p) { return Base64.getEncoder().encodeToString(p.getBytes(StandardCharsets.UTF_8)); }
            public String decrypt(String s) { return new String(Base64.getDecoder().decode(s), StandardCharsets.UTF_8); }
        });
        Prefs pm = new Prefs(ctx);
        pm.setLastMasquePeer("h2", "192.0.2.2:443");
        pm.setLastMasquePeer("h3", "198.51.100.1:2408");
        pm.clearAccount();
        check("192.0.2.2:443".equals(pm.lastMasquePeer("h2")) && "198.51.100.1:2408".equals(pm.lastMasquePeer("h3")),
                "Prefs stores H2 and H3 MASQUE peers separately and preserves them across sign-out");
        Prefs.setCipherForTests(null);

        // 10. Server name splitting and country flags
        check(Arrays.equals(new String[]{"United States", "Miami"}, Modes.splitLocation("United States - Miami")),
                "Modes.splitLocation separates country and city");
        check(Arrays.equals(new String[]{"United Kingdom", "London · East"}, Modes.splitLocation("United Kingdom - London - East")),
                "Modes.splitLocation keeps nested city qualifiers");
        check(Arrays.equals(new String[]{"Germany", ""}, Modes.splitLocation("Germany")),
                "Modes.splitLocation handles country-only entries");
        check("\uD83C\uDDFA\uD83C\uDDF8".equals(Modes.countryFlag("US"))
                && "\uD83C\uDDEC\uD83C\uDDE7".equals(Modes.countryFlag("UK"))
                && "".equals(Modes.countryFlag("AUTO")),
                "Modes.countryFlag maps ISO/UK codes to flags and rejects AUTO");

        // 11. Natural cubic route geometry and exact Bezier legs
        double[] routeX = {12, 34, 20, 44};
        double[] routeY = {0, 12, 25, 40};
        NaturalSpline route = new NaturalSpline(routeX, routeY);
        check(route.legCount() == 3, "NaturalSpline creates one leg per stop interval");
        for (int i = 0; i < routeY.length; i++) {
            check(Math.abs(route.x(routeY[i]) - routeX[i]) < 1e-9,
                    "NaturalSpline interpolates stop " + i);
        }
        check(Math.abs(route.secondDerivative(routeY[0])) < 1e-9
                && Math.abs(route.secondDerivative(routeY[routeY.length - 1])) < 1e-9,
                "NaturalSpline has natural zero second derivatives at both ends");
        for (int i = 1; i < routeY.length - 1; i++) {
            NaturalSpline.Leg left = route.leg(i - 1);
            NaturalSpline.Leg right = route.leg(i);
            check(Math.abs(left.firstDerivative(left.y1) - right.firstDerivative(right.y0)) < 1e-9,
                    "NaturalSpline tangent is continuous at stop " + i);
            check(Math.abs(left.secondDerivative(left.y1) - right.secondDerivative(right.y0)) < 1e-9,
                    "NaturalSpline second derivative is continuous at stop " + i);
        }
        for (int i = 0; i < route.legCount(); i++) {
            NaturalSpline.Leg leg = route.leg(i);
            double u = 0.37;
            check(Math.abs(leg.bezierX(0) - leg.x0) < 1e-9
                    && Math.abs(leg.bezierX(1) - leg.x1) < 1e-9
                    && Math.abs(leg.bezierY(0) - leg.y0) < 1e-9
                    && Math.abs(leg.bezierY(1) - leg.y1) < 1e-9,
                    "NaturalSpline Bezier leg " + i + " has exact endpoints");
            check(Math.abs(leg.bezierX(u) - route.x(leg.bezierY(u))) < 1e-8,
                    "NaturalSpline Bezier leg " + i + " matches its cubic polynomial");
        }

        // 12. Location descriptions, ISO validation, and flag fallbacks
        check("US".equals(Modes.countryCode("ms-pro-us-nyc-pr-p-14", "United States - Miami")),
                "Modes.countryCode prefers the description over hostname tokens");
        check("DZ".equals(Modes.countryCode("dz-pro-algiers-1", "Algeria-Algiers-city")),
                "Modes.countryCode handles unspaced Algeria descriptions");
        check(Arrays.equals(new String[]{"Algeria", "Algiers · city"},
                Modes.splitLocation("Algeria-Algiers-city")),
                "Modes.splitLocation handles unspaced country and city qualifiers");
        check("US".equals(Modes.countryCode("hostname", "United States"))
                && "GB".equals(Modes.countryCode("hostname", "United Kingdom - London"))
                && "KR".equals(Modes.countryCode("hostname", "South Korea - Seoul"))
                && "AE".equals(Modes.countryCode("hostname", "United Arab Emirates - Dubai")),
                "Modes.countryCode maps common country names and aliases");
        check("".equals(Modes.countryCode("ms-pro-us-nyc-pr-p-14", ""))
                && "".equals(Modes.countryCode("hostname", "ZZ"))
                && "".equals(Modes.countryFlag("ZZ"))
                && "".equals(Modes.countryFlag("AUTO")),
                "Modes rejects hostname guesses and invalid ISO codes");
        check("AUTO".equals(Modes.locationBadge("", "Automatic"))
                && "".equals(Modes.locationBadge("hostname", "Unknown location")),
                "Modes.locationBadge distinguishes automatic and unknown locations");

        // 13. Review follow-up: flag boundaries
        check("".equals(Modes.countryCode("hostname", "Korea"))
                && "".equals(Modes.countryCode("Korea", ""))
                && "".equals(Modes.locationBadge("hostname", "Korea")),
                "Bare Korea stays unknown");
        check("".equals(Modes.countryCode("hostname", "Congo"))
                && "".equals(Modes.countryCode("Congo", "")),
                "Bare Congo stays unknown");
        check("KR".equals(Modes.countryCode("hostname", "South Korea"))
                && "KP".equals(Modes.countryCode("hostname", "North Korea")),
                "South Korea and North Korea map to KR and KP");
        check("CD".equals(Modes.countryCode("hostname", "Congo - Kinshasa"))
                && "CG".equals(Modes.countryCode("hostname", "Congo - Brazzaville"))
                && "CD".equals(Modes.countryCode("hostname", "Congo-Kinshasa"))
                && "CG".equals(Modes.countryCode("hostname", "Congo, Brazzaville")),
                "Congo variants resolve in spaced, unspaced, and comma forms");
        check("CD".equals(Modes.countryCode("hostname", "Congo - Kinshasa - city")),
                "Longest validated country prefix wins over earlier delimiters");
        check(Arrays.equals(new String[]{"Congo - Kinshasa", ""}, Modes.splitLocation("Congo - Kinshasa")),
                "A full country name is not split at its own delimiter");
        check("KR".equals(Modes.countryCode("hostname", "South Korea - Seoul"))
                && "KR".equals(Modes.countryCode("hostname", "South Korea, Seoul"))
                && "KR".equals(Modes.countryCode("hostname", "South Korea-Seoul")),
                "Spaced, comma, and unspaced description forms resolve");
        check("ZA".equals(Modes.countryCode("hostname", "SouthAfrica"))
                && "ZA".equals(Modes.countryCode("hostname", "South Africa"))
                && "ZA".equals(Modes.countryCode("hostname", "SouthAfrica-Johannesburg")),
                "Compact generic display names resolve");
        check("".equals(Modes.countryCode("south-korea", ""))
                && "".equals(Modes.countryCode("south-korea", "Seoul"))
                && "KR".equals(Modes.countryCode("KR", ""))
                && "KR".equals(Modes.countryCode("South Korea", ""))
                && "GB".equals(Modes.countryCode("UK", "")),
                "Raw names accept only ISO codes or exact country names");
        check("".equals(Modes.locationBadge("south-korea", ""))
                && "".equals(Modes.locationBadge("my-server-1", ""))
                && "AUTO".equals(Modes.locationBadge("", ""))
                && "AUTO".equals(Modes.locationBadge("", "Automatic"))
                && Modes.countryFlag("KR").equals(Modes.locationBadge("South Korea", "")),
                "Named servers with empty descriptions never default to Automatic");
        check("KR".equals(Modes.countryCode("hostname", "South Korea - Seoul",
                Modes.splitLocation("South Korea - Seoul"))),
                "countryCode overload reuses a precomputed split");

        // 14. Audit-fix regressions: Logx KV secrets + Rust paths + duplicate collapsing, Proto, Http, UdpRelay
        String kv = Logx.redact("access_token=abc123SECRET hash=deadbeef9999 path=aether::masque::client");
        check(!kv.contains("abc123SECRET") && !kv.contains("deadbeef9999") && kv.contains("aether::masque::client"),
                "Logx redacts key=value secrets without mangling Rust :: module paths");

        String friendly = Logx.formatFriendly(
                "12-27 12:00:01 I/HssTunnel: starting Aether\n"
                        + "12-27 12:00:02 I/HssTunnel: starting Aether\n"
                        + "12-27 12:00:03 I/HssTunnel: starting Aether\n");
        check("12:00  Starting secure bridge  (x3)".equals(friendly),
                "Logx.formatFriendly collapses duplicate runs once with (x3)");

        java.nio.file.Path wipeDir = java.nio.file.Files.createTempDirectory("veilbridge-wipe-");
        Context wipeCtx = new Context();
        wipeCtx.filesDir = wipeDir.toString();
        java.nio.file.Path aetherDir = wipeDir.resolve("aether");
        java.nio.file.Files.createDirectories(aetherDir);
        java.nio.file.Files.write(aetherDir.resolve("aether.prev.log"), "secret".getBytes(StandardCharsets.UTF_8));
        java.nio.file.Path cacheDir = wipeCtx.getCacheDir().toPath();
        java.nio.file.Files.write(cacheDir.resolve("tmp.bin"), "cache".getBytes(StandardCharsets.UTF_8));
        Logx.deleteLogFiles(wipeCtx);
        check(!java.nio.file.Files.exists(aetherDir) && !java.nio.file.Files.exists(cacheDir.resolve("tmp.bin")),
                "Logx.deleteLogFiles wipes files/aether/ and cacheDir contents");
        java.nio.file.Files.deleteIfExists(cacheDir);
        java.nio.file.Files.deleteIfExists(wipeDir);

        expectIOE(() -> Http.parseResponse("HTTP/1.1 200 OK\r\nContent-Length: 5\r\nContent-Length: 6\r\n\r\nhello!".getBytes(StandardCharsets.US_ASCII)),
                "Http rejects conflicting duplicate Content-Length headers", "conflicting");
        expectIOE(() -> Http.decodeChunked("4\r\nWikiXX0\r\n\r\n".getBytes(StandardCharsets.US_ASCII)),
                "Http.decodeChunked rejects invalid chunk terminator", "terminator");

        expectIAE(() -> Proto.parse(Proto.varint(0x800000008L)), "Proto rejects truncated >32-bit field tags");
        expectIAE(() -> Proto.parse(new byte[]{0x00, 0x01}), "Proto rejects field number 0");
        byte[] many = new byte[16385 * 2];
        for (int k = 0; k < 16385; k++) { many[k * 2] = 0x08; many[k * 2 + 1] = 0x01; }
        expectIAE(() -> Proto.parse(many), "Proto enforces max field count cap");

        check(!UdpRelay.isStarved(0L, 1_000_000L, UdpRelay.STARVE_TIMEOUT_MS),
                "UdpRelay idle period with no unanswered data is not starved");
        check(!UdpRelay.isStarved(100_000L, 100_100L, UdpRelay.STARVE_TIMEOUT_MS),
                "UdpRelay first data packet after quiet period is not starved immediately");
        check(UdpRelay.isStarved(100_000L, 145_000L, UdpRelay.STARVE_TIMEOUT_MS),
                "UdpRelay unanswered data reaching 45s triggers starvation");

        Prefs.setCipherForTests(new Prefs.Cipher() {
            public String encrypt(String p) { throw new RuntimeException("keystore unavailable"); }
            public String decrypt(String s) { throw new RuntimeException("keystore unavailable"); }
        });
        Prefs pf = new Prefs(ctx);
        check(!pf.saveAuth("tok", "https://partner.example.test"),
                "Prefs.saveAuth returns false when Keystore encryption fails");
        Prefs.setCipherForTests(null);

        // 15. GeoRules CIDR parsing, complement subtraction, and Prefs bypassApps
        long[] c1 = GeoRules.parseCidr("192.0.2.5/24");
        check(c1 != null && "192.0.2.0".equals(GeoRules.formatIpv4(c1[0]))
                && "192.0.2.255".equals(GeoRules.formatIpv4(c1[1])),
                "GeoRules.parseCidr masks IPv4 network and broadcast bounds");
        check(GeoRules.parseCidr("999.0.0.1/24") == null && GeoRules.parseCidr("1.2.3.4/33") == null,
                "GeoRules.parseCidr rejects invalid IPv4 and prefix");

        List<String> parsedIr = GeoRules.parseAmneziaJson("[{\"hostname\":\"2.57.3.0/24\",\"ip\":\"\"},{\"hostname\":\"bad\"}]");
        check(parsedIr.size() == 1 && "2.57.3.0/24".equals(parsedIr.get(0)),
                "GeoRules.parseAmneziaJson extracts valid CIDR hostnames and ignores invalid entries");

        List<String> fullMinusNone = GeoRules.excludeCidrs(Collections.emptyList());
        check(fullMinusNone.equals(Collections.singletonList("0.0.0.0/0")),
                "GeoRules.excludeCidrs empty input keeps 0.0.0.0/0");
        List<String> half = GeoRules.excludeCidrs(Arrays.asList("0.0.0.0/1"));
        check(half.equals(Collections.singletonList("128.0.0.0/1")),
                "GeoRules.excludeCidrs complements 0.0.0.0/1 cleanly");
        List<String> merged = GeoRules.excludeCidrs(Arrays.asList("0.0.0.0/2", "64.0.0.0/2", "32.0.0.0/8"));
        check(merged.equals(Collections.singletonList("128.0.0.0/1")),
                "GeoRules.excludeCidrs merges overlapping and adjacent ranges");
        List<String> singleOut = GeoRules.excludeCidrs(Collections.singletonList("192.0.2.0/24"));
        boolean excludesSample = true;
        long sampleIp = GeoRules.parseCidr("192.0.2.42/32")[0];
        for (String r : singleOut) {
            long[] b = GeoRules.parseCidr(r);
            if (sampleIp >= b[0] && sampleIp <= b[1]) excludesSample = false;
        }
        check(excludesSample && singleOut.size() > 1,
                "GeoRules.excludeCidrs excludes target IP from allowed routes");

        // Regression test: GeoRules.loadExcludedCidrs validates + merges Iran ranges
        // for API 33+ excludeRoute(), fails closed on invalid/small/broad files, and
        // loadAllowedIps keeps pure IPv4 complements (no ::/0).
        java.io.File geoDir = java.nio.file.Files.createTempDirectory("vb-georules-test").toFile();
        Context geoCtx = new Context();
        geoCtx.filesDir = geoDir.getAbsolutePath();
        java.io.File rulesFile = GeoRules.rulesFile(geoCtx);
        try {
            java.nio.file.Files.write(rulesFile.toPath(),
                    "[{\"hostname\":\"192.0.2.0/25\",\"ip\":\"\"},{\"hostname\":\"192.0.2.128/25\",\"ip\":\"\"}]"
                            .getBytes(StandardCharsets.UTF_8));
            check(GeoRules.loadExcludedCidrs(geoCtx, false).isEmpty(),
                    "GeoRules.loadExcludedCidrs returns empty when bypassIran is off");
            check(GeoRules.loadExcludedCidrs(geoCtx, true).isEmpty(),
                    "GeoRules.loadExcludedCidrs fails closed on undersized saved list");
            check(GeoRules.loadAllowedIps(geoCtx, false).equals(Collections.singletonList("0.0.0.0/0")),
                    "GeoRules.loadAllowedIps keeps 0.0.0.0/0 when bypassIran is off");

            // Build 110 non-adjacent /24 ranges plus one adjacent pair (198.51.100.0/25 + .128/25)
            StringBuilder validJson = new StringBuilder("[");
            List<String> validRaw = new ArrayList<>();
            for (int i = 0; i < 110; i++) {
                String c = "2." + (i * 2) + ".0.0/24";
                validRaw.add(c);
                if (i > 0) validJson.append(',');
                validJson.append("{\"hostname\":\"").append(c).append("\",\"ip\":\"\"}");
            }
            validJson.append(",{\"hostname\":\"198.51.100.0/25\",\"ip\":\"\"}");
            validJson.append(",{\"hostname\":\"198.51.100.128/25\",\"ip\":\"\"}]");
            java.nio.file.Files.write(rulesFile.toPath(), validJson.toString().getBytes(StandardCharsets.UTF_8));
            List<String> excl = GeoRules.loadExcludedCidrs(geoCtx, true);
            check(excl.size() == 111 && excl.contains("198.51.100.0/24"),
                    "GeoRules.loadExcludedCidrs accepts valid list and merges adjacent ranges");
            List<String> onIps = GeoRules.loadAllowedIps(geoCtx, true);
            check(!onIps.contains("::/0") && !onIps.contains("0.0.0.0/0") && onIps.size() > 1,
                    "GeoRules.loadAllowedIps returns IPv4-only complement routes without ::/0");

            // Reject 100 copies of 0.0.0.0/0
            List<String> allZero = Collections.nCopies(100, "0.0.0.0/0");
            expectIOE(() -> GeoRules.validateAndMerge(allZero),
                    "GeoRules rejects 100 copies of 0.0.0.0/0", "overly broad");

            // Reject broad /9 mixed with valid /24s
            List<String> withBroad = new ArrayList<>(validRaw);
            withBroad.add("100.0.0.0/9");
            expectIOE(() -> GeoRules.validateAndMerge(withBroad),
                    "GeoRules rejects /9 prefix even alongside valid /24s", "overly broad");

            // Reject 150 duplicate copies of one /24
            expectIOE(() -> GeoRules.validateAndMerge(Collections.nCopies(150, "2.57.3.0/24")),
                    "GeoRules rejects duplicate /24 entries below distinct minimum", "unexpectedly few");

            // Reject 100 non-adjacent /10 blocks (>5% of IPv4 space)
            List<String> tooLarge = new ArrayList<>();
            for (int a = 0; a < 200; a += 2) tooLarge.add(a + ".0.0.0/10");
            expectIOE(() -> GeoRules.validateAndMerge(tooLarge),
                    "GeoRules rejects list exceeding 5% IPv4 exclusion cap", "too much IPv4 space");

            // Saved file containing 0.0.0.0/0 falls back to full tunnel on load
            StringBuilder evilJson = new StringBuilder("[");
            for (int i = 0; i < 100; i++) {
                if (i > 0) evilJson.append(',');
                evilJson.append("{\"hostname\":\"0.0.0.0/0\",\"ip\":\"\"}");
            }
            evilJson.append(']');
            java.nio.file.Files.write(rulesFile.toPath(), evilJson.toString().getBytes(StandardCharsets.UTF_8));
            check(GeoRules.loadExcludedCidrs(geoCtx, true).isEmpty(),
                    "GeoRules.loadExcludedCidrs falls back to full tunnel on hostile saved file");
        } finally {
            rulesFile.delete();
            geoDir.delete();
        }

        Prefs pb = new Prefs(ctx);
        check(!pb.bypassIran() && pb.bypassApps().isEmpty(),
                "Prefs defaults bypassIran OFF and bypassApps empty");
        pb.setBypassApps(new HashSet<>(Arrays.asList("ir.example.bank", "com.android.chrome")));
        check(pb.bypassApps().contains("ir.example.bank") && pb.bypassApps().size() == 2,
                "Prefs persists bypassApps StringSet as a defensive copy");
        pb.setBypassApps(Collections.emptySet());

        // 16. Fixed neutral timezone in EliteApi and PartnerApi (#5)
        java.util.TimeZone origTz = java.util.TimeZone.getDefault();
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Asia/Tehran"));
            byte[] di = EliteApi.deviceInfo("deadbeef", "tok", EliteApi.SIGNATURE);
            Map<Integer, List<Proto.Field>> diFields = Proto.parse(di);
            String sentTz = new String(Proto.getBytes(diFields, 14), StandardCharsets.UTF_8);
            check("UTC".equals(sentTz), "EliteApi.deviceInfo sends UTC regardless of device timezone");
            String loginForm = PartnerApi.loginFormBody("jwt123", "elite", "dev-1");
            check(loginForm.contains("&tz=UTC&") && !loginForm.contains("Tehran"),
                    "PartnerApi.loginFormBody sends tz=UTC regardless of device timezone");
        } finally {
            java.util.TimeZone.setDefault(origTz);
        }
        check(PartnerApi.isValidCredentialHost("vpn.example.com")
                && !PartnerApi.isValidCredentialHost("127.0.0.1")
                && !PartnerApi.isValidCredentialHost("vpn.example.com/evil"),
                "PartnerApi.isValidCredentialHost allows public hostnames and rejects loopback/paths");

        // 17. BypassPackages missing-app pruning (#6)
        BypassPackages.PruneResult pr = BypassPackages.pruneMissing(
                new HashSet<>(Arrays.asList("com.installed.app", "com.removed.app", "io.github.phnx28.veilbridge", "")),
                new HashSet<>(Collections.singletonList("com.installed.app")),
                "io.github.phnx28.veilbridge");
        check(pr.keep.equals(Collections.singleton("com.installed.app"))
                && pr.removed.contains("com.removed.app")
                && pr.removed.contains("io.github.phnx28.veilbridge"),
                "BypassPackages.pruneMissing keeps installed apps and removes missing/self entries");

        Context pkgCtx = new Context();
        pkgCtx.packageManager.installed.add("ir.bank.present");
        Prefs pp = new Prefs(pkgCtx);
        pp.setBypassApps(new HashSet<>(Arrays.asList("ir.bank.present", "ir.bank.deleted")));
        Set<String> kept = BypassPackages.pruneUninstalled(pkgCtx, pp);
        check(kept.equals(Collections.singleton("ir.bank.present"))
                && pp.bypassApps().equals(Collections.singleton("ir.bank.present")),
                "BypassPackages.pruneUninstalled removes deleted app from Prefs");

        // 18. TunnelHealth evaluation and recovery limits (#2)
        TunnelHealth th = new TunnelHealth();
        th.onTunnelUp(1_000L);
        check(th.check(false, 1_000L, 0L, 0L, 2_000L) == TunnelHealth.Status.DEAD_AETHER,
                "TunnelHealth flags dead Aether immediately");
        check(th.check(true, 0L, 0L, 0L, 10_000L) == TunnelHealth.Status.OK,
                "TunnelHealth allows initial handshake grace window");
        check(th.check(true, 0L, 0L, 0L, 1_000L + TunnelHealth.INITIAL_HANDSHAKE_GRACE_MS)
                == TunnelHealth.Status.STALE_HANDSHAKE,
                "TunnelHealth flags missing initial handshake after grace window");
        th.onTunnelUp(1_000L);
        check(th.check(true, 10_000L, 100L, 100L, 10_000L + TunnelHealth.HANDSHAKE_STALE_MS + 10_000L)
                == TunnelHealth.Status.OK,
                "TunnelHealth stays OK when tunnel is idle with no new unanswered TX");
        check(th.check(true, 10_000L, 200L, 100L, 200_000L) == TunnelHealth.Status.OK,
                "TunnelHealth allows unanswered TX inside grace window");
        check(th.check(true, 10_000L, 300L, 100L, 200_000L + TunnelHealth.UNANSWERED_TX_GRACE_MS)
                == TunnelHealth.Status.STALE_HANDSHAKE,
                "TunnelHealth flags stale handshake with unanswered outbound TX");
        check(th.check(true, 10_000L, 300L, 250L, 260_000L) == TunnelHealth.Status.OK,
                "TunnelHealth clears unanswered TX timer when RX advances");
        th.recordRecoveryAttempt();
        th.recordRecoveryAttempt();
        th.check(true, 265_000L, 300L, 300L, 270_000L);
        check(th.consecutiveRecoveries() == 0,
                "TunnelHealth resets recovery counter on fresh handshake with RX");
        check(th.recordRecoveryAttempt() == 1 && th.canRecover()
                && th.recordRecoveryAttempt() == 2 && th.canRecover()
                && th.recordRecoveryAttempt() == 3 && !th.canRecover(),
                "TunnelHealth caps consecutive recoveries at 3");

        // 19. UdpRelay.Slot stop-on-replace and re-associate request (M1 & M2)
        List<String> stopped = new ArrayList<>();
        UdpRelay.Slot<String> slot = new UdpRelay.Slot<>(stopped::add);
        slot.clear();
        check(stopped.isEmpty(), "UdpRelay.Slot clear on empty slot is a no-op");
        slot.replace("r1");
        slot.replace("r1");
        check(stopped.isEmpty() && "r1".equals(slot.current()),
                "UdpRelay.Slot replacing with same instance does not stop it");
        slot.replace("r2");
        check(stopped.equals(Collections.singletonList("r1")) && "r2".equals(slot.current()),
                "UdpRelay.Slot replace stops previous instance (prevents Reconnect leak)");
        slot.clear();
        check(stopped.equals(Arrays.asList("r1", "r2")) && slot.current() == null,
                "UdpRelay.Slot clear stops active instance");

        UdpRelay probeRelay = new UdpRelay("127.0.0.1", 1, "127.0.0.1", 2, 0);
        check(!probeRelay.isReassocRequested(), "UdpRelay starts without forced re-associate");
        probeRelay.requestReassociate();
        check(probeRelay.isReassocRequested(), "UdpRelay.requestReassociate sets flag");

        // 20. NetworkMonitor debounce logic (M2)
        check(!NetworkMonitor.shouldTriggerChange(-1L, 10L, 0L, 5_000L, NetworkMonitor.DEBOUNCE_MS),
                "NetworkMonitor ignores initial network callback");
        check(!NetworkMonitor.shouldTriggerChange(10L, 10L, 0L, 5_000L, NetworkMonitor.DEBOUNCE_MS),
                "NetworkMonitor ignores duplicate network handle");
        check(NetworkMonitor.shouldTriggerChange(10L, 20L, 0L, 5_000L, NetworkMonitor.DEBOUNCE_MS),
                "NetworkMonitor triggers on underlying network switch");
        check(!NetworkMonitor.shouldTriggerChange(20L, 30L, 5_000L, 5_500L, NetworkMonitor.DEBOUNCE_MS),
                "NetworkMonitor debounces rapid network flap");
        check(NetworkMonitor.shouldTriggerChange(20L, 30L, 5_000L, 6_600L, NetworkMonitor.DEBOUNCE_MS),
                "NetworkMonitor triggers again after debounce window");

        // 21. HssSession pure helpers (M3)
        HssSession.Session hs = new HssSession.Session();
        hs.ttl = 900;
        check(HssSession.refreshMillis(hs) == 810_000, "HssSession.refreshMillis subtracts 90s from TTL");
        hs.ttl = 30;
        check(HssSession.refreshMillis(hs) == 60_000, "HssSession.refreshMillis clamps minimum to 60s");
        String jwtPayload = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"sub\":\"user-42\"}".getBytes(StandardCharsets.UTF_8));
        check("user-42".equals(HssSession.jwtSub("hdr." + jwtPayload + ".sig")),
                "HssSession.jwtSub extracts sub from unpadded URL-safe JWT");
        boolean badJwtThrew = false;
        try { HssSession.jwtSub("not-a-jwt"); } catch (Exception expected) { badJwtThrew = true; }
        check(badJwtThrew, "HssSession.jwtSub rejects malformed JWT");
        check(HssSession.isAuthRejected(new PartnerApi.HttpStatusError(401, "unauth"))
                && HssSession.isAuthRejected(new PartnerApi.HttpStatusError(403, "denied"))
                && !HssSession.isAuthRejected(new PartnerApi.HttpStatusError(500, "boom"))
                && HssSession.isAuthRejected(new PartnerApi.PartnerError("TOKEN_EXPIRED"))
                && !HssSession.isAuthRejected(new PartnerApi.PartnerError("SERVER_BUSY")),
                "HssSession.isAuthRejected distinguishes auth failures from transient errors");
        Prefs.setCipherForTests(new Prefs.Cipher() {
            public String encrypt(String plain) { return "enc:" + plain; }
            public String decrypt(String encoded) { return encoded.startsWith("enc:") ? encoded.substring(4) : encoded; }
        });
        Context authCtx = new Context();
        Prefs ap = new Prefs(authCtx);
        check(HssSession.savedAuth(ap, "127.0.0.1", 1819) == null,
                "HssSession.savedAuth returns null when missing token/base");
        ap.saveAuth("tok-abc", "https://partner.example.com");
        HssSession.Auth auth = HssSession.savedAuth(ap, "127.0.0.1", 1819);
        check(auth != null && "tok-abc".equals(auth.accessToken)
                && "https://partner.example.com".equals(auth.partnerBase),
                "HssSession.savedAuth reconstructs saved PartnerApi auth");
        Prefs.setCipherForTests(null);

        System.out.println("ALL UNIT TESTS PASSED: " + passed + " checks");
    }
}
