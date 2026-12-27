package customerrevenue.fu1;

import java.util.*;
import testutil.Check;
import static customerrevenue.CustomerRevenueSuite.thrown;

public final class RevenueTrackerTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        Check.section("Customer revenue FU1 (nested)");
        Check.eq("fu1: grandchild counts for every ancestor", () -> {
            RevenueTracker t = new RevenueTracker();
            t.insert(100); t.insert(40, 0); t.insert(70, 1);
            return List.of(t.total(0), t.total(1), t.total(2));
        }, List.of(210L, 110L, 70L));
        Check.eq("fu1: separate trees do not mix", () -> {
            RevenueTracker t = new RevenueTracker();
            t.insert(10); t.insert(20); t.insert(5, 0); t.insert(7, 1); t.insert(1, 3);
            return List.of(t.total(0), t.total(1), t.total(3));
        }, List.of(15L, 28L, 8L));
        Check.eq("fu1: lowestK uses nested totals", () -> {
            RevenueTracker t = new RevenueTracker();
            t.insert(100); t.insert(40, 0); t.insert(70, 1); t.insert(150);
            return t.lowestK(4, 69);
        }, List.of(2, 1, 3, 0));
        Check.eq("fu1: siblings both credit the parent", () -> {
            RevenueTracker t = new RevenueTracker();
            t.insert(1); t.insert(2, 0); t.insert(3, 0); t.insert(4, 2);
            return List.of(t.total(0), t.total(2));
        }, List.of(10L, 7L));
        Check.eq("fu1: threshold excludes equal totals", () -> {
            RevenueTracker t = new RevenueTracker();
            t.insert(5); t.insert(5, 0); t.insert(10);
            return t.lowestK(3, 5);
        }, List.of(0, 2));
        Check.eq("fu1: zero-revenue referral leaves totals", () -> {
            RevenueTracker t = new RevenueTracker();
            t.insert(5); t.insert(0, 0);
            return List.of(t.total(0), t.lowestK(5, -1));
        }, List.of(5L, List.of(1, 0)));
        Check.eq("fu1: deep chain of 2000 is exact", () -> {
            RevenueTracker t = new RevenueTracker();
            t.insert(1);
            for (int i = 1; i < 2000; i++) t.insert(1, i - 1);
            return List.of(t.total(0), t.total(1999), t.lowestK(2, 0));
        }, List.of(2000L, 1L, List.of(1999, 1998)));
        Check.eq("fu1: ties by id after updates", () -> {
            RevenueTracker t = new RevenueTracker();
            t.insert(3); t.insert(5); t.insert(2, 0);      // 0 -> 5, ties with 1
            return t.lowestK(3, 0);
        }, List.of(2, 0, 1));
        Check.eq("fu1: errors same as base", () -> {
            RevenueTracker t = new RevenueTracker();
            return List.of(thrown(() -> t.insert(1, 0)), thrown(() -> t.insert(-3)), String.valueOf(t.size()));
        }, List.of("IllegalArgumentException", "IllegalArgumentException", "0"));
        Check.eq("fu1: random vs brute force", RevenueTrackerTest::random, "ok");
    }

    static String random() {
        Random rnd = new Random(26);
        for (int round = 0; round < 200; round++) {
            RevenueTracker t = new RevenueTracker();
            List<Long> own = new ArrayList<>();
            List<Integer> par = new ArrayList<>();
            for (int step = 0; step < 60; step++) {
                if (own.isEmpty() || rnd.nextInt(4) > 0) {
                    long r = rnd.nextInt(20);
                    if (!own.isEmpty() && rnd.nextInt(3) > 0) {
                        int p = rnd.nextInt(own.size());
                        t.insert(r, p); par.add(p);
                    } else { t.insert(r); par.add(-1); }
                    own.add(r);
                } else {
                    long[] tot = new long[own.size()];
                    for (int i = 0; i < tot.length; i++)       // brute: add own revenue up the chain
                        for (int a = i; a != -1; a = par.get(a)) tot[a] += own.get(i);
                    int k = rnd.nextInt(6);
                    long min = rnd.nextInt(60) - 2;
                    List<Integer> ids = new ArrayList<>();
                    for (int i = 0; i < tot.length; i++) if (tot[i] > min) ids.add(i);
                    ids.sort(Comparator.<Integer>comparingLong(i -> tot[i]).thenComparingInt(i -> i));
                    List<Integer> want = ids.subList(0, Math.min(k, ids.size()));
                    List<Integer> got = t.lowestK(k, min);
                    if (!got.equals(want)) return "round " + round + " got " + got + " want " + want;
                    for (int i = 0; i < tot.length; i++) if (t.total(i) != tot[i]) return "total " + i;
                }
            }
        }
        return "ok";
    }
}
