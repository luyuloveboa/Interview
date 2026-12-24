package sourcetag;

import java.util.*;

/** Runs the tests of Source Tagging, plus shared helpers: a naive labeller and a strict mini parser. */
public class SourceTagSuite {
    public static void main(String[] args) { run(); }

    public static void run() {
        sourcetag.base.SourceTaggerTest.run();
        sourcetag.fu1.SourceTaggerTest.run();
        sourcetag.fu2.SourceTaggerTest.run();
    }

    public static String thrown(Runnable r) {
        try { r.run(); return "no exception"; } catch (RuntimeException e) { return e.getClass().getSimpleName(); }
    }

    /**
     * Naive answer: for each character and each phase, the comma-joined ids (in input order) of the
     * sources having a quote occurrence that covers the character, or null. O(n * total quote work).
     */
    public static String[][] brute(String text, List<List<Map.Entry<String, List<String>>>> phases) {
        String[][] lab = new String[text.length()][phases.size()];
        for (int ph = 0; ph < phases.size(); ph++) {
            for (int c = 0; c < text.length(); c++) {
                StringJoiner j = new StringJoiner(",");
                for (Map.Entry<String, List<String>> src : phases.get(ph)) {
                    boolean cov = false;
                    for (String q : src.getValue())
                        for (int st = Math.max(0, c - q.length() + 1); st <= c && !cov; st++)
                            if (text.startsWith(q, st)) cov = true;
                    if (cov) j.add(src.getKey());
                }
                lab[c][ph] = j.length() == 0 ? null : j.toString();
            }
        }
        return lab;
    }

    /** Result of parsing tagged output. */
    public static final class Parsed {
        public final StringBuilder text = new StringBuilder();
        public final List<List<String>> stacks = new ArrayList<>();   // per char: "name=label" bottom first
        public final List<String> opens = new ArrayList<>();          // every open tag in order, "name=label"
    }

    /** Strict parser for exactly the output format; throws on anything malformed. */
    public static Parsed parse(String s) {
        Parsed p = new Parsed();
        Deque<String> stack = new ArrayDeque<>();
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == '<') {
                int end = s.indexOf('>', i);
                if (end < 0) throw new IllegalStateException("unclosed tag at " + i);
                String body = s.substring(i + 1, end);
                if (body.startsWith("/")) {
                    String name = body.substring(1);
                    if (stack.isEmpty() || !stack.peek().startsWith(name + "=")) throw new IllegalStateException("bad close " + name + " stack " + stack);
                    stack.pop();
                } else {
                    String name = body.contains(" ") ? body.substring(0, body.indexOf(' ')) : body;
                    String label = "";
                    if (body.contains(" ")) {
                        String attr = body.substring(body.indexOf(' ') + 1);
                        if (!attr.startsWith("src=\"") || !attr.endsWith("\"")) throw new IllegalStateException("bad attr " + attr);
                        label = attr.substring(5, attr.length() - 1);
                    }
                    stack.push(name + "=" + label);
                    p.opens.add(name + "=" + label);
                }
                i = end + 1;
            } else if (c == '&') {
                int end = s.indexOf(';', i);
                String ent = s.substring(i, end + 1);
                char ch = switch (ent) {
                    case "&amp;" -> '&'; case "&lt;" -> '<'; case "&gt;" -> '>'; case "&quot;" -> '"';
                    default -> throw new IllegalStateException("bad entity " + ent);
                };
                add(p, stack, ch);
                i = end + 1;
            } else if (c == '>' || c == '"') {
                throw new IllegalStateException("unescaped " + c);
            } else {
                add(p, stack, c);
                i++;
            }
        }
        if (!stack.isEmpty()) throw new IllegalStateException("unclosed " + stack);
        return p;
    }

    private static void add(Parsed p, Deque<String> stack, char ch) {
        p.text.append(ch);
        List<String> st = new ArrayList<>(stack);
        Collections.reverse(st);
        p.stacks.add(st);
    }

    /** Random text over a tiny alphabet (with XML specials) so quotes match often and overlap. */
    public static String randomText(Random r, int n) {
        String alpha = "aab<&\"";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) sb.append(alpha.charAt(r.nextInt(alpha.length())));
        return sb.toString();
    }

    public static List<String> randomQuotes(Random r, String text) {
        List<String> qs = new ArrayList<>();
        int m = 1 + r.nextInt(3);
        for (int i = 0; i < m; i++) {
            if (r.nextInt(4) == 0 || text.isEmpty()) { qs.add(randomText(r, 1 + r.nextInt(3))); continue; }
            int a = r.nextInt(text.length());
            int b = Math.min(text.length(), a + 1 + r.nextInt(4));
            qs.add(text.substring(a, b));
        }
        return qs;
    }
}
