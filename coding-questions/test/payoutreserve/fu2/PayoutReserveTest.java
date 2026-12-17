package payoutreserve.fu2;

import testutil.Check;
import java.util.*;
import static payoutreserve.PayoutReserveSuite.thrown;
import payoutreserve.fu2.PayoutReserve.*;

public final class PayoutReserveTest {
    public static void main(String[] args) { run(); }

    static final Map<String, Policy> OLD = Map.of("default", new Policy("5", 100_000));
    static final Map<String, Policy> NEW = Map.of("default", new Policy("10", 100_000), "charity", new Policy("0", 0));

    static PayoutReserve schedule(Long newCap) {
        return new PayoutReserve().addPolicySet(100, new PolicySet(OLD, null)).addPolicySet(200, new PolicySet(NEW, newCap));
    }

    public static void run() {
        Check.section("Payout reserve FU2");
        Check.eq("fu2: old set before change", () -> schedule(null).calculatePayoutReserve(
                new Merchant(Map.of("sales", 100_000L), 199)).total(), 5_000L);
        Check.eq("fu2: new set exactly at effective time", () -> schedule(null).calculatePayoutReserve(
                new Merchant(Map.of("sales", 100_000L), 200)).total(), 10_000L);
        Check.eq("fu2: result says which set", () -> schedule(null).calculatePayoutReserve(
                new Merchant(Map.of("sales", 1L), 150)).effectiveFrom(), 100L);
        Check.eq("fu2: before any policy rejected", () -> thrown(() -> schedule(null).calculatePayoutReserve(
                new Merchant(Map.of("sales", 1L), 99))), "IllegalArgumentException");
        Check.eq("fu2: total cap after per-source caps", () -> schedule(150_000L).calculatePayoutReserve(
                new Merchant(Map.of("a", 5_000_000L, "b", 5_000_000L), 300)).total(), 150_000L);
        Check.eq("fu2: breakdown is before total cap", () -> schedule(150_000L).calculatePayoutReserve(
                new Merchant(Map.of("a", 5_000_000L, "b", 5_000_000L), 300)).bySource(),
                new TreeMap<>(Map.of("a", 100_000L, "b", 100_000L)));
        Check.eq("fu2: total cap not reached", () -> schedule(150_000L).calculatePayoutReserve(
                new Merchant(Map.of("a", 500_000L), 300)).total(), 50_000L);
        Check.eq("fu2: named source policy comes from the set in force (old)", () -> schedule(null).calculatePayoutReserve(
                new Merchant(Map.of("charity", 100_000L), 150)).total(), 5_000L);
        Check.eq("fu2: named source policy comes from the set in force (new)", () -> schedule(null).calculatePayoutReserve(
                new Merchant(Map.of("charity", 100_000L), 250)).total(), 0L);
        Check.eq("fu2: no total cap leaves the sum uncapped", () -> schedule(null).calculatePayoutReserve(
                new Merchant(Map.of("a", 5_000_000L, "b", 5_000_000L), 300)).total(), 200_000L);
        Check.eq("fu2: total cap zero", () -> schedule(0L).calculatePayoutReserve(
                new Merchant(Map.of("a", 500_000L), 300)).total(), 0L);
        Check.eq("fu2: added out of order still picks floor", () -> new PayoutReserve()
                .addPolicySet(200, new PolicySet(NEW, null)).addPolicySet(100, new PolicySet(OLD, null))
                .calculatePayoutReserve(new Merchant(Map.of("x", 100_000L), 150)).total(), 5_000L);
        Check.eq("fu2: duplicate effective time rejected", () -> thrown(() -> new PayoutReserve()
                .addPolicySet(1, new PolicySet(OLD, null)).addPolicySet(1, new PolicySet(NEW, null))), "IllegalArgumentException");
        Check.eq("fu2: negative total cap rejected", () -> thrown(() -> new PolicySet(OLD, -1L)), "IllegalArgumentException");
        Check.eq("fu2: unknown source and no default rejected", () -> thrown(() -> new PayoutReserve()
                .addPolicySet(0, new PolicySet(Map.of("a", new Policy("1", 1)), null))
                .calculatePayoutReserve(new Merchant(Map.of("b", 1L), 5))), "IllegalArgumentException");
    }
}
