package deliverycost.base;

import java.util.*;

/**
 * Rippling "Delivery Cost" phone screen, base part.
 *
 * addDriver(driverId, hourlyRateCents), recordDelivery(driverId, start, end), getTotalCost().
 * Times are epoch seconds, intervals are half-open [start, end). Money is integer cents.
 *
 * Exact money: a delivery costs rateCents * seconds / 3600 cents, which is usually not a whole cent.
 * We keep the running total in "cent-seconds" (rateCents * seconds, an exact long) and round to cents
 * only once, when the total is read. Rounding each delivery and then summing would drift.
 */
public class DeliveryCost {
    static final long SECONDS_PER_HOUR = 3600;

    /** One completed delivery. The rate is frozen when it is recorded. */
    public record Delivery(String driverId, long start, long end, long centSeconds) {}

    protected final Map<String, Long> rateCents = new HashMap<>();
    /** Per driver: start -> end, used to reject a driver's overlapping deliveries. */
    protected final Map<String, TreeMap<Long, Long>> intervals = new HashMap<>();
    protected long totalCentSeconds = 0;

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
        Map.Entry<Long, Long> before = mine.floorEntry(start);      // starts at or before our start
        if (before != null && before.getValue() > start) throw new IllegalArgumentException("overlapping delivery");
        Long after = mine.ceilingKey(start);                           // starts at or after our start
        if (after != null && after < end) throw new IllegalArgumentException("overlapping delivery");
        long cost = Math.multiplyExact(rate, end - start);   // start >= 0, so end - start cannot wrap
        totalCentSeconds = Math.addExact(totalCentSeconds, cost);
        mine.put(start, end);
        return new Delivery(driverId, start, end, cost);
    }

    /** Total cost of every recorded delivery, in cents. O(1). */
    public long getTotalCost() {
        return toCents(totalCentSeconds);
    }

    /** Rounds cent-seconds to whole cents, half up. Inputs are never negative. */
    static long toCents(long centSeconds) {
        return (centSeconds + SECONDS_PER_HOUR / 2) / SECONDS_PER_HOUR;
    }
}
