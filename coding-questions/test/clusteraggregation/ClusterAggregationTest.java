package clusteraggregation;

import clusteraggregation.base.Cluster;
import java.io.*;
import java.util.*;
import testutil.Check;

public class ClusterAggregationTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        base();
        async();
    }

    /** Runs r and returns what it printed, one entry per line. */
    static List<String> printed(Runnable r) {
        PrintStream old = System.out;
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        System.setOut(new PrintStream(buf, true));
        try { r.run(); } finally { System.setOut(old); }
        String s = buf.toString().replace("\r", "").trim();
        return s.isEmpty() ? List.of() : List.of(s.split("\n"));
    }

    /**
     * Test-only harness: sendAsyncMessage only queues; drain() delivers queued messages in RANDOM order
     * (through the real sendAsyncMessage), so replies arrive out of order and nothing recurses.
     */
    static class QueuedCluster extends Cluster {
        final List<Object[]> queue = new ArrayList<>();
        final Random rnd;
        QueuedCluster(int rootId, Random rnd) { super(rootId); this.rnd = rnd; }
        @Override public void sendAsyncMessage(int targetId, String message, int fromId) { queue.add(new Object[]{targetId, message, fromId}); }
        void drain() {
            while (!queue.isEmpty()) {
                int i = rnd.nextInt(queue.size());
                Object[] m = queue.get(i);
                queue.set(i, queue.get(queue.size() - 1));          // O(1) random removal
                queue.remove(queue.size() - 1);
                super.sendAsyncMessage((int) m[0], (String) m[1], (int) m[2]);
            }
        }
    }

    /** A tree: root id plus children lists (in order). */
    record Tree(int root, Map<Integer, List<Integer>> children) {
        <C extends Cluster> C build(C c) {
            Map<Integer, Integer> parent = new HashMap<>();
            for (Map.Entry<Integer, List<Integer>> e : children.entrySet()) for (int ch : e.getValue()) parent.put(ch, e.getKey());
            for (Map.Entry<Integer, List<Integer>> e : children.entrySet()) c.addNode(e.getKey(), parent.getOrDefault(e.getKey(), -1), e.getValue());
            return c;
        }
        /** Reference answer, computed directly (iteratively: chains can be 10^4 deep). */
        String topology() {
            StringBuilder sb = new StringBuilder();
            Deque<Object> stack = new ArrayDeque<>();                // Integer = visit node, String = literal text
            stack.push(root);
            while (!stack.isEmpty()) {
                Object x = stack.pop();
                if (x instanceof String s) { sb.append(s); continue; }
                int id = (Integer) x;
                sb.append(id);
                List<Integer> ch = children.get(id);
                if (ch.isEmpty()) continue;
                stack.push(")");
                for (int i = ch.size() - 1; i >= 0; i--) { stack.push(ch.get(i)); if (i > 0) stack.push(","); }
                stack.push("(");
            }
            return sb.toString();
        }
    }

    static Tree tree(int root, int[][] edges) {                      // edges: {node, child1, child2, ...}
        Map<Integer, List<Integer>> m = new LinkedHashMap<>();
        for (int[] e : edges) {
            List<Integer> ch = new ArrayList<>();
            for (int i = 1; i < e.length; i++) ch.add(e[i]);
            m.put(e[0], ch);
        }
        return new Tree(root, m);
    }

    /** n nodes with distinct random ids; each node's parent is a random earlier node; children in random order. */
    static Tree randomTree(Random r, int n, boolean chain) {
        List<Integer> ids = new ArrayList<>();
        Set<Integer> used = new HashSet<>();
        while (ids.size() < n) { int id = r.nextInt(1_000_000); if (used.add(id)) ids.add(id); }
        Map<Integer, List<Integer>> m = new LinkedHashMap<>();
        for (int id : ids) m.put(id, new ArrayList<>());
        for (int i = 1; i < n; i++) m.get(ids.get(chain ? i - 1 : r.nextInt(i))).add(ids.get(i));
        for (List<Integer> ch : m.values()) Collections.shuffle(ch, r);
        return new Tree(ids.get(0), m);
    }

    static List<String> syncRun(Tree t, String... ops) {
        Cluster c = t.build(new Cluster(t.root()));
        return printed(() -> { for (String op : ops) c.sendAsyncMessage(t.root(), op, -1); });
    }

    static List<String> asyncRun(Tree t, long seed, String... ops) {
        QueuedCluster c = t.build(new QueuedCluster(t.root(), new Random(seed)));
        return printed(() -> { for (String op : ops) c.sendAsyncMessage(t.root(), op, -1); c.drain(); });
    }

    static final Tree EX1 = tree(1, new int[][]{{1, 2, 3}, {2, 4}, {3, 5, 6}, {4}, {5}, {6, 7}, {7}});
    static final Tree EX2 = tree(1, new int[][]{{1, 2, 3, 4}, {2, 5, 6}, {3, 7}, {4, 8, 9, 10}, {5, 11}, {6}, {7, 12},
            {8}, {9, 13}, {10}, {11}, {12}, {13, 14, 15}, {14}, {15}});
    static final Tree SINGLE = tree(100, new int[][]{{100}});
    static final Tree CHAIN5 = tree(10, new int[][]{{10, 20}, {20, 30}, {30, 40}, {40, 50}, {50}});

    static void base() {
        Check.section("Cluster aggregation: base (given synchronous harness)");
        Check.eq("ex1: count", () -> syncRun(EX1, "count"), List.of("7"));
        Check.eq("ex1: topology", () -> syncRun(EX1, "topology"), List.of("1(2(4),3(5,6(7)))"));
        Check.eq("ex2: count", () -> syncRun(EX2, "count"), List.of("15"));
        Check.eq("ex2: topology", () -> syncRun(EX2, "topology"), List.of("1(2(5(11),6),3(7(12)),4(8,9(13(14,15)),10))"));
        Check.eq("single node: count", () -> syncRun(SINGLE, "count"), List.of("1"));
        Check.eq("single node: topology", () -> syncRun(SINGLE, "topology"), List.of("100"));
        Check.eq("chain: count", () -> syncRun(CHAIN5, "count"), List.of("5"));
        Check.eq("chain: topology", () -> syncRun(CHAIN5, "topology"), List.of("10(20(30(40(50))))"));
        Check.eq("children keep the given order, not sorted", () -> syncRun(tree(1, new int[][]{{1, 3, 2}, {3}, {2}}), "topology"), List.of("1(3,2)"));
        Check.eq("only the root prints, exactly once", () -> syncRun(EX2, "count", "topology").size(), 2);
        Check.eq("repeated requests start fresh (no leftover counts)", () -> syncRun(EX1, "count", "count", "topology", "topology"),
                List.of("7", "7", "1(2(4),3(5,6(7)))", "1(2(4),3(5,6(7)))"));
        Check.eq("root id is not 0 and ids are not contiguous", () -> syncRun(tree(500, new int[][]{{500, 7, 42}, {7}, {42, 9}, {9}}), "count", "topology"),
                List.of("4", "500(7,42(9))"));
        Check.eq("unknown message is ignored", () -> syncRun(EX1, "hello"), List.of());
        Check.eq("200 random trees match the reference", () -> {
            Random r = new Random(1);
            for (int i = 0; i < 200; i++) {
                Tree t = randomTree(r, 1 + r.nextInt(60), false);
                List<String> exp = List.of(String.valueOf(t.children().size()), t.topology());
                List<String> got = syncRun(t, "count", "topology");
                if (!got.equals(exp)) return "tree " + i + ": got " + got + " expected " + exp;
            }
            return "ok";
        }, "ok");
        Check.eq("n = 10^4, one long chain, given synchronous harness (no StackOverflowError)", () -> {
            Tree t = randomTree(new Random(2), 10_000, true);
            return syncRun(t, "count", "topology").equals(List.of("10000", t.topology()));
        }, true);
        Check.eq("n = 10^4, random tree, given synchronous harness", () -> {
            Tree t = randomTree(new Random(3), 10_000, false);
            return syncRun(t, "count", "topology").equals(List.of("10000", t.topology()));
        }, true);
    }

    static void async() {
        Check.section("Cluster aggregation: random delivery order (real async behaviour)");
        Check.eq("ex1, shuffled delivery", () -> asyncRun(EX1, 1, "count"), List.of("7"));
        Check.eq("ex2, shuffled delivery: children still in order", () -> asyncRun(EX2, 2, "topology"),
                List.of("1(2(5(11),6),3(7(12)),4(8,9(13(14,15)),10))"));
        Check.eq("count and topology in flight at the same time", () -> {
            List<String> out = new ArrayList<>(asyncRun(EX2, 3, "count", "topology"));
            Collections.sort(out);                                   // either may finish first
            return out;
        }, List.of("1(2(5(11),6),3(7(12)),4(8,9(13(14,15)),10))", "15"));
        Check.eq("300 random trees x random delivery orders match the reference", () -> {
            Random r = new Random(4);
            for (int i = 0; i < 300; i++) {
                Tree t = randomTree(r, 1 + r.nextInt(80), r.nextInt(10) == 0);
                List<String> exp = new ArrayList<>(List.of(String.valueOf(t.children().size()), t.topology()));
                List<String> got = new ArrayList<>(asyncRun(t, r.nextLong(), "count", "topology"));
                Collections.sort(exp);
                Collections.sort(got);
                if (!got.equals(exp)) return "tree " + i + ": got " + got + " expected " + exp;
            }
            return "ok";
        }, "ok");
        Check.eq("n = 10^4, random tree", () -> {
            Tree t = randomTree(new Random(5), 10_000, false);
            return asyncRun(t, 5, "count").equals(List.of("10000")) && asyncRun(t, 6, "topology").equals(List.of(t.topology()));
        }, true);
        Check.eq("n = 10^4, one long chain", () -> {
            Tree t = randomTree(new Random(7), 10_000, true);
            return asyncRun(t, 7, "count").equals(List.of("10000")) && asyncRun(t, 8, "topology").equals(List.of(t.topology()));
        }, true);
    }
}
