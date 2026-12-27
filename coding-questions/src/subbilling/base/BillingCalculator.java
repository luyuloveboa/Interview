package subbilling.base;

import java.util.*;

/**
 * Stripe subscription billing, Parts 1-2: monthly subscriptions plus mid-cycle changes.
 *
 * subscriptions: "user_id,subscription_id,monthly_cost"           (cost in cents)
 * changes:       "user_id,old_subscription_id,new_subscription_id,new_monthly_cost,change_day"
 * Output rows [user_id, total_cents], sorted by user id.
 *
 * The cycle is days 1..30. A replaced subscription is active up to change_day - 1, the new one
 * from change_day through day 30 (unless it is replaced again). A subscription costs
 * monthly_cost * days_active / 30. Fractions are kept until the very end: every amount is kept
 * scaled by 30 (cost * days), and each user's total is floored once.
 */
public final class BillingCalculator {
    public static final int CYCLE_DAYS = 30;
    private static final java.util.function.BiPredicate<String[], Set<String>> READY =
            (f, known) -> known.contains(f[1]);

    /** One subscription's life inside the cycle. end = CYCLE_DAYS until it is replaced. */
    static final class Sub {
        final String user;
        final long monthlyCost;
        final int start;
        int end = CYCLE_DAYS;
        Sub(String user, long monthlyCost, int start) { this.user = user; this.monthlyCost = monthlyCost; this.start = start; }
        long scaledCharge() { return Math.multiplyExact(monthlyCost, (long) Math.max(0, end - start + 1)); }
    }

    public String[][] calculateMonthlyCharges(String[] subscriptions, String[] changes) {
        Map<String, Sub> subs = new HashMap<>();
        for (String row : subscriptions) {
            String[] f = split(row, 3);
            if (subs.put(f[1], new Sub(f[0], cost(f[2]), 1)) != null)
                throw new IllegalArgumentException("duplicate subscription id " + f[1]);
        }

        // Changes may arrive out of order, and a change may replace the subscription an earlier
        // change created, so apply them by day. Within one day a row whose old id does not exist
        // yet waits until the row creating it has run, so input order never changes the answer.
        List<String[]> sorted = new ArrayList<>();
        for (String row : changes) sorted.add(split(row, 5));
        sorted.sort(Comparator.comparingInt(f -> day(f[4])));
        for (String[] f : sameDayChainOrder(sorted, subs.keySet())) {
            int day = day(f[4]);
            Sub old = subs.get(f[1]);
            if (old == null) throw new IllegalArgumentException("unknown subscription " + f[1]);
            if (old.end != CYCLE_DAYS) throw new IllegalArgumentException("subscription replaced twice: " + f[1]);
            if (day < old.start) throw new IllegalArgumentException("change before subscription starts: " + f[1]);
            old.end = day - 1;                                   // change_day 1 leaves 0 days
            if (subs.put(f[2], new Sub(f[0], cost(f[3]), day)) != null)
                throw new IllegalArgumentException("duplicate subscription id " + f[2]);
        }

        Map<String, Long> scaled = new TreeMap<>();              // sorted by user id
        for (Sub s : subs.values()) scaled.merge(s.user, s.scaledCharge(), Math::addExact);
        String[][] out = new String[scaled.size()][];
        int i = 0;
        for (Map.Entry<String, Long> e : scaled.entrySet())
            out[i++] = new String[] {e.getKey(), Long.toString(e.getValue() / CYCLE_DAYS)};  // non-negative: / floors
        return out;
    }

    /**
     * Reorders rows of equal day so that a row comes after the row that creates its old id.
     * Rows still waiting at the end of a day are left in place: applying them reports the error.
     */
    static List<String[]> sameDayChainOrder(List<String[]> byDay, Set<String> existing) {
        Set<String> known = new HashSet<>(existing);
        List<String[]> out = new ArrayList<>();
        for (int i = 0; i < byDay.size(); ) {
            int j = i;
            while (j < byDay.size() && day(byDay.get(j)[4]) == day(byDay.get(i)[4])) j++;
            List<String[]> waiting = new ArrayList<>(byDay.subList(i, j));
            boolean progress = true;
            while (!waiting.isEmpty() && progress) {
                progress = false;
                for (Iterator<String[]> it = waiting.iterator(); it.hasNext(); ) {
                    String[] f = it.next();
                    if (READY.test(f, known)) { out.add(f); known.add(f[2]); it.remove(); progress = true; }
                }
            }
            out.addAll(waiting);
            i = j;
        }
        return out;
    }

    static String[] split(String row, int n) {
        String[] f = row.split(",", -1);
        if (f.length != n) throw new IllegalArgumentException("expected " + n + " fields: " + row);
        for (int i = 0; i < n; i++) {
            f[i] = f[i].trim();
            if (f[i].isEmpty()) throw new IllegalArgumentException("empty field: " + row);
        }
        return f;
    }

    static long cost(String s) {
        long v = Long.parseLong(s);
        if (v < 0) throw new IllegalArgumentException("negative amount " + s);
        return v;
    }

    static int day(String s) {
        int d = Integer.parseInt(s);
        if (d < 1 || d > CYCLE_DAYS) throw new IllegalArgumentException("change_day out of range " + s);
        return d;
    }
}
