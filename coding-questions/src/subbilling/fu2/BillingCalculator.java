package subbilling.fu2;

import java.util.*;

/**
 * Stripe subscription billing, Parts 1-5: one combined invoice per user.
 *
 * subscriptions: "user_id,subscription_id,monthly_cost"           (cost in cents)
 * changes:       "user_id,old_subscription_id,new_subscription_id,new_monthly_cost,change_day"
 * pricing:       "product_id,upper_bound,unit_price"   [FU1 NEW] bound -1 = unlimited (last tier)
 * usage:         "user_id,product_id,quantity"          [FU1 NEW]
 * Output rows [user_id, total_cents], sorted by user id.
 *
 * The cycle is days 1..30. A replaced subscription is active up to change_day - 1, the new one
 * from change_day through day 30 (unless it is replaced again). A subscription costs
 * monthly_cost * days_active / 30. Fractions are kept until the very end: every amount is kept
 * scaled by 30 (cost * days), and each user's total is floored once.
 *
 * [FU1 NEW] Usage: quantities are summed per (user, product) first, then priced marginally:
 * the units up to the first bound cost the first tier's price, the next units up to the second
 * bound the second price, and so on. A flat price is the case of one tier with bound -1.
 * A user with usage but no subscription still gets a row.
 *
 * [FU2 NEW] Combined invoice rules:
 *  - old_subscription_id "-" is a pure addition: a new subscription from change_day, replacing nothing.
 *  - A change may not replace, on the same day, a subscription that a change created that day
 *    (same-day changes along one chain are rejected); independent chains may share a day.
 *  - Every new id is globally fresh, retired ids included.
 *  - A change must belong to the same user as the subscription it replaces.
 *  - Every user that appears anywhere gets a row, also with a total of 0.
 */
public final class BillingCalculator {
    public static final int CYCLE_DAYS = 30;
    public static final String PURE_ADDITION = "-";              // [FU2 NEW]
    private static final java.util.function.BiPredicate<String[], Set<String>> READY =
            (f, known) -> f[1].equals(PURE_ADDITION) || known.contains(f[1]);   // [FU2 CHANGED]

    /** One subscription's life inside the cycle. end = CYCLE_DAYS until it is replaced. */
    static final class Sub {
        final String user;
        final long monthlyCost;
        final int start;
        final boolean fromChange;                                // [FU2 NEW] created by a change row
        int end = CYCLE_DAYS;
        Sub(String user, long monthlyCost, int start, boolean fromChange) {
            this.user = user; this.monthlyCost = monthlyCost; this.start = start; this.fromChange = fromChange;
        }
        long scaledCharge() { return Math.multiplyExact(monthlyCost, (long) Math.max(0, end - start + 1)); }
    }

    public String[][] calculateMonthlyCharges(String[] subscriptions, String[] changes,
                                              String[] pricing, String[] usage) {   // [FU1 CHANGED]
        Map<String, Sub> subs = new HashMap<>();
        for (String row : subscriptions) {
            String[] f = split(row, 3);
            if (f[1].equals(PURE_ADDITION)) throw new IllegalArgumentException("bad subscription id -");  // [FU2 NEW]
            if (subs.put(f[1], new Sub(f[0], cost(f[2]), 1, false)) != null)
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
            if (!f[1].equals(PURE_ADDITION)) {                   // [FU2 CHANGED] "-" replaces nothing
                Sub old = subs.get(f[1]);
                if (old == null) throw new IllegalArgumentException("unknown subscription " + f[1]);
                if (old.end != CYCLE_DAYS) throw new IllegalArgumentException("subscription replaced twice: " + f[1]);
                if (!old.user.equals(f[0]))                      // [FU2 NEW]
                    throw new IllegalArgumentException("change by another user: " + f[1]);
                if (day < old.start || (old.fromChange && day == old.start))   // [FU2 CHANGED]
                    throw new IllegalArgumentException("change on or before the day " + f[1] + " started");
                old.end = day - 1;                               // change_day 1 leaves 0 days
            }
            if (f[2].equals(PURE_ADDITION)) throw new IllegalArgumentException("bad new id " + f[2]);
            if (subs.put(f[2], new Sub(f[0], cost(f[3]), day, true)) != null)
                throw new IllegalArgumentException("duplicate subscription id " + f[2]);
        }

        Map<String, Long> scaled = new TreeMap<>();              // sorted by user id
        for (Sub s : subs.values()) scaled.merge(s.user, s.scaledCharge(), Math::addExact);

        // [FU1 NEW] usage: sum per (user, product), then price the total once per pair
        Map<String, List<long[]>> tiers = parseTiers(pricing);
        Map<String, Map<String, Long>> qty = new HashMap<>();
        for (String row : usage) {
            String[] f = split(row, 3);
            qty.computeIfAbsent(f[0], k -> new HashMap<>()).merge(f[1], cost(f[2]), Math::addExact);
        }
        for (Map.Entry<String, Map<String, Long>> u : qty.entrySet())
            for (Map.Entry<String, Long> p : u.getValue().entrySet()) {
                List<long[]> t = tiers.get(p.getKey());
                if (t == null) throw new IllegalArgumentException("no price for product " + p.getKey());
                long charge = usageCharge(t, p.getValue());
                scaled.merge(u.getKey(), Math.multiplyExact(charge, (long) CYCLE_DAYS), Math::addExact);
            }
        String[][] out = new String[scaled.size()][];
        int i = 0;
        for (Map.Entry<String, Long> e : scaled.entrySet())
            out[i++] = new String[] {e.getKey(), Long.toString(e.getValue() / CYCLE_DAYS)};  // non-negative: / floors
        return out;
    }

    /** [FU1 NEW] product -> tiers [bound, unitPrice] sorted by bound, the unlimited tier last. */
    static Map<String, List<long[]>> parseTiers(String[] pricing) {
        Map<String, List<long[]>> tiers = new HashMap<>();
        for (String row : pricing) {
            String[] f = split(row, 3);
            long bound = Long.parseLong(f[1]);
            if (bound != -1 && bound < 1) throw new IllegalArgumentException("bad tier bound " + row);
            tiers.computeIfAbsent(f[0], k -> new ArrayList<>())
                 .add(new long[] {bound == -1 ? Long.MAX_VALUE : bound, cost(f[2])});
        }
        for (Map.Entry<String, List<long[]>> e : tiers.entrySet()) {
            List<long[]> t = e.getValue();
            t.sort(Comparator.comparingLong(a -> a[0]));
            if (t.get(t.size() - 1)[0] != Long.MAX_VALUE)
                throw new IllegalArgumentException("no unlimited tier for " + e.getKey());
            for (int i = 1; i < t.size(); i++)
                if (t.get(i)[0] == t.get(i - 1)[0])
                    throw new IllegalArgumentException("repeated tier bound for " + e.getKey());
        }
        return tiers;
    }

    /** [FU1 NEW] Marginal pricing: each unit is priced by the tier it falls in. */
    static long usageCharge(List<long[]> tiers, long quantity) {
        long charge = 0, prev = 0;
        for (long[] t : tiers) {
            if (quantity <= prev) break;
            long units = Math.min(quantity, t[0]) - prev;
            charge = Math.addExact(charge, Math.multiplyExact(units, t[1]));
            prev = t[0];
        }
        return charge;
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
