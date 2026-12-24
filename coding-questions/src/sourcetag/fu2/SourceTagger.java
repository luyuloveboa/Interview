package sourcetag.fu2;

import java.util.*;

/**
 * Source Tagging, FU2: tagging runs in phases (for example phase 1 cites sources, phase 2 marks
 * defined terms). Each phase matches against the plain paragraph, never against markup a
 * previous phase added, and the final output is one well-formed XML string:
 *   - an earlier phase's tags are always outside a later phase's tags;
 *   - when a later span crosses an earlier tag's edge, the later span is split there;
 *   - inside one phase, pieces are labelled by their covering sources, as in FU1.
 *
 * [FU2 CHANGED] The text is no longer rewritten after each phase. Phases only record spans;
 * render() builds the string once. Rewriting the tagged string per phase is the trap: a later
 * quote that crosses an inserted tag no longer matches, and nesting breaks.
 */
public final class SourceTagger {
    public record Source(String id, List<String> quotes) {
        public Source {
            if (id == null || id.isEmpty() || !id.matches("[A-Za-z0-9_.-]+"))
                throw new IllegalArgumentException("bad source id: " + id);
            if (quotes == null) throw new IllegalArgumentException("null quotes");
            for (String q : quotes) if (q == null) throw new IllegalArgumentException("null quote");
            quotes = List.copyOf(quotes);
        }
    }

    /** One labelled piece of one phase: [start, end) covered by exactly the sources in label. */
    record Segment(int start, int end, String label) { }

    private final String text;
    private final List<String> tagNames = new ArrayList<>();                                   // [FU2 NEW]
    private final List<List<Segment>> phases = new ArrayList<>();                              // [FU2 NEW]

    public SourceTagger(String text) {
        if (text == null) throw new IllegalArgumentException("null text");
        checkXmlChars(text);
        this.text = text;
    }

    /** [FU2 NEW] Adds a phase whose spans render as <tagName src="...">. Later phases nest inside. */
    public SourceTagger addPhase(String tagName, List<Source> sources) {
        if (tagName == null || !tagName.matches("[A-Za-z_][A-Za-z0-9_.-]*") || tagName.toLowerCase(Locale.ROOT).startsWith("xml"))
            throw new IllegalArgumentException("bad tag name: " + tagName);
        if (sources == null) throw new IllegalArgumentException("null sources");
        phases.add(segments(text, sources));
        tagNames.add(tagName);
        return this;
    }

    /** FU1's sweep, returning the labelled pieces instead of a string. */
    static List<Segment> segments(String text, List<Source> sources) {
        int n = text.length(), k = sources.size();
        Set<String> seen = new HashSet<>();
        TreeMap<Integer, List<int[]>> edges = new TreeMap<>();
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
        List<Segment> out = new ArrayList<>();
        boolean[] active = new boolean[k];
        int count = 0, pos = 0;
        for (Map.Entry<Integer, List<int[]>> e : edges.entrySet()) {
            int at = e.getKey();
            if (count > 0 && pos < at) out.add(new Segment(pos, at, label(active, sources)));
            for (int[] ev : e.getValue()) { active[ev[0]] = ev[1] > 0; count += ev[1]; }
            pos = at;
        }
        return out;                                       // count is 0 after the last edge (at n)
    }

    private static String label(boolean[] active, List<Source> sources) {
        StringJoiner j = new StringJoiner(",");
        for (int s = 0; s < active.length; s++) if (active[s]) j.add(sources.get(s).id());
        return j.toString();
    }

    /**
     * [FU2 NEW] Cuts the text at every segment edge of every phase. For each piece the wanted open
     * tags are (phase, segment) for each phase covering it, earliest phase first. Tags already open
     * stay open as long as the stack agrees from the bottom; from the first difference up, close
     * and reopen. That is exactly "split the inner span at the outer edge".
     * Cost: O(C log C) to sort the C cuts, plus O(C x P) for the walk, plus the output.
     */
    public String render() {
        int n = text.length(), p = phases.size();
        TreeSet<Integer> cuts = new TreeSet<>(List.of(0, n));
        for (List<Segment> ph : phases) for (Segment s : ph) { cuts.add(s.start()); cuts.add(s.end()); }
        int[] ptr = new int[p];                           // next segment of each phase not yet passed
        Deque<int[]> stack = new ArrayDeque<>();          // {phase, segIndex}, bottom = first element
        StringBuilder out = new StringBuilder(n + 64);
        Integer prev = null;
        for (int cut : cuts) {
            if (prev != null && prev < cut) {
                List<int[]> want = new ArrayList<>();
                for (int ph = 0; ph < p; ph++) {
                    List<Segment> segs = phases.get(ph);
                    while (ptr[ph] < segs.size() && segs.get(ptr[ph]).end() <= prev) ptr[ph]++;
                    if (ptr[ph] < segs.size() && segs.get(ptr[ph]).start() <= prev) want.add(new int[]{ph, ptr[ph]});
                }
                List<int[]> have = new ArrayList<>(stack);
                Collections.reverse(have);                // bottom first
                int common = 0;
                while (common < have.size() && common < want.size()
                        && Arrays.equals(have.get(common), want.get(common))) common++;
                while (stack.size() > common) {
                    int[] top = stack.pop();
                    out.append("</").append(tagNames.get(top[0])).append('>');
                }
                for (int i = common; i < want.size(); i++) {
                    int[] w = want.get(i);
                    out.append('<').append(tagNames.get(w[0])).append(" src=\"")
                       .append(phases.get(w[0]).get(w[1]).label()).append("\">");
                    stack.push(w);
                }
                escape(out, text, prev, cut);
            }
            prev = cut;
        }
        while (!stack.isEmpty()) out.append("</").append(tagNames.get(stack.pop()[0])).append('>');
        return out.toString();
    }

    /** Single-phase shortcut, same output as FU1 with tag name "cite". */
    public static String tag(String text, List<Source> sources) {
        return new SourceTagger(text).addPhase("cite", sources).render();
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

    static void escape(StringBuilder out, String text, int from, int to) {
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
