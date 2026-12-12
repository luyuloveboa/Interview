package tokenizer;

import java.util.*;
import testutil.Check;

public class TokenizerTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        base();
        fu1();
        fu2();
        randomVsBruteForce();
    }

    /** Runs the call and returns "Type: message" of what it threw, or "no exception". */
    static String err(Runnable r) {
        try { r.run(); return "no exception"; }
        catch (RuntimeException e) { return e.getClass().getSimpleName() + ": " + e.getMessage(); }
    }

    static final List<String> VOCAB = List.of("a", "b", "c", "ab", "abc", "bc", "cat", "ca", "t", " ");

    static void base() {
        Check.section("base: greedy longest match");
        var t = new tokenizer.base.Tokenizer(VOCAB);
        Check.eq("longest token wins", t.tokenize("abc"), List.of("abc"));
        Check.eq("several tokens", t.tokenize("abcab"), List.of("abc", "ab"));
        Check.eq("cat", t.tokenize("cat cab"), List.of("cat", " ", "ca", "b"));
        Check.eq("empty text", t.tokenize(""), List.of());
        Check.eq("single char", t.tokenize("t"), List.of("t"));
        Check.eq("longest match, then the next token", t.tokenize("abct"), List.of("abc", "t"));
        var noLookahead = new tokenizer.base.Tokenizer(List.of("ab", "a", "bc"));
        Check.eq("greedy, not lookahead: \"ab\" strands the \"c\" though \"a\"+\"bc\" fits",
                err(() -> noLookahead.tokenize("abc")), "IllegalArgumentException: no token matches at 2");
        Check.eq("unknown char fails", err(() -> t.tokenize("abz")), "IllegalArgumentException: no token matches at 2");
        Check.eq("empty token rejected", err(() -> new tokenizer.base.Tokenizer(List.of("a", ""))), "IllegalArgumentException: empty token");
        var dup = new tokenizer.base.Tokenizer(List.of("aa", "aa", "a"));
        Check.eq("duplicate tokens ok", dup.tokenize("aaa"), List.of("aa", "a"));
        Check.eq("long text", new tokenizer.base.Tokenizer(List.of("ab")).tokenize("ab".repeat(1000)).size(), 1000);
    }

    static void fu1() {
        Check.section("FU1: UNK, encode and decode");
        var t = new tokenizer.fu1.Tokenizer(VOCAB);
        Check.eq("unknown becomes <unk>", t.tokenize("abz"), List.of("ab", "<unk>"));
        Check.eq("each unknown char is one UNK", t.tokenize("zzc"), List.of("<unk>", "<unk>", "c"));
        Check.eq("encode ids", t.encode("abc cat"), List.of(4, 9, 6));
        Check.eq("encode with UNK", t.encode("xab"), List.of(-1, 3));
        Check.eq("decode", t.decode(List.of(4, 9, 6)), "abc cat");
        Check.eq("round trip", t.decode(t.encode("cab bat")), "cab bat");
        Check.eq("decode UNK throws", err(() -> t.decode(List.of(-1))), "IllegalArgumentException: cannot decode id -1");
        Check.eq("decode bad id throws", err(() -> t.decode(List.of(99))), "IllegalArgumentException: cannot decode id 99");
        Check.eq("all unknown", t.tokenize("??"), List.of("<unk>", "<unk>"));
        Check.eq("emoji is one UNK", new tokenizer.fu1.Tokenizer(List.of("a")).tokenize("a\uD83D\uDE00a"), List.of("a", "<unk>", "a"));
        Check.eq("empty", t.encode(""), List.of());
    }

    static void fu2() {
        Check.section("FU2: fewest tokens (DP)");
        var greedy = new tokenizer.fu1.Tokenizer(List.of("ab", "a", "bc"));
        var dp = new tokenizer.fu2.Tokenizer(List.of("ab", "a", "bc"));
        Check.eq("greedy leaves an UNK", greedy.tokenize("abc"), List.of("ab", "<unk>"));
        Check.eq("DP covers everything", dp.tokenize("abc"), List.of("a", "bc"));
        var v2 = List.of("abc", "a", "bcd");
        Check.eq("fewer UNKs beat fewer tokens", new tokenizer.fu2.Tokenizer(v2).tokenize("abcd"), List.of("a", "bcd"));
        var v3 = List.of("a", "aa", "aaa");
        Check.eq("fewest tokens", new tokenizer.fu2.Tokenizer(v3).tokenize("aaaaa"), List.of("aaa", "aa"));
        var v4 = List.of("x", "xy", "yz", "z");
        Check.eq("greedy would use 2, DP also 2, keeps longest first", new tokenizer.fu2.Tokenizer(v4).tokenize("xyz"), List.of("xy", "z"));
        var t = new tokenizer.fu2.Tokenizer(VOCAB);
        Check.eq("matches greedy when greedy is optimal", t.tokenize("abcab"), List.of("abc", "ab"));
        Check.eq("UNK still possible", t.tokenize("a?b"), List.of("a", "<unk>", "b"));
        Check.eq("emoji is one UNK", new tokenizer.fu2.Tokenizer(List.of("a")).tokenize("a\uD83D\uDE00a"), List.of("a", "<unk>", "a"));
        Check.eq("round trip", t.decode(t.encode("cat abc")), "cat abc");
        Check.eq("empty", t.encode(""), List.of());
        int n = new tokenizer.fu2.Tokenizer(List.of("a", "aa", "aaa", "b")).encode("aab".repeat(20000)).size();
        Check.eq("60k chars", n, 40000);
    }

    /** Tries every way to cut the text (tokens or one-char UNKs) and keeps the best (UNKs, tokens). */
    static int[] brute(String s, Set<String> vocab, int i, Map<Integer, int[]> memo) {
        if (i == s.length()) return new int[]{0, 0};
        if (memo.containsKey(i)) return memo.get(i);
        int[] r = brute(s, vocab, i + 1, memo);
        int[] best = {r[0] + 1, r[1] + 1};
        for (int j = i + 1; j <= s.length(); j++) {
            if (!vocab.contains(s.substring(i, j))) continue;
            int[] q = brute(s, vocab, j, memo);
            if (q[0] < best[0] || (q[0] == best[0] && q[1] + 1 < best[1])) best = new int[]{q[0], q[1] + 1};
        }
        memo.put(i, best);
        return best;
    }

    static void randomVsBruteForce() {
        Check.section("random: DP is optimal, greedy is never better, output covers the text");
        Random rnd = new Random(42);
        int notOptimal = 0, greedyBetter = 0, badCover = 0, greedyWorse = 0;
        for (int round = 0; round < 500; round++) {
            Set<String> vs = new LinkedHashSet<>();
            int k = 2 + rnd.nextInt(6);
            while (vs.size() < k) {
                StringBuilder sb = new StringBuilder();
                for (int l = 1 + rnd.nextInt(3); l > 0; l--) sb.append((char) ('a' + rnd.nextInt(3)));
                vs.add(sb.toString());
            }
            List<String> vocab = new ArrayList<>(vs);
            StringBuilder text = new StringBuilder();
            for (int l = rnd.nextInt(12); l > 0; l--) text.append((char) ('a' + rnd.nextInt(4)));
            String s = text.toString();
            var dp = new tokenizer.fu2.Tokenizer(vocab);
            var greedy = new tokenizer.fu1.Tokenizer(vocab);
            List<Integer> ids = dp.encode(s);
            int unk = (int) ids.stream().filter(x -> x == -1).count();
            int[] best = brute(s, vs, 0, new HashMap<>());
            if (unk != best[0] || ids.size() != best[1]) notOptimal++;
            List<Integer> g = greedy.encode(s);
            int gu = (int) g.stream().filter(x -> x == -1).count();
            if (gu < unk || (gu == unk && g.size() < ids.size())) greedyBetter++;
            if (gu > unk || (gu == unk && g.size() > ids.size())) greedyWorse++;
            int covered = 0;
            for (int x : ids) covered += x == -1 ? 1 : vocab.get(x).length();
            if (covered != s.length()) badCover++;
            else {
                int pos = 0;
                for (int x : ids) {
                    if (x != -1 && !s.startsWith(vocab.get(x), pos)) badCover++;
                    pos += x == -1 ? 1 : vocab.get(x).length();
                }
            }
        }
        Check.eq("DP matches brute force", notOptimal, 0);
        Check.eq("greedy never beats DP", greedyBetter, 0);
        Check.eq("tokens rebuild the text", badCover, 0);
        Check.eq("greedy is sometimes worse (the reason for FU2)", greedyWorse > 0, true);
    }
}
