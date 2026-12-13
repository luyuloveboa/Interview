package mergetransactions.base;

import testutil.Check;
import java.util.*;

public final class TransactionMergerTest {
    static int passed = 0;

    public static void main(String[] args) {
        run();
        System.out.println("TransactionMergerTest (base): " + passed + " tests passed");
    }

    /** Runs every test method of this version; each is one check. */
    public static void run() {
        Check.section("Merge transactions base");
        Check.eq("base: exampleOne", () -> { exampleOne(); return "ok"; }, "ok");
        Check.eq("base: chainingExample", () -> { chainingExample(); return "ok"; }, "ok");
        Check.eq("base: boundaryExactly60", () -> { boundaryExactly60(); return "ok"; }, "ok");
        Check.eq("base: amountComparedAsNumber", () -> { amountComparedAsNumber(); return "ok"; }, "ok");
        Check.eq("base: identicalRecordsCollapse", () -> { identicalRecordsCollapse(); return "ok"; }, "ok");
        Check.eq("base: differentKeysNeverMerge", () -> { differentKeysNeverMerge(); return "ok"; }, "ok");
        Check.eq("base: unsortedInput", () -> { unsortedInput(); return "ok"; }, "ok");
        Check.eq("base: badRecordRejected", () -> { badRecordRejected(); return "ok"; }, "ok");
        Check.eq("base: randomizedAgainstUnionFind", () -> { randomizedAgainstUnionFind(); return "ok"; }, "ok");
    }

    static List<String> r(String u, String a, String m, String t) {
        return List.of(u, a, m, t);
    }

    static void exampleOne() {
        List<List<String>> out = TransactionMerger.merge(List.of(
            r("alice", "50", "amazon", "100"),
            r("alice", "50", "amazon", "140"),
            r("alice", "50", "amazon", "300"),
            r("bob", "20", "uber", "100")));
        eq(List.of(
            r("alice", "50", "amazon", "100"),
            r("bob", "20", "uber", "100"),
            r("alice", "50", "amazon", "300")), out, "example 1");
        passed++;
    }

    static void chainingExample() {
        List<List<String>> out = TransactionMerger.merge(List.of(
            r("u", "5", "starbucks", "1000"),
            r("u", "5", "starbucks", "1050"),
            r("u", "5", "starbucks", "1100"),
            r("u", "5", "starbucks", "1200")));
        eq(List.of(r("u", "5", "starbucks", "1000"), r("u", "5", "starbucks", "1200")), out, "chain");
        passed++;
    }

    static void boundaryExactly60() {
        List<List<String>> out = TransactionMerger.merge(List.of(
            r("carol", "30", "lyft", "500"),
            r("carol", "30", "lyft", "560"),
            r("carol", "30", "lyft", "621")));
        eq(List.of(r("carol", "30", "lyft", "500"), r("carol", "30", "lyft", "621")), out, "60 merges, 61 splits");
        passed++;
    }

    static void amountComparedAsNumber() {
        List<List<String>> out = TransactionMerger.merge(List.of(
            r("carol", "30", "lyft", "500"),
            r("carol", "9", "lyft", "500")));
        eq(List.of(r("carol", "9", "lyft", "500"), r("carol", "30", "lyft", "500")), out, "9 before 30");
        passed++;
    }

    static void identicalRecordsCollapse() {
        List<List<String>> out = TransactionMerger.merge(List.of(
            r("a", "1", "m", "7"), r("a", "1", "m", "7"), r("a", "1", "m", "7")));
        eq(List.of(r("a", "1", "m", "7")), out, "identical");
        passed++;
    }

    static void differentKeysNeverMerge() {
        List<List<String>> out = TransactionMerger.merge(List.of(
            r("a", "1", "m", "0"), r("a", "2", "m", "1"), r("a", "1", "n", "2"), r("b", "1", "m", "3")));
        eq(4, out.size(), "four groups");
        passed++;
    }

    static void unsortedInput() {
        List<List<String>> out = TransactionMerger.merge(List.of(
            r("a", "1", "m", "200"), r("a", "1", "m", "100"), r("a", "1", "m", "150")));
        eq(List.of(r("a", "1", "m", "100")), out, "sorted inside the key");
        passed++;
    }

    static void badRecordRejected() {
        try {
            TransactionMerger.merge(List.of(List.of("a", "1", "m")));
            throw new AssertionError("expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // ok
        }
        passed++;
    }

    /** Brute force: union every pair within 60 seconds, then take each set's minimum. */
    static void randomizedAgainstUnionFind() {
        Random rnd = new Random(7);
        for (int round = 0; round < 200; round++) {
            int n = 1 + rnd.nextInt(30);
            List<List<String>> in = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                in.add(r("u" + rnd.nextInt(2), Integer.toString(1 + rnd.nextInt(2)), "m" + rnd.nextInt(2),
                    Integer.toString(rnd.nextInt(400))));
            }
            int[] parent = new int[n];
            for (int i = 0; i < n; i++) parent[i] = i;
            for (int i = 0; i < n; i++) {
                for (int j = i + 1; j < n; j++) {
                    List<String> a = in.get(i), b = in.get(j);
                    if (a.get(0).equals(b.get(0)) && a.get(1).equals(b.get(1)) && a.get(2).equals(b.get(2))
                        && Math.abs(Long.parseLong(a.get(3)) - Long.parseLong(b.get(3))) <= 60) {
                        parent[find(parent, i)] = find(parent, j);
                    }
                }
            }
            Map<Integer, List<String>> best = new HashMap<>();
            for (int i = 0; i < n; i++) {
                best.merge(find(parent, i), in.get(i),
                    (x, y) -> Long.parseLong(x.get(3)) <= Long.parseLong(y.get(3)) ? x : y);
            }
            List<List<String>> expected = new ArrayList<>(best.values());
            expected.sort(Comparator.comparingLong((List<String> x) -> Long.parseLong(x.get(3)))
                .thenComparing(x -> x.get(0)).thenComparing(x -> x.get(2))
                .thenComparingLong(x -> Long.parseLong(x.get(1))));
            eq(expected, TransactionMerger.merge(in), "round " + round);
        }
        passed++;
    }

    static int find(int[] p, int x) {
        while (p[x] != x) x = p[x] = p[p[x]];
        return x;
    }

    static void eq(Object expected, Object actual, String what) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError(what + ": expected " + expected + " but was " + actual);
        }
    }
}
