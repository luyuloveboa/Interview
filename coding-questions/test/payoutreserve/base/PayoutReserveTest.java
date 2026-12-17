package payoutreserve.base;

import testutil.Check;
import static payoutreserve.PayoutReserveSuite.thrown;
import payoutreserve.base.PayoutReserve.*;

public final class PayoutReserveTest {
    public static void main(String[] args) { run(); }

    static long calc(long volume, String rate, long cap) {
        return PayoutReserve.calculatePayoutReserve(new Merchant(volume, 0), new Policy(rate, cap));
    }

    public static void run() {
        Check.section("Payout reserve base");
        Check.eq("base: prompt example below cap", () -> calc(1_500_000, "5.0", 150_000), 75_000L);
        Check.eq("base: prompt example capped", () -> calc(3_500_000, "5.0", 150_000), 150_000L);
        Check.eq("base: exactly at cap", () -> calc(3_000_000, "5.0", 150_000), 150_000L);
        Check.eq("base: one cent over cap volume", () -> calc(3_000_020, "5.0", 150_000), 150_000L);
        Check.eq("base: zero volume", () -> calc(0, "5.0", 150_000), 0L);
        Check.eq("base: negative volume holds nothing", () -> calc(-5_000, "5.0", 150_000), 0L);
        Check.eq("base: zero rate", () -> calc(1_000_000, "0", 150_000), 0L);
        Check.eq("base: zero cap", () -> calc(1_000_000, "5", 0), 0L);
        Check.eq("base: 100% rate", () -> calc(1_234, "100", 10_000), 1_234L);
        Check.eq("base: half cent rounds up", () -> calc(10, "5", 100), 1L);       // 0.5 -> 1
        Check.eq("base: below half rounds down", () -> calc(9, "5", 100), 0L);     // 0.45 -> 0
        Check.eq("base: fractional rate rounds half-up (1.45 -> 1)", () -> calc(50, "2.9", 100), 1L);
        Check.eq("base: fractional rate exact", () -> calc(1_000_000, "2.9", 1_000_000), 29_000L);
        Check.eq("base: decimal rate 0.1 no float error", () -> calc(30, "10", 100), 3L);
        Check.eq("base: huge volume no overflow", () -> calc(Long.MAX_VALUE, "5", 7), 7L);
        Check.eq("base: rate above 100 rejected", () -> thrown(() -> new Policy("100.01", 1)), "IllegalArgumentException");
        Check.eq("base: negative rate rejected", () -> thrown(() -> new Policy("-1", 1)), "IllegalArgumentException");
        Check.eq("base: negative cap rejected", () -> thrown(() -> new Policy("5", -1)), "IllegalArgumentException");
        Check.eq("base: bad rate text rejected", () -> thrown(() -> new Policy("five", 1)), "NumberFormatException");
        Check.eq("base: null policy rejected", () -> thrown(() -> PayoutReserve.calculatePayoutReserve(new Merchant(1, 0), null)),
                "IllegalArgumentException");
    }
}
