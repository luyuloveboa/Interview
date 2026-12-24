package kycverify.base;

import java.util.ArrayList;
import java.util.List;

/**
 * Stripe KYC business verification, Parts 1-2.
 *
 * Input is a CSV string: a header line, then one business per line with six fields
 * (business_name, business_profile_name, full_statement_descriptor,
 * short_statement_descriptor, url, product_description). No field contains a comma.
 * Output is one line per record, in input order, reporting only the first failed check:
 *   "VERIFIED: <name> | OK"  or  "NOT VERIFIED: <name> | <REASON>".
 */
public final class KycVerifier {
    public static final int FIELDS = 6;
    public static final int NAME = 0, PROFILE_NAME = 1, FULL_DESCRIPTOR = 2,
            SHORT_DESCRIPTOR = 3, URL = 4, PRODUCT_DESCRIPTION = 5;
    public static final int MIN_DESCRIPTOR = 5, MAX_DESCRIPTOR = 31;

    public List<String> validateBusinesses(String csv) {
        List<String> out = new ArrayList<>();
        if (csv == null) return out;
        String[] lines = csv.split("\r?\n", -1);
        int last = lines.length - 1;
        while (last >= 1 && lines[last].trim().isEmpty()) last--;   // trailing blank lines are ignored
        for (int i = 1; i <= last; i++) {                           // line 0 is the header
            String[] f = parse(lines[i]);
            out.add(format(f[NAME], check(f)));
        }
        return out;
    }

    /** Splits and trims; a row with the wrong number of fields gets null fields (fails MISSING_FIELD). */
    static String[] parse(String line) {
        String[] raw = line.split(",", -1);
        String[] f = new String[FIELDS];
        for (int i = 0; i < FIELDS; i++) f[i] = i < raw.length ? raw[i].trim() : null;
        if (raw.length > FIELDS) f[FIELDS - 1] = null;              // extra columns: malformed row
        if (f[NAME] == null) f[NAME] = "";
        return f;
    }

    /** Returns the first failure code, or "OK". */
    String check(String[] f) {
        for (String v : f) if (v == null || v.isEmpty()) return "MISSING_FIELD";
        int len = f[FULL_DESCRIPTOR].length();                      // already trimmed
        if (len < MIN_DESCRIPTOR || len > MAX_DESCRIPTOR) return "INVALID_DESCRIPTOR_LENGTH";
        return "OK";
    }

    static String format(String name, String code) {
        return ("OK".equals(code) ? "VERIFIED: " : "NOT VERIFIED: ") + name + " | " + code;
    }
}
