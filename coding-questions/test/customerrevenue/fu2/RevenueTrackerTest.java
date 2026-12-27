package customerrevenue.fu2;

import java.util.*;
import java.util.concurrent.*;
import testutil.Check;

public final class RevenueTrackerTest {
    public static void main(String[] args) { run(); }

    static Object[] op(Object... a) { return a; }

    static List<Object> run(RevenueTracker t, Object... ops) { return t.process(Arrays.asList(ops)); }

    static final String E = RevenueTracker.ERROR;

    public static void run() {
        Check.section("Customer revenue FU2 (operations)");
        Check.eq("fu2: PracHub example 1", () -> run(new RevenueTracker(),
                op("add", 100), op("add_referral", 40, 0), op("add_referral", 70, 1), op("add", 150),
                op("top_direct", 3), op("top_nested", 3), op("add_referral", 20, 99), op("top_direct", 0)),
                List.of(0, 1, 2, 3, List.of(3, 0, 2), List.of(0, 3, 1), E, List.of()));
        Check.eq("fu2: failed op uses no id", () -> run(new RevenueTracker(),
                op("add", 1), op("add_referral", 2, 5), op("add", 3)), List.of(0, E, 1));
        Check.eq("fu2: empty input and empty tracker", () -> List.of(
                run(new RevenueTracker()), run(new RevenueTracker(), op("top_direct", 3), op("top_nested", 1))),
                List.of(List.of(), List.of(List.of(), List.of())));
        Check.eq("fu2: wrong name, arg count, non-array", () -> run(new RevenueTracker(),
                op("ADD", 1), op("add"), op("add", 1, 2), op("add_referral", 1), op("top_direct"),
                "add", null, op(), op(5, 1)),
                List.of(E, E, E, E, E, E, E, E, E));
        Check.eq("fu2: booleans, doubles, strings are not integers", () -> run(new RevenueTracker(),
                op("add", true), op("add", 1.0), op("add", "5"), op("add", 4),
                op("add_referral", 1, false), op("top_direct", 2.0), op("top_nested", true)),
                List.of(E, E, E, 0, E, E, E));
        Check.eq("fu2: revenue range [0, 1e9], Long accepted", () -> run(new RevenueTracker(),
                op("add", -1), op("add", 1_000_000_001L), op("add", 0), op("add", 1_000_000_000L),
                op("add_referral", -5, 0)),
                List.of(E, E, 0, 1, E));
        Check.eq("fu2: negative k valid and empty", () -> run(new RevenueTracker(),
                op("add", 1), op("top_nested", -3), op("top_direct", Long.MIN_VALUE)),
                List.of(0, List.of(), List.of()));
        Check.eq("fu2: huge k returns everyone", () -> run(new RevenueTracker(),
                op("add", 1), op("add", 2), op("top_direct", Long.MAX_VALUE)),
                List.of(0, 1, List.of(1, 0)));
        Check.eq("fu2: customer cap", () -> run(new RevenueTracker(2),
                op("add", 1), op("add_referral", 2, 0), op("add", 3), op("add_referral", 3, 0), op("top_nested", 5)),
                List.of(0, 1, E, E, List.of(0, 1)));
        Check.eq("fu2: ties by id in both rankings", () -> run(new RevenueTracker(),
                op("add", 5), op("add", 5), op("add_referral", 0, 1), op("top_direct", 3), op("top_nested", 3)),
                List.of(0, 1, 2, List.of(0, 1, 2), List.of(0, 1, 2)));
        Check.eq("fu2: referrer id must be in int range", () -> run(new RevenueTracker(),
                op("add", 1), op("add_referral", 1, 4_294_967_296L), op("add_referral", 1, -1)),
                List.of(0, E, E));
        Check.eq("fu2: nested totals 64-bit", () -> {
            RevenueTracker t = new RevenueTracker();
            t.apply(op("add", 1_000_000_000));
            for (int i = 1; i < 50; i++) t.apply(op("add_referral", 1_000_000_000, i - 1));
            return t.nested(0);
        }, 50_000_000_000L);
        Check.eq("fu2: static wrapper", () -> RevenueTracker.processRevenueOperations(
                List.of(op("add", 7), op("top_direct", 1))), List.of(0, List.of(0)));
        Check.eq("fu2: concurrent adds get unique ids", () -> {
            RevenueTracker t = new RevenueTracker();
            t.apply(op("add", 0));
            ExecutorService ex = Executors.newFixedThreadPool(8);
            List<Future<Object>> fs = new ArrayList<>();
            for (int i = 0; i < 800; i++) fs.add(ex.submit(() -> t.apply(op("add_referral", 1, 0))));
            Set<Object> ids = new HashSet<>();
            try {
                for (Future<Object> f : fs) ids.add(f.get());
            } catch (InterruptedException | ExecutionException e) {
                throw new RuntimeException(e);
            } finally {
                ex.shutdown();
            }
            return List.of(ids.size(), t.nested(0), t.size());
        }, List.of(800, 800L, 801));
        Check.eq("fu2: random vs brute force", RevenueTrackerTest::random, "ok");
    }

    static String random() {
        Random rnd = new Random(2026);
        for (int round = 0; round < 200; round++) {
            RevenueTracker t = new RevenueTracker(30);
            List<Long> own = new ArrayList<>();
            List<Integer> par = new ArrayList<>();
            for (int step = 0; step < 80; step++) {
                int kind = rnd.nextInt(5);
                Object want, got;
                if (kind <= 1) {
                    long r = rnd.nextInt(25) - 2;
                    got = t.apply(op("add", r));
                    if (r < 0 || own.size() >= 30) want = E;
                    else { want = own.size(); own.add(r); par.add(-1); }
                } else if (kind == 2) {
                    long r = rnd.nextInt(25) - 2;
                    int p = rnd.nextInt(own.size() + 3) - 1;
                    got = t.apply(op("add_referral", r, p));
                    if (r < 0 || p < 0 || p >= own.size() || own.size() >= 30) want = E;
                    else { want = own.size(); own.add(r); par.add(p); }
                } else {
                    boolean direct = kind == 3;
                    int k = rnd.nextInt(8) - 2;
                    got = t.apply(op(direct ? "top_direct" : "top_nested", k));
                    long[] v = new long[own.size()];
                    for (int i = 0; i < v.length; i++) {
                        if (direct) v[i] = own.get(i);
                        else for (int a = i; a != -1; a = par.get(a)) v[a] += own.get(i);
                    }
                    List<Integer> ids = new ArrayList<>();
                    for (int i = 0; i < v.length; i++) ids.add(i);
                    ids.sort((x, y) -> v[x] != v[y] ? Long.compare(v[y], v[x]) : Integer.compare(x, y));
                    want = new ArrayList<>(ids.subList(0, Math.max(0, Math.min(k, ids.size()))));
                }
                if (!Objects.equals(got, want)) return "round " + round + " step " + step + " got " + got + " want " + want;
            }
        }
        return "ok";
    }
}
