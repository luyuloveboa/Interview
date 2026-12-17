package payoutreserve.fu2;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;

/**
 * Follow-ups: (1) policy sets have effective timestamps; the merchant's timestamp picks the set
 * in force (latest effectiveFrom <= timestamp). (2) An optional cap on the merchant's total,
 * applied after the per-source caps.
 */
public final class PayoutReserve {
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    public static final String DEFAULT = "default";

    public record Merchant(Map<String, Long> currentProcessingVolume, long timestamp) {
        public Merchant {
            if (currentProcessingVolume == null) throw new IllegalArgumentException("volume map is required");
            currentProcessingVolume = Map.copyOf(currentProcessingVolume);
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

    // [FU2 NEW] one dated set of policies; totalCap null means no cap on the total
    public record PolicySet(Map<String, Policy> bySource, Long totalCap) {
        public PolicySet {
            if (bySource == null) throw new IllegalArgumentException("policy map is required");
            bySource = Map.copyOf(bySource);
            if (totalCap != null && totalCap < 0) throw new IllegalArgumentException("total cap must be >= 0");
        }
    }

    /** bySource is before the total cap; total is after it. effectiveFrom says which set was used. */
    public record Result(long total, SortedMap<String, Long> bySource, long effectiveFrom) {}

    // [FU2 NEW] effectiveFrom -> policy set
    private final TreeMap<Long, PolicySet> schedule = new TreeMap<>();

    public PayoutReserve addPolicySet(long effectiveFrom, PolicySet set) {
        if (set == null) throw new IllegalArgumentException("policy set is required");
        if (schedule.putIfAbsent(effectiveFrom, set) != null)
            throw new IllegalArgumentException("a policy set already starts at " + effectiveFrom);
        return this;
    }

    // [FU2 CHANGED]
    public Result calculatePayoutReserve(Merchant merchant) {
        if (merchant == null) throw new IllegalArgumentException("merchant is required");
        Map.Entry<Long, PolicySet> inForce = schedule.floorEntry(merchant.timestamp());
        if (inForce == null) throw new IllegalArgumentException("no policy in force at " + merchant.timestamp());
        Map<String, Policy> policies = inForce.getValue().bySource();
        SortedMap<String, Long> bySource = new TreeMap<>();
        long sum = 0;
        for (Map.Entry<String, Long> e : merchant.currentProcessingVolume().entrySet()) {
            Policy p = policies.getOrDefault(e.getKey(), policies.get(DEFAULT));
            if (p == null) throw new IllegalArgumentException("no policy for source '" + e.getKey() + "' and no default");
            long r = reserveFor(e.getValue(), p);
            bySource.put(e.getKey(), r);
            sum = Math.addExact(sum, r);
        }
        Long cap = inForce.getValue().totalCap();
        long total = cap == null ? sum : Math.min(sum, cap);   // per-source caps first, then the total cap
        return new Result(total, Collections.unmodifiableSortedMap(bySource), inForce.getKey());
    }

    static long reserveFor(long volume, Policy policy) {
        if (volume <= 0) return 0;
        long raw = BigDecimal.valueOf(volume).multiply(policy.reserveRatePercent())
                .divide(HUNDRED, 0, RoundingMode.HALF_UP).longValueExact();
        return Math.min(raw, policy.maxReserve());
    }
}
