package deliverycost.fu2;

import testutil.Check;
import java.util.*;

public final class DeliveryCostTest {
    public static void main(String[] args) { run(); }

    static final long H = 3600, DAY = 24 * H;

    static DeliveryCost drivers(int n) {
        DeliveryCost c = new DeliveryCost();
        for (int i = 0; i < n; i++) c.addDriver("d" + i, 1000);
        return c;
    }

    /** Brute force: count active deliveries at every second-boundary start inside the window. */
    static int brute(List<long[]> ds, long now) {
        long ws = now - DAY;
        int best = 0;
        for (long[] d : ds) {
            long t = Math.max(d[0], ws);
            if (t >= now) continue;
            int n = 0;
            for (long[] o : ds) if (o[0] <= t && t < o[1]) n++;
            best = Math.max(best, n);
        }
        return best;
    }

    public static void run() {
        Check.section("Delivery cost FU2");
        Check.eq("fu2: no deliveries", () -> drivers(1).maxActiveDriversInLast24Hours(DAY), 0);
        Check.eq("fu2: one delivery", () -> {
            DeliveryCost c = drivers(1);
            c.recordDelivery("d0", H, 2 * H);
            return c.maxActiveDriversInLast24Hours(DAY);
        }, 1);
        Check.eq("fu2: three overlapping drivers", () -> {
            DeliveryCost c = drivers(3);
            c.recordDelivery("d0", 0, 3 * H);
            c.recordDelivery("d1", H, 2 * H);
            c.recordDelivery("d2", 90 * 60, 4 * H);
            return c.maxActiveDriversInLast24Hours(DAY);
        }, 3);
        Check.eq("fu2: end and start at same second do not overlap", () -> {
            DeliveryCost c = drivers(2);
            c.recordDelivery("d0", 0, H);
            c.recordDelivery("d1", H, 2 * H);
            return c.maxActiveDriversInLast24Hours(DAY);
        }, 1);
        Check.eq("fu2: one driver back to back counts once", () -> {
            DeliveryCost c = drivers(1);
            c.recordDelivery("d0", 0, H);
            c.recordDelivery("d0", H, 2 * H);
            return c.maxActiveDriversInLast24Hours(DAY);
        }, 1);
        Check.eq("fu2: busy period older than 24h ignored", () -> {
            DeliveryCost c = drivers(3);
            c.recordDelivery("d0", 0, H);
            c.recordDelivery("d1", 0, H);
            c.recordDelivery("d2", 2 * DAY, 2 * DAY + H);
            return c.maxActiveDriversInLast24Hours(2 * DAY + 2 * H);
        }, 1);
        Check.eq("fu2: delivery straddling window start is clipped in", () -> {
            DeliveryCost c = drivers(2);
            c.recordDelivery("d0", DAY - H, DAY + H);    // window for now=2*DAY starts at DAY
            c.recordDelivery("d1", DAY + 30 * 60, DAY + 2 * H);
            return c.maxActiveDriversInLast24Hours(2 * DAY);
        }, 2);
        Check.eq("fu2: delivery ending exactly at window start is out", () -> {
            DeliveryCost c = drivers(2);
            c.recordDelivery("d0", DAY - H, DAY);
            c.recordDelivery("d1", DAY - H, DAY + H);
            return c.maxActiveDriversInLast24Hours(2 * DAY);
        }, 1);
        Check.eq("fu2: delivery starting at now is out", () -> {
            DeliveryCost c = drivers(2);
            c.recordDelivery("d0", DAY - H, DAY + H);
            c.recordDelivery("d1", DAY, DAY + H);
            return c.maxActiveDriversInLast24Hours(DAY);
        }, 1);
        Check.eq("fu2: delivery longer than the whole window", () -> {
            DeliveryCost c = drivers(2);
            c.recordDelivery("d0", 0, 3 * DAY);
            c.recordDelivery("d1", DAY + H, DAY + 2 * H);
            return c.maxActiveDriversInLast24Hours(2 * DAY);
        }, 2);
        Check.eq("fu2: query before any time is 0", () -> {
            DeliveryCost c = drivers(1);
            c.recordDelivery("d0", 0, H);
            return List.of(c.maxActiveDriversInLast24Hours(0), c.maxActiveDriversInLast24Hours(Long.MIN_VALUE));
        }, List.of(0, 0));
        Check.eq("fu2: payouts from FU1 still work", () -> {
            DeliveryCost c = drivers(1);
            c.recordDelivery("d0", 0, H);
            return List.of(c.payUpToTime(H), c.getCostToBePaid(), c.getTotalCost());
        }, List.of(1000L, 0L, 1000L));
        Check.eq("fu2: random against brute force", () -> {
            Random r = new Random(42);
            for (int trial = 0; trial < 50; trial++) {
                int n = 1 + r.nextInt(8);
                DeliveryCost c = drivers(n);
                List<long[]> ds = new ArrayList<>();
                long[] nextFree = new long[n];
                for (int i = 0; i < 40; i++) {
                    int d = r.nextInt(n);
                    long s = nextFree[d] + r.nextInt(4 * (int) H);
                    long e = s + 1 + (r.nextInt(10) == 0 ? r.nextInt(3 * (int) DAY) : r.nextInt(3 * (int) H));
                    c.recordDelivery("d" + d, s, e);
                    ds.add(new long[]{s, e});
                    nextFree[d] = e;
                }
                for (int q = 0; q < 5; q++) {
                    long now = r.nextInt(5 * (int) DAY);
                    int got = c.maxActiveDriversInLast24Hours(now), want = brute(ds, now);
                    if (got != want) return "trial " + trial + " now " + now + ": " + got + " vs " + want;
                }
            }
            return "ok";
        }, "ok");
    }
}
