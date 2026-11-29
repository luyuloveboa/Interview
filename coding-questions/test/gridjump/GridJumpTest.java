package gridjump;

import java.math.BigInteger;
import java.util.*;
import testutil.Check;

public class GridJumpTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        base();
        fu1();
        fu2();
        fu3();
        randomVsBruteForce();
    }

    static final int[][] EX1 = {{1, 2, 3, 4}, {5, 6, 1, 2}, {7, 8, 9, 1}, {3, 2, 5, 6}};
    static final int[][] EX2 = {{1, 5, 1}, {-100, -100, -100}, {1, 50, 1}, {1, 1, 200}};
    static final int[][] EX3 = {{2, 1, 3}, {-5, 10, -1}, {4, -2, 6}};

    /** Every valid path from (0, p): {score, adjusted score, the path}. */
    static void allPaths(int[][] b, int i, int j, int jumpsLeft, List<int[]> cur, List<List<int[]>> out) {
        cur.add(new int[]{i, j});
        if (i == b.length - 1) out.add(new ArrayList<>(cur));
        else {
            for (int d = -1; d <= 1; d++) if (j + d >= 0 && j + d < b[0].length) allPaths(b, i + 1, j + d, jumpsLeft, cur, out);
            if (jumpsLeft > 0 && i + 2 < b.length) allPaths(b, i + 2, j, jumpsLeft - 1, cur, out);
        }
        cur.remove(cur.size() - 1);
    }

    static int score(int[][] b, List<int[]> path, int X, int Y) {
        int s = 0;
        for (int t = 0; t < path.size(); t++) {
            int v = b[path.get(t)[0]][path.get(t)[1]];
            s += v;
            if (t >= 1 && b[path.get(t - 1)[0]][path.get(t - 1)[1]] == v) s += X;
            if (t >= 2 && b[path.get(t - 2)[0]][path.get(t - 2)[1]] < b[path.get(t - 1)[0]][path.get(t - 1)[1]]
                    && b[path.get(t - 1)[0]][path.get(t - 1)[1]] < v) s += Y;
        }
        return s;
    }

    /** "" if path is a valid path from (0, p) with at most K jumps, else why not. */
    static String validPath(int[][] b, int p, int K, List<int[]> path) {
        if (path.isEmpty() || path.get(0)[0] != 0 || path.get(0)[1] != p) return "doesn't start at [0, " + p + "]";
        if (path.get(path.size() - 1)[0] != b.length - 1) return "doesn't end in the bottom row";
        int jumps = 0;
        for (int t = 1; t < path.size(); t++) {
            int di = path.get(t)[0] - path.get(t - 1)[0], dj = path.get(t)[1] - path.get(t - 1)[1];
            if (di == 1 && Math.abs(dj) <= 1) continue;
            if (di == 2 && dj == 0) { jumps++; continue; }
            return "illegal move at step " + t;
        }
        return jumps <= K ? "" : "uses " + jumps + " jumps";
    }

    static String show(List<int[]> path) {
        StringBuilder sb = new StringBuilder("[");
        for (int[] c : path) sb.append(sb.length() > 1 ? ", " : "").append(Arrays.toString(c));
        return sb.append(']').toString();
    }

    static void base() {
        Check.section("Grid jump: base (max score)");
        Check.eq("ex1", () -> new gridjump.base.Solution().maxScore(EX1, 1, 1), 23);
        Check.eq("ex2: the jump skips the -100 row", () -> new gridjump.base.Solution().maxScore(EX2, 1, 1), 255);
        Check.eq("ex3: K = 0", () -> new gridjump.base.Solution().maxScore(EX3, 1, 0), 17);
        Check.eq("one row: just the start", () -> new gridjump.base.Solution().maxScore(new int[][]{{-3, 9}}, 0, 5), -3);
        Check.eq("one column, no jumps", () -> new gridjump.base.Solution().maxScore(new int[][]{{1}, {-5}, {2}}, 0, 0), -2);
        Check.eq("one column, jump over the negative", () -> new gridjump.base.Solution().maxScore(new int[][]{{1}, {-5}, {2}}, 0, 1), 3);
        Check.eq("jumping is optional (skipping a positive row is worse)", () -> new gridjump.base.Solution().maxScore(new int[][]{{1}, {5}, {2}}, 0, 1), 8);
        Check.eq("all negative: least bad path", () -> new gridjump.base.Solution().maxScore(new int[][]{{-1, -1}, {-9, -2}, {-3, -8}}, 0, 0), -6);
        Check.eq("K larger than useful", () -> new gridjump.base.Solution().maxScore(EX2, 1, 4), 255);
        Check.eq("200 x 200 grid runs fast", () -> {
            int[][] b = new int[200][200];
            Random r = new Random(1);
            for (int[] row : b) for (int j = 0; j < 200; j++) row[j] = r.nextInt(20001) - 10000;
            long t = System.nanoTime();
            new gridjump.base.Solution().maxScore(b, 100, 200);
            return (System.nanoTime() - t) / 1_000_000 < 3000;
        }, true);
    }

    static void fu1() {
        Check.section("Grid jump: FU1 (one optimal path)");
        Check.eq("ex1", () -> show(new gridjump.fu1.Solution().maxPath(EX1, 1, 1)), "[[0, 1], [1, 1], [2, 2], [3, 3]]");
        Check.eq("ex2: the jump skips row 1", () -> show(new gridjump.fu1.Solution().maxPath(EX2, 1, 1)), "[[0, 1], [2, 1], [3, 2]]");
        Check.eq("ex3", () -> show(new gridjump.fu1.Solution().maxPath(EX3, 1, 0)), "[[0, 1], [1, 1], [2, 2]]");
        Check.eq("one row", () -> show(new gridjump.fu1.Solution().maxPath(new int[][]{{4, 5}}, 1, 0)), "[[0, 1]]");
        for (int[][] b : List.of(EX1, EX2, EX3, new int[][]{{0, 0, 0}, {0, 0, 0}, {0, 0, 0}, {0, 0, 0}})) {
            Check.eq("path is valid and scores the max (" + b.length + "x" + b[0].length + ")", () -> {
                List<int[]> path = new gridjump.fu1.Solution().maxPath(b, 1, 1);
                String err = validPath(b, 1, 1, path);
                return err.isEmpty() ? score(b, path, 0, 0) == new gridjump.base.Solution().maxScore(b, 1, 1) : err;
            }, true);
        }
        Check.eq("does not use more jumps than K", () -> validPath(new int[][]{{1}, {-5}, {1}, {-5}, {1}}, 0, 1,
                new gridjump.fu1.Solution().maxPath(new int[][]{{1}, {-5}, {1}, {-5}, {1}}, 0, 1)), "");
        Check.eq("uses both allowed jumps when they pay off", () -> show(new gridjump.fu1.Solution().maxPath(new int[][]{{1}, {-5}, {1}, {-5}, {1}}, 0, 2)),
                "[[0, 0], [2, 0], [4, 0]]");
    }

    static void fu2() {
        Check.section("Grid jump: FU2 (count optimal paths)");
        Check.eq("ex1", () -> new gridjump.fu2.Solution().countMaxPaths(EX1, 1, 1), BigInteger.ONE);
        Check.eq("ex2: single column of zeros with one jump", () -> new gridjump.fu2.Solution().countMaxPaths(new int[][]{{0}, {0}, {0}}, 0, 1), BigInteger.TWO);
        Check.eq("ex3: 3x3 zeros, no jumps", () -> new gridjump.fu2.Solution().countMaxPaths(new int[][]{{0, 0, 0}, {0, 0, 0}, {0, 0, 0}}, 1, 0), BigInteger.valueOf(7));
        Check.eq("one row: one path", () -> new gridjump.fu2.Solution().countMaxPaths(new int[][]{{7}}, 0, 0), BigInteger.ONE);
        Check.eq("unique best path", () -> new gridjump.fu2.Solution().countMaxPaths(EX2, 1, 1), BigInteger.ONE);
        Check.eq("ties split across branches", () -> new gridjump.fu2.Solution().countMaxPaths(new int[][]{{0, 0}, {5, 5}}, 0, 0), BigInteger.TWO);
        Check.eq("column of 5 zeros, K = 2", () -> new gridjump.fu2.Solution().countMaxPaths(new int[][]{{0}, {0}, {0}, {0}, {0}}, 0, 2), BigInteger.valueOf(5));
        Check.eq("column of 5 zeros, K = 1", () -> new gridjump.fu2.Solution().countMaxPaths(new int[][]{{0}, {0}, {0}, {0}, {0}}, 0, 1), BigInteger.valueOf(4));
        Check.eq("200 x 200 zeros: huge count, no overflow", () -> {
            BigInteger c = new gridjump.fu2.Solution().countMaxPaths(new int[200][200], 100, 0);
            return c.bitLength() > 250 && c.signum() > 0;
        }, true);
        Check.eq("counts match a brute-force enumeration on 3x3 zeros with K = 1", () -> {
            int[][] b = new int[3][3];
            List<List<int[]>> all = new ArrayList<>();
            allPaths(b, 0, 1, 1, new ArrayList<>(), all);
            return new gridjump.fu2.Solution().countMaxPaths(b, 1, 1).intValue() == all.size();
        }, true);
    }

    static void fu3() {
        Check.section("Grid jump: FU3 (bonus scoring)");
        Check.eq("ex1: Y for 1 < 2 < 6", () -> new gridjump.fu3.Solution().maxScoreWithBonus(new int[][]{{1, 2, 3}, {2, 2, 4}, {3, 5, 6}}, 0, 0, 10, 100), 109);
        Check.eq("ex2: X twice for 5, 5, 5", () -> new gridjump.fu3.Solution().maxScoreWithBonus(new int[][]{{5, 1}, {5, 1}, {5, 1}}, 0, 0, 10, 100), 35);
        Check.eq("ex3: no bonus = FU1 answer", () -> new gridjump.fu3.Solution().maxScoreWithBonus(EX2, 1, 1, 0, 0), 255);
        Check.eq("overlapping Y windows each count", () -> new gridjump.fu3.Solution().maxScoreWithBonus(new int[][]{{1}, {2}, {3}, {4}}, 0, 0, 0, 100), 10 + 200);
        Check.eq("a jump connects two visited cells (X across the jump)", () -> new gridjump.fu3.Solution().maxScoreWithBonus(new int[][]{{7}, {-1}, {7}}, 0, 1, 50, 0), 64);
        Check.eq("the skipped cell isn't part of a Y window", () -> new gridjump.fu3.Solution().maxScoreWithBonus(new int[][]{{1}, {9}, {2}, {3}}, 0, 1, 0, 100), Math.max(1 + 9 + 2 + 3, 1 + 2 + 3 + 100));
        Check.eq("Y needs strictly increasing (equal values: X only)", () -> new gridjump.fu3.Solution().maxScoreWithBonus(new int[][]{{1}, {1}, {2}}, 0, 0, 1, 100), 4 + 1);
        Check.eq("bonus can make a lower-sum path best", () -> new gridjump.fu3.Solution().maxScoreWithBonus(new int[][]{{1, 1}, {2, 9}, {3, 0}}, 0, 0, 0, 100), 106);
        Check.eq("one row: no pairs, no bonus", () -> new gridjump.fu3.Solution().maxScoreWithBonus(new int[][]{{3}}, 0, 0, 100, 100), 3);
        Check.eq("200 x 200 grid runs fast", () -> {
            int[][] b = new int[200][200];
            Random r = new Random(2);
            for (int[] row : b) for (int j = 0; j < 200; j++) row[j] = r.nextInt(5);
            long t = System.nanoTime();
            new gridjump.fu3.Solution().maxScoreWithBonus(b, 0, 200, 10, 20);
            return (System.nanoTime() - t) / 1_000_000 < 3000;
        }, true);
    }

    static void randomVsBruteForce() {
        Check.section("Grid jump: random small grids vs brute force");
        Random r = new Random(151);
        int[] bad = new int[4];
        String[] first = new String[4];
        for (int it = 0; it < 1500; it++) {
            int n = 1 + r.nextInt(5), m = 1 + r.nextInt(4), p = r.nextInt(m), K = r.nextInt(n + 1), X = r.nextInt(5), Y = r.nextInt(5);
            int[][] b = new int[n][m];
            for (int[] row : b) for (int j = 0; j < m; j++) row[j] = r.nextInt(5) - 2;
            List<List<int[]>> all = new ArrayList<>();
            allPaths(b, 0, p, K, new ArrayList<>(), all);
            int best = Integer.MIN_VALUE, bestBonus = Integer.MIN_VALUE, count = 0;
            for (List<int[]> path : all) best = Math.max(best, score(b, path, 0, 0));
            for (List<int[]> path : all) { if (score(b, path, 0, 0) == best) count++; bestBonus = Math.max(bestBonus, score(b, path, X, Y)); }
            String desc = Arrays.deepToString(b) + " p=" + p + " K=" + K;
            if (new gridjump.base.Solution().maxScore(b, p, K) != best && bad[0]++ == 0) first[0] = desc;
            List<int[]> path = new gridjump.fu1.Solution().maxPath(b, p, K);
            if ((!validPath(b, p, K, path).isEmpty() || score(b, path, 0, 0) != best) && bad[1]++ == 0) first[1] = desc + " got " + show(path);
            if (new gridjump.fu2.Solution().countMaxPaths(b, p, K).intValue() != count && bad[2]++ == 0) first[2] = desc + " expected " + count;
            if (new gridjump.fu3.Solution().maxScoreWithBonus(b, p, K, X, Y) != bestBonus && bad[3]++ == 0) first[3] = desc + " X=" + X + " Y=" + Y + " expected " + bestBonus;
        }
        String[] names = {"base: max score", "FU1: optimal path", "FU2: path count", "FU3: bonus score"};
        for (int v = 0; v < 4; v++) {
            if (bad[v] == 0) Check.eq(names[v] + " on random grids", 0, 0);
            else Check.fail(names[v] + " on random grids", bad[v] + " wrong. First: " + first[v]);
        }
    }
}
