package graphstore.fu2;

import testutil.Check;
import java.util.*;
import java.util.concurrent.*;

public final class GraphStoreTest {
    private static int passed = 0;

    public static void main(String[] args) { run(); }

    /** Runs every test method of this version; each is one check. */
    public static void run() {
        Check.section("fu2");
        Check.eq("fu2: deleteRemovesAllEdges", () -> { try { deleteRemovesAllEdges(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("fu2: deleteWithReverseEdges", () -> { try { deleteWithReverseEdges(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("fu2: deleteUnknownIsFalse", () -> { try { deleteUnknownIsFalse(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("fu2: incomingWithoutReverse", () -> { try { incomingWithoutReverse(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("fu2: incomingAfterOverwriteAndDisconnect", () -> { try { incomingAfterOverwriteAndDisconnect(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("fu2: concurrentReadersAndWriters", () -> { try { concurrentReadersAndWriters(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
    }

    static GraphStore store(String... ids) {
        GraphStore g = new GraphStore();
        for (String id : ids) g.upsert(new GraphStore.GraphObject(id, Map.of()));
        return g;
    }

    static void deleteRemovesAllEdges() {
        GraphStore g = store("a", "b", "c");
        g.connect("a", "follows", "b", Map.of());
        g.connect("c", "follows", "b", Map.of());
        g.connect("b", "likes", "a", Map.of());
        g.connect("b", "knows", "b", Map.of());
        eq(true, g.deleteObject("b"), "deleted");
        eq(0, g.outgoing("a").size(), "a's edge to b gone");
        eq(0, g.outgoing("c").size(), "c's edge to b gone");
        eq(false, g.hasEdge("b", "knows", "b"), "self loop gone");
        expectIae(() -> g.outgoing("b"));
        g.checkInvariant();
        passed++;
    }

    static void deleteWithReverseEdges() {
        GraphStore g = store("p", "c", "x");
        g.registerReverse("parent_of", "child_of");
        g.registerReverse("friend", "friend");
        g.connect("p", "parent_of", "c", Map.of());
        g.connect("c", "friend", "x", Map.of());
        g.connect("x", "friend", "x", Map.of());
        g.deleteObject("c");
        eq(0, g.outgoing("p").size(), "parent_of removed");
        eq(1, g.outgoing("x").size(), "only x's symmetric self loop left");
        g.checkInvariant();
        g.deleteObject("x");
        g.checkInvariant();
        passed++;
    }

    static void deleteUnknownIsFalse() {
        GraphStore g = store("a");
        eq(false, g.deleteObject("nope"), "unknown");
        eq(true, g.deleteObject("a"), "known");
        eq(false, g.deleteObject("a"), "already deleted");
        passed++;
    }

    static void incomingWithoutReverse() {
        GraphStore g = store("x", "a", "b", "c");
        g.connect("a", "follows", "x", Map.of());
        g.connect("b", "follows", "x", Map.of());
        g.connect("c", "likes", "x", Map.of());
        List<String> sources = new ArrayList<>();
        for (GraphStore.Edge e : g.incoming("x", "follows")) sources.add(e.sourceId());
        eq(List.of("a", "b"), sources, "followers of x");
        eq(0, g.incoming("x", "blocks").size(), "none");
        passed++;
    }

    static void incomingAfterOverwriteAndDisconnect() {
        GraphStore g = store("x", "a");
        g.connect("a", "rates", "x", Map.of("stars", 3));
        g.connect("a", "rates", "x", Map.of("stars", 5));
        eq(5, g.incoming("x", "rates").get(0).properties().get("stars"), "incoming sees overwrite");
        g.disconnect("a", "rates", "x");
        eq(0, g.incoming("x", "rates").size(), "incoming sees disconnect");
        g.checkInvariant();
        passed++;
    }

    static void concurrentReadersAndWriters() throws Exception {
        int n = 50;
        String[] ids = new String[n];
        for (int i = 0; i < n; i++) ids[i] = "n" + i;
        GraphStore g = store(ids);
        g.registerReverse("parent_of", "child_of");
        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> fs = new ArrayList<>();
        for (int t = 0; t < 4; t++) {
            final long seed = t;
            fs.add(pool.submit(() -> { // writers
                Random rnd = new Random(seed);
                start.await();
                for (int i = 0; i < 5_000; i++) {
                    String a = ids[rnd.nextInt(n)];
                    String b = ids[rnd.nextInt(n)];
                    if (rnd.nextBoolean()) g.connect(a, "parent_of", b, Map.of("i", i));
                    else g.disconnect(b, "child_of", a);
                }
                return null;
            }));
        }
        for (int t = 0; t < 4; t++) {
            final long seed = 100 + t;
            fs.add(pool.submit(() -> { // readers check the invariant while writers run
                Random rnd = new Random(seed);
                start.await();
                for (int i = 0; i < 5_000; i++) {
                    String a = ids[rnd.nextInt(n)];
                    for (GraphStore.Edge e : g.outgoing(a, "parent_of")) {
                        if (e.sourceId() == null || e.targetId() == null) throw new AssertionError("bad edge");
                    }
                    g.incoming(a, "child_of");
                    if (i % 250 == 0) g.checkInvariant(); // read lock: a consistent snapshot
                }
                return null;
            }));
        }
        start.countDown();
        for (Future<?> f : fs) f.get(60, TimeUnit.SECONDS);
        pool.shutdown();
        g.checkInvariant();
        passed++;
    }

    static void expectIae(Runnable r) {
        try {
            r.run();
            throw new AssertionError("expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // ok
        }
    }

    static void eq(Object expected, Object actual, String what) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError(what + ": expected " + expected + " but was " + actual);
        }
    }
}
