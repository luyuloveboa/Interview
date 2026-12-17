package payoutreserve.fu1;

import testutil.Check;
import java.util.*;
import static payoutreserve.PayoutReserveSuite.thrown;
import payoutreserve.fu1.PayoutReserve.*;

public final class PayoutReserveTest {
    public static void main(String[] args) { run(); }

    static final Map<String, Policy> PROMPT = Map.of(
            "subscriptions", new Policy("3", 75_000),
            "advertising", new Policy("6", 120_000),
            "charity", new Policy("0", 0),
            "default", new Policy("5", 100_000));

    static Result calc(Map<String, Long> vol, Map<String, Policy> pol) {
        return PayoutReserve.calculatePayoutReserve(new Merchant(vol, 0), pol);
    }

    public static void run() {
        Check.section("Payout reserve FU1");
        Check.eq("fu1: prompt example", () -> calc(Map.of("subscriptions", 1_000_000L, "charity", 200_000L), PROMPT).total(), 30_000L);
        Check.eq("fu1: breakdown", () -> calc(Map.of("subscriptions", 1_000_000L, "charity", 200_000L), PROMPT).bySource(),
                new TreeMap<>(Map.of("charity", 0L, "subscriptions", 30_000L)));
        Check.eq("fu1: unknown source uses default", () -> calc(Map.of("sales", 1_000_000L), PROMPT).total(), 50_000L);
        Check.eq("fu1: default cap applies to each unnamed source separately", () ->
                calc(Map.of("sales", 5_000_000L, "tips", 5_000_000L), PROMPT).total(), 200_000L);
        Check.eq("fu1: cap per source before summing", () ->
                calc(Map.of("subscriptions", 10_000_000L, "advertising", 10_000_000L), PROMPT).total(), 195_000L);
        Check.eq("fu1: negative source does not offset another", () ->
                calc(Map.of("subscriptions", 1_000_000L, "sales", -9_000_000L), PROMPT).total(), 30_000L);
        Check.eq("fu1: advertising cap alone", () -> calc(Map.of("advertising", 2_000_000L), PROMPT).total(), 120_000L);
        Check.eq("fu1: named and default sources mixed", () ->
                calc(Map.of("advertising", 1_000_000L, "sales", 1_000_000L, "charity", 9_000_000L), PROMPT).total(), 110_000L);
        Check.eq("fu1: null policy value rejected, not defaulted", () -> thrown(() -> {
            Map<String, Policy> m = new HashMap<>(PROMPT); m.put("ads", null);
            calc(Map.of("ads", 100L), m); }), "NullPointerException");
        Check.eq("fu1: empty volume map", () -> calc(Map.of(), PROMPT).total(), 0L);
        Check.eq("fu1: named source works without default", () ->
                calc(Map.of("ads", 100L), Map.of("ads", new Policy("10", 100))).total(), 10L);
        Check.eq("fu1: missing default and unknown source rejected", () ->
                thrown(() -> calc(Map.of("sales", 1L), Map.of("ads", new Policy("1", 1)))), "IllegalArgumentException");
        Check.eq("fu1: null volume value rejected", () -> thrown(() -> {
            Map<String, Long> m = new HashMap<>(); m.put("a", null); new Merchant(m, 0); }), "NullPointerException");
        Check.eq("fu1: breakdown is read-only", () -> thrown(() ->
                calc(Map.of("sales", 1L), PROMPT).bySource().put("x", 1L)), "UnsupportedOperationException");
        Check.eq("fu1: input map later changes do not leak in", () -> {
            Map<String, Long> m = new HashMap<>(Map.of("sales", 100_000L));
            Merchant mer = new Merchant(m, 0); m.put("sales", 9_999_999L);
            return PayoutReserve.calculatePayoutReserve(mer, PROMPT).total(); }, 5_000L);
    }
}
