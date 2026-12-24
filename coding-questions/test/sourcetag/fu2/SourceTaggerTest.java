package sourcetag.fu2;

import testutil.Check;
import java.util.*;
import sourcetag.fu2.SourceTagger.Source;
import static sourcetag.SourceTagSuite.*;

public final class SourceTaggerTest {
    public static void main(String[] args) { run(); }

    static Source src(String id, String... q) { return new Source(id, List.of(q)); }

    public static void run() {
        Check.section("Source tagging FU2");
        Check.eq("fu2: later span crossing an earlier edge is split", () -> new SourceTagger("abcdef")
                .addPhase("cite", List.of(src("s1", "abcd")))
                .addPhase("term", List.of(src("t1", "cdef")))
                .render(),
                "<cite src=\"s1\">ab<term src=\"t1\">cd</term></cite><term src=\"t1\">ef</term>");
        Check.eq("fu2: later span starting before an earlier tag is split too", () -> new SourceTagger("abcdef")
                .addPhase("cite", List.of(src("s1", "cdef")))
                .addPhase("term", List.of(src("t1", "abcd")))
                .render(),
                "<term src=\"t1\">ab</term><cite src=\"s1\"><term src=\"t1\">cd</term>ef</cite>");
        Check.eq("fu2: later span inside earlier one nests without splitting", () -> new SourceTagger("abcdef")
                .addPhase("cite", List.of(src("s1", "abcdef")))
                .addPhase("term", List.of(src("t1", "cd")))
                .render(),
                "<cite src=\"s1\">ab<term src=\"t1\">cd</term>ef</cite>");
        Check.eq("fu2: earlier label change splits the later span", () -> new SourceTagger("abcd")
                .addPhase("cite", List.of(src("s1", "abcd"), src("s2", "cd")))
                .addPhase("term", List.of(src("t", "bc")))
                .render(),
                "<cite src=\"s1\">a<term src=\"t\">b</term></cite><cite src=\"s1,s2\"><term src=\"t\">c</term>d</cite>");
        Check.eq("fu2: later phase matches text that earlier tags cut through", () -> new SourceTagger("the term of art")
                .addPhase("cite", List.of(src("s", "the te")))
                .addPhase("term", List.of(src("d", "term of")))
                .render(),
                "<cite src=\"s\">the <term src=\"d\">te</term></cite><term src=\"d\">rm of</term> art");
        Check.eq("fu2: three phases", () -> new SourceTagger("abc")
                .addPhase("a", List.of(src("x", "abc")))
                .addPhase("b", List.of(src("y", "bc")))
                .addPhase("c", List.of(src("z", "ab")))
                .render(),
                "<a src=\"x\"><c src=\"z\">a</c><b src=\"y\"><c src=\"z\">b</c>c</b></a>");
        Check.eq("fu2: single-phase matches FU1", () -> SourceTagger.tag("a<bcdef",
                List.of(src("s1", "<bcd"), src("s2", "cdef"))),
                sourcetag.fu1.SourceTagger.tag("a<bcdef", List.of(new sourcetag.fu1.SourceTagger.Source("s1", List.of("<bcd")),
                        new sourcetag.fu1.SourceTagger.Source("s2", List.of("cdef")))));
        Check.eq("fu2: no phases -> escaped text", () -> new SourceTagger("a&b").render(), "a&amp;b");
        Check.eq("fu2: empty text", () -> new SourceTagger("").addPhase("x", List.of(src("s", "a"))).render(), "");
        Check.eq("fu2: render twice same output", () -> {
            SourceTagger t = new SourceTagger("abc").addPhase("x", List.of(src("s", "b")));
            return t.render().equals(t.render()); }, true);
        Check.eq("fu2: bad tag name", () -> thrown(() -> new SourceTagger("a").addPhase("1x", List.of())), "IllegalArgumentException");
        Check.eq("fu2: reserved xml tag name", () -> thrown(() -> new SourceTagger("a").addPhase("xmlFoo", List.of())), "IllegalArgumentException");
        Check.eq("fu2: tag name with space", () -> thrown(() -> new SourceTagger("a").addPhase("a b", List.of())), "IllegalArgumentException");
        Check.eq("fu2: duplicate source id within phase", () -> thrown(() -> new SourceTagger("a")
                .addPhase("x", List.of(src("s", "a"), src("s", "a")))), "IllegalArgumentException");
        Check.eq("fu2: same id in two phases is fine", () -> new SourceTagger("a")
                .addPhase("x", List.of(src("s", "a"))).addPhase("y", List.of(src("s", "a"))).render(),
                "<x src=\"s\"><y src=\"s\">a</y></x>");
        Check.eq("fu2: parses as XML", () -> {
            try {
                String x = new SourceTagger("a<b & c \"d\" > e").addPhase("cite", List.of(src("s1", "<b & c")))
                        .addPhase("term", List.of(src("t", "c \"d\" >"))).render();
                javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder()
                        .parse(new org.xml.sax.InputSource(new java.io.StringReader("<r>" + x + "</r>")));
                return "ok";
            } catch (Exception e) { return e.toString(); } }, "ok");
        Check.eq("fu2: random vs brute (well-formed, labels per char, outer phase never split)", () -> {
            Random r = new Random(9);
            for (int t = 0; t < 600; t++) {
                String text = randomText(r, r.nextInt(30));
                int phaseCount = r.nextInt(4);
                SourceTagger tagger = new SourceTagger(text);
                List<List<Map.Entry<String, List<String>>>> plain = new ArrayList<>();
                String[] names = {"p0", "p1", "p2"};
                for (int ph = 0; ph < phaseCount; ph++) {
                    int k = r.nextInt(3);
                    List<Source> srcs = new ArrayList<>();
                    List<Map.Entry<String, List<String>>> pl = new ArrayList<>();
                    for (int s = 0; s < k; s++) {
                        List<String> qs = randomQuotes(r, text);
                        srcs.add(new Source("s" + s, qs));
                        pl.add(Map.entry("s" + s, qs));
                    }
                    tagger.addPhase(names[ph], srcs);
                    plain.add(pl);
                }
                String got = tagger.render();
                Parsed p;
                try { p = parse(got); } catch (IllegalStateException e) { return "malformed " + got + ": " + e.getMessage(); }
                if (!p.text.toString().equals(text)) return "text changed: " + got;
                String[][] want = brute(text, plain);
                for (int i = 0; i < text.length(); i++) {
                    List<String> exp = new ArrayList<>();
                    for (int ph = 0; ph < phaseCount; ph++) if (want[i][ph] != null) exp.add(names[ph] + "=" + want[i][ph]);
                    if (!p.stacks.get(i).equals(exp)) return "char " + i + " got " + p.stacks.get(i) + " want " + exp + " in " + got;
                }
                for (int ph = 0; ph < phaseCount; ph++) {           // phase ph reopens only when it or an outer phase changes
                    int runs = 0;
                    for (int i = 0; i < text.length(); i++) {
                        if (want[i][ph] == null) continue;
                        boolean same = i > 0;
                        for (int q = 0; q <= ph && same; q++) same = Objects.equals(want[i][q], want[i - 1][q]);
                        if (!same) runs++;
                    }
                    String prefix = names[ph] + "=";
                    long opens = p.opens.stream().filter(o -> o.startsWith(prefix)).count();
                    if (opens != runs) return "phase " + ph + " split more than needed: " + got;
                }
            }
            return "ok"; }, "ok");
        Check.eq("fu2: match that would cut an emoji in half is skipped", () -> new SourceTagger("x\uD83D\uDE00y")
                .addPhase("c", List.of(src("s", "\uD83D"), src("t", "\uD83D\uDE00"))).render(),
                "x<c src=\"t\">\uD83D\uDE00</c>y");
        Check.eq("fu2: control character rejected", () -> thrown(() -> new SourceTagger("a\u0001b")), "IllegalArgumentException");
        Check.eq("fu2: lone surrogate rejected", () -> thrown(() -> new SourceTagger("a\uD83Db")), "IllegalArgumentException");
        Check.eq("fu2: tab and newline allowed", () -> new SourceTagger("a\tb\n").render(), "a\tb\n");
        Check.eq("fu2: null quote rejected", () -> thrown(() -> new Source("s", Arrays.asList("a", null))), "IllegalArgumentException");
        Check.eq("fu2: many short sources on a long text are fast", () -> {
            StringBuilder sb = new StringBuilder();
            Random r = new Random(2);
            for (int i = 0; i < 200_000; i++) sb.append((char) ('a' + r.nextInt(26)));
            String text = sb.toString();
            List<Source> srcs = new ArrayList<>();
            for (int i = 0; i < 5000; i++) { int at = r.nextInt(text.length() - 20); srcs.add(src("s" + i, text.substring(at, at + 20))); }
            long t0 = System.nanoTime();
            String out = new SourceTagger(text).addPhase("c", srcs).render();
            return (System.nanoTime() - t0) / 1_000_000 < 1500 && out.length() > text.length(); }, true);
        Check.eq("fu2: large input is fast", () -> {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 200_000; i++) sb.append((char) ('a' + (i * 7) % 5));
            String text = sb.toString();
            long t0 = System.nanoTime();
            String out = new SourceTagger(text).addPhase("c", List.of(src("s", text.substring(10, 20)), src("t", "abc")))
                    .addPhase("d", List.of(src("u", text.substring(100, 105)))).render();
            return (System.nanoTime() - t0) / 1_000_000 < 1500 && out.length() > text.length(); }, true);
    }
}
