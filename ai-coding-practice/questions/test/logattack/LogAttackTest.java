package logattack;

import java.util.*;
import testutil.Check;

public class LogAttackTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        base();
        parser();
        rules();
        streaming();
        randomRulesVsBrute();
        randomStreamVsBatch();
    }

    static List<String> fails(String ip, long... times) {
        List<String> out = new ArrayList<>();
        for (long t : times) out.add(t + " " + ip + " /login 401");
        return out;
    }

    static void base() {
        Check.section("base: brute force in a sliding window");
        var d = new logattack.base.BruteForceDetector(3, 10);
        List<String> log = new ArrayList<>();
        log.addAll(fails("1.1.1.1", 0, 2, 4, 6));                   // 4 in 10 s -> flagged
        log.addAll(fails("2.2.2.2", 0, 5, 10, 15));                 // never more than 2 in any (t-10, t]
        log.add("3 3.3.3.3 /login 200");
        Check.eq("only the fast attacker", d.detect(log), List.of("1.1.1.1"));
        Check.eq("exactly N is not more than N", d.detect(fails("9.9.9.9", 1, 2, 3)), List.of());
        Check.eq("event W seconds old has left the window", d.detect(fails("9.9.9.9", 0, 1, 2, 10)), List.of());
        Check.eq("W - 1 seconds old still counts", d.detect(fails("9.9.9.9", 1, 1, 2, 10)), List.of("9.9.9.9"));
        Check.eq("same second counts every line", d.detect(fails("9.9.9.9", 5, 5, 5, 5)), List.of("9.9.9.9"));
        List<String> shuffled = new ArrayList<>(fails("4.4.4.4", 9, 1, 7, 3));
        Check.eq("unsorted input is sorted first", d.detect(shuffled), List.of("4.4.4.4"));
        Check.eq("other statuses ignored", d.detect(List.of("1 5.5.5.5 /x 403", "1 5.5.5.5 /x 500", "1 5.5.5.5 /x 403", "1 5.5.5.5 /x 403", "1 5.5.5.5 /x 403")), List.of());
        Check.eq("empty log", d.detect(List.of()), List.of());
        Check.eq("sorted output", new logattack.base.BruteForceDetector(0, 5).detect(List.of("1 10.0.0.2 /l 401", "1 10.0.0.1 /l 401")), List.of("10.0.0.1", "10.0.0.2"));
        Check.eq("bad window rejected", err(() -> new logattack.base.BruteForceDetector(1, 0)), "IllegalArgumentException");
    }

    static void parser() {
        Check.section("FU1: robust parsing");
        var p = new logattack.fu1.LogParser();
        Check.eq("plain line", p.parse("100 10.0.0.1 /login 401").map(Object::toString).orElse("none"),
                "Event[time=100, ip=10.0.0.1, path=/login, status=401]");
        Check.eq("ISO timestamp, tabs, method, CRLF", p.parse("2026-01-01T00:00:05Z\t10.0.0.1  POST /login 401\r").map(e -> e.time() + " " + e.path()).orElse("none"),
                "1767225605 /login");
        Check.eq("IPv6", p.parse("1 ::1 /a 200").isPresent(), true);
        Check.eq("blank skipped", p.parse("   ").isPresent(), false);
        Check.eq("comment skipped", p.parse("# header").isPresent(), false);
        Check.eq("blank and comment are not malformed", p.malformed(), 0);
        String[] bad = {"1 10.0.0.1 /a", "x 10.0.0.1 /a 200", "1 300.0.0.1 /a 200", "1 10.0.0 /a 200",
                "1 10.0.0.1 a 200", "1 10.0.0.1 /a OK", "1 10.0.0.1 /a 999", "1 10.0.0.1 /a 200 extra", null, "-5 10.0.0.1 /a 200"};
        int accepted = 0;
        for (String s : bad) if (p.parse(s).isPresent()) accepted++;
        Check.eq("all malformed lines rejected", accepted, 0);
        Check.eq("malformed count", p.malformed(), bad.length);
        Check.eq("reasons", p.rejected().toString(), "{field count=2, ip=2, null=1, path=1, status=2, timestamp=2}");
    }

    static void rules() {
        Check.section("FU1: several rules");
        List<String> log = new ArrayList<>();
        log.addAll(fails("1.1.1.1", 0, 1, 2));                     // brute force with N = 2
        for (int i = 0; i < 4; i++) log.add(i + " 2.2.2.2 /admin" + i + " 404");    // 4 distinct 404 paths
        for (int i = 0; i < 6; i++) log.add("5 3.3.3.3 /same 404");                 // many 404s, one path
        for (int i = 0; i < 6; i++) log.add("7 4.4.4.4 /home 200");                 // burst
        log.add("garbage line");
        log.add("");
        var a = new logattack.fu1.Analyzer(List.of(
                logattack.fu1.WindowRule.bruteForce(2, 10),
                logattack.fu1.WindowRule.pathScan(3, 10),
                logattack.fu1.WindowRule.burst(5, 10)));
        var r = a.analyze(log);
        Check.eq("brute force", r.flagged().get("brute-force"), List.of("1.1.1.1"));
        Check.eq("path scan counts distinct paths", r.flagged().get("path-scan"), List.of("2.2.2.2"));
        Check.eq("burst counts every request", r.flagged().get("burst"), List.of("3.3.3.3", "4.4.4.4"));
        Check.eq("malformed counted", r.malformed(), 1);
        Check.eq("second analyze starts clean", a.analyze(List.of("1 1.1.1.1 /login 401")).flagged().get("brute-force"), List.of());

        // Distinct paths in the window: a repeated path counts once, and an expired copy must not remove
        // a copy that is still inside.
        var scan = logattack.fu1.WindowRule.pathScan(1, 10);
        String seen = "";
        seen += scan.onEvent(ev(0, "5.5.5.5", "/a", 404)) + ",";
        seen += scan.onEvent(ev(5, "5.5.5.5", "/a", 404)) + ",";   // same path again: still 1 distinct
        seen += scan.onEvent(ev(12, "5.5.5.5", "/b", 404)) + ","; // /a@0 left, /a@5 still in: {/a, /b}
        seen += scan.onEvent(ev(16, "5.5.5.5", "/b", 404));       // /a@5 left: {/b}
        Check.eq("distinct paths with repeats and expiry", seen, "false,false,true,false");
        Check.eq("200s ignored by path scan", logattack.fu1.WindowRule.pathScan(0, 10).onEvent(ev(1, "5.5.5.5", "/a", 200)), false);
        Check.eq("negative threshold rejected", err(() -> logattack.fu1.WindowRule.burst(-1, 5)), "IllegalArgumentException");
    }

    static logattack.fu1.Event ev(long t, String ip, String path, int status) { return new logattack.fu1.Event(t, ip, path, status); }

    static logattack.fu2.StreamingAnalyzer stream(long lateness) {
        return new logattack.fu2.StreamingAnalyzer(List.of(
                logattack.fu2.WindowRule.bruteForce(2, 10),
                logattack.fu2.WindowRule.burst(4, 10)), lateness);
    }

    static void streaming() {
        Check.section("FU2: streaming, lateness, first detection");
        var s = stream(5);
        for (String line : List.of("10 1.1.1.1 /login 401", "8 1.1.1.1 /login 401", "12 1.1.1.1 /login 401",
                "9 1.1.1.1 /login 401", "20 1.1.1.1 /login 401")) s.accept(line);
        s.finish();
        Check.eq("out-of-order events reordered; first detection at t=10", s.detections().toString(),
                "[Detection[rule=brute-force, ip=1.1.1.1, firstTime=10]]");
        Check.eq("nothing dropped", s.droppedLate(), 0L);

        var late = stream(2);
        late.accept("10 1.1.1.1 /login 401");
        late.accept("7 1.1.1.1 /login 401");                       // 7 < 10 - 2: too late
        late.accept("8 1.1.1.1 /login 401");                       // exactly on the watermark: accepted
        Check.eq("too-late event dropped", late.droppedLate(), 1L);
        Check.eq("watermark holds back recent events", late.buffered(), 1);
        Check.eq("no detection yet", late.detections(), List.of());
        late.accept("11 1.1.1.1 /login 401");
        late.finish();
        Check.eq("detected after finish", late.detections().toString(), "[Detection[rule=brute-force, ip=1.1.1.1, firstTime=11]]");
        Check.eq("buffer empty after finish", late.buffered(), 0);

        var once = stream(0);
        for (int t = 0; t < 30; t++) once.accept(t + " 6.6.6.6 /login 401");
        once.finish();
        Check.eq("reported once per rule and ip", once.detections().size(), 2);
        Check.eq("lateness 0 means in-order only", once.droppedLate(), 0L);
        var two = stream(0);
        two.accept("5 7.7.7.7 /x 200");
        two.accept("4 7.7.7.7 /x 200");
        Check.eq("lateness 0 drops any older event", two.droppedLate(), 1L);
        two.accept("bad");
        Check.eq("malformed counted in stream", two.malformed(), 1);
        Check.eq("negative lateness rejected", err(() -> stream(-1)), "IllegalArgumentException");

        var order = stream(100);
        order.accept("50 10.0.0.2 /x 200");
        for (int i = 0; i < 5; i++) order.accept("40 10.0.0.2 /x 200");
        for (int i = 0; i < 5; i++) order.accept("40 10.0.0.1 /x 200");
        order.finish();
        Check.eq("report sorted by time, rule, ip", order.detections().toString(),
                "[Detection[rule=burst, ip=10.0.0.1, firstTime=40], Detection[rule=burst, ip=10.0.0.2, firstTime=40]]");
    }

    /** Brute force: for each matching event, look at all matching events of that ip in (t - W, t]. */
    static Map<String, Long> bruteFirst(List<long[]> evs, int kind, int n, long w) {
        Map<String, Long> first = new TreeMap<>();
        List<long[]> sorted = new ArrayList<>(evs);
        sorted.sort(Comparator.comparingLong(e -> e[0]));
        for (long[] e : sorted) {
            if (!matches(kind, e)) continue;
            Set<Long> keys = new HashSet<>();
            int count = 0;
            for (long[] o : sorted) {
                if (o[1] == e[1] && matches(kind, o) && o[0] > e[0] - w && o[0] <= e[0]) { count++; keys.add(o[2]); }
            }
            int size = kind == 1 ? keys.size() : count;
            if (size > n) first.putIfAbsent("ip" + e[1], e[0]);
        }
        return first;
    }

    static boolean matches(int kind, long[] e) {
        return kind == 0 ? e[3] == 401 : kind == 1 ? e[3] == 404 : true;
    }

    static List<long[]> randomEvents(Random rnd, int count) {
        List<long[]> evs = new ArrayList<>();
        int[] statuses = {200, 401, 404};
        for (int i = 0; i < count; i++) evs.add(new long[]{rnd.nextInt(60), rnd.nextInt(4), rnd.nextInt(5), statuses[rnd.nextInt(3)]});
        return evs;
    }

    static String line(long[] e) { return e[0] + " 10.0.0." + e[1] + " /p" + e[2] + " " + e[3]; }

    static void randomRulesVsBrute() {
        Check.section("FU1: random logs vs brute force");
        Random rnd = new Random(5);
        int bad = 0;
        for (int round = 0; round < 150; round++) {
            List<long[]> evs = randomEvents(rnd, 80);
            int n = 1 + rnd.nextInt(4);
            long w = 1 + rnd.nextInt(12);
            List<String> lines = new ArrayList<>();
            for (long[] e : evs) lines.add(line(e));
            var r = new logattack.fu1.Analyzer(List.of(
                    logattack.fu1.WindowRule.bruteForce(n, w), logattack.fu1.WindowRule.pathScan(n, w),
                    logattack.fu1.WindowRule.burst(n, w))).analyze(lines);
            String[] names = {"brute-force", "path-scan", "burst"};
            for (int kind = 0; kind < 3; kind++) {
                List<String> expect = new ArrayList<>();
                for (String ip : bruteFirst(evs, kind, n, w).keySet()) expect.add("10.0.0." + ip.substring(2));
                Collections.sort(expect);
                if (!r.flagged().get(names[kind]).equals(expect)) bad++;
            }
        }
        Check.eq("all three rules match brute force in 150 logs", bad, 0);
    }

    static void randomStreamVsBatch() {
        Check.section("FU2: shuffled within lateness = sorted");
        Random rnd = new Random(9);
        int bad = 0, timeBad = 0;
        for (int round = 0; round < 150; round++) {
            List<long[]> evs = randomEvents(rnd, 80);
            long lateness = rnd.nextInt(8);
            // Arrival order: sort by (time + random delay in [0, lateness]); then an event is never more
            // than `lateness` behind the max seen, so nothing is dropped.
            List<long[]> arrival = new ArrayList<>(evs);
            Map<long[], Long> key = new IdentityHashMap<>();
            for (long[] e : arrival) key.put(e, e[0] + (lateness == 0 ? 0 : rnd.nextInt((int) lateness + 1)));
            arrival.sort(Comparator.comparingLong(key::get));
            var s = new logattack.fu2.StreamingAnalyzer(List.of(
                    logattack.fu2.WindowRule.bruteForce(2, 7), logattack.fu2.WindowRule.pathScan(2, 7)), lateness);
            for (long[] e : arrival) s.accept(line(e));
            s.finish();
            if (s.droppedLate() != 0) bad++;
            Map<String, Long> got = new TreeMap<>();
            for (var d : s.detections()) got.put(d.rule() + "|" + d.ip(), d.firstTime());
            Map<String, Long> want = new TreeMap<>();
            bruteFirst(evs, 0, 2, 7).forEach((ip, t) -> want.put("brute-force|10.0.0." + ip.substring(2), t));
            bruteFirst(evs, 1, 2, 7).forEach((ip, t) -> want.put("path-scan|10.0.0." + ip.substring(2), t));
            if (!got.equals(want)) timeBad++;
        }
        Check.eq("no event dropped when delays stay within lateness", bad, 0);
        Check.eq("first detection times match brute force", timeBad, 0);
    }

    static String err(Runnable r) {
        try { r.run(); return "no exception"; }
        catch (RuntimeException e) { return e.getClass().getSimpleName(); }
    }
}
