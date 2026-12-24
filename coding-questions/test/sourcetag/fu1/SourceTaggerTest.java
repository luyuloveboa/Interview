package sourcetag.fu1;

import testutil.Check;
import java.util.*;
import sourcetag.fu1.SourceTagger.Source;
import static sourcetag.SourceTagSuite.*;

public final class SourceTaggerTest {
    public static void main(String[] args) { run(); }

    static Source src(String id, String... q) { return new Source(id, List.of(q)); }

    public static void run() {
        Check.section("Source tagging FU1");
        Check.eq("fu1: two sources, crossing spans split into pieces", () -> SourceTagger.tag("abcdef",
                List.of(src("s1", "abcd"), src("s2", "cdef"))),
                "<cite src=\"s1\">ab</cite><cite src=\"s1,s2\">cd</cite><cite src=\"s2\">ef</cite>");
        Check.eq("fu1: nested span", () -> SourceTagger.tag("abcdef", List.of(src("s1", "abcdef"), src("s2", "cd"))),
                "<cite src=\"s1\">ab</cite><cite src=\"s1,s2\">cd</cite><cite src=\"s1\">ef</cite>");
        Check.eq("fu1: ids listed in input order", () -> SourceTagger.tag("xy", List.of(src("z", "xy"), src("a", "xy"))),
                "<cite src=\"z,a\">xy</cite>");
        Check.eq("fu1: same source touching quotes merge", () -> SourceTagger.tag("abcd", List.of(src("s", "ab", "cd"))),
                "<cite src=\"s\">abcd</cite>");
        Check.eq("fu1: different sources touching stay separate", () -> SourceTagger.tag("abcd", List.of(src("s", "ab"), src("t", "cd"))),
                "<cite src=\"s\">ab</cite><cite src=\"t\">cd</cite>");
        Check.eq("fu1: escapes text, matches raw text", () -> SourceTagger.tag("a<b & \"c\"", List.of(src("s", "<b &"))),
                "a<cite src=\"s\">&lt;b &amp;</cite> &quot;c&quot;");
        Check.eq("fu1: source with no match is ignored", () -> SourceTagger.tag("abc", List.of(src("s", "zz"))), "abc");
        Check.eq("fu1: no sources", () -> SourceTagger.tag("a&b", List.of()), "a&amp;b");
        Check.eq("fu1: duplicate id rejected", () -> thrown(() -> SourceTagger.tag("a", List.of(src("s", "a"), src("s", "a")))),
                "IllegalArgumentException");
        Check.eq("fu1: id that would break the attribute rejected", () -> thrown(() -> src("a\"b", "x")), "IllegalArgumentException");
        Check.eq("fu1: empty quote rejected", () -> thrown(() -> SourceTagger.tag("a", List.of(src("s", "")))), "IllegalArgumentException");
        Check.eq("fu1: emoji not split", () -> SourceTagger.tag("x\uD83D\uDE00y", List.of(src("s", "\uDE00y"))), "x\uD83D\uDE00y");
        Check.eq("fu1: control character rejected", () -> thrown(() -> SourceTagger.tag("a\u0000", List.of())), "IllegalArgumentException");
        Check.eq("fu1: null source rejected", () -> thrown(() -> SourceTagger.tag("a", Arrays.asList(src("s", "a"), null))), "IllegalArgumentException");
        Check.eq("fu1: null quote rejected", () -> thrown(() -> new Source("s", Arrays.asList((String) null))), "IllegalArgumentException");
        Check.eq("fu1: parses as XML", () -> {
            try {
                String x = SourceTagger.tag("a<b & c \"d\" > e", List.of(src("s1", "<b & c"), src("s2", "c \"d")));
                javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder()
                        .parse(new org.xml.sax.InputSource(new java.io.StringReader("<r>" + x + "</r>")));
                return "ok";
            } catch (Exception e) { return e.toString(); } }, "ok");
        Check.eq("fu1: random vs brute (labels, text, minimal tags)", () -> {
            Random r = new Random(5);
            for (int t = 0; t < 500; t++) {
                String text = randomText(r, r.nextInt(30));
                int k = r.nextInt(4);
                List<Source> srcs = new ArrayList<>();
                List<Map.Entry<String, List<String>>> plain = new ArrayList<>();
                for (int s = 0; s < k; s++) {
                    List<String> qs = randomQuotes(r, text);
                    srcs.add(new Source("s" + s, qs));
                    plain.add(Map.entry("s" + s, qs));
                }
                String got = SourceTagger.tag(text, srcs);
                Parsed p = parse(got);
                if (!p.text.toString().equals(text)) return "text changed: " + got;
                String[][] want = brute(text, List.of(plain));
                for (int i = 0; i < text.length(); i++) {
                    List<String> exp = want[i][0] == null ? List.of() : List.of("cite=" + want[i][0]);
                    if (!p.stacks.get(i).equals(exp)) return "char " + i + " of " + text + " got " + p.stacks.get(i) + " want " + exp;
                }
                int pieces = 0;                                     // one tag per maximal run of equal labels
                for (int i = 0; i < text.length(); i++)
                    if (want[i][0] != null && (i == 0 || !want[i][0].equals(want[i - 1][0]))) pieces++;
                if (p.opens.size() != pieces) return "tags " + p.opens.size() + " want " + pieces + ": " + got;
            }
            return "ok"; }, "ok");
    }
}
