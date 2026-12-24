package sourcetag.fu1;

import java.util.*;

/**
 * Source Tagging, FU1: each source has an id and several quotes. The output must say which
 * sources back each part of the text, stay well-formed when spans of different sources cross,
 * and escape the text so it is valid XML.
 *
 * Crossing spans can't nest (<a><b></a></b> is invalid), so the text is cut at every span edge
 * and each piece gets one tag listing all sources that cover it: <cite src="s1,s2">.
 */
public final class SourceTagger {
    private SourceTagger() {}

    public record Source(String id, List<String> quotes) {                                     // [FU1 NEW]
        public Source {
            if (id == null || id.isEmpty() || !id.matches("[A-Za-z0-9_.-]+"))
                throw new IllegalArgumentException("bad source id: " + id);
            if (quotes == null) throw new IllegalArgumentException("null quotes");
            for (String q : quotes) if (q == null) throw new IllegalArgumentException("null quote");
            quotes = List.copyOf(quotes);
        }
    }

    public static String tag(String text, List<Source> sources) {
        if (text == null || sources == null) throw new IllegalArgumentException("null input");
        checkXmlChars(text);
        int n = text.length();
        int k = sources.size();
        Set<String> seen = new HashSet<>();
        // [FU1 NEW] per source: merged match intervals; their edges go into one sorted map
        TreeMap<Integer, List<int[]>> edges = new TreeMap<>();     // pos -> list of {source, +1/-1}
        for (int s = 0; s < k; s++) {
            Source src = sources.get(s);
            if (src == null) throw new IllegalArgumentException("null source");
            if (!seen.add(src.id())) throw new IllegalArgumentException("duplicate source id: " + src.id());
            // [per source] collect match intervals, sort, merge touching ones: O(matches log matches), not O(n)
            List<int[]> spans = new ArrayList<>();
            for (String q : src.quotes()) {
                if (q.isEmpty()) throw new IllegalArgumentException("empty quote");
                for (int i = text.indexOf(q); i >= 0; i = text.indexOf(q, i + 1)) {
                    if (splitsPair(text, i) || splitsPair(text, i + q.length())) continue;
                    spans.add(new int[]{i, i + q.length()});
                }
            }
            spans.sort((a, b) -> Integer.compare(a[0], b[0]));
            int curS = -1, curE = -1;
            for (int[] sp : spans) {
                if (sp[0] <= curE) { curE = Math.max(curE, sp[1]); continue; }
                if (curE > curS) addEdges(edges, s, curS, curE);
                curS = sp[0]; curE = sp[1];
            }
            if (curE > curS) addEdges(edges, s, curS, curE);
        }
        // [FU1 NEW] sweep: between consecutive edges the set of covering sources is constant
        StringBuilder out = new StringBuilder(n + 32);
        boolean[] active = new boolean[k];
        int activeCount = 0;
        int pos = 0;
        for (Map.Entry<Integer, List<int[]>> e : edges.entrySet()) {
            int at = e.getKey();
            emit(out, text, pos, at, active, activeCount, sources);
            for (int[] ev : e.getValue()) {
                active[ev[0]] = ev[1] > 0;
                activeCount += ev[1];
            }
            pos = at;
        }
        emit(out, text, pos, n, active, activeCount, sources);
        return out.toString();
    }

    private static void emit(StringBuilder out, String text, int from, int to, boolean[] active, int count,
                             List<Source> sources) {
        if (from >= to) return;
        if (count == 0) { escape(out, text, from, to); return; }
        StringJoiner ids = new StringJoiner(",");
        for (int s = 0; s < active.length; s++) if (active[s]) ids.add(sources.get(s).id());   // input order
        out.append("<cite src=\"").append(ids).append("\">");
        escape(out, text, from, to);
        out.append("</cite>");
    }

    private static void addEdges(TreeMap<Integer, List<int[]>> edges, int source, int start, int end) {
        edges.computeIfAbsent(start, x -> new ArrayList<>()).add(new int[]{source, 1});
        edges.computeIfAbsent(end, x -> new ArrayList<>()).add(new int[]{source, -1});
    }

    /** True if position i (0 < i < n) falls between the two halves of a surrogate pair. */
    static boolean splitsPair(String t, int i) {
        return i > 0 && i < t.length() && Character.isHighSurrogate(t.charAt(i - 1)) && Character.isLowSurrogate(t.charAt(i));
    }

    /** XML 1.0 can't carry these even escaped, so the text is rejected up front. */
    static void checkXmlChars(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            boolean bad = (c < 0x20 && c != '\t' && c != '\n' && c != '\r') || c == 0xFFFE || c == 0xFFFF
                    || (Character.isHighSurrogate(c) && (i + 1 >= text.length() || !Character.isLowSurrogate(text.charAt(i + 1))))
                    || (Character.isLowSurrogate(c) && (i == 0 || !Character.isHighSurrogate(text.charAt(i - 1))));
            if (bad) throw new IllegalArgumentException("text has a character XML 1.0 cannot hold at " + i);
        }
    }

    static void escape(StringBuilder out, String text, int from, int to) {                    // [FU1 NEW]
        for (int i = from; i < to; i++) {
            char c = text.charAt(i);
            switch (c) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '"' -> out.append("&quot;");
                default -> out.append(c);
            }
        }
    }
}
