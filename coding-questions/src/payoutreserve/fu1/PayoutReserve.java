package payoutreserve.fu1;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;

/**
 * Part 2: volume and policy are both per source. Each source is capped on its own, then summed.
 * A source with no named policy uses "default". The result also carries a per-source breakdown
 * so support can explain the number to the merchant.
 */
public final class PayoutReserve {
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    public static final String DEFAULT = "default";

    // [FU1 CHANGED] volume is a map source -> cents
    public record Merchant(Map<String, Long> currentProcessingVolume, long timestamp) {
        public Merchant {
            if (currentProcessingVolume == null) throw new IllegalArgumentException("volume map is required");
            currentProcessingVolume = Map.copyOf(currentProcessingVolume);   // rejects null keys/values
        }
    }

    public record Policy(BigDecimal reserveRatePercent, long maxReserve) {
        public Policy {
            if (reserveRatePercent == null) throw new IllegalArgumentException("rate is required");
            if (reserveRatePercent.signum() < 0 || reserveRatePercent.compareTo(HUNDRED) > 0)
                throw new IllegalArgumentException("rate must be in [0, 100]: " + reserveRatePercent);
            if (maxReserve < 0) throw new IllegalArgumentException("max reserve must be >= 0: " + maxReserve);
        }
        public Policy(String ratePercent, long maxReserve) { this(new BigDecimal(ratePercent), maxReserve); }
    }

    // [FU1 NEW] total plus the capped amount per source, sources in name order
    public record Result(long total, SortedMap<String, Long> bySource) {}

    private PayoutReserve() {}

    // [FU1 CHANGED]
    public static Result calculatePayoutReserve(Merchant merchant, Map<String, Policy> policies) {
        if (merchant == null || policies == null) throw new IllegalArgumentException("merchant and policies are required");
        policies = Map.copyOf(policies);                       // a null policy value is an error, not "use default"
        SortedMap<String, Long> bySource = new TreeMap<>();
        long total = 0;
        for (Map.Entry<String, Long> e : merchant.currentProcessingVolume().entrySet()) {
            Policy p = policies.get(e.getKey());
            if (p == null) p = policies.get(DEFAULT);
            if (p == null) throw new IllegalArgumentException("no policy for source '" + e.getKey() + "' and no default");
            long r = reserveFor(e.getValue(), p);
            bySource.put(e.getKey(), r);
            total = Math.addExact(total, r);
        }
        return new Result(total, Collections.unmodifiableSortedMap(bySource));
    }

    static long reserveFor(long volume, Policy policy) {
        if (volume <= 0) return 0;
        long raw = BigDecimal.valueOf(volume).multiply(policy.reserveRatePercent())
                .divide(HUNDRED, 0, RoundingMode.HALF_UP).longValueExact();
        return Math.min(raw, policy.maxReserve());
    }
}
