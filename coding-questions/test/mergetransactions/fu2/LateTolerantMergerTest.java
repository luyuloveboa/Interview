package mergetransactions.fu2;

import testutil.Check;
import java.util.*;

/** TransactionMerger (Part 1) in this package is the oracle; StreamingMerger is Part 2. */
public final class LateTolerantMergerTest {
    static int passed = 0;

    public static void main(String[] args) {
        run();
        System.out.println("LateTolerantMergerTest (fu2): " + passed + " tests passed");
    }

    /** Runs every test method of this version; each is one check. */
    public static void run() {
        Check.section("Merge transactions fu2");
        Check.eq("fu2: reordersWithinLateness", () -> { reordersWithinLateness(); return "ok"; }, "ok");
        Check.eq("fu2: lateRecordGoesToLateList", () -> { lateRecordGoesToLateList(); return "ok"; }, "ok");
        Check.eq("fu2: exactlyAtWatermarkIsAccepted", () -> { exactlyAtWatermarkIsAccepted(); return "ok"; }, "ok");
        Check.eq("fu2: zeroLatenessIsPart2", () -> { zeroLatenessIsPart2(); return "ok"; }, "ok");
        Check.eq("fu2: randomizedBoundedDisorderMatchesBatch", () -> { randomizedBoundedDisorderMatchesBatch(); return "ok"; }, "ok");
        Check.eq("fu2: badRecordFailsFast", () -> { badRecordFailsFast(); return "ok"; }, "ok");
        Check.eq("fu2: watermarkAloneClosesGroups", () -> { watermarkAloneClosesGroups(); return "ok"; }, "ok");
        Check.eq("fu2: callerReusingListIsSafe", () -> { callerReusingListIsSafe(); return "ok"; }, "ok");
        Check.eq("fu2: acceptAfterFlushFails", () -> { acceptAfterFlushFails(); return "ok"; }, "ok");
        Check.eq("fu2: hugeLatenessDoesNotOverflow", () -> { hugeLatenessDoesNotOverflow(); return "ok"; }, "ok");
    }

    static List<String> r(String u, String a, String m, String t) {
        return List.of(u, a, m, t);
    }

    static void reordersWithinLateness() {
        LateTolerantMerger m = new LateTolerantMerger(30);
        List<List<String>> out = new ArrayList<>();
        out.addAll(m.accept(r("a", "1", "m", "120")));
        out.addAll(m.accept(r("a", "1", "m", "100")));     // 20 s late: fine
        out.addAll(m.accept(r("a", "1", "m", "300")));
        out.addAll(m.flush());
        eq(List.of(r("a", "1", "m", "100"), r("a", "1", "m", "300")), out, "earliest is the late one");
        eq(List.of(), m.drainLate(), "nothing late");
        passed++;
    }

    static void lateRecordGoesToLateList() {
        LateTolerantMerger m = new LateTolerantMerger(10);
        m.accept(r("a", "1", "m", "100"));
        eq(List.of(), m.accept(r("a", "1", "m", "50")), "late: not merged");
        eq(List.of(r("a", "1", "m", "50")), m.drainLate(), "kept for reconciliation");
        eq(List.of(), m.drainLate(), "drained");
        passed++;
    }

    static void exactlyAtWatermarkIsAccepted() {
        LateTolerantMerger m = new LateTolerantMerger(10);
        m.accept(r("a", "1", "m", "100"));
        m.accept(r("a", "1", "m", "90"));                  // 100 - 10 = 90: on time
        eq(List.of(), m.drainLate(), "not late");
        eq(List.of(r("a", "1", "m", "90")), m.flush(), "merged with 100");
        passed++;
    }

    static void zeroLatenessIsPart2() {
        LateTolerantMerger m = new LateTolerantMerger(0);
        m.accept(r("a", "1", "m", "100"));
        eq(0, m.heldCount(), "released at once");
        eq(List.of(r("a", "1", "m", "100")), m.accept(r("b", "1", "m", "161")), "final at 161");
        passed++;
    }

    static void randomizedBoundedDisorderMatchesBatch() {
        Random rnd = new Random(23);
        int lateSeen = 0;
        for (int round = 0; round < 400; round++) {
            int n = 1 + rnd.nextInt(40);
            long L = rnd.nextInt(80);
            List<List<String>> in = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                in.add(r("u" + rnd.nextInt(3), Integer.toString(1 + rnd.nextInt(2)), "m" + rnd.nextInt(2),
                    Integer.toString(rnd.nextInt(600))));
            }
            // Jitter up to 2L so that some records really do break the promise.
            Map<List<String>, Long> jitter = new IdentityHashMap<>();
            for (List<String> x : in) jitter.put(x, Long.parseLong(x.get(3)) + rnd.nextInt((int) (2 * L) + 1));
            in.sort(Comparator.comparingLong(jitter::get));

            // Independent oracle: late = more than L behind the max of the records before it.
            List<List<String>> expectedLate = new ArrayList<>();
            List<List<String>> onTime = new ArrayList<>();
            long maxBefore = Long.MIN_VALUE;
            for (List<String> x : in) {
                long t = Long.parseLong(x.get(3));
                if (maxBefore != Long.MIN_VALUE && maxBefore - t > L) expectedLate.add(x);
                else onTime.add(x);
                maxBefore = Math.max(maxBefore, t);
            }
            lateSeen += expectedLate.size();

            LateTolerantMerger m = new LateTolerantMerger(L);
            List<List<String>> got = new ArrayList<>();
            long newest = Long.MIN_VALUE;
            for (List<String> x : in) {
                newest = Math.max(newest, Long.parseLong(x.get(3)));
                List<List<String>> step = m.accept(x);
                // Exactly the groups that are final by now: newest record of the group < watermark - 60.
                // (A group's later records are all on time and arrive before the watermark passes them.)
                {
                    Set<List<String>> due = new HashSet<>();
                    for (List<String> g : TransactionMerger.merge(onTime)) {
                        if (newestInGroup(onTime, g) < newest - L - 60 && !got.contains(g)) due.add(g);
                    }
                    eq(due, new HashSet<>(step), "emitted exactly when final, round " + round);
                }
                got.addAll(step);
            }
            got.addAll(m.flush());
            eq(expectedLate, m.drainLate(), "late set, round " + round);
            got.sort(Comparator.comparingLong((List<String> x) -> Long.parseLong(x.get(3)))
                .thenComparing(x -> x.get(0)).thenComparing(x -> x.get(2))
                .thenComparingLong(x -> Long.parseLong(x.get(1))));
            eq(TransactionMerger.merge(onTime), got, "round " + round);
        }
        check(lateSeen > 50, "the random input exercised the late path: " + lateSeen);
        passed++;
    }

    /** Newest timestamp among on-time records chained into the group that starts at g. */
    static long newestInGroup(List<List<String>> records, List<String> g) {
        List<Long> ts = new ArrayList<>();
        for (List<String> x : records) if (x.subList(0, 3).equals(g.subList(0, 3))) ts.add(Long.parseLong(x.get(3)));
        Collections.sort(ts);
        long start = Long.parseLong(g.get(3));
        long last = start;
        for (long t : ts) if (t > last && t - last <= 60) last = t;
        return last;
    }

    static void check(boolean cond, String what) {
        if (!cond) throw new AssertionError(what);
    }

    static void watermarkAloneClosesGroups() {
        LateTolerantMerger m = new LateTolerantMerger(10);
        m.accept(r("a", "1", "m", "100"));
        // watermark 175 - 10 = 165 > 100 + 60: final now, even though 175 itself is still held
        eq(List.of(r("a", "1", "m", "100")), m.accept(r("b", "1", "m", "175")), "closed by watermark");
        eq(1, m.heldCount(), "175 still held");
        passed++;
    }

    static void callerReusingListIsSafe() {
        LateTolerantMerger m = new LateTolerantMerger(100);
        List<String> buf = new ArrayList<>(List.of("a", "1", "m", "100"));
        m.accept(buf);
        buf.set(3, "not a number");
        m.accept(r("a", "1", "m", "110"));
        eq(List.of(r("a", "1", "m", "100")), m.flush(), "used the copy");
        try {
            new LateTolerantMerger(100).accept(Arrays.asList("a", null, "m", "5"));
            throw new AssertionError("expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // ok
        }
        passed++;
    }

    static void acceptAfterFlushFails() {
        LateTolerantMerger m = new LateTolerantMerger(30);
        m.accept(r("a", "1", "m", "100"));
        m.accept(r("a", "1", "m", "120"));
        m.flush();
        try {
            m.accept(r("a", "1", "m", "95"));
            throw new AssertionError("accept after flush should fail");
        } catch (IllegalStateException expected) { }
        eq(0, m.heldCount(), "nothing held after the failed accept");
        passed++;
    }

    static void hugeLatenessDoesNotOverflow() {
        LateTolerantMerger m = new LateTolerantMerger(Long.MAX_VALUE);
        List<List<String>> out = new ArrayList<>();
        out.addAll(m.accept(r("a", "1", "m", "-5")));
        out.addAll(m.accept(r("a", "1", "m", "-4")));
        out.addAll(m.accept(r("a", "1", "m", String.valueOf(Long.MAX_VALUE))));
        eq(List.of(), m.drainLate(), "nothing is late when lateness is unlimited");
        out.addAll(m.flush());
        eq(List.of(r("a", "1", "m", "-5"), r("a", "1", "m", String.valueOf(Long.MAX_VALUE))), out,
           "-5 and -4 merge; the far-future record is its own group");
        passed++;
    }

    static void badRecordFailsFast() {
        LateTolerantMerger m = new LateTolerantMerger(5);
        try {
            m.accept(r("a", "x", "m", "1"));
            throw new AssertionError("expected NumberFormatException");
        } catch (NumberFormatException expected) {
            // ok
        }
        eq(0, m.heldCount(), "nothing held");
        passed++;
    }

    static void eq(Object expected, Object actual, String what) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError(what + ": expected " + expected + " but was " + actual);
        }
    }
}
