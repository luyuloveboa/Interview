package kycverify.fu2;

import java.util.*;

/**
 * Part 4 on top of Parts 1-3: the business name and the profile name must be similar.
 * Each name becomes a set of upper-cased letter/digit tokens without legal or filler words;
 * they match when both sets are non-empty and the shared tokens are at least half of the
 * smaller set (exactly half passes).
 */
public final class KycVerifier {
    public static final int FIELDS = 6;
    public static final int NAME = 0, PROFILE_NAME = 1, FULL_DESCRIPTOR = 2,
            SHORT_DESCRIPTOR = 3, URL = 4, PRODUCT_DESCRIPTION = 5;
    public static final int MIN_DESCRIPTOR = 5, MAX_DESCRIPTOR = 31;

    // the prompt's five generic descriptors; compared as whole values, ignoring case
    public static final List<String> DEFAULT_GENERIC =
            List.of("online store", "ecommerce", "retail", "shop", "general merchandise");

    private final Set<String> generic = new HashSet<>();            // lower-cased, space-normalised
    private final List<List<String>> forbidden = new ArrayList<>(); // each phrase as word tokens

    // [FU2 NEW] legal suffixes and filler words that say nothing about who the business is
    public static final Set<String> IGNORED =
            Set.of("THE", "INC", "LLC", "LTD", "CORP", "COMPANY", "CO");

    public KycVerifier() { this(DEFAULT_GENERIC, List.of()); }


    public KycVerifier(Collection<String> genericDescriptors, Collection<String> forbiddenPhrases) {
        for (String g : genericDescriptors) generic.add(normalise(g));
        for (String p : forbiddenPhrases) {
            List<String> t = words(p);
            if (t.isEmpty()) throw new IllegalArgumentException("empty forbidden phrase");
            forbidden.add(t);
        }
    }

    public List<String> validateBusinesses(String csv) {
        List<String> out = new ArrayList<>();
        if (csv == null) return out;
        String[] lines = csv.split("\r?\n", -1);
        int last = lines.length - 1;
        while (last >= 1 && lines[last].trim().isEmpty()) last--;
        for (int i = 1; i <= last; i++) {
            String[] f = parse(lines[i]);
            out.add(format(f[NAME], check(f)));
        }
        return out;
    }

    static String[] parse(String line) {
        String[] raw = line.split(",", -1);
        String[] f = new String[FIELDS];
        for (int i = 0; i < FIELDS; i++) f[i] = i < raw.length ? raw[i].trim() : null;
        if (raw.length > FIELDS) f[FIELDS - 1] = null;
        if (f[NAME] == null) f[NAME] = "";
        return f;
    }

    String check(String[] f) {
        for (String v : f) if (v == null || v.isEmpty()) return "MISSING_FIELD";
        int len = f[FULL_DESCRIPTOR].length();
        if (len < MIN_DESCRIPTOR || len > MAX_DESCRIPTOR) return "INVALID_DESCRIPTOR_LENGTH";
        if (generic.contains(normalise(f[FULL_DESCRIPTOR]))) return "GENERIC_DESCRIPTOR";
        if (containsPhrase(words(f[PRODUCT_DESCRIPTION]), forbidden)) return "FORBIDDEN_DESCRIPTION";
        if (!namesMatch(f[NAME], f[PROFILE_NAME])) return "NAME_MISMATCH";                          // [FU2 NEW]
        return "OK";
    }

    // "Online   Store" == "online store"; "online store pro" is not generic
    static String normalise(String s) { return s.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT); }

    // maximal runs of ASCII letters/digits, lower-cased
    static List<String> words(String s) {
        List<String> t = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (int i = 0; i <= s.length(); i++) {
            char c = i < s.length() ? s.charAt(i) : ' ';
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')) {
                cur.append(Character.toLowerCase(c));
            } else if (cur.length() > 0) { t.add(cur.toString()); cur.setLength(0); }
        }
        return t;
    }

    // whole-word match: "loan" hits "Loan offers" but not "Sloane Studio"
    static boolean containsPhrase(List<String> text, List<List<String>> phrases) {
        for (List<String> p : phrases)
            for (int i = 0; i + p.size() <= text.size(); i++)
                if (text.subList(i, i + p.size()).equals(p)) return true;
        return false;
    }

    // [FU2 NEW]
    static Set<String> nameTokens(String name) {
        Set<String> t = new HashSet<>();
        for (String w : words(name)) {
            String u = w.toUpperCase(Locale.ROOT);
            if (!IGNORED.contains(u)) t.add(u);
        }
        return t;
    }

    // [FU2 NEW] shared * 2 >= min size, so "exactly half" passes without floating point
    static boolean namesMatch(String a, String b) {
        Set<String> x = nameTokens(a), y = nameTokens(b);
        if (x.isEmpty() || y.isEmpty()) return false;
        Set<String> small = x.size() <= y.size() ? x : y, big = small == x ? y : x;
        int shared = 0;
        for (String t : small) if (big.contains(t)) shared++;
        return 2 * shared >= small.size();
    }

    static String format(String name, String code) {
        return ("OK".equals(code) ? "VERIFIED: " : "NOT VERIFIED: ") + name + " | " + code;
    }
}
