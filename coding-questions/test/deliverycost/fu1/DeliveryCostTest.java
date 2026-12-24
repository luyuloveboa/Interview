package deliverycost.fu1;

import testutil.Check;
import java.util.*;
import static deliverycost.DeliveryCostSuite.thrown;

public final class DeliveryCostTest {
    public static void main(String[] args) { run(); }

    static final long H = 3600;

    static DeliveryCost sample() {
        DeliveryCost c = new DeliveryCost();
        c.addDriver("a", 2000);
        c.addDriver("b", 3000);
        c.recordDelivery("a", 0, H);                    // 2000, ends at 1h
        c.recordDelivery("b", 0, 2 * H);                // 6000, ends at 2h
        c.recordDelivery("a", 2 * H, 3 * H);            // 2000, ends at 3h
        return c;
    }

    public static void run() {
        Check.section("Delivery cost FU1");
        Check.eq("fu1: base total still works", () -> sample().getTotalCost(), 10_000L);
        Check.eq("fu1: nothing paid yet, all owed", () -> sample().getCostToBePaid(), 10_000L);
        Check.eq("fu1: pay before any end pays nothing", () -> {
            DeliveryCost c = sample();
            return List.of(c.payUpToTime(H - 1), c.getCostToBePaid());
        }, List.of(0L, 10_000L));
        Check.eq("fu1: end exactly at pay time is paid", () -> {
            DeliveryCost c = sample();
            return List.of(c.payUpToTime(H), c.getCostToBePaid());
        }, List.of(2000L, 8000L));
        Check.eq("fu1: delivery still running is not paid", () -> {
            DeliveryCost c = sample();
            return List.of(c.payUpToTime(2 * H + 1800), c.getCostToBePaid());   // a's 2nd ends at 3h
        }, List.of(8000L, 2000L));
        Check.eq("fu1: paying in steps adds up, total unchanged", () -> {
            DeliveryCost c = sample();
            long p = c.payUpToTime(H) + c.payUpToTime(2 * H) + c.payUpToTime(10 * H);
            return List.of(p, c.getCostToBePaid(), c.getTotalCost());
        }, List.of(10_000L, 0L, 10_000L));
        Check.eq("fu1: same or earlier time does not pay twice", () -> {
            DeliveryCost c = sample();
            c.payUpToTime(2 * H);
            return List.of(c.payUpToTime(2 * H), c.payUpToTime(H), c.getCostToBePaid());
        }, List.of(0L, 0L, 2000L));
        Check.eq("fu1: late-recorded old delivery waits for next payout", () -> {
            DeliveryCost c = sample();
            c.payUpToTime(10 * H);
            c.addDriver("c", 3600);
            c.recordDelivery("c", 100, 200);            // ended long before the last payout
            long owed = c.getCostToBePaid();
            long paid = c.payUpToTime(10 * H);
            return List.of(owed, paid, c.getCostToBePaid(), c.getTotalCost());
        }, List.of(100L, 100L, 0L, 10_100L));
        Check.eq("fu1: payouts sum exactly with fractional cents", () -> {
            DeliveryCost c = new DeliveryCost();
            c.addDriver("a", 1000);                     // 1 s = 0.2777.. cents
            long paid = 0;
            for (int i = 0; i < 9; i++) {
                c.recordDelivery("a", i * 10L, i * 10L + 1);
                paid += c.payUpToTime(i * 10L + 1);
            }
            return List.of(paid, c.getCostToBePaid(), c.getTotalCost());
        }, List.of(3L, 0L, 3L));
        Check.eq("fu1: paid + owed always equals total", () -> {
            DeliveryCost c = new DeliveryCost();
            c.addDriver("a", 1234);
            c.addDriver("b", 777);
            Random r = new Random(7);
            long paid = 0, t = 0;
            for (int i = 0; i < 500; i++) {
                t += 41 + r.nextInt(50);                 // each driver's next start is past its last end
                c.recordDelivery(i % 2 == 0 ? "a" : "b", t, t + 1 + r.nextInt(40));
                if (i % 7 == 0) paid += c.payUpToTime(t - r.nextInt(100));
                if (paid + c.getCostToBePaid() != c.getTotalCost()) return "mismatch at " + i;
            }
            paid += c.payUpToTime(Long.MAX_VALUE);
            return paid == c.getTotalCost() && c.getCostToBePaid() == 0 ? "ok" : "final mismatch";
        }, "ok");
        Check.eq("fu1: earlier t pays a delivery recorded since", () -> {
            DeliveryCost c = sample();
            c.payUpToTime(10 * H);
            c.addDriver("c", 3600);
            c.recordDelivery("c", 100, 300);
            return List.of(c.payUpToTime(500), c.payUpToTime(500), c.getCostToBePaid());
        }, List.of(200L, 0L, 0L));
        Check.eq("fu1: pay on empty service", () -> {
            DeliveryCost c = new DeliveryCost();
            return List.of(c.payUpToTime(100), c.getCostToBePaid());
        }, List.of(0L, 0L));
        Check.eq("fu1: overlap still rejected", () -> thrown(() -> {
            DeliveryCost c = sample();
            c.recordDelivery("a", 1800, 2400);
        }), "IllegalArgumentException");
        Check.eq("fu1: 100k deliveries settle fast", () -> {
            DeliveryCost c = new DeliveryCost();
            c.addDriver("a", 3600);
            for (int i = 0; i < 100_000; i++) c.recordDelivery("a", i * 2L, i * 2L + 1);
            long paid = 0;
            for (int i = 0; i < 100_000; i += 1000) paid += c.payUpToTime(i * 2L + 1);
            paid += c.payUpToTime(Long.MAX_VALUE);
            return paid;
        }, 100_000L);
    }
}
