package sourcetag.base;

import java.util.*;

/**
 * Source Tagging, base: wrap every place in the paragraph where any source phrase appears in
 * <mark>...</mark>. Overlapping or touching matches become one tag, so the output never nests.
 * The base assumes plain text without '<' or '&' (escaping comes in FU1).
 */
public final class SourceTagger {
    private SourceTagger() {}

    public static String tag(String text, List<String> phrases) {
        if (text == null || phrases == null) throw new IllegalArgumentException("null input");
        int n = text.length();
        int[] diff = new int[n + 1];                    // +1 at match start, -1 at match end
        for (String p : phrases) {
            if (p == null || p.isEmpty()) throw new IllegalArgumentException("empty phrase");
            for (int i = text.indexOf(p); i >= 0; i = text.indexOf(p, i + 1)) {   // i + 1: overlapping matches too
                if (splitsPair(text, i) || splitsPair(text, i + p.length())) continue;   // never cut an emoji in half
                diff[i]++;
                diff[i + p.length()]--;
            }
        }
        StringBuilder out = new StringBuilder(n + 16);
        boolean open = false;
        int depth = 0;
        for (int i = 0; i < n; i++) {
            depth += diff[i];
            boolean covered = depth > 0;
            if (covered && !open) { out.append("<mark>"); open = true; }
            if (!covered && open) { out.append("</mark>"); open = false; }   // touching spans never close here
            out.append(text.charAt(i));
        }
        if (open) out.append("</mark>");
        return out.toString();
    }

    /** True if position i (0 < i < n) falls between the two halves of a surrogate pair. */
    static boolean splitsPair(String t, int i) {
        return i > 0 && i < t.length() && Character.isHighSurrogate(t.charAt(i - 1)) && Character.isLowSurrogate(t.charAt(i));
    }
}
