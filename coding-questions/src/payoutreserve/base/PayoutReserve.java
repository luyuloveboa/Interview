package payoutreserve.base;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Part 1: reserve for one merchant = min(volume * rate%, maxReserve).
 * Money is integer cents; the rate is a decimal string ("5.0" = 5%) so no double rounding creeps in.
 * Fractions of a cent round half-up (choice made here; confirm with the interviewer).
 */
public final class PayoutReserve {
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    public record Merchant(long currentProcessingVolume, long timestamp) {}

    public record Policy(BigDecimal reserveRatePercent, long maxReserve) {
        public Policy {
            if (reserveRatePercent == null) throw new IllegalArgumentException("rate is required");
            if (reserveRatePercent.signum() < 0 || reserveRatePercent.compareTo(HUNDRED) > 0)
                throw new IllegalArgumentException("rate must be in [0, 100]: " + reserveRatePercent);
            if (maxReserve < 0) throw new IllegalArgumentException("max reserve must be >= 0: " + maxReserve);
        }
        public Policy(String ratePercent, long maxReserve) { this(new BigDecimal(ratePercent), maxReserve); }
    }

    private PayoutReserve() {}

    public static long calculatePayoutReserve(Merchant merchant, Policy policy) {
        if (merchant == null || policy == null) throw new IllegalArgumentException("merchant and policy are required");
        return reserveFor(merchant.currentProcessingVolume(), policy);
    }

    /** Rate first, then cap. Zero or negative volume (refunds outweigh sales) holds nothing back. */
    static long reserveFor(long volume, Policy policy) {
        if (volume <= 0) return 0;
        long raw = BigDecimal.valueOf(volume).multiply(policy.reserveRatePercent())
                .divide(HUNDRED, 0, RoundingMode.HALF_UP).longValueExact();
        return Math.min(raw, policy.maxReserve());
    }
}
