package connectgroups;

import java.util.*;
import connectgroups.base.Solution;
import testutil.Check;

public class ConnectGroupsTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        examples();
        edges();
        uniformity();
        performance();
    }

    @SafeVarargs
    static List<List<Integer>> g(List<Integer>... gs) { return Arrays.asList(gs); }

    static List<Integer> l(Integer... xs) { return Arrays.asList(xs); }

    /** The validator from the problem's template. */
    static boolean valid(List<List<Integer>> groups, List<List<Integer>> edges) {
        int k = groups.size();
        if (edges.size() != k - 1) return false;
        Map<Integer, Integer> groupOf = new HashMap<>();
        for (int i = 0; i < k; i++) for (int node : groups.get(i)) groupOf.put(node, i);
        int[] parent = new int[k];
        for (int i = 0; i < k; i++) parent[i] = i;
        for (List<Integer> e : edges) {
            if (e.size() != 2) return false;
            Integer a = groupOf.get(e.get(0)), b = groupOf.get(e.get(1));
            if (a == null || b == null || a.equals(b)) return false;
            int ra = find(parent, a), rb = find(parent, b);
            if (ra == rb) return false;
            parent[ra] = rb;
        }
        return true;                                                 // k-1 merges without a cycle => connected
    }

    static int find(int[] p, int x) { while (x != p[x]) x = p[x] = p[p[x]]; return x; }

    static boolean validMany(List<List<Integer>> groups, int runs, long seed) {
        Solution s = new Solution(new Random(seed));
        for (int i = 0; i < runs; i++) if (!valid(groups, s.connectGroups(groups))) return false;
        return true;
    }

    static void examples() {
        Check.section("Connect groups: template tests (500 samples each must be valid)");
        Check.eq("test1", () -> validMany(g(l(1), l(2, 3), l(4, 5, 6)), 500, 1), true);
        Check.eq("test2", () -> validMany(g(l(5, 6), l(7), l(8, 9), l(10, 11, 12)), 500, 2), true);
        Check.eq("test3", () -> validMany(g(l(1010, 1001, 1111), l(2020), l(3030, 3040, 3050), l(4040)), 500, 3), true);
        Check.eq("test4", () -> validMany(g(l(10, 11), l(20, 21)), 500, 4), true);
        Check.eq("test5: one group -> no edges", () -> new Solution().connectGroups(g(l(100, 101, 102, 103))), List.of());
        Check.eq("test6: all singletons", () -> validMany(g(l(1), l(2), l(3), l(4), l(5)), 500, 6), true);
    }

    static void edges() {
        Check.section("Connect groups: edge cases");
        Check.eq("single node", () -> new Solution().connectGroups(g(l(7))), List.of());
        Check.eq("two singletons: the only answer", () -> key(new Solution().connectGroups(g(l(2), l(1)))), "[1-2]");
        Check.eq("big ids", () -> validMany(g(l(1_000_000_000), l(999_999_999, 1)), 200, 7), true);
        Check.eq("one huge group + singletons", () -> {
            List<Integer> big = new ArrayList<>();
            for (int i = 0; i < 1000; i++) big.add(i + 10);
            return validMany(g(big, l(1), l(2), l(3)), 200, 8);
        }, true);
        Check.eq("input is not modified", () -> {
            List<List<Integer>> in = g(l(1, 2), l(3), l(4, 5));
            String before = in.toString();
            new Solution().connectGroups(in);
            return in.toString().equals(before);
        }, true);
    }

    /** Canonical form of an outcome: sorted set of sorted pairs. */
    static String key(List<List<Integer>> edges) {
        List<String> es = new ArrayList<>();
        for (List<Integer> e : edges) es.add(Math.min(e.get(0), e.get(1)) + "-" + Math.max(e.get(0), e.get(1)));
        Collections.sort(es);
        return es.toString();
    }

    /** Brute force: every set of K-1 cross-group node pairs that is valid. */
    static Set<String> allOutcomes(List<List<Integer>> groups) {
        List<List<Integer>> pairs = new ArrayList<>();
        for (int a = 0; a < groups.size(); a++) for (int b = a + 1; b < groups.size(); b++)
            for (int u : groups.get(a)) for (int v : groups.get(b)) pairs.add(Arrays.asList(u, v));
        Set<String> out = new HashSet<>();
        choose(groups, pairs, 0, new ArrayList<>(), out);
        return out;
    }

    static void choose(List<List<Integer>> groups, List<List<Integer>> pairs, int from, List<List<Integer>> cur, Set<String> out) {
        if (cur.size() == groups.size() - 1) { if (valid(groups, cur)) out.add(key(cur)); return; }
        for (int i = from; i < pairs.size(); i++) { cur.add(pairs.get(i)); choose(groups, pairs, i + 1, cur, out); cur.remove(cur.size() - 1); }
    }

    /** Samples many times: exactly the brute-force outcome set is hit, and every count is near the mean. */
    static String uniform(List<List<Integer>> groups, int perOutcome, long seed) {
        Set<String> all = allOutcomes(groups);
        Map<String, Integer> cnt = new HashMap<>();
        Solution s = new Solution(new Random(seed));
        int runs = perOutcome * all.size();
        for (int i = 0; i < runs; i++) cnt.merge(key(s.connectGroups(groups)), 1, Integer::sum);
        if (!cnt.keySet().equals(all)) return "outcome sets differ: got " + cnt.size() + " expected " + all.size();
        double tol = 5 * Math.sqrt(perOutcome);                       // 5 sigma
        for (Map.Entry<String, Integer> e : cnt.entrySet())
            if (Math.abs(e.getValue() - perOutcome) > tol) return e.getKey() + " seen " + e.getValue() + " times, expected ~" + perOutcome;
        return all.size() + " outcomes, uniform";
    }

    static void uniformity() {
        Check.section("Connect groups: uniform over all concrete edge sets (vs brute force)");
        // count formula: prod s_i * N^(K-2)
        Check.eq("[[1,2],[3],[4]]: 2*4 = 8", () -> uniform(g(l(1, 2), l(3), l(4)), 4000, 11), "8 outcomes, uniform");
        Check.eq("ex1 [[1],[2,3],[4,5,6]]: 6*6 = 36", () -> uniform(g(l(1), l(2, 3), l(4, 5, 6)), 3000, 12), "36 outcomes, uniform");
        Check.eq("[[10,11],[20,21]]: 4", () -> uniform(g(l(10, 11), l(20, 21)), 5000, 13), "4 outcomes, uniform");
        Check.eq("4 singletons: Cayley 4^2 = 16", () -> uniform(g(l(1), l(2), l(3), l(4)), 3000, 14), "16 outcomes, uniform");
        Check.eq("ex2 sizes 2,1,2,3: 12*8^2 = 768", () -> uniform(g(l(5, 6), l(7), l(8, 9), l(10, 11, 12)), 600, 15), "768 outcomes, uniform");
        Check.eq("sizes 3,1,1,1,1: 3*7^3 = 1029", () -> uniform(g(l(1, 2, 3), l(4), l(5), l(6), l(7)), 500, 16), "1029 outcomes, uniform");
    }

    static void performance() {
        Check.section("Connect groups: limits");
        Check.eq("10^5 singleton groups, fast", () -> {
            List<List<Integer>> gs = new ArrayList<>();
            for (int i = 1; i <= 100_000; i++) gs.add(l(i));
            long t = System.nanoTime();
            List<List<Integer>> e = new Solution(new Random(21)).connectGroups(gs);
            return valid(gs, e) && (System.nanoTime() - t) / 1_000_000 < 2000;
        }, true);
        Check.eq("10^5 nodes in 300 random-size groups", () -> {
            Random r = new Random(22);
            List<List<Integer>> gs = new ArrayList<>();
            for (int i = 0; i < 300; i++) gs.add(new ArrayList<>());
            for (int v = 1; v <= 100_000; v++) gs.get(v <= 300 ? v - 1 : r.nextInt(300)).add(v * 7);
            return valid(gs, new Solution(new Random(23)).connectGroups(gs));
        }, true);
    }
}
