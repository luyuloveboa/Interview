package sourcetag.base;

import testutil.Check;
import java.util.*;
import static sourcetag.SourceTagSuite.*;

public final class SourceTaggerTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        Check.section("Source tagging base");
        Check.eq("base: one match", () -> SourceTagger.tag("the court held that", List.of("court held")),
                "the <mark>court held</mark> that");
        Check.eq("base: overlapping matches merge", () -> SourceTagger.tag("abcxyz", List.of("abc", "bcx")),
                "<mark>abcx</mark>yz");
        Check.eq("base: touching matches merge", () -> SourceTagger.tag("aaabbcc", List.of("aaa", "bb")),
                "<mark>aaabb</mark>cc");
        Check.eq("base: self-overlapping occurrences", () -> SourceTagger.tag("aaaa", List.of("aa")), "<mark>aaaa</mark>");
        Check.eq("base: separate matches", () -> SourceTagger.tag("x a x a x", List.of("a")),
                "x <mark>a</mark> x <mark>a</mark> x");
        Check.eq("base: no match", () -> SourceTagger.tag("hello", List.of("zz")), "hello");
        Check.eq("base: whole text", () -> SourceTagger.tag("abc", List.of("abc")), "<mark>abc</mark>");
        Check.eq("base: phrase longer than text", () -> SourceTagger.tag("ab", List.of("abc")), "ab");
        Check.eq("base: empty text", () -> SourceTagger.tag("", List.of("a")), "");
        Check.eq("base: case sensitive", () -> SourceTagger.tag("Court court", List.of("court")), "Court <mark>court</mark>");
        Check.eq("base: duplicate phrases fine", () -> SourceTagger.tag("ab", List.of("a", "a")), "<mark>a</mark>b");
        Check.eq("base: emoji not split", () -> SourceTagger.tag("a\uD83D\uDE00", List.of("a\uD83D")), "a\uD83D\uDE00");
        Check.eq("base: empty phrase rejected", () -> thrown(() -> SourceTagger.tag("ab", List.of(""))), "IllegalArgumentException");
        Check.eq("base: null text rejected", () -> thrown(() -> SourceTagger.tag(null, List.of("a"))), "IllegalArgumentException");
        Check.eq("base: random vs brute", () -> {
            Random r = new Random(11);
            for (int t = 0; t < 400; t++) {
                String text = randomText(r, r.nextInt(25)).replace("<", "c").replace("&", "d").replace("\"", "e");
                List<String> qs = randomQuotes(r, text);
                String got = SourceTagger.tag(text, qs);
                String[][] want = brute(text, List.of(List.of(Map.entry("m", qs))));
                StringBuilder exp = new StringBuilder();
                for (int i = 0; i < text.length(); i++) {
                    boolean c = want[i][0] != null, before = i > 0 && want[i - 1][0] != null;
                    if (c && !before) exp.append("<mark>");
                    if (!c && before) exp.append("</mark>");
                    exp.append(text.charAt(i));
                }
                if (text.length() > 0 && want[text.length() - 1][0] != null) exp.append("</mark>");
                if (!exp.toString().equals(got)) return text + " " + qs + " -> " + got + " want " + exp;
            }
            return "ok"; }, "ok");
    }
}
