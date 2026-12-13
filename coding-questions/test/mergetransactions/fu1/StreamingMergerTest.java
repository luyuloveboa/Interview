package mergetransactions.fu1;

import testutil.Check;
import java.util.*;

/** TransactionMerger (Part 1) in this package is the oracle. */
public final class StreamingMergerTest {
    static int passed = 0;

    public static void main(String[] args) {
        run();
        System.out.println("StreamingMergerTest (fu1): " + passed + " tests passed");
    }

    /** Runs every test method of this version; each is one check. */
    public static void run() {
        Check.section("Merge transactions fu1");
        Check.eq("fu1: emitsWhenFinal", () -> { emitsWhenFinal(); return "ok"; }, "ok");
        Check.eq("fu1: chainKeepsGroupOpen", () -> { chainKeepsGroupOpen(); return "ok"; }, "ok");
        Check.eq("fu1: boundary60StaysOpen", () -> { boundary60StaysOpen(); return "ok"; }, "ok");
        Check.eq("fu1: flushEmitsRest", () -> { flushEmitsRest(); return "ok"; }, "ok");
        Check.eq("fu1: outOfOrderRejected", () -> { outOfOrderRejected(); return "ok"; }, "ok");
        Check.eq("fu1: memoryStaysSmall", () -> { memoryStaysSmall(); return "ok"; }, "ok");
        Check.eq("fu1: randomizedSameRowsAsBatch", () -> { randomizedSameRowsAsBatch(); return "ok"; }, "ok");
        Check.eq("fu1: badRecordLeavesStateAlone", () -> { badRecordLeavesStateAlone(); return "ok"; }, "ok");
        Check.eq("fu1: nullFieldRejectedAndAdvanceTo", () -> { nullFieldRejectedAndAdvanceTo(); return "ok"; }, "ok");
    }

    static List<String> r(String u, String a, String m, String t) {
        return List.of(u, a, m, t);
    }

    static void emitsWhenFinal() {
        StreamingMerger s = new StreamingMerger();
        eq(List.of(), s.accept(r("alice", "50", "amazon", "100")), "nothing yet");
        eq(List.of(), s.accept(r("alice", "50", "amazon", "140")), "merged");
        eq(List.of(), s.accept(r("bob", "20", "uber", "150")), "other key");
        eq(List.of(r("alice", "50", "amazon", "100")), s.accept(r("bob", "20", "uber", "201")), "alice final at 201");
        eq(List.of(r("bob", "20", "uber", "150")), s.accept(r("carl", "1", "x", "262")), "bob final at 262 (201+61)");
        passed++;
    }

    static void chainKeepsGroupOpen() {
        StreamingMerger s = new StreamingMerger();
        for (int t = 0; t <= 600; t += 50) eq(List.of(), s.accept(r("u", "5", "s", Integer.toString(t))), "t=" + t);
        eq(1, s.openGroups(), "one long chain");
        eq(List.of(r("u", "5", "s", "0")), s.flush(), "earliest kept");
        passed++;
    }

    static void boundary60StaysOpen() {
        StreamingMerger s = new StreamingMerger();
        s.accept(r("a", "1", "m", "100"));
        eq(List.of(), s.accept(r("b", "1", "m", "160")), "exactly 60: could still chain");
        eq(List.of(r("a", "1", "m", "100")), s.accept(r("b", "1", "m", "161")), "61: final");
        passed++;
    }

    static void flushEmitsRest() {
        StreamingMerger s = new StreamingMerger();
        s.accept(r("b", "2", "m", "10"));
        s.accept(r("a", "2", "m", "10"));
        eq(List.of(r("a", "2", "m", "10"), r("b", "2", "m", "10")), s.flush(), "sorted by user on a tie");
        eq(List.of(), s.flush(), "empty after flush");
        passed++;
    }

    static void outOfOrderRejected() {
        StreamingMerger s = new StreamingMerger();
        s.accept(r("a", "1", "m", "100"));
        try {
            s.accept(r("a", "1", "m", "99"));
            throw new AssertionError("expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // ok
        }
        passed++;
    }

    static void memoryStaysSmall() {
        StreamingMerger s = new StreamingMerger();
        for (int i = 0; i < 100_000; i++) s.accept(r("u" + (i % 1000), "1", "m", Integer.toString(i * 2)));
        check(s.openGroups() <= StreamingMerger.WINDOW_SECONDS / 2 + 1, "only keys seen in the last 60 s: " + s.openGroups());
        passed++;
    }

    static void randomizedSameRowsAsBatch() {
        Random rnd = new Random(11);
        for (int round = 0; round < 300; round++) {
            int n = 1 + rnd.nextInt(40);
            List<List<String>> in = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                in.add(r("u" + rnd.nextInt(3), Integer.toString(1 + rnd.nextInt(2)), "m" + rnd.nextInt(2),
                    Integer.toString(rnd.nextInt(500))));
            }
            in.sort(Comparator.comparingLong(x -> Long.parseLong(x.get(3))));
            StreamingMerger s = new StreamingMerger();
            List<List<String>> streamed = new ArrayList<>();
            for (List<String> rec : in) {
                long t = Long.parseLong(rec.get(3));
                List<List<String>> got = s.accept(rec);
                // Timing: exactly the groups whose newest record is more than 60 s before t, not yet emitted.
                List<List<String>> due = new ArrayList<>();
                for (Map.Entry<List<String>, Long> e : newestOf(in).entrySet()) {
                    if (t - e.getValue() > 60 && !streamed.contains(e.getKey())) due.add(e.getKey());
                }
                eq(new HashSet<>(due), new HashSet<>(got), "emitted on time, round " + round + " t=" + t);
                streamed.addAll(got);
            }
            streamed.addAll(s.flush());
            List<List<String>> batch = TransactionMerger.merge(in);
            List<List<String>> sortedStream = new ArrayList<>(streamed);
            sortedStream.sort(Comparator.comparingLong((List<String> x) -> Long.parseLong(x.get(3)))
                .thenComparing(x -> x.get(0)).thenComparing(x -> x.get(2))
                .thenComparingLong(x -> Long.parseLong(x.get(1))));
            eq(batch, sortedStream, "round " + round);
        }
        passed++;
    }

    /** Oracle groups (Part 1 rows) mapped to the newest timestamp in each group, from a sorted input. */
    static Map<List<String>, Long> newestOf(List<List<String>> sorted) {
        Map<List<String>, Long> out = new LinkedHashMap<>();
        Map<String, List<String>> current = new HashMap<>();
        Map<String, Long> last = new HashMap<>();
        for (List<String> x : sorted) {
            String key = x.get(0) + "|" + x.get(1) + "|" + x.get(2);
            long t = Long.parseLong(x.get(3));
            Long prev = last.get(key);
            if (prev == null || t - prev > 60) current.put(key, List.of(x.get(0), x.get(1), x.get(2), x.get(3)));
            last.put(key, t);
            out.put(current.get(key), t);
        }
        return out;
    }

    static void badRecordLeavesStateAlone() {
        StreamingMerger s = new StreamingMerger();
        s.accept(r("a", "1", "m", "100"));
        try {
            s.accept(r("a", "oops", "m", "500"));
            throw new AssertionError("expected NumberFormatException");
        } catch (NumberFormatException expected) {
            // ok
        }
        eq(List.of(), s.accept(r("a", "1", "m", "120")), "120 still accepted and merged");
        eq(List.of(r("a", "1", "m", "100")), s.flush(), "one group");
        passed++;
    }

    static void nullFieldRejectedAndAdvanceTo() {
        StreamingMerger s = new StreamingMerger();
        s.accept(r("a", "1", "m", "100"));
        s.accept(r("b", "1", "m", "100"));
        try {
            s.accept(Arrays.asList(null, "1", "m", "105"));
            throw new AssertionError("expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // ok
        }
        eq(2, s.openGroups(), "nothing lost");
        eq(List.of(), s.advanceTo(160), "60 s: still open");
        eq(List.of(r("a", "1", "m", "100"), r("b", "1", "m", "100")), s.advanceTo(161), "quiet stream closes both");
        passed++;
    }

    static void check(boolean cond, String what) {
        if (!cond) throw new AssertionError(what);
    }

    static void eq(Object expected, Object actual, String what) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError(what + ": expected " + expected + " but was " + actual);
        }
    }
}
