package customerrevenue.base;

import java.util.*;

/**
 * Customer revenue with direct referrals (Databricks phone screen).
 * A customer's total = own revenue + the own revenue of every customer it referred directly
 * (one level only). lowestK returns the k customers with the lowest total strictly above a
 * threshold, ties by id.
 *
 * Index: TreeSet of (total, id). A referral changes the referrer's total, so the referrer's
 * entry is removed, updated and re-inserted (never mutate a key while it sits in the tree).
 * insert O(log n), lowestK O(log n + k).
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
    private final TreeSet<Entry> byTotal = new TreeSet<>();

    /** Adds a customer with no referrer; returns its id (0, 1, 2, ...). */
    public int insert(long revenue) {
        checkRevenue(revenue);
        return add(revenue);
    }

    /** Adds a customer referred by an existing customer; the referrer's total grows by revenue. */
    public int insert(long revenue, int referrerId) {
        checkRevenue(revenue);
        checkId(referrerId);
        int id = add(revenue);
        long old = total.get(referrerId);
        byTotal.remove(new Entry(old, referrerId));
        total.set(referrerId, old + revenue);
        byTotal.add(new Entry(old + revenue, referrerId));
        return id;
    }

    /** Up to k ids with total > minTotal, lowest total first, ties by smaller id. */
    public List<Integer> lowestK(int k, long minTotal) {
        if (k < 0) throw new IllegalArgumentException("k must be >= 0");
        List<Integer> out = new ArrayList<>();
        if (k == 0) return out;
        // (minTotal, MAX_VALUE) sorts after every entry whose total is <= minTotal
        for (Entry e : byTotal.tailSet(new Entry(minTotal, Integer.MAX_VALUE), false)) {
            out.add(e.id());
            if (out.size() == k) break;
        }
        return out;
    }

    public long total(int id) { checkId(id); return total.get(id); }

    public int size() { return own.size(); }

    private int add(long revenue) {
        int id = own.size();
        own.add(revenue);
        total.add(revenue);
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
