package customerrevenue.fu1;

import java.util.*;

/**
 * FU1: nested referrals. A customer's total = own revenue + the own revenue of all its direct
 * and indirect referrals (its whole subtree in the referral forest).
 *
 * A new customer is always a leaf, and its revenue never changes, so inserting it adds its
 * revenue to every ancestor: walk the parent chain and remove/update/re-insert each ancestor's
 * (total, id) entry. insert O(depth * log n), lowestK O(log n + k).
 *
 * Trade-off: a long chain makes inserts O(n log n) each. Because parents always have smaller
 * ids, all totals can instead be rebuilt in one reverse pass (O(n)) and sorted at query time;
 * that wins when inserts far outnumber queries or chains are deep. The eager walk wins for the
 * usual shallow, query-heavy case.
 */
public class RevenueTracker {
    record Entry(long total, int id) implements Comparable<Entry> {
        public int compareTo(Entry o) {
            int c = Long.compare(total, o.total);
            return c != 0 ? c : Integer.compare(id, o.id);
        }
    }

    private final List<Long> own = new ArrayList<>();
    private final List<Long> total = new ArrayList<>();
    private final List<Integer> parent = new ArrayList<>();   // -1 = no referrer
    private final TreeSet<Entry> byTotal = new TreeSet<>();

    public int insert(long revenue) {
        checkRevenue(revenue);
        return add(revenue, -1);
    }

    public int insert(long revenue, int referrerId) {
        checkRevenue(revenue);
        checkId(referrerId);
        int id = add(revenue, referrerId);
        if (revenue > 0) {                                     // zero revenue changes no total
            for (int a = referrerId; a != -1; a = parent.get(a)) {
                long old = total.get(a);
                byTotal.remove(new Entry(old, a));
                total.set(a, old + revenue);
                byTotal.add(new Entry(old + revenue, a));
            }
        }
        return id;
    }

    public List<Integer> lowestK(int k, long minTotal) {
        if (k < 0) throw new IllegalArgumentException("k must be >= 0");
        List<Integer> out = new ArrayList<>();
        if (k == 0) return out;
        for (Entry e : byTotal.tailSet(new Entry(minTotal, Integer.MAX_VALUE), false)) {
            out.add(e.id());
            if (out.size() == k) break;
        }
        return out;
    }

    public long total(int id) { checkId(id); return total.get(id); }

    public int size() { return own.size(); }

    private int add(long revenue, int p) {
        int id = own.size();
        own.add(revenue);
        total.add(revenue);
        parent.add(p);
        byTotal.add(new Entry(revenue, id));
        return id;
    }

    private static void checkRevenue(long r) {
        if (r < 0) throw new IllegalArgumentException("revenue must be >= 0");
    }

    private void checkId(int id) {
        if (id < 0 || id >= own.size()) throw new IllegalArgumentException("unknown customer " + id);
    }
}
