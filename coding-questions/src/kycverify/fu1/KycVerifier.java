package kycverify.fu1;

import java.util.*;

/**
 * Part 3 on top of Parts 1-2: generic statement descriptors are blocked, and the product
 * description must not contain a forbidden word or phrase.
 */
public final class KycVerifier {
    public static final int FIELDS = 6;
    public static final int NAME = 0, PROFILE_NAME = 1, FULL_DESCRIPTOR = 2,
            SHORT_DESCRIPTOR = 3, URL = 4, PRODUCT_DESCRIPTION = 5;
    public static final int MIN_DESCRIPTOR = 5, MAX_DESCRIPTOR = 31;

    // [FU1 NEW] the prompt's five generic descriptors; compared as whole values, ignoring case
    public static final List<String> DEFAULT_GENERIC =
            List.of("online store", "ecommerce", "retail", "shop", "general merchandise");

    private final Set<String> generic = new HashSet<>();            // [FU1 NEW] lower-cased, space-normalised
    private final List<List<String>> forbidden = new ArrayList<>(); // [FU1 NEW] each phrase as word tokens

    public KycVerifier() { this(DEFAULT_GENERIC, List.of()); }

    // [FU1 NEW]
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
        if (generic.contains(normalise(f[FULL_DESCRIPTOR]))) return "GENERIC_DESCRIPTOR";            // [FU1 NEW]
        if (containsPhrase(words(f[PRODUCT_DESCRIPTION]), forbidden)) return "FORBIDDEN_DESCRIPTION"; // [FU1 NEW]
        return "OK";
    }

    // [FU1 NEW] "Online   Store" == "online store"; "online store pro" is not generic
    static String normalise(String s) { return s.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT); }

    // [FU1 NEW] maximal runs of ASCII letters/digits, lower-cased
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

    // [FU1 NEW] whole-word match: "loan" hits "Loan offers" but not "Sloane Studio"
    static boolean containsPhrase(List<String> text, List<List<String>> phrases) {
        for (List<String> p : phrases)
            for (int i = 0; i + p.size() <= text.size(); i++)
                if (text.subList(i, i + p.size()).equals(p)) return true;
        return false;
    }

    static String format(String name, String code) {
        return ("OK".equals(code) ? "VERIFIED: " : "NOT VERIFIED: ") + name + " | " + code;
    }
}
