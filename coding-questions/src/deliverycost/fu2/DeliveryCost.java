package deliverycost.fu2;

import java.util.*;

/**
 * Rippling "Delivery Cost", FU2 (bonus question): maxActiveDriversInLast24Hours(now) returns the
 * largest number of drivers delivering at the same moment during the window [now - 24h, now).
 * FU1 is unchanged.
 *
 * A driver's own deliveries never overlap (rejected in recordDelivery), so counting overlapping
 * deliveries is the same as counting drivers. Intervals are half-open: one delivery ending at 10:00
 * and another starting at 10:00 are never active together.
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
    // [FU2 NEW] every delivery by start time, and the longest one seen, to find those touching a window
    protected final TreeMap<Long, List<Delivery>> byStart = new TreeMap<>();
    protected long longestDelivery = 0;
    static final long DAY_SECONDS = 24 * SECONDS_PER_HOUR;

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
        byStart.computeIfAbsent(start, k -> new ArrayList<>()).add(d);   // [FU2 NEW]
        longestDelivery = Math.max(longestDelivery, end - start);       // [FU2 NEW]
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

    /**
     * [FU2 NEW] Max drivers delivering at once in [now - 24h, now). Each delivery is clipped to the
     * window, then a sweep over +1 at start / -1 at end, with ends sorted before starts at the same
     * second (half-open). Only deliveries with start in [windowStart - longest, now) can touch the
     * window, so we read just that slice of byStart. O(log n + k log k) for k deliveries in the slice.
     * One very long delivery widens the slice for every later query (worst case a full scan); fine here,
     * since deliveries are at most a few hours. An interval tree is the fix if lengths are unbounded.
     */
    public int maxActiveDriversInLast24Hours(long now) {
        long windowStart = now - DAY_SECONDS;
        long from = Math.max(0, windowStart - longestDelivery);     // all starts are >= 0
        if (from >= now) return 0;
        List<long[]> events = new ArrayList<>();                    // {time, +1 or -1}
        for (List<Delivery> list : byStart.subMap(from, true, now, false).values()) {
            for (Delivery d : list) {
                long s = Math.max(d.start(), windowStart), e = Math.min(d.end(), now);
                if (s >= e) continue;                                   // ended before the window opened
                events.add(new long[]{s, 1});
                events.add(new long[]{e, -1});
            }
        }
        events.sort((a, b) -> a[0] != b[0] ? Long.compare(a[0], b[0]) : Long.compare(a[1], b[1]));
        int active = 0, best = 0;
        for (long[] ev : events) {
            active += (int) ev[1];
            best = Math.max(best, active);
        }
        return best;
    }

    static long toCents(long centSeconds) {
        return (centSeconds + SECONDS_PER_HOUR / 2) / SECONDS_PER_HOUR;
    }
}
