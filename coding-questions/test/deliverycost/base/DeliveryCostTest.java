package deliverycost.base;

import testutil.Check;
import static deliverycost.DeliveryCostSuite.thrown;

public final class DeliveryCostTest {
    public static void main(String[] args) { run(); }

    static final long H = 3600;

    public static void run() {
        Check.section("Delivery cost base");
        Check.eq("base: empty total is 0", () -> new DeliveryCost().getTotalCost(), 0L);
        Check.eq("base: one 2h delivery at $20/h = $40", () -> {
            DeliveryCost c = new DeliveryCost();
            c.addDriver("a", 2000);
            c.recordDelivery("a", 0, 2 * H);
            return c.getTotalCost();
        }, 4000L);
        Check.eq("base: two drivers add up", () -> {
            DeliveryCost c = new DeliveryCost();
            c.addDriver("a", 2000);
            c.addDriver("b", 3000);
            c.recordDelivery("a", 0, H);                 // 2000
            c.recordDelivery("b", 0, 30 * 60);           // 1500
            c.recordDelivery("a", H, H + 90 * 60);       // 3000, adjacent to the first is allowed
            return c.getTotalCost();
        }, 6500L);
        Check.eq("base: rounds once at the end, no drift", () -> {
            DeliveryCost c = new DeliveryCost();
            c.addDriver("a", 1000);                      // $10/h: 1 second = 0.2777.. cents
            for (int i = 0; i < 9; i++) c.recordDelivery("a", i * 10L, i * 10L + 1);
            return c.getTotalCost();                     // 9 s = 2.5 cents -> 3 (per-delivery rounding gives 0)
        }, 3L);
        Check.eq("base: half cent rounds up", () -> {
            DeliveryCost c = new DeliveryCost();
            c.addDriver("a", 1800);                      // 1 s = 0.5 cent
            c.recordDelivery("a", 0, 1);
            return c.getTotalCost();
        }, 1L);
        Check.eq("base: zero rate driver costs nothing", () -> {
            DeliveryCost c = new DeliveryCost();
            c.addDriver("v", 0);
            c.recordDelivery("v", 0, 3 * H);
            return c.getTotalCost();
        }, 0L);
        Check.eq("base: record returns the frozen cent-seconds", () -> {
            DeliveryCost c = new DeliveryCost();
            c.addDriver("a", 2000);
            return c.recordDelivery("a", 100, 160).centSeconds();
        }, 120_000L);
        Check.eq("base: unknown driver rejected", () -> thrown(() -> new DeliveryCost().recordDelivery("x", 0, 1)),
                "IllegalArgumentException");
        Check.eq("base: duplicate driver rejected", () -> thrown(() -> {
            DeliveryCost c = new DeliveryCost();
            c.addDriver("a", 1);
            c.addDriver("a", 2);
        }), "IllegalArgumentException");
        Check.eq("base: negative rate rejected", () -> thrown(() -> new DeliveryCost().addDriver("a", -1)),
                "IllegalArgumentException");
        Check.eq("base: null id rejected", () -> thrown(() -> new DeliveryCost().addDriver(null, 1)),
                "IllegalArgumentException");
        Check.eq("base: end before start rejected", () -> thrown(() -> {
            DeliveryCost c = new DeliveryCost();
            c.addDriver("a", 1);
            c.recordDelivery("a", 10, 5);
        }), "IllegalArgumentException");
        Check.eq("base: negative time rejected", () -> thrown(() -> {
            DeliveryCost c = new DeliveryCost();
            c.addDriver("a", 100);
            c.recordDelivery("a", Long.MIN_VALUE + 10, Long.MAX_VALUE - 10);
        }), "IllegalArgumentException");
        Check.eq("base: zero-length delivery rejected", () -> thrown(() -> {
            DeliveryCost c = new DeliveryCost();
            c.addDriver("a", 1);
            c.recordDelivery("a", 10, 10);
        }), "IllegalArgumentException");
        Check.eq("base: overlap with earlier delivery rejected", () -> thrown(() -> {
            DeliveryCost c = new DeliveryCost();
            c.addDriver("a", 1);
            c.recordDelivery("a", 0, 100);
            c.recordDelivery("a", 50, 150);
        }), "IllegalArgumentException");
        Check.eq("base: overlap with later delivery rejected", () -> thrown(() -> {
            DeliveryCost c = new DeliveryCost();
            c.addDriver("a", 1);
            c.recordDelivery("a", 100, 200);
            c.recordDelivery("a", 50, 101);
        }), "IllegalArgumentException");
        Check.eq("base: same start rejected", () -> thrown(() -> {
            DeliveryCost c = new DeliveryCost();
            c.addDriver("a", 1);
            c.recordDelivery("a", 100, 200);
            c.recordDelivery("a", 100, 150);
        }), "IllegalArgumentException");
        Check.eq("base: delivery inside another rejected", () -> thrown(() -> {
            DeliveryCost c = new DeliveryCost();
            c.addDriver("a", 1);
            c.recordDelivery("a", 0, 300);
            c.recordDelivery("a", 100, 200);
        }), "IllegalArgumentException");
        Check.eq("base: rejected delivery does not change the total", () -> {
            DeliveryCost c = new DeliveryCost();
            c.addDriver("a", 3600);
            c.recordDelivery("a", 0, 100);
            try { c.recordDelivery("a", 50, 150); } catch (IllegalArgumentException e) { /* expected */ }
            return c.getTotalCost();
        }, 100L);
        Check.eq("base: other drivers may overlap", () -> {
            DeliveryCost c = new DeliveryCost();
            c.addDriver("a", 3600);
            c.addDriver("b", 3600);
            c.recordDelivery("a", 0, 100);
            c.recordDelivery("b", 0, 100);
            return c.getTotalCost();
        }, 200L);
    }
}
