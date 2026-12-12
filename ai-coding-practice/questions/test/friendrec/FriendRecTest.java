package friendrec;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import testutil.Check;

public class FriendRecTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        base();
        fu1();
        fu2();
        randomVsBrute();
        randomCacheVsFresh();
        concurrent();
    }

    // 1 - 2, 1 - 3, 2 - 4, 3 - 4, 2 - 5, 4 - 6: user 1 has friends 2, 3.
    static final int[][] SMALL = {{1, 2}, {1, 3}, {2, 4}, {3, 4}, {2, 5}, {4, 6}};

    static void base() {
        Check.section("base: mutual friends");
        var g = new friendrec.base.FriendRec();
        for (int[] e : SMALL) g.addFriendship(e[0], e[1]);
        Check.eq("4 has two mutual friends, 5 has one", g.recommend(1, 5), List.of(4, 5));
        Check.eq("k cuts the list", g.recommend(1, 1), List.of(4));
        Check.eq("k = 0", g.recommend(1, 0), List.of());
        Check.eq("negative k", g.recommend(1, -3), List.of());
        Check.eq("three hops away (6) not recommended", g.recommend(1, 10).contains(6), false);
        Check.eq("mutualCount", g.mutualCount(1, 4), 2);
        Check.eq("mutualCount symmetric", g.mutualCount(4, 1), 2);
        Check.eq("unknown user", g.recommend(99, 3), List.of());
        Check.eq("user with no friends-of-friends", single().recommend(1, 3), List.of());
        Check.eq("self-friendship rejected", err(() -> g.addFriendship(7, 7)), "IllegalArgumentException");
        g.addFriendship(1, 2);                                      // duplicate is a no-op
        Check.eq("duplicate edge does not double count", g.recommend(1, 5), List.of(4, 5));
        // Ties by smaller id: 1 - 2 - {9, 8, 7}
        var t = new friendrec.base.FriendRec();
        for (int c : new int[]{9, 8, 7}) t.addFriendship(2, c);
        t.addFriendship(1, 2);
        Check.eq("ties by smaller id", t.recommend(1, 3), List.of(7, 8, 9));
        Check.eq("friend is never recommended", t.recommend(7, 5), List.of(1, 8, 9));
    }

    static friendrec.base.FriendRec single() {
        var g = new friendrec.base.FriendRec();
        g.addFriendship(1, 2);
        return g;
    }

    static void fu1() {
        Check.section("FU1: weights, exclusions, heap");
        var g = new friendrec.fu1.FriendRec();
        for (int[] e : SMALL) g.addFriendship(e[0], e[1]);
        Check.eq("weights 1 = mutual count", g.recommendWithScores(1, 5).toString(), "[Rec[id=4, score=2], Rec[id=5, score=1]]");
        g.addFriendship(2, 5, 10);                                  // 2 talks to 5 a lot: 1*10 > 1*1 + 1*1
        Check.eq("weight changes order", g.recommend(1, 5), List.of(5, 4));
        Check.eq("weighted score", g.recommendWithScores(1, 1).get(0).score(), 10L);
        g.addFriendship(1, 3, 6);                                   // 4 now scores 1*1 + 6*1 = 7
        Check.eq("first-hop weight counts too", g.recommendWithScores(1, 2).toString(), "[Rec[id=5, score=10], Rec[id=4, score=7]]");
        g.block(1, 5);
        Check.eq("blocked by user", g.recommend(1, 5), List.of(4));
        g.block(4, 1);
        Check.eq("blocked the other way", g.recommend(1, 5), List.of());
        var h = new friendrec.fu1.FriendRec();
        for (int[] e : SMALL) h.addFriendship(e[0], e[1]);
        h.sendRequest(1, 4);
        Check.eq("request already sent", h.recommend(1, 5), List.of(5));
        Check.eq("request is one-directional", h.recommend(4, 5).contains(1), true);
        Check.eq("zero weight rejected", err(() -> h.addFriendship(1, 9, 0)), "IllegalArgumentException");
        Check.eq("k = 0", h.recommend(1, 0), List.of());
        // Heap keeps the right k among many candidates.
        var big = new friendrec.fu1.FriendRec();
        for (int c = 100; c < 200; c++) big.addFriendship(2, c, c % 7 + 1);
        big.addFriendship(1, 2);
        List<Integer> top = big.recommend(1, 3);
        Check.eq("heap top 3 (weight 7 = ids with c % 7 == 6, smallest ids)", top, List.of(104, 111, 118));
        Check.eq("k larger than candidates", big.recommend(1, 1000).size(), 100);
    }

    static void fu2() {
        Check.section("FU2: incremental cache");
        var g = new friendrec.fu2.FriendRec();
        for (int[] e : SMALL) g.addFriendship(e[0], e[1]);
        Check.eq("first query", g.recommend(1, 5), List.of(4, 5));
        Check.eq("now cached", g.isCached(1), true);
        g.addFriendship(3, 7);                                      // new path 1 - 3 - 7
        Check.eq("add reaches cached user", g.recommend(1, 5), List.of(4, 5, 7));
        g.removeFriendship(2, 4);                                   // 4 drops to one mutual friend
        Check.eq("remove lowers score", g.recommend(1, 5), List.of(4, 5, 7));
        Check.eq("scores after remove", g.recommendWithScores(1, 5).toString(),
                "[Rec[id=4, score=1], Rec[id=5, score=1], Rec[id=7, score=1]]");
        g.addFriendship(1, 4);                                      // 4 becomes a friend: excluded, its friends appear
        Check.eq("new friend excluded, its friends join", g.recommend(1, 5), List.of(5, 6, 7));
        g.removeFriendship(1, 2);                                   // 5 was only reachable through 2; 2 is not a friend-of-friend
        Check.eq("lost path drops candidates", g.recommend(1, 5), List.of(6, 7));
        Check.eq("cached == fresh", g.recommendWithScores(1, 5), g.recommendUncached(1, 5));
        g.addFriendship(3, 7, 5);                                   // weight change
        Check.eq("weight change patches cache", g.recommendWithScores(1, 1).toString(), "[Rec[id=7, score=5]]");
        Check.eq("remove missing edge", g.removeFriendship(8, 9), false);
        g.block(1, 7);
        Check.eq("block applies to cached user", g.recommend(1, 5), List.of(6));
        Check.eq("only queried users cached", g.cachedUsers(), 1);
        // A user cached with no friends picks up a new one.
        var h = new friendrec.fu2.FriendRec();
        h.addFriendship(2, 3);
        Check.eq("empty before", h.recommend(1, 5), List.of());
        h.addFriendship(1, 2);
        Check.eq("first friendship of a cached user", h.recommend(1, 5), List.of(3));
        Check.eq("other side updated", h.recommend(3, 5), List.of(1));
        h.removeFriendship(1, 2);
        Check.eq("back to empty", h.recommend(1, 5), List.of());
        Check.eq("other side back to empty", h.recommend(3, 5), List.of());
    }

    /** Brute-force scores straight from the definition, on an edge-weight matrix. */
    static List<Integer> brute(int[][] w, Set<Long> blocked, Set<Long> sent, int u, int k) {
        int n = w.length;
        List<long[]> c = new ArrayList<>();
        for (int v = 0; v < n; v++) {
            if (v == u || w[u][v] > 0 || blocked.contains(key(u, v)) || blocked.contains(key(v, u)) || sent.contains(key(u, v))) continue;
            long s = 0;
            for (int m = 0; m < n; m++) s += (long) w[u][m] * w[m][v];
            if (s > 0) c.add(new long[]{v, s});
        }
        c.sort((x, y) -> x[1] != y[1] ? Long.compare(y[1], x[1]) : Long.compare(x[0], y[0]));
        List<Integer> out = new ArrayList<>();
        for (int i = 0; i < Math.min(k, c.size()); i++) out.add((int) c.get(i)[0]);
        return out;
    }

    static long key(int a, int b) { return (long) a << 32 | b; }

    static void randomVsBrute() {
        Check.section("random graphs vs brute force (base, FU1)");
        Random rnd = new Random(7);
        int badBase = 0, badFu1 = 0;
        for (int round = 0; round < 200; round++) {
            int n = 3 + rnd.nextInt(10);
            int[][] ones = new int[n][n], w = new int[n][n];
            var b = new friendrec.base.FriendRec();
            var f = new friendrec.fu1.FriendRec();
            Set<Long> blocked = new HashSet<>(), sent = new HashSet<>();
            for (int i = 0; i < n; i++) for (int j = i + 1; j < n; j++) {
                if (rnd.nextInt(3) == 0) {
                    int wt = 1 + rnd.nextInt(4);
                    ones[i][j] = ones[j][i] = 1;
                    w[i][j] = w[j][i] = wt;
                    b.addFriendship(i, j);
                    f.addFriendship(i, j, wt);
                }
            }
            for (int x = 0; x < 3; x++) {
                int p = rnd.nextInt(n), q = rnd.nextInt(n);
                if (rnd.nextBoolean()) { f.block(p, q); blocked.add(key(p, q)); }
                else { f.sendRequest(p, q); sent.add(key(p, q)); }
            }
            int u = rnd.nextInt(n), k = rnd.nextInt(n + 1);
            if (!b.recommend(u, k).equals(brute(ones, Set.of(), Set.of(), u, k))) badBase++;
            if (!f.recommend(u, k).equals(brute(w, blocked, sent, u, k))) badFu1++;
        }
        Check.eq("base matches brute force in 200 graphs", badBase, 0);
        Check.eq("FU1 matches brute force in 200 graphs", badFu1, 0);
    }

    static void randomCacheVsFresh() {
        Check.section("FU2: random updates, cache vs recompute");
        Random rnd = new Random(3);
        int bad = 0, steps = 0;
        for (int round = 0; round < 50; round++) {
            int n = 4 + rnd.nextInt(8);
            var g = new friendrec.fu2.FriendRec();
            for (int step = 0; step < 200; step++, steps++) {
                int a = rnd.nextInt(n), b = rnd.nextInt(n);
                int op = rnd.nextInt(10);
                if (a != b && op < 4) g.addFriendship(a, b, 1 + rnd.nextInt(3));
                else if (op < 7) g.removeFriendship(a, b);
                else if (op == 7) g.block(a, b);
                else if (op == 8) g.sendRequest(a, b);
                int u = rnd.nextInt(n);
                if (!g.recommendWithScores(u, n).equals(g.recommendUncached(u, n))) bad++;
            }
            for (int u = 0; u < n; u++) if (!g.recommendWithScores(u, n).equals(g.recommendUncached(u, n))) bad++;
        }
        Check.eq("cache never disagrees with a fresh computation (" + steps + " steps)", bad, 0);
    }

    static void concurrent() {
        Check.section("FU2: thread safety");
        Check.eq("concurrent readers and writers", () -> {
            var g = new friendrec.fu2.ConcurrentFriendRec();
            int n = 30, threads = 8;
            for (int i = 0; i < n; i++) g.addFriendship(i, (i + 1) % n);
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            AtomicInteger errors = new AtomicInteger();
            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> fs = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                int seed = t;
                fs.add(pool.submit(() -> {
                    Random r = new Random(seed);
                    try {
                        start.await();
                        for (int i = 0; i < 2000; i++) {
                            int a = r.nextInt(n), b = r.nextInt(n);
                            if (seed % 2 == 0) {
                                if (a != b && r.nextBoolean()) g.addFriendship(a, b, 1 + r.nextInt(3)); else g.removeFriendship(a, b);
                            } else {
                                g.recommend(a, 5);
                            }
                        }
                    } catch (Throwable e) { errors.incrementAndGet(); }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> f : fs) { try { f.get(); } catch (Exception e) { errors.incrementAndGet(); } }
            pool.shutdown();
            g.addFriendship(0, 15);
            if (!g.removeFriendship(0, 15) || g.removeFriendship(0, 15)) errors.incrementAndGet();  // returns whether an edge was removed
            int mismatches = 0;                                     // after the dust settles, every cache entry is exact
            for (int u = 0; u < n; u++) {
                List<Integer> fresh = new ArrayList<>();
                for (var rec : g.recommendUncached(u, n)) fresh.add(rec.id());
                if (!g.recommend(u, n).equals(fresh)) mismatches++;
            }
            return errors.get() + " errors, " + mismatches + " mismatches";
        }, "0 errors, 0 mismatches");
    }

    static String err(Runnable r) {
        try { r.run(); return "no exception"; }
        catch (RuntimeException e) { return e.getClass().getSimpleName(); }
    }
}
