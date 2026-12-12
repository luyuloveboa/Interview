package lfuranking;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import testutil.Check;

public class LfuRankingTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        try {
            base();
            baseRandomVsReference();
            fu1ReadThrough();
            fu1TopN();
            fu2Sequential();
            fu2SingleFlight();
            fu2FailureShared();
            fu2Stress();
        } catch (Exception e) {
            Check.fail("unexpected", e.toString());
        }
    }

    static String err(Runnable r) {
        try { r.run(); return "no exception"; }
        catch (RuntimeException e) { return e.getClass().getSimpleName(); }
    }

    static void base() {
        Check.section("base: LFU get / put / eviction");
        var c = new lfuranking.base.LfuCache<String, Integer>(2);
        Check.eq("miss", c.get("a"), null);
        c.put("a", 1);
        c.put("b", 2);
        Check.eq("hit", c.get("a"), 1);                            // a: 2 uses, b: 1
        c.put("c", 3);                                             // evicts b (least frequent)
        Check.eq("least frequent evicted", c.get("b"), null);
        Check.eq("frequent kept", c.get("a"), 1);                  // a: 3
        Check.eq("new key kept", c.get("c"), 3);                   // c: 2
        Check.eq("counts", c.frequency("a") + "," + c.frequency("c"), "3,2");

        var t = new lfuranking.base.LfuCache<String, Integer>(2);
        t.put("x", 1);
        t.put("y", 2);                                             // both count 1, x is older
        t.put("z", 3);
        Check.eq("tie: least recent evicted", t.get("x"), null);
        Check.eq("tie: more recent kept", t.get("y"), 2);

        var u = new lfuranking.base.LfuCache<String, Integer>(2);
        u.put("p", 1);
        u.put("q", 2);
        u.get("p");                                                // p: 2, q: 1
        u.put("q", 20);                                            // update counts as a use: q: 2, q now more recent
        u.put("r", 3);                                             // tie at 2: p is least recent
        Check.eq("update counts as a use", u.get("q"), 20);
        Check.eq("tie at higher count: least recent evicted", u.get("p"), null);
        Check.eq("size at capacity", u.size(), 2);

        var one = new lfuranking.base.LfuCache<String, Integer>(1);
        one.put("a", 1);
        one.get("a");
        one.get("a");
        one.put("b", 2);                                           // capacity 1: new key always replaces
        Check.eq("capacity 1 replaces even a hot key", one.get("a") + "," + one.get("b"), "null,2");
        Check.eq("put then get gives count 2", one.frequency("b"), 2);
        Check.eq("capacity 0 rejected", err(() -> new lfuranking.base.LfuCache<String, Integer>(0)), "IllegalArgumentException");
        Check.eq("null value rejected", err(() -> c.put("n", null)), "NullPointerException");
        Check.eq("rejected null takes no slot", c.size(), 2);
    }

    /** Naive reference: on eviction scan for min (count, last use). */
    static final class RefLfu {
        final int cap; long tick = 0;
        final Map<Integer, int[]> m = new HashMap<>();             // key -> {value}
        final Map<Integer, Integer> cnt = new HashMap<>();
        final Map<Integer, Long> last = new HashMap<>();
        RefLfu(int cap) { this.cap = cap; }
        Integer get(int k) {
            if (!m.containsKey(k)) return null;
            cnt.merge(k, 1, Integer::sum); last.put(k, ++tick);
            return m.get(k)[0];
        }
        void put(int k, int v) {
            if (m.containsKey(k)) { m.get(k)[0] = v; cnt.merge(k, 1, Integer::sum); last.put(k, ++tick); return; }
            if (m.size() == cap) {
                int victim = Collections.min(m.keySet(), Comparator.<Integer>comparingInt(cnt::get).thenComparingLong(last::get));
                m.remove(victim); cnt.remove(victim); last.remove(victim);
            }
            m.put(k, new int[]{v}); cnt.put(k, 1); last.put(k, ++tick);
        }
    }

    static void baseRandomVsReference() {
        Check.section("base + FU1 + FU2: random ops vs naive reference");
        Random rnd = new Random(7);
        int bad = 0, badTop = 0;
        for (int round = 0; round < 200; round++) {
            int cap = 1 + rnd.nextInt(6);
            var b = new lfuranking.base.LfuCache<Integer, Integer>(cap);
            var f1 = new lfuranking.fu1.RankingCache<Integer, Integer>(cap, k -> -k);
            var f2 = new lfuranking.fu2.RankingCache<Integer, Integer>(cap, k -> -k);
            RefLfu ref = new RefLfu(cap);
            for (int step = 0; step < 150; step++) {
                int k = rnd.nextInt(10);
                if (rnd.nextBoolean()) {
                    int v = rnd.nextInt(100);
                    b.put(k, v); f1.put(k, v); f2.put(k, v); ref.put(k, v);
                } else {
                    Integer exp = ref.get(k);
                    if (!Objects.equals(b.get(k), exp)) bad++;
                    if (exp == null) ref.put(k, -k);               // read-through caches load -k on a miss
                    Integer want = exp == null ? -k : exp;
                    if (!Objects.equals(f1.get(k), want)) bad++;
                    if (!Objects.equals(f2.get(k), want)) bad++;
                    if (exp == null) b.put(k, -k);                 // keep base in step with the others
                }
                if (b.size() != ref.m.size() || f1.size() != ref.m.size() || f2.size() != ref.m.size()) bad++;
                List<Integer> expTop = new ArrayList<>(ref.m.keySet());
                expTop.sort(Comparator.<Integer>comparingInt(ref.cnt::get).thenComparingLong(ref.last::get).reversed());
                expTop = expTop.subList(0, Math.min(3, expTop.size()));
                if (!f1.topN(3).equals(expTop) || !f2.topN(3).equals(expTop)) badTop++;
            }
        }
        Check.eq("200 runs x 150 steps: values and sizes match", bad, 0);
        Check.eq("topN(3) matches reference ordering", badTop, 0);
    }

    static void fu1ReadThrough() {
        Check.section("FU1: read-through over the ranking API");
        var api = new lfuranking.fu1.FakeRankingApi<String, Integer>(k -> k.startsWith("none") ? null : k.length());
        var c = new lfuranking.fu1.RankingCache<String, Integer>(2, api);
        Check.eq("miss loads", c.get("apple"), 5);
        Check.eq("one call", api.calls(), 1);
        Check.eq("hit does not call", c.get("apple") + " calls=" + api.calls(), "5 calls=1");
        Check.eq("miss counts as the first use", c.frequency("apple"), 2);
        c.get("kiwi");
        c.get("fig");                                              // apple 2, kiwi 1: loading fig evicts kiwi
        Check.eq("LFU eviction on load", c.frequency("kiwi") + "," + c.frequency("fig"), "0,1");
        c.get("kiwi");                                             // reloaded: second call for kiwi
        Check.eq("evicted key is fetched again", api.calls("kiwi"), 2);
        Check.eq("null answer returned", c.get("none1"), null);
        Check.eq("null answer not cached", c.get("none1") + " calls=" + api.calls("none1"), "null calls=2");
        Check.eq("null answer takes no slot", c.size(), 2);
        Check.eq("null api rejected", err(() -> new lfuranking.fu1.RankingCache<String, Integer>(2, null)), "NullPointerException");
    }

    static void fu1TopN() {
        Check.section("FU1: topN");
        var api = new lfuranking.fu1.FakeRankingApi<String, Integer>(String::length);
        var c = new lfuranking.fu1.RankingCache<String, Integer>(5, api);
        for (String k : List.of("a", "b", "b", "c", "c", "c", "d", "d"))
            c.get(k);                                              // a1 b2 c3 d2 (d more recent than b)
        Check.eq("top 3, ties most recent first", c.topN(3), List.of("c", "d", "b"));
        Check.eq("top 1", c.topN(1), List.of("c"));
        Check.eq("n larger than size", c.topN(10), List.of("c", "d", "b", "a"));
        Check.eq("n = 0", c.topN(0), List.of());
        Check.eq("negative n rejected", err(() -> c.topN(-1)), "IllegalArgumentException");
        Check.eq("topN does not count as use", c.frequency("c"), 3);
        Check.eq("empty cache", new lfuranking.fu1.RankingCache<String, Integer>(3, api).topN(2), List.of());
        Check.eq("API calls = distinct keys", api.calls(), 4);
    }

    static void fu2Sequential() {
        Check.section("FU2: same behavior single-threaded");
        var api = new lfuranking.fu2.FakeRankingApi<String, Integer>(String::length);
        var c = new lfuranking.fu2.RankingCache<String, Integer>(2, api);
        Check.eq("miss loads", c.get("abc"), 3);
        Check.eq("hit", c.get("abc") + " calls=" + api.calls(), "3 calls=1");
        c.get("de");
        c.get("f");                                                // evicts de
        Check.eq("eviction", c.frequency("de") + "," + c.frequency("abc"), "0,2");
        Check.eq("topN", c.topN(2), List.of("abc", "f"));
        c.put("abc", 99);
        Check.eq("put overrides", c.get("abc"), 99);
    }

    /** Waits (up to 5 s) until every thread is parked or finished. */
    static boolean awaitAllWaiting(List<Thread> ts) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            boolean all = true;
            for (Thread t : ts) if (t.isAlive() && t.getState() != Thread.State.WAITING) all = false;
            if (all) return true;
            Thread.sleep(1);
        }
        return false;
    }

    static void joinAll(List<Thread> ts) throws InterruptedException {
        for (Thread t : ts) t.join(20000);
    }

    /**
     * The proof: the fake API blocks until all 16 callers are parked (1 inside fetch, 15 waiting on its
     * future), so every caller really misses while the load is in flight. Exactly one API call must happen.
     */
    static void fu2SingleFlight() throws Exception {
        Check.section("FU2: concurrent misses for one key call the API once");
        CountDownLatch release = new CountDownLatch(1);
        var api = new lfuranking.fu2.FakeRankingApi<String, Integer>(k -> {
            try { release.await(); } catch (InterruptedException e) { throw new IllegalStateException(e); }
            return 42;
        });
        var c = new lfuranking.fu2.RankingCache<String, Integer>(4, api);
        ConcurrentLinkedQueue<Integer> results = new ConcurrentLinkedQueue<>();
        List<Thread> ts = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            Thread t = new Thread(() -> results.add(c.get("hot")));
            t.setDaemon(true);
            t.start();
            ts.add(t);
        }
        Check.eq("all 16 callers parked", awaitAllWaiting(ts), true);
        Check.eq("exactly one fetch started while all callers wait", api.calls(), 1);
        release.countDown();
        joinAll(ts);
        Check.eq("API called once", api.calls("hot"), 1);
        Check.eq("all 16 callers got the value", new HashSet<>(results) + " x" + results.size(), "[42] x16");
        Check.eq("every get counted as a use", c.frequency("hot"), 16);
        Check.eq("cached afterwards, no new call", c.get("hot") + " calls=" + api.calls(), "42 calls=1");

        // A miss on another key is not blocked by an in-flight load.
        CountDownLatch slowRelease = new CountDownLatch(1);
        var api2 = new lfuranking.fu2.FakeRankingApi<String, Integer>(k -> {
            if (k.equals("slow")) {
                try { slowRelease.await(); } catch (InterruptedException e) { throw new IllegalStateException(e); }
            }
            return k.length();
        });
        var c2 = new lfuranking.fu2.RankingCache<String, Integer>(4, api2);
        Thread slow = new Thread(() -> c2.get("slow"));
        slow.setDaemon(true);
        slow.start();
        Check.eq("other keys load while one is in flight", () -> c2.get("fast"), 4);
        slowRelease.countDown();
        slow.join(20000);
        Check.eq("slow key cached after release", c2.frequency("slow"), 1);

        // A put that lands while the load is in flight wins: the loader keeps the newer cached value.
        CountDownLatch putRelease = new CountDownLatch(1);
        var api3 = new lfuranking.fu2.FakeRankingApi<String, Integer>(k -> {
            try { putRelease.await(); } catch (InterruptedException e) { throw new IllegalStateException(e); }
            return 1;
        });
        var c3 = new lfuranking.fu2.RankingCache<String, Integer>(4, api3);
        AtomicReference<Integer> loaded = new AtomicReference<>();
        Thread loader = new Thread(() -> loaded.set(c3.get("k")));
        loader.setDaemon(true);
        loader.start();
        Check.eq("loader parked in fetch", awaitAllWaiting(List.of(loader)) && api3.calls() == 1, true);
        c3.put("k", 99);
        putRelease.countDown();
        loader.join(20000);
        Check.eq("put during load wins", loaded.get() + "," + c3.get("k"), "99,99");
        Check.eq("put + load + get counted as 3 uses", c3.frequency("k"), 3);
    }

    static void fu2FailureShared() throws Exception {
        Check.section("FU2: API failure");
        AtomicInteger mode = new AtomicInteger(1);                  // 1 = fail, 0 = ok
        CountDownLatch release = new CountDownLatch(1);
        var api = new lfuranking.fu2.FakeRankingApi<String, Integer>(k -> {
            if (mode.get() == 1) {
                try { release.await(); } catch (InterruptedException e) { throw new IllegalStateException(e); }
                throw new IllegalStateException("ranking service down");
            }
            return 7;
        });
        var c = new lfuranking.fu2.RankingCache<String, Integer>(4, api);
        AtomicInteger failures = new AtomicInteger();
        List<Thread> ts = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            Thread t = new Thread(() -> {
                try { c.get("k"); } catch (IllegalStateException e) { failures.incrementAndGet(); }
            });
            t.setDaemon(true);
            t.start();
            ts.add(t);
        }
        Check.eq("all 8 callers parked", awaitAllWaiting(ts), true);
        release.countDown();
        joinAll(ts);
        Check.eq("all waiters see the same failure", failures.get(), 8);
        Check.eq("one shared call", api.calls(), 1);
        Check.eq("failure not cached", c.size(), 0);
        mode.set(0);
        Check.eq("next get retries", c.get("k") + " calls=" + api.calls(), "7 calls=2");
    }

    /** Many threads, many keys, capacity large enough: each key fetched exactly once; counts add up. */
    static void fu2Stress() throws Exception {
        Check.section("FU2: stress");
        int dup = 0, wrong = 0;
        for (int iter = 0; iter < 20; iter++) {
            final int seed = iter;
            var api = new lfuranking.fu2.FakeRankingApi<Integer, Integer>(k -> k * 10);
            var c = new lfuranking.fu2.RankingCache<Integer, Integer>(200, api);
            AtomicInteger bad = new AtomicInteger();
            CountDownLatch go = new CountDownLatch(1);
            List<Thread> ts = new ArrayList<>();
            for (int id = 0; id < 8; id++) {
                final int tid = id;
                Thread t = new Thread(() -> {
                    try { go.await(); } catch (InterruptedException e) { return; }
                    List<Integer> keys = new ArrayList<>();
                    for (int k = 0; k < 100; k++) keys.add(k);
                    Collections.shuffle(keys, new Random(seed * 31 + tid));
                    for (int k : keys) if (c.get(k) != k * 10) bad.incrementAndGet();
                });
                t.setDaemon(true);
                t.start();
                ts.add(t);
            }
            go.countDown();
            joinAll(ts);
            for (int k = 0; k < 100; k++) {
                if (api.calls(k) != 1) dup++;
                if (c.frequency(k) != 8) wrong++;
            }
            wrong += bad.get();
        }
        Check.eq("each key fetched once (20 rounds x 8 threads x 100 keys)", dup, 0);
        Check.eq("right values, each key counted 8 times", wrong, 0);

        // Small capacity: evictions under contention must keep the structure consistent.
        var api = new lfuranking.fu2.FakeRankingApi<Integer, Integer>(k -> k);
        var c = new lfuranking.fu2.RankingCache<Integer, Integer>(16, api);
        AtomicInteger bad = new AtomicInteger();
        CountDownLatch go = new CountDownLatch(1);
        List<Thread> ts = new ArrayList<>();
        for (int id = 0; id < 8; id++) {
            final int tid = id;
            Thread t = new Thread(() -> {
                try { go.await(); } catch (InterruptedException e) { return; }
                Random r = new Random(tid);
                for (int i = 0; i < 20000; i++) {
                    int k = r.nextInt(100);
                    if (r.nextInt(10) == 0) c.topN(5);
                    else if (c.get(k) != k) bad.incrementAndGet();
                }
            });
            t.setDaemon(true);
            t.start();
            ts.add(t);
        }
        go.countDown();
        joinAll(ts);
        Check.eq("eviction stress: right values", bad.get(), 0);
        Check.eq("eviction stress: size <= capacity", c.size() <= 16, true);
        Check.eq("eviction stress: topN sized by cache", c.topN(100).size(), c.size());
    }
}
