package io.github.phnx28.veilbridge;

import java.text.Normalizer;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Curated bridge option labels and pure location/flag helpers. */
final class Modes {
    private Modes() {}

    static final String[] MODE_KEYS = {"h2", "h3", "auto"};
    static final String[] MODE_LABELS = {
            "HTTP/2 (TCP 443)",
            "HTTP/3 (QUIC)",
            "Auto (H2 / H3)"};
    static final String[] MODE_SHORT = {"H2", "H3", "Auto"};

    static final String[] SCAN_KEYS = {"balanced", "turbo", "verified", "thorough"};
    static final String[] SCAN_LABELS = {
            "Balanced",
            "Turbo",
            "Verified",
            "Thorough"};

    static final String[] NOIZE_KEYS = {"", "off", "light", "firewall", "balanced", "gfw", "aggressive"};
    static final String[] NOIZE_LABELS = {
            "Auto", "Off", "Light", "Firewall", "Balanced", "GFW", "Aggressive"};

    static final String[] SNI_KEYS = {
            "www.chatgpt.com", "chatgpt.com", "www.cloudflare.com", "speed.cloudflare.com", "cdnjs.cloudflare.com"};
    static final String[] SNI_LABELS = {
            "www.chatgpt.com", "chatgpt.com", "www.cloudflare.com",
            "speed.cloudflare.com", "cdnjs.cloudflare.com"};

    static final String[] EXIT_KEYS = {"", "DE", "NL", "GB", "FI", "SE", "FR", "US"};
    static final String[] EXIT_LABELS = {
            "Auto", "Germany (DE)", "Netherlands (NL)",
            "United Kingdom (GB)", "Finland (FI)", "Sweden (SE)", "France (FR)", "United States (US)"};

    private static final Set<String> ISO_CODES = new HashSet<>(Arrays.asList(Locale.getISOCountries()));
    private static final Map<String, String> COUNTRY_ALIASES = new HashMap<>();
    private static final Map<String, String> NORMALIZED_NAMES = new HashMap<>();
    private static final Map<String, String> COMPACT_NAMES = new HashMap<>();
    private static final Map<String, String> EXACT_NAMES = new HashMap<>();
    private static final Set<String> AMBIGUOUS_NAMES = new HashSet<>();

    static {
        String[] codes = Locale.getISOCountries();
        Arrays.sort(codes);
        for (String code : codes) {
            registerDisplayName(new Locale("", code).getDisplayCountry(Locale.US), code);
        }
        alias("United States", "US");
        alias("United States of America", "US");
        alias("USA", "US");
        alias("U.S.A.", "US");
        alias("America", "US");
        alias("United Kingdom", "GB");
        alias("UK", "GB");
        alias("U.K.", "GB");
        alias("Great Britain", "GB");
        alias("Britain", "GB");
        alias("England", "GB");
        alias("Scotland", "GB");
        alias("Wales", "GB");
        alias("Northern Ireland", "GB");
        alias("South Korea", "KR");
        alias("Republic of Korea", "KR");
        alias("Korea Republic", "KR");
        alias("ROK", "KR");
        alias("North Korea", "KP");
        alias("DPRK", "KP");
        alias("Congo - Kinshasa", "CD");
        alias("Congo - Brazzaville", "CG");
        alias("United Arab Emirates", "AE");
        alias("UAE", "AE");
        alias("U.A.E.", "AE");
        alias("Emirates", "AE");
        alias("Algeria", "DZ");
        alias("Germany", "DE");
        alias("Deutschland", "DE");
        alias("Netherlands", "NL");
        alias("Holland", "NL");
        alias("Czech Republic", "CZ");
        alias("Czechia", "CZ");
        alias("Russia", "RU");
        alias("Russian Federation", "RU");
        alias("Vietnam", "VN");
        alias("Viet Nam", "VN");
        alias("Spain", "ES");
        alias("Espana", "ES");
    }

    /** Display names are mapped once; a name shared by two codes stays unknown unless an alias pins it. */
    private static void registerDisplayName(String name, String code) {
        String normalized = normalizeName(name);
        if (normalized.isEmpty()) return;
        putGeneric(NORMALIZED_NAMES, normalized, code);
        putGeneric(COMPACT_NAMES, normalized.replace(" ", ""), code);
        putGeneric(EXACT_NAMES, name.trim().toLowerCase(Locale.US), code);
    }

    private static void putGeneric(Map<String, String> map, String key, String code) {
        if (key.isEmpty() || AMBIGUOUS_NAMES.contains(key)) return;
        String existing = map.get(key);
        if (existing == null) {
            map.put(key, code);
        } else if (!existing.equals(code)) {
            map.remove(key);
            AMBIGUOUS_NAMES.add(key);
        }
    }

    private static void alias(String name, String code) {
        String key = normalizeName(name);
        COUNTRY_ALIASES.put(key, code);
        COUNTRY_ALIASES.put(key.replace(" ", ""), code);
        EXACT_NAMES.put(name.trim().toLowerCase(Locale.US), code);
    }

    private static String normalizeName(String value) {
        if (value == null) return "";
        String decomposed = Normalizer.normalize(value.trim().toLowerCase(Locale.US), Normalizer.Form.NFD);
        StringBuilder result = new StringBuilder();
        boolean separator = false;
        for (int i = 0; i < decomposed.length(); i++) {
            char c = decomposed.charAt(i);
            int type = Character.getType(c);
            if (type == Character.NON_SPACING_MARK || type == Character.COMBINING_SPACING_MARK
                    || type == Character.ENCLOSING_MARK) continue;
            boolean letterOrDigit = c >= 'a' && c <= 'z' || c >= '0' && c <= '9';
            if (letterOrDigit) {
                if (separator && result.length() > 0) result.append(' ');
                result.append(c);
                separator = false;
            } else {
                separator = true;
            }
        }
        return result.toString().trim();
    }

    private static String normalizeCode(String code) {
        if (code == null) return "";
        String normalized = code.trim().toUpperCase(Locale.US);
        return "UK".equals(normalized) ? "GB" : normalized;
    }

    static boolean isIsoCountryCode(String code) {
        return ISO_CODES.contains(normalizeCode(code));
    }

    private static String codeForCountryName(String value) {
        String normalized = normalizeName(value);
        if (normalized.isEmpty()) return "";
        String alias = COUNTRY_ALIASES.get(normalized);
        if (alias == null) alias = COUNTRY_ALIASES.get(normalized.replace(" ", ""));
        if (alias != null) return alias;
        String code = NORMALIZED_NAMES.get(normalized);
        if (code == null) code = COMPACT_NAMES.get(normalized.replace(" ", ""));
        if (code != null) return code;
        String compact = normalized.replace(" ", "");
        if (compact.length() == 2) {
            String upper = compact.toUpperCase(Locale.US);
            if (isIsoCountryCode(upper)) return normalizeCode(upper);
        }
        return "";
    }

    /** Raw names match only validated ISO codes or exact country names, never normalized hostname shapes. */
    private static String codeForRawName(String rawName) {
        if (rawName == null) return "";
        String trimmed = rawName.trim();
        if (trimmed.isEmpty()) return "";
        String code = normalizeCode(trimmed);
        if (code.length() == 2 && isIsoCountryCode(code)) return code;
        String exact = EXACT_NAMES.get(trimmed.toLowerCase(Locale.US));
        return exact == null ? "" : exact;
    }

    private static String compactName(String value) {
        return normalizeName(value).replace(" ", "");
    }

    private static boolean isAutomatic(String value) {
        String normalized = compactName(value);
        return normalized.equals("auto") || normalized.equals("automatic") || normalized.equals("best");
    }

    private static String countryFromDescription(String description, String[] split) {
        if (description == null || description.trim().isEmpty() || isAutomatic(description)) return "";
        return codeForCountryName(split[0]);
    }

    /**
     * Resolves a location from its human description, never from hostname tokens.
     * The raw name is considered only as a validated ISO code or an exact country name.
     * Returns a validated ISO alpha-2 code, or empty when the location is unknown.
     */
    static String countryCode(String rawName, String label) {
        return countryCode(rawName, label, splitLocation(label));
    }

    static String countryCode(String rawName, String label, String[] split) {
        if (isAutomatic(label)) return "";
        String fromLabel = countryFromDescription(label, split);
        if (!fromLabel.isEmpty()) return fromLabel;
        if (isAutomatic(rawName)) return "";
        return codeForRawName(rawName);
    }

    static String locationBadge(String rawName, String label) {
        return locationBadge(rawName, label, splitLocation(label));
    }

    static String locationBadge(String rawName, String label, String[] split) {
        boolean labelEmpty = label == null || label.trim().isEmpty();
        boolean rawEmpty = rawName == null || rawName.trim().isEmpty();
        if (labelEmpty && rawEmpty) return "AUTO";
        if (isAutomatic(label)) return "AUTO";
        return countryFlag(countryCode(rawName, label, split));
    }

    private static int indexOf(String[] arr, String v) {
        for (int i = 0; i < arr.length; i++) if (arr[i].equals(v)) return i;
        return 0;
    }

    static int modeIndex(String key) { return indexOf(MODE_KEYS, key); }
    static int scanIndex(String key) { return indexOf(SCAN_KEYS, key); }
    static int noizeIndex(String key) { return indexOf(NOIZE_KEYS, key == null ? "" : key); }
    static int sniIndex(String key) { return indexOf(SNI_KEYS, key); }
    static int exitIndex(String key) { return indexOf(EXIT_KEYS, key == null ? "" : key); }

    static String modeShort(String key) {
        if ("h3".equals(key)) return "H3";
        if ("auto".equals(key)) return "Auto";
        return "H2";
    }

    static String modeSummary(String mode, String scan) {
        return "Bridge: " + MODE_LABELS[modeIndex(mode)] + " · " + scanLabel(scan);
    }

    static String scanLabel(String scan) {
        switch (scan == null ? "balanced" : scan) {
            case "turbo": return "Turbo";
            case "verified": return "Verified";
            case "thorough": return "Thorough";
            default: return "Balanced";
        }
    }

    private static boolean isDash(char c) {
        return c == '-' || c == '–' || c == '—';
    }

    private static String collapseSpaces(String value) {
        StringBuilder result = new StringBuilder();
        boolean space = false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isWhitespace(c)) {
                space = true;
            } else {
                if (space && result.length() > 0) result.append(' ');
                result.append(c);
                space = false;
            }
        }
        return result.toString().trim();
    }

    private static String cleanCity(String value) {
        return collapseSpaces(value.replace("-", " · ")
                .replace("–", " · ").replace("—", " · "));
    }

    private static int spacedDelimiter(String value) {
        for (int i = 1; i < value.length() - 1; i++) {
            if (isDash(value.charAt(i)) && Character.isWhitespace(value.charAt(i - 1))
                    && Character.isWhitespace(value.charAt(i + 1))) return i;
        }
        return -1;
    }

    /** Splits spaced, comma-separated, and country-prefixed unspaced locations. */
    static String[] splitLocation(String desc) {
        if (desc == null) return new String[]{"", ""};
        String t = desc.trim();
        if (t.isEmpty()) return new String[]{"", ""};
        // A description that is itself a country name keeps its own delimiters.
        if (!codeForCountryName(t).isEmpty()) return new String[]{t, ""};
        // The longest validated country prefix wins over any delimiter position.
        int delimiter = -1;
        for (int i = 1; i < t.length() - 1; i++) {
            char c = t.charAt(i);
            if (!isDash(c) && c != ',') continue;
            String candidate = t.substring(0, i).trim();
            if (isDash(c)) {
                boolean spaced = Character.isWhitespace(t.charAt(i - 1)) && Character.isWhitespace(t.charAt(i + 1));
                // An unspaced two-letter prefix is a hostname token, not enough evidence for a flag.
                if (!spaced && compactName(candidate).length() <= 2) continue;
            }
            if (!codeForCountryName(candidate).isEmpty()) delimiter = i;
        }
        if (delimiter > 0) {
            String city = t.substring(delimiter + 1).trim();
            if (isDash(t.charAt(delimiter))) city = cleanCity(city);
            return new String[]{t.substring(0, delimiter).trim(), city};
        }
        int spaced = spacedDelimiter(t);
        if (spaced > 0) {
            return new String[]{t.substring(0, spaced).trim(), cleanCity(t.substring(spaced + 1))};
        }
        int comma = t.indexOf(',');
        if (comma > 0 && comma < t.length() - 1) {
            return new String[]{t.substring(0, comma).trim(), t.substring(comma + 1).trim()};
        }
        return new String[]{t, ""};
    }

    /** Converts a validated ISO code to regional indicators, retaining UK as a GB alias. */
    static String countryFlag(String code) {
        String normalized = normalizeCode(code);
        if (!isIsoCountryCode(normalized)) return "";
        char c1 = normalized.charAt(0);
        char c2 = normalized.charAt(1);
        return new String(Character.toChars(0x1F1E6 + (c1 - 'A')))
                + new String(Character.toChars(0x1F1E6 + (c2 - 'A')));
    }
}
