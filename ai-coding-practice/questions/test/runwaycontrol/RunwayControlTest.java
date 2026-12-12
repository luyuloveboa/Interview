package runwaycontrol;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import testutil.Check;

public class RunwayControlTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        base();
        fu1();
        fu2Basics();
        fu2MatchesFu1WhenOnline();
        fu2CommittedNeverMove();
        fu2Concurrent();
    }

    static String error(Runnable r) {
        try { r.run(); return "no error"; } catch (RuntimeException e) { return e.getClass().getSimpleName(); }
    }

    // ---------------- base ----------------

    static runwaycontrol.base.RunwayScheduler.Request b(String id, boolean land, long t) {
        return new runwaycontrol.base.RunwayScheduler.Request(id,
                land ? runwaycontrol.base.RunwayScheduler.Type.LAND : runwaycontrol.base.RunwayScheduler.Type.TAKEOFF, t);
    }

    static void base() {
        Check.section("base: one runway, landings first, separation");
        var s = new runwaycontrol.base.RunwayScheduler(5);
        Check.eq("landings jump the queue", s.schedule(List.of(b("T1", false, 0), b("L1", true, 2), b("T2", false, 3),
                b("L2", true, 4), b("T3", false, 20))).toString(), "[T1@0, L1@5, L2@10, T2@15, T3@20]");
        Check.eq("same time: landing first", s.schedule(List.of(b("T", false, 7), b("L", true, 7))).toString(), "[L@7, T@12]");
        Check.eq("a started takeoff is not interrupted", s.schedule(List.of(b("T", false, 0), b("L", true, 1))).toString(), "[T@0, L@5]");
        Check.eq("idle runway jumps to the next request", s.schedule(List.of(b("A", true, 100), b("B", false, 3))).toString(), "[B@3, A@100]");
        Check.eq("gap exactly the separation", s.schedule(List.of(b("A", true, 0), b("B", true, 5))).toString(), "[A@0, B@5]");
        Check.eq("ties: earlier request, then input order", s.schedule(List.of(b("X", false, 1), b("Y", false, 0), b("Z", false, 0))).toString(),
                "[Y@0, Z@5, X@10]");
        Check.eq("slot keeps the requested time", s.schedule(List.of(b("A", true, 0), b("B", true, 1))).get(1).requested(), 1L);
        Check.eq("empty", s.schedule(List.of()), List.of());
        Check.eq("separation 0", new runwaycontrol.base.RunwayScheduler(0).schedule(List.of(b("T", false, 0), b("L", true, 0))).toString(), "[L@0, T@0]");
        Check.eq("negative times work", s.schedule(List.of(b("A", true, -10))).toString(), "[A@-10]");
        Check.eq("duplicate id", error(() -> s.schedule(List.of(b("A", true, 0), b("A", false, 1)))), "IllegalArgumentException");
        Check.eq("negative separation", error(() -> new runwaycontrol.base.RunwayScheduler(-1)), "IllegalArgumentException");
        var many = new ArrayList<runwaycontrol.base.RunwayScheduler.Request>();
        for (int i = 0; i < 200_000; i++) many.add(b("p" + i, i % 3 == 0, i / 2));
        Check.eq("200k requests, last start", () -> s.schedule(many).get(199_999).start(), 999_995L);
    }

    // ---------------- FU1 ----------------

    static final runwaycontrol.fu1.RunwayController.Type E1 = runwaycontrol.fu1.RunwayController.Type.EMERGENCY,
            L1 = runwaycontrol.fu1.RunwayController.Type.LAND, T1 = runwaycontrol.fu1.RunwayController.Type.TAKEOFF;

    static void fu1() {
        Check.section("FU1: several runways, emergencies preempt");
        var c = new runwaycontrol.fu1.RunwayController(2, 10);
        c.request("A", T1, 0);
        c.request("B", L1, 0);
        c.request("C", T1, 0);
        c.request("D", L1, 1);
        Check.eq("two runways", c.schedule().toString(), "[B@0/r0, A@0/r1, D@10/r0, C@10/r1]");

        var one = new runwaycontrol.fu1.RunwayController(1, 10);
        one.request("L", L1, 0);
        one.request("T1", T1, 0);
        one.request("T2", T1, 5);
        Check.eq("before the emergency", one.schedule().toString(), "[L@0/r0, T1@10/r0, T2@20/r0]");
        one.request("E", E1, 12);
        Check.eq("emergency at 12 pushes T2, T1 already started", one.schedule().toString(), "[L@0/r0, T1@10/r0, E@20/r0, T2@30/r0]");

        var two = new runwaycontrol.fu1.RunwayController(1, 10);
        two.request("L", L1, 0);
        two.request("T1", T1, 0);
        two.request("T2", T1, 5);
        two.request("E", E1, 5);
        Check.eq("emergency at 5 goes before both takeoffs", two.schedule().toString(), "[L@0/r0, E@10/r0, T1@20/r0, T2@30/r0]");

        var three = new runwaycontrol.fu1.RunwayController(1, 10);
        three.request("L", L1, 3);
        three.request("E", E1, 3);
        three.request("X", L1, 0);
        Check.eq("emergency beats a landing", three.schedule().toString(), "[X@0/r0, E@10/r0, L@20/r0]");

        var idle = new runwaycontrol.fu1.RunwayController(3, 10);
        idle.request("A", L1, 50);
        idle.request("B", L1, 50);
        idle.request("C", T1, 51);
        Check.eq("lowest free runway first, no slot before the request", idle.schedule().toString(), "[A@50/r0, B@50/r1, C@51/r2]");
        var late = new runwaycontrol.fu1.RunwayController(2, 10);
        late.request("A", L1, 0);
        late.request("B", L1, 30);
        late.request("C", T1, 30);
        Check.eq("an idle runway does not serve the past", late.schedule().toString(), "[A@0/r0, B@30/r0, C@30/r1]");
        Check.eq("empty", new runwaycontrol.fu1.RunwayController(2, 5).schedule(), List.of());
        Check.eq("duplicate id", error(() -> late.request("A", T1, 1)), "IllegalArgumentException");
        Check.eq("zero runways", error(() -> new runwaycontrol.fu1.RunwayController(0, 1)), "IllegalArgumentException");
        Check.eq("invariants on random input", fu1Valid(new Random(7), 3, 7, 500), "ok");
    }

    /** Every request scheduled once, never before its time, separation per runway respected. */
    static String fu1Valid(Random rnd, int runways, long sep, int n) {
        var c = new runwaycontrol.fu1.RunwayController(runways, sep);
        Map<String, Long> times = new HashMap<>();
        for (int i = 0; i < n; i++) {
            long t = rnd.nextInt(n * 2);
            var type = runwaycontrol.fu1.RunwayController.Type.values()[rnd.nextInt(3)];
            c.request("p" + i, type, t);
            times.put("p" + i, t);
        }
        var slots = c.schedule();
        if (slots.size() != n) return "size " + slots.size();
        long[] lastStart = new long[runways];
        Arrays.fill(lastStart, Long.MIN_VALUE / 2);
        Set<String> seen = new HashSet<>();
        for (var s : slots) {
            if (!seen.add(s.id())) return "twice " + s.id();
            if (s.start() < times.get(s.id())) return "too early " + s;
            if (s.start() - lastStart[s.runway()] < sep) return "separation " + s;
            lastStart[s.runway()] = s.start();
        }
        return "ok";
    }

    // ---------------- FU2 ----------------

    static final runwaycontrol.fu2.RunwayController.Type E2 = runwaycontrol.fu2.RunwayController.Type.EMERGENCY,
            L2 = runwaycontrol.fu2.RunwayController.Type.LAND, T2 = runwaycontrol.fu2.RunwayController.Type.TAKEOFF;

    static void fu2Basics() {
        Check.section("FU2: commit, cancel, delay");
        var c = new runwaycontrol.fu2.RunwayController(1, 10);
        Check.eq("first request", c.request("A", T2, 0, 0).toString(), "A@0/r0");
        Check.eq("landing at the same moment takes the slot", c.request("B", L2, 0, 0).toString(), "B@0/r0");
        Check.eq("A moved", c.schedule(0).toString(), "[B@0/r0, A@10/r0]");
        Check.eq("C behind A", c.request("C", T2, 5, 1).toString(), "C@20/r0");
        Check.eq("cannot cancel a started op", c.cancel("B", 2), false);
        Check.eq("cancel A", c.cancel("A", 2), true);
        Check.eq("cancel twice", c.cancel("A", 2), false);
        Check.eq("cancel unknown", c.cancel("Q", 2), false);
        Check.eq("C moves up", c.schedule(2).toString(), "[B@0/r0, C@10/r0]");
        Check.eq("delay C by 15 from its slot", c.delay("C", 15, 3).toString(), "C@25/r0");
        Check.eq("emergency in the gap", c.request("E", E2, 0, 4).toString(), "E@10/r0");
        Check.eq("everything", c.schedule(30).toString(), "[B@0/r0, E@10/r0, C@25/r0]");
        Check.eq("cannot cancel after start", c.cancel("C", 30), false);
        Check.eq("cannot delay after start", error(() -> c.delay("C", 5, 30)), "IllegalStateException");
        Check.eq("cancelled id cannot be reused", error(() -> c.request("A", L2, 40, 30)), "IllegalArgumentException");
        Check.eq("late caller: clock does not go back", c.request("F", L2, 0, 5).toString(), "F@35/r0");
        Check.eq("clock", c.clock(), 30L);
        Check.eq("zero delay", error(() -> c.delay("F", 0, 30)), "IllegalArgumentException");
        Check.eq("schedule is read-only", error(() -> c.schedule(30).clear()), "UnsupportedOperationException");

        var two = new runwaycontrol.fu2.RunwayController(2, 10);
        two.request("A", T2, 0, 0);
        two.request("B", T2, 0, 0);
        two.request("C", T2, 0, 0);
        Check.eq("two runways", two.schedule(0).toString(), "[A@0/r0, B@0/r1, C@10/r0]");
        Check.eq("emergency at 5 takes the first free runway", two.request("E", E2, 5, 5).toString(), "E@10/r0");
        Check.eq("C pushed to runway 1", two.schedule(5).toString(), "[A@0/r0, B@0/r1, E@10/r0, C@10/r1]");
        Check.eq("delayed emergency: C takes 10, E gets the other runway at 11", two.delay("E", 1, 6).toString(), "E@11/r1");
        Check.eq("plan after the delay", two.schedule(6).toString(), "[A@0/r0, B@0/r1, C@10/r0, E@11/r1]");
    }

    /** Requests made online (now = their time) with no cancels give exactly FU1's batch plan. */
    static void fu2MatchesFu1WhenOnline() {
        Check.section("FU2: online plan equals FU1 batch plan");
        String result = "ok";
        for (int seed = 0; seed < 30 && result.equals("ok"); seed++) {
            Random rnd = new Random(seed);
            int runways = 1 + rnd.nextInt(3);
            long sep = rnd.nextInt(8);
            var batch = new runwaycontrol.fu1.RunwayController(runways, sep);
            var online = new runwaycontrol.fu2.RunwayController(runways, sep);
            long t = 0;
            for (int i = 0; i < 120; i++) {
                t += rnd.nextInt(4);
                int k = rnd.nextInt(3);
                batch.request("p" + i, runwaycontrol.fu1.RunwayController.Type.values()[k], t);
                online.request("p" + i, runwaycontrol.fu2.RunwayController.Type.values()[k], t, t);
            }
            String a = batch.schedule().toString(), b2 = online.schedule(t).toString();
            if (!a.equals(b2)) result = "seed " + seed + "\n batch  " + a + "\n online " + b2;
        }
        Check.eq("30 random runs", result, "ok");
    }

    /** Random requests, cancels and delays: an operation that started never moves or disappears. */
    static void fu2CommittedNeverMove() {
        Check.section("FU2: history never changes");
        String result = "ok";
        for (int seed = 0; seed < 20 && result.equals("ok"); seed++) {
            Random rnd = new Random(100 + seed);
            var c = new runwaycontrol.fu2.RunwayController(1 + rnd.nextInt(3), 1 + rnd.nextInt(6));
            Map<String, String> started = new HashMap<>();
            long now = 0;
            for (int i = 0; i < 300 && result.equals("ok"); i++) {
                now += rnd.nextInt(3);
                int op = rnd.nextInt(10);
                String id = "p" + rnd.nextInt(Math.max(1, i));
                if (op < 6) c.request("p" + i, runwaycontrol.fu2.RunwayController.Type.values()[rnd.nextInt(3)], now + rnd.nextInt(20) - 5, now);
                else if (op < 8) c.cancel(id, now);
                else try { c.delay(id, 1 + rnd.nextInt(10), now); } catch (IllegalStateException ignored) {}
                Map<String, String> current = new HashMap<>();
                for (var s : c.schedule(now)) {
                    current.put(s.id(), s.toString());
                    if (s.start() < now) started.putIfAbsent(s.id(), s.toString());
                                    }
                for (var e : started.entrySet())
                    if (!e.getValue().equals(current.get(e.getKey()))) result = "seed " + seed + ": " + e.getValue() + " became " + current.get(e.getKey());
            }
        }
        Check.eq("20 random runs", result, "ok");
    }

    static void fu2Concurrent() {
        Check.section("FU2: concurrent requests, cancels and delays");
        int threads = 8, ops = 400;
        long sep = 3;
        var c = new runwaycontrol.fu2.RunwayController(2, sep);
        AtomicLong clock = new AtomicLong();
        Set<String> alive = ConcurrentHashMap.newKeySet();
        CyclicBarrier start = new CyclicBarrier(threads);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<?>> fs = new ArrayList<>();
        for (int th = 0; th < threads; th++) {
            final int id = th;
            fs.add(pool.submit(() -> {
                start.await();
                Random rnd = new Random(id);
                List<String> mine = new ArrayList<>();
                for (int i = 0; i < ops; i++) {
                    long now = clock.getAndAdd(1);
                    int op = rnd.nextInt(10);
                    if (op < 7 || mine.isEmpty()) {
                        String name = "t" + id + "-" + i;
                        c.request(name, runwaycontrol.fu2.RunwayController.Type.values()[rnd.nextInt(3)], now + rnd.nextInt(50), now);
                        alive.add(name);
                        mine.add(name);
                    } else if (op < 9) {
                        String name = mine.get(rnd.nextInt(mine.size()));
                        if (c.cancel(name, now)) alive.remove(name);
                    } else {
                        try { c.delay(mine.get(rnd.nextInt(mine.size())), 1 + rnd.nextInt(5), now); } catch (IllegalStateException ignored) {}
                    }
                }
                return null;
            }));
        }
        String err = "none";
        for (Future<?> f : fs) {
            try { f.get(60, TimeUnit.SECONDS); } catch (Exception e) { err = String.valueOf(e); }
        }
        pool.shutdownNow();
        Check.eq("no thread failed", err, "none");
        var slots = c.schedule(Long.MAX_VALUE / 4);
        Set<String> ids = new HashSet<>();
        long[] last = {Long.MIN_VALUE / 2, Long.MIN_VALUE / 2};
        String bad = "ok";
        for (var s : slots) {
            if (!ids.add(s.id())) bad = "twice " + s;
            if (s.start() < s.requested()) bad = "before its time " + s;
            if (s.start() - last[s.runway()] < sep) bad = "separation " + s;
            last[s.runway()] = s.start();
        }
        Check.eq("each live op scheduled once, cancelled ones gone", ids.equals(alive), true);
        Check.eq("separation and times hold", bad, "ok");
    }
}
