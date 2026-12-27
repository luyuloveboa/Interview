package customerrevenue.base;

import java.util.*;
import testutil.Check;
import static customerrevenue.CustomerRevenueSuite.thrown;

public final class RevenueTrackerTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        Check.section("Customer revenue base");
        Check.eq("base: ids start at 0 and are consecutive", () -> {
            RevenueTracker t = new RevenueTracker();
            return List.of(t.insert(10), t.insert(20), t.insert(5, 0));
        }, List.of(0, 1, 2));
        Check.eq("base: direct referral adds to referrer's total", () -> {
            RevenueTracker t = new RevenueTracker();
            t.insert(100); t.insert(50, 0);
            return List.of(t.total(0), t.total(1));
        }, List.of(150L, 50L));
        Check.eq("base: only one level (grandchild not counted)", () -> {
            RevenueTracker t = new RevenueTracker();
            t.insert(100); t.insert(40, 0); t.insert(70, 1);
            return List.of(t.total(0), t.total(1), t.total(2));
        }, List.of(140L, 110L, 70L));
        Check.eq("base: lowestK strictly above threshold, ascending", () -> {
            RevenueTracker t = new RevenueTracker();
            t.insert(10); t.insert(20); t.insert(30); t.insert(40);
            return t.lowestK(2, 20);
        }, List.of(2, 3));
        Check.eq("base: ties broken by smaller id", () -> {
            RevenueTracker t = new RevenueTracker();
            t.insert(5); t.insert(7); t.insert(5); t.insert(5);
            return t.lowestK(3, 0);
        }, List.of(0, 2, 3));
        Check.eq("base: equal to threshold is excluded", () -> {
            RevenueTracker t = new RevenueTracker();
            t.insert(10); t.insert(10); t.insert(11);
            return t.lowestK(5, 10);
        }, List.of(2));
        Check.eq("base: k larger than matches returns all", () -> {
            RevenueTracker t = new RevenueTracker();
            t.insert(1); t.insert(2);
            return t.lowestK(10, -1);
        }, List.of(0, 1));
        Check.eq("base: k = 0 and empty tracker give empty", () -> {
            RevenueTracker t = new RevenueTracker();
            List<Integer> a = t.lowestK(3, 0);
            t.insert(5);
            return List.of(a, t.lowestK(0, 0));
        }, List.of(List.of(), List.of()));
        Check.eq("base: referral moves referrer in the ranking", () -> {
            RevenueTracker t = new RevenueTracker();
            t.insert(10); t.insert(20); t.insert(15, 0);     // 0 -> 25
            return t.lowestK(3, 0);
        }, List.of(2, 1, 0));
        Check.eq("base: zero revenue customer is ranked at 0", () -> {
            RevenueTracker t = new RevenueTracker();
            t.insert(0); t.insert(3);
            return List.of(t.lowestK(5, -1), t.lowestK(5, 0));
        }, List.of(List.of(0, 1), List.of(1)));
        Check.eq("base: unknown referrer rejected, no id used", () -> {
            RevenueTracker t = new RevenueTracker();
            t.insert(1);
            String e = thrown(() -> t.insert(5, 7));
            return List.of(e, String.valueOf(t.insert(2)));
        }, List.of("IllegalArgumentException", "1"));
        Check.eq("base: negative revenue and negative k rejected", () -> {
            RevenueTracker t = new RevenueTracker();
            t.insert(1);
            return List.of(thrown(() -> t.insert(-1)), thrown(() -> t.lowestK(-1, 0)), thrown(() -> t.insert(-1, 0)));
        }, List.of("IllegalArgumentException", "IllegalArgumentException", "IllegalArgumentException"));
        Check.eq("base: large totals stay exact in long", () -> {
            RevenueTracker t = new RevenueTracker();
            t.insert(1_000_000_000L);
            for (int i = 0; i < 5; i++) t.insert(1_000_000_000L, 0);
            return t.total(0);
        }, 6_000_000_000L);
        Check.eq("base: random vs brute force", RevenueTrackerTest::random, "ok");
    }

    static String random() {
        Random rnd = new Random(1226);
        for (int round = 0; round < 200; round++) {
            RevenueTracker t = new RevenueTracker();
            List<Long> own = new ArrayList<>(), tot = new ArrayList<>();
            for (int step = 0; step < 60; step++) {
                if (own.isEmpty() || rnd.nextInt(4) > 0) {
                    long r = rnd.nextInt(20);
                    if (!own.isEmpty() && rnd.nextBoolean()) {
                        int p = rnd.nextInt(own.size());
                        t.insert(r, p);
                        tot.set(p, tot.get(p) + r);
                    } else t.insert(r);
                    own.add(r); tot.add(r);
                } else {
                    int k = rnd.nextInt(6);
                    long min = rnd.nextInt(30) - 2;
                    List<Integer> ids = new ArrayList<>();
                    for (int i = 0; i < tot.size(); i++) if (tot.get(i) > min) ids.add(i);
                    ids.sort(Comparator.<Integer>comparingLong(tot::get).thenComparingInt(i -> i));
                    List<Integer> want = ids.subList(0, Math.min(k, ids.size()));
                    List<Integer> got = t.lowestK(k, min);
                    if (!got.equals(want)) return "round " + round + " got " + got + " want " + want;
                }
            }
        }
        return "ok";
    }
}
