package io.github.phnx28.veilbridge;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * Pure IPv4 CIDR exclusion helper and downloader for Iran geo rules
 * from https://github.com/FDeghy/Iran-v2ray-rules (amnezia-ir-ipv4.json).
 */
final class GeoRules {
    static final String REPO_URL = "https://github.com/FDeghy/Iran-v2ray-rules";
    static final String LATEST_API = "https://api.github.com/repos/FDeghy/Iran-v2ray-rules/releases/latest";
    static final String ASSET_NAME = "amnezia-ir-ipv4.json";
    private static final String FILE_NAME = "iran-ipv4.json";
    private static final long MAX_IPV4 = 0xFFFFFFFFL;
    static final int MIN_EXPECTED_RANGES = 100;
    static final int MIN_ALLOWED_PREFIX = 10;
    static final long MAX_EXCLUDED_ADDRESSES = (MAX_IPV4 + 1L) / 20L; // 5% of IPv4 space
    private static final String TAG = "HssGeo";

    private GeoRules() {}

    static File rulesFile(Context ctx) {
        return new File(ctx.getApplicationContext().getFilesDir(), FILE_NAME);
    }

    static boolean hasRules(Context ctx) {
        File f = rulesFile(ctx);
        return f.isFile() && f.length() > 16;
    }

    /** Parses an IPv4 CIDR string into an inclusive unsigned [start, end] range, or null if invalid. */
    static long[] parseCidr(String cidr) {
        if (cidr == null) return null;
        String t = cidr.trim();
        int slash = t.indexOf('/');
        String ipPart;
        int prefix;
        if (slash < 0) {
            ipPart = t;
            prefix = 32;
        } else {
            ipPart = t.substring(0, slash);
            try {
                prefix = Integer.parseInt(t.substring(slash + 1));
            } catch (NumberFormatException e) {
                return null;
            }
            if (prefix < 0 || prefix > 32) return null;
        }
        String[] parts = ipPart.split("\\.", -1);
        if (parts.length != 4) return null;
        long addr = 0;
        for (int i = 0; i < 4; i++) {
            String p = parts[i];
            if (p.isEmpty() || p.length() > 3) return null;
            int oct;
            try {
                oct = Integer.parseInt(p);
            } catch (NumberFormatException e) {
                return null;
            }
            if (oct < 0 || oct > 255) return null;
            addr = (addr << 8) | oct;
        }
        long mask = prefix == 0 ? 0L : ((MAX_IPV4 << (32 - prefix)) & MAX_IPV4);
        long start = addr & mask;
        long end = start | ((~mask) & MAX_IPV4);
        return new long[]{start, end};
    }

    static String formatIpv4(long addr) {
        return ((addr >>> 24) & 0xff) + "."
                + ((addr >>> 16) & 0xff) + "."
                + ((addr >>> 8) & 0xff) + "."
                + (addr & 0xff);
    }

    /** Extracts IPv4 CIDR entries from amnezia-ir-ipv4.json format: [{"hostname":"x.x.x.x/n","ip":""}, ...] */
    static List<String> parseAmneziaJson(String json) throws IOException {
        if (json == null || json.isEmpty()) throw new IOException("empty geo rules response");
        List<String> out = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(json);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String cidr = o.optString("hostname", o.optString("ip", "")).trim();
                if (!cidr.isEmpty() && parseCidr(cidr) != null) {
                    out.add(cidr);
                }
            }
        } catch (Exception e) {
            throw new IOException("invalid geo rules JSON: " + e.getMessage());
        }
        return out;
    }

    /** Emits minimal aligned CIDR blocks covering [start, end] inclusive. */
    private static void appendRangeAsCidrs(long start, long end, List<String> out) {
        long cur = start;
        while (cur <= end) {
            int tz = cur == 0 ? 32 : Long.numberOfTrailingZeros(cur);
            long remaining = end - cur + 1;
            int maxBitsByRemaining = 63 - Long.numberOfLeadingZeros(remaining);
            int sizeBits = Math.min(tz, maxBitsByRemaining);
            int prefix = 32 - sizeBits;
            out.add(formatIpv4(cur) + "/" + prefix);
            cur += (1L << sizeBits);
        }
    }

    private static List<long[]> mergeRanges(List<String> excluded) {
        List<long[]> ranges = new ArrayList<>();
        if (excluded != null) {
            for (String c : excluded) {
                long[] r = parseCidr(c);
                if (r != null) ranges.add(r);
            }
        }
        if (ranges.isEmpty()) return Collections.emptyList();
        ranges.sort(Comparator.comparingLong((long[] a) -> a[0]).thenComparingLong(a -> a[1]));

        // Merge overlapping and adjacent ranges.
        List<long[]> merged = new ArrayList<>();
        long curStart = ranges.get(0)[0];
        long curEnd = ranges.get(0)[1];
        for (int i = 1; i < ranges.size(); i++) {
            long[] next = ranges.get(i);
            if (next[0] <= curEnd + 1) {
                if (next[1] > curEnd) curEnd = next[1];
            } else {
                merged.add(new long[]{curStart, curEnd});
                curStart = next[0];
                curEnd = next[1];
            }
        }
        merged.add(new long[]{curStart, curEnd});
        return merged;
    }

    /** Returns minimal merged IPv4 CIDRs covering all valid excluded ranges. */
    static List<String> mergeCidrs(List<String> excluded) {
        List<long[]> merged = mergeRanges(excluded);
        if (merged.isEmpty()) return Collections.emptyList();
        List<String> out = new ArrayList<>();
        for (long[] r : merged) {
            appendRangeAsCidrs(r[0], r[1], out);
        }
        return out;
    }

    /** Computes 0.0.0.0/0 minus all valid excluded IPv4 CIDRs as minimal aligned AllowedIPs. */
    static List<String> excludeCidrs(List<String> excluded) {
        List<long[]> merged = mergeRanges(excluded);
        if (merged.isEmpty()) {
            return Collections.singletonList("0.0.0.0/0");
        }

        // Take complement inside [0, 0xFFFFFFFF].
        List<String> allowed = new ArrayList<>();
        long pos = 0L;
        for (long[] ex : merged) {
            if (pos < ex[0]) {
                appendRangeAsCidrs(pos, ex[0] - 1, allowed);
            }
            pos = ex[1] + 1;
            if (pos > MAX_IPV4) break;
        }
        if (pos <= MAX_IPV4) {
            appendRangeAsCidrs(pos, MAX_IPV4, allowed);
        }
        return allowed;
    }

    /** Returns the prefix length (0..32) of a valid IPv4 CIDR string, or -1 if invalid. */
    static int prefixLength(String cidr) {
        if (cidr == null) return -1;
        String t = cidr.trim();
        int slash = t.indexOf('/');
        if (slash < 0) return parseCidr(t) != null ? 32 : -1;
        if (parseCidr(t) == null) return -1;
        try {
            return Integer.parseInt(t.substring(slash + 1));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /**
     * Validates and merges raw bypass CIDRs so a malformed or hostile list cannot
     * exclude the whole internet (rejects broad prefixes, requires enough distinct
     * merged ranges, and caps total excluded IPv4 address space).
     */
    static List<String> validateAndMerge(List<String> rawCidrs) throws IOException {
        if (rawCidrs == null || rawCidrs.isEmpty()) {
            throw new IOException("empty geo rules list");
        }
        List<String> valid = new ArrayList<>();
        for (String c : rawCidrs) {
            int prefix = prefixLength(c);
            if (prefix < 0) {
                throw new IOException("invalid CIDR entry in geo rules: " + c);
            }
            if (prefix < MIN_ALLOWED_PREFIX) {
                throw new IOException("refusing overly broad bypass prefix /" + prefix + ": " + c);
            }
            valid.add(c.trim());
        }
        List<long[]> merged = mergeRanges(valid);
        if (merged.size() < MIN_EXPECTED_RANGES) {
            throw new IOException("unexpectedly few distinct Iran CIDR ranges: " + merged.size());
        }
        long total = 0L;
        for (long[] r : merged) {
            total += (r[1] - r[0] + 1L);
            if (total > MAX_EXCLUDED_ADDRESSES) {
                throw new IOException("Iran bypass list excludes too much IPv4 space: " + total);
            }
        }
        List<String> out = new ArrayList<>();
        for (long[] r : merged) {
            appendRangeAsCidrs(r[0], r[1], out);
        }
        return out;
    }

    /** Loads validated, merged Iran IPv4 CIDRs to exclude, or empty when disabled/missing/invalid. */
    static List<String> loadExcludedCidrs(Context ctx, boolean bypassIran) {
        if (!bypassIran) return Collections.emptyList();
        File f = rulesFile(ctx);
        if (!f.isFile()) {
            Logx.w(TAG, "Iran bypass enabled but rules file missing; using full tunnel");
            return Collections.emptyList();
        }
        try {
            String raw = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            List<String> cidrs = parseAmneziaJson(raw);
            List<String> merged = validateAndMerge(cidrs);
            Logx.i(TAG, "Iran bypass loaded: raw=" + cidrs.size() + " mergedExcluded=" + merged.size());
            return merged;
        } catch (Exception e) {
            Logx.w(TAG, "failed to load Iran rules (falling back to full tunnel): " + e.getMessage());
            return Collections.emptyList();
        }
    }

    /**
     * Loads IPv4-only AllowedIPs for pre-API-33 split routing: 0.0.0.0/0 when disabled
     * or missing, otherwise complement IPv4 CIDRs (no ::/0; IPv6 is blocked by omitting
     * allowFamily(AF_INET6) when building the VpnService interface).
     */
    static List<String> loadAllowedIps(Context ctx, boolean bypassIran) {
        List<String> excluded = loadExcludedCidrs(ctx, bypassIran);
        if (excluded.isEmpty()) return Collections.singletonList("0.0.0.0/0");
        return excludeCidrs(excluded);
    }

    private static Http.Response getWithRedirects(String url, String proxyHost, int proxyPort, int timeoutMs) throws IOException {
        String current = url;
        for (int hop = 0; hop < 4; hop++) {
            if (!current.startsWith("https://")) throw new IOException("refusing non-HTTPS redirect");
            Map<String, String> h = Collections.singletonMap("Accept", "application/vnd.github+json");
            Http.Response r = Http.request("GET", current, h, null, proxyHost, proxyPort, timeoutMs);
            if (r.status == 301 || r.status == 302 || r.status == 303 || r.status == 307 || r.status == 308) {
                String loc = r.headers.get("location");
                if (loc == null || loc.isEmpty()) throw new IOException("redirect missing Location header");
                current = loc;
                continue;
            }
            return r;
        }
        throw new IOException("too many redirects fetching geo rules");
    }

    /** Downloads latest amnezia-ir-ipv4.json and saves atomically. Returns CIDR count. */
    static int downloadLatest(Context ctx, String proxyHost, int proxyPort) throws IOException {
        Http.Response meta = getWithRedirects(LATEST_API, proxyHost, proxyPort, 20_000);
        if (meta.status != 200) throw new IOException("GitHub API HTTP " + meta.status);
        String downloadUrl = null;
        try {
            JSONObject rel = new JSONObject(new String(meta.body, StandardCharsets.UTF_8));
            JSONArray assets = rel.optJSONArray("assets");
            if (assets != null) {
                for (int i = 0; i < assets.length(); i++) {
                    JSONObject a = assets.optJSONObject(i);
                    if (a != null && ASSET_NAME.equals(a.optString("name", ""))) {
                        downloadUrl = a.optString("browser_download_url", "");
                        break;
                    }
                }
            }
        } catch (Exception e) {
            throw new IOException("failed to parse GitHub release metadata");
        }
        if (downloadUrl == null || !downloadUrl.startsWith("https://")) {
            throw new IOException("missing " + ASSET_NAME + " in latest release");
        }
        Http.Response dataResp = getWithRedirects(downloadUrl, proxyHost, proxyPort, 30_000);
        if (dataResp.status != 200) throw new IOException("rules download HTTP " + dataResp.status);
        String body = new String(dataResp.body, StandardCharsets.UTF_8);
        List<String> cidrs = parseAmneziaJson(body);
        List<String> validated = validateAndMerge(cidrs);
        File target = rulesFile(ctx);
        File tmp = new File(target.getParentFile(), FILE_NAME + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(dataResp.body);
        }
        if (target.exists() && !target.delete()) {
            throw new IOException("cannot replace existing geo rules file");
        }
        if (!tmp.renameTo(target)) {
            tmp.delete();
            throw new IOException("cannot finalize geo rules file");
        }
        Prefs p = new Prefs(ctx);
        p.setGeoRulesMeta(validated.size(), System.currentTimeMillis());
        Logx.i(TAG, "updated Iran geo rules: raw=" + cidrs.size() + " merged=" + validated.size());
        return validated.size();
    }
}
