package guessnumber;

import java.util.*;
import testutil.Check;

public class GuessNumberTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        base();
        fu1();
    }

    /** Simulated server: checks every rule and counts calls. */
    static class Server implements GuessServer {
        final int upper, secret;
        final Set<Integer> used = new HashSet<>();
        Integer pending;
        int calls = 0;
        Server(int upper, int secret) { this.upper = upper; this.secret = secret; }
        public String check(int guess) {
            calls++;
            if (guess < 1 || guess > upper) throw new IllegalStateException("guess " + guess + " out of [1, " + upper + "]");
            if (!used.add(guess)) throw new IllegalStateException("guess " + guess + " repeated");
            String fb = pending == null ? "PENDING" : pending < secret ? "TOO_LOW" : pending > secret ? "TOO_HIGH" : "CORRECT";
            pending = guess;
            return fb;
        }
    }

    static class BatchServer implements BatchGuessServer {
        final int[] upper, secret;
        final List<Set<Integer>> used = new ArrayList<>();
        final Integer[] pending;
        final boolean[] stopped;
        int batches = 0;
        BatchServer(int[] upper, int[] secret) {
            this.upper = upper; this.secret = secret;
            pending = new Integer[upper.length];
            stopped = new boolean[upper.length];
            for (int i = 0; i < upper.length; i++) used.add(new HashSet<>());
        }
        public String[] checkBatch(int[] g) {
            batches++;
            if (g.length != upper.length) throw new IllegalStateException("batch length " + g.length);
            String[] fb = new String[g.length];
            for (int i = 0; i < g.length; i++) {
                fb[i] = pending[i] == null ? "PENDING" : pending[i] < secret[i] ? "TOO_LOW" : pending[i] > secret[i] ? "TOO_HIGH" : "CORRECT";
                if (g[i] == -1) { stopped[i] = true; pending[i] = null; continue; }
                if (stopped[i]) throw new IllegalStateException("game " + i + " guessed again after -1");
                if (g[i] < 1 || g[i] > upper[i]) throw new IllegalStateException("game " + i + ": guess " + g[i] + " out of range");
                if (!used.get(i).add(g[i])) throw new IllegalStateException("game " + i + ": guess " + g[i] + " repeated");
                pending[i] = g[i];
            }
            return fb;
        }
    }

    /** Worst-case calls promised by the recurrence: smallest K with A(K-1) >= n. */
    static int bound(long n) {
        if (n == 1) return 0;
        long[] a = new long[100];
        a[0] = 1; a[1] = 1;                                           // A(-1), A(0)
        for (int i = 2; i < 100; i++) a[i] = a[i - 1] + a[i - 2] + 1;
        int k = 1;
        while (a[k] < n) k++;                                         // a[k] = A(k-1)
        return k;
    }

    /** Exhaustive minimax over ALL strategies: optimal worst-case calls for an interval of n values. */
    static int[] optimum(int maxN) {
        int[][] f = new int[maxN + 1][];                              // f[s][p+1]; p = -1: nothing useful pending
        for (int s = 1; s <= maxN; s++) {
            f[s] = new int[s + 1];
            if (s == 1) continue;
            for (int p = 0; p < s; p++) {
                int L = p, R = s - 1 - p;
                int fL = L > 0 ? f[L][0] : 0, fR = R > 0 ? f[R][0] : 0;
                int best = Math.max(fL, fR);                          // new guess wasted
                for (int q = 0; q < L; q++) best = Math.min(best, Math.max(f[L][q + 1], fR));
                for (int q = 0; q < R; q++) best = Math.min(best, Math.max(fL, f[R][q + 1]));
                f[s][p + 1] = 1 + best;
            }
            int best = Integer.MAX_VALUE;
            for (int p = 0; p < s; p++) best = Math.min(best, f[s][p + 1]);
            f[s][0] = 1 + best;
        }
        int[] res = new int[maxN + 1];
        for (int s = 1; s <= maxN; s++) res[s] = f[s][0];
        return res;
    }

    static String play(int upper, int secret) {
        Server s = new Server(upper, secret);
        int got = new guessnumber.base.Solution().findNumber(upper, s);
        return got + " in " + s.calls + " calls";
    }

    static void base() {
        Check.section("Guess number: base (one game, delayed feedback)");
        Check.eq("ex1: upperBound 10, secret 6", () -> play(10, 6).split(" ")[0], "6");
        Check.eq("ex2: upperBound 50, secret 17", () -> play(50, 17).split(" ")[0], "17");
        Check.eq("ex3: upperBound 31, secret 25", () -> play(31, 25).split(" ")[0], "25");
        Check.eq("upperBound 1: no calls at all", () -> play(1, 1), "1 in 0 calls");
        Check.eq("upperBound 2, secret 1", () -> play(2, 1), "1 in 2 calls");
        Check.eq("upperBound 2, secret 2", () -> play(2, 2), "2 in 2 calls");
        Check.eq("upperBound 3, secret 3", () -> play(3, 3), "3 in 2 calls");

        int[] opt = optimum(40);
        Check.eq("worst case = exhaustive minimax optimum, every n in 1..40", () -> {
            for (int n = 1; n <= 40; n++) {
                int worst = 0;
                for (int s = 1; s <= n; s++) {
                    Server srv = new Server(n, s);
                    if (new guessnumber.base.Solution().findNumber(n, srv) != s) return "wrong answer for n=" + n + " secret=" + s;
                    worst = Math.max(worst, srv.calls);
                }
                if (worst != opt[n]) return "n=" + n + ": worst " + worst + " but optimum " + opt[n];
            }
            return "ok";
        }, "ok");
        Check.eq("the recurrence bound equals the optimum for n in 1..40", () -> {
            for (int n = 1; n <= 40; n++) if (bound(n) != opt[n]) return "n=" + n + ": bound " + bound(n) + " vs " + opt[n];
            return "ok";
        }, "ok");
        Check.eq("every secret for n = 1000 found within the bound", () -> {
            int worst = 0;
            for (int s = 1; s <= 1000; s++) {
                Server srv = new Server(1000, s);
                if (new guessnumber.base.Solution().findNumber(1000, srv) != s) return "wrong for " + s;
                worst = Math.max(worst, srv.calls);
            }
            return worst == bound(1000) ? "ok" : "worst " + worst + " vs bound " + bound(1000);
        }, "ok");
        Check.eq("upperBound 1e9: 2000 random secrets + both ends, within " + bound(1_000_000_000) + " calls", () -> {
            Random r = new Random(7);
            int ub = 1_000_000_000;
            List<Integer> secrets = new ArrayList<>(List.of(1, ub, ub - 1, 2));
            for (int i = 0; i < 2000; i++) secrets.add(1 + r.nextInt(ub));
            for (int s : secrets) {
                Server srv = new Server(ub, s);
                if (new guessnumber.base.Solution().findNumber(ub, srv) != s) return "wrong for " + s;
                if (srv.calls > bound(ub)) return srv.calls + " calls for " + s;
            }
            return "ok";
        }, "ok");
    }

    static String playBatch(int[] upper, int[] secret) {
        BatchServer s = new BatchServer(upper, secret);
        int[] got = new guessnumber.fu1.Solution().findNumbers(upper, s);
        return Arrays.toString(got) + " in " + s.batches + " batches";
    }

    /** Batches needed = the slowest game: max over games of the single-game call count. */
    static int expectedBatches(int[] upper, int[] secret) {
        int worst = 0;
        for (int i = 0; i < upper.length; i++) {
            Server s = new Server(upper[i], secret[i]);
            new guessnumber.base.Solution().findNumber(upper[i], s);
            worst = Math.max(worst, s.calls);
        }
        return worst;
    }

    static void batch(String name, int[] upper, int[] secret) {
        Check.eq(name, () -> playBatch(upper, secret), Arrays.toString(secret) + " in " + expectedBatches(upper, secret) + " batches");
    }

    static void fu1() {
        Check.section("Guess number: FU1 (parallel games, batched)");
        batch("ex1", new int[]{4, 3}, new int[]{3, 1});
        batch("ex2", new int[]{10, 50, 8}, new int[]{6, 17, 4});
        batch("ex3", new int[]{20, 20, 20, 20}, new int[]{2, 13, 8, 17});
        Check.eq("all games already known: no batches", () -> playBatch(new int[]{1, 1, 1}, new int[]{1, 1, 1}), "[1, 1, 1] in 0 batches");
        batch("one known game among others (submits -1 from the start)", new int[]{1, 100}, new int[]{1, 64});
        batch("single game behaves like base", new int[]{31}, new int[]{25});
        batch("same guesses allowed across games", new int[]{5, 5, 5, 5, 5}, new int[]{1, 2, 3, 4, 5});
        batch("very different sizes finish at different times", new int[]{2, 1_000_000_000, 7}, new int[]{2, 999_999_937, 7});
        Check.eq("1000 random games, each up to 1e9", () -> {
            Random r = new Random(11);
            int n = 1000;
            int[] upper = new int[n], secret = new int[n];
            for (int i = 0; i < n; i++) { upper[i] = 1 + r.nextInt(1_000_000_000); secret[i] = 1 + r.nextInt(upper[i]); }
            BatchServer s = new BatchServer(upper, secret);
            int[] got = new guessnumber.fu1.Solution().findNumbers(upper, s);
            if (!Arrays.equals(got, secret)) return "wrong secrets";
            return s.batches == expectedBatches(upper, secret) ? "ok" : s.batches + " batches vs " + expectedBatches(upper, secret);
        }, "ok");
        Check.eq("every secret combination for two games of size 12", () -> {
            for (int a = 1; a <= 12; a++)
                for (int b = 1; b <= 12; b++) {
                    int[] upper = {12, 12}, secret = {a, b};
                    BatchServer s = new BatchServer(upper, secret);
                    if (!Arrays.equals(new guessnumber.fu1.Solution().findNumbers(upper, s), secret)) return "wrong for " + a + "," + b;
                    if (s.batches != expectedBatches(upper, secret)) return "too many batches for " + a + "," + b;
                }
            return "ok";
        }, "ok");
    }
}
