package deliverycost.fu1;

import java.util.*;

/**
 * Rippling "Delivery Cost", FU1: payUpToTime(t) settles every delivery that ended at or before t;
 * getCostToBePaid() is what is still owed.
 *
 * Choice (confirm with the interviewer): whole deliveries are paid, only once they have ended by t.
 * A delivery recorded late, with an end before an earlier payout time, waits for the next payout.
 * A settled delivery leaves the heap, so nothing is ever paid twice; a repeat or earlier t pays only
 * deliveries recorded since the last payout that ended by t.
 */
public class DeliveryCost {
    static final long SECONDS_PER_HOUR = 3600;

    public record Delivery(String driverId, long start, long end, long centSeconds) {}

    protected final Map<String, Long> rateCents = new HashMap<>();
    protected final Map<String, TreeMap<Long, Long>> intervals = new HashMap<>();
    protected long totalCentSeconds = 0;
    // [FU1 NEW] unpaid deliveries, earliest end first, and the exact running total already settled
    protected final PriorityQueue<Delivery> unpaid = new PriorityQueue<>(Comparator.comparingLong(Delivery::end));
    protected long paidCentSeconds = 0;

    public void addDriver(String driverId, long hourlyRateCents) {
        if (driverId == null) throw new IllegalArgumentException("driver id is null");
        if (hourlyRateCents < 0) throw new IllegalArgumentException("negative rate");
        if (rateCents.containsKey(driverId)) throw new IllegalArgumentException("driver already exists: " + driverId);
        rateCents.put(driverId, hourlyRateCents);
        intervals.put(driverId, new TreeMap<>());
    }

    public Delivery recordDelivery(String driverId, long start, long end) {
        Long rate = rateCents.get(driverId);
        if (rate == null) throw new IllegalArgumentException("unknown driver: " + driverId);
        if (start < 0) throw new IllegalArgumentException("times are epoch seconds, must be >= 0");
        if (end <= start) throw new IllegalArgumentException("end must be after start");
        TreeMap<Long, Long> mine = intervals.get(driverId);
        Map.Entry<Long, Long> before = mine.floorEntry(start);
        if (before != null && before.getValue() > start) throw new IllegalArgumentException("overlapping delivery");
        Long after = mine.ceilingKey(start);
        if (after != null && after < end) throw new IllegalArgumentException("overlapping delivery");
        long cost = Math.multiplyExact(rate, end - start);   // start >= 0, so end - start cannot wrap
        totalCentSeconds = Math.addExact(totalCentSeconds, cost);
        mine.put(start, end);
        Delivery d = new Delivery(driverId, start, end, cost);
        unpaid.add(d);                                                  // [FU1 NEW]
        return d;
    }

    public long getTotalCost() {
        return toCents(totalCentSeconds);
    }

    /**
     * [FU1 NEW] Settles all unpaid deliveries with end <= upToTime. Returns the cents paid by this call.
     * Payouts are measured against the exact cumulative amount settled (rounded total paid after minus
     * before), so all payouts add up to round(paid) and paid + owed is always exactly getTotalCost().
     * Rounding each delivery or each payout on its own would drift by a cent. O(k log n) for k settled.
     */
    public long payUpToTime(long upToTime) {
        long paidBefore = toCents(paidCentSeconds);
        while (!unpaid.isEmpty() && unpaid.peek().end() <= upToTime) {
            paidCentSeconds += unpaid.poll().centSeconds();
        }
        return toCents(paidCentSeconds) - paidBefore;
    }

    /** [FU1 NEW] Cents still owed: total minus what was paid, both rounded the same way. O(1). */
    public long getCostToBePaid() {
        return getTotalCost() - toCents(paidCentSeconds);
    }

    static long toCents(long centSeconds) {
        return (centSeconds + SECONDS_PER_HOUR / 2) / SECONDS_PER_HOUR;
    }
}
