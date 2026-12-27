package customerrevenue.fu2;

import java.util.*;

/**
 * FU2: the operation-list form (PracHub "Track Customer Revenue and Referral Revenue").
 * process(ops) returns one result per op:
 *   {"add", revenue}                     -> new id
 *   {"add_referral", revenue, referrer}  -> new id
 *   {"top_direct", k}                    -> up to k ids by own revenue, high first, ties by id
 *   {"top_nested", k}                    -> up to k ids by subtree revenue, high first, ties by id
 * An invalid op yields "ERROR", changes nothing, uses no id, and processing goes on.
 * Invalid: not an Object[] with a known name and the right argument count; a numeric field
 * that is not an Integer or Long (Boolean, Double, String are rejected); revenue outside
 * [0, 1e9]; unknown referrer; more than maxCustomers customers. k <= 0 is valid (empty list).
 *
 * Two TreeSets: own revenue never changes (insert once); nested totals change along the
 * ancestor chain (remove/update/re-insert, as FU1). All public methods are synchronized, so
 * the tracker can be shared by threads; each op is atomic.
 */
public class RevenueTracker {
    public static final String ERROR = "ERROR";
    public static final long MAX_REVENUE = 1_000_000_000L;

    record Entry(long value, int id) implements Comparable<Entry> {
        public int compareTo(Entry o) {          // high value first, then smaller id
            int c = Long.compare(o.value, value);
            return c != 0 ? c : Integer.compare(id, o.id);
        }
    }

    private final int maxCustomers;
    private final List<Long> own = new ArrayList<>();
    private final List<Long> nested = new ArrayList<>();
    private final List<Integer> parent = new ArrayList<>();
    private final TreeSet<Entry> byOwn = new TreeSet<>();
    private final TreeSet<Entry> byNested = new TreeSet<>();

    public RevenueTracker() { this(100_000); }

    public RevenueTracker(int maxCustomers) { this.maxCustomers = maxCustomers; }

    /** Convenience wrapper matching the PracHub signature. */
    public static List<Object> processRevenueOperations(List<Object> operations) {
        return new RevenueTracker().process(operations);
    }

    public synchronized List<Object> process(List<Object> operations) {
        List<Object> out = new ArrayList<>();
        for (Object op : operations) out.add(apply(op));
        return out;
    }

    public synchronized Object apply(Object op) {
        if (!(op instanceof Object[] a) || a.length == 0 || !(a[0] instanceof String name)) return ERROR;
        switch (name) {
            case "add": {
                if (a.length != 2) return ERROR;
                Long r = integer(a[1]);
                if (r == null || r < 0 || r > MAX_REVENUE || own.size() >= maxCustomers) return ERROR;
                return add(r, -1);
            }
            case "add_referral": {
                if (a.length != 3) return ERROR;
                Long r = integer(a[1]), ref = integer(a[2]);
                if (r == null || ref == null || r < 0 || r > MAX_REVENUE) return ERROR;
                if (ref < 0 || ref >= own.size() || own.size() >= maxCustomers) return ERROR;
                int p = (int) (long) ref;
                int id = add(r, p);
                if (r > 0) {
                    for (int x = p; x != -1; x = parent.get(x)) {
                        long old = nested.get(x);
                        byNested.remove(new Entry(old, x));
                        nested.set(x, old + r);
                        byNested.add(new Entry(old + r, x));
                    }
                }
                return id;
            }
            case "top_direct":
            case "top_nested": {
                if (a.length != 2) return ERROR;
                Long k = integer(a[1]);
                if (k == null) return ERROR;
                return top(name.equals("top_direct") ? byOwn : byNested, k);
            }
            default:
                return ERROR;
        }
    }

    public synchronized long nested(int id) { return nested.get(id); }

    public synchronized int size() { return own.size(); }

    private static List<Integer> top(TreeSet<Entry> set, long k) {
        List<Integer> out = new ArrayList<>();
        if (k <= 0) return out;
        for (Entry e : set) {
            if (out.size() >= k) break;
            out.add(e.id());
        }
        return out;
    }

    /** Integer or Long only; Boolean is not a number here (Python's bool trap). */
    private static Long integer(Object o) {
        if (o instanceof Integer i) return (long) i;
        if (o instanceof Long l) return l;
        return null;
    }

    private int add(long revenue, int p) {
        int id = own.size();
        own.add(revenue);
        nested.add(revenue);
        parent.add(p);
        byOwn.add(new Entry(revenue, id));
        byNested.add(new Entry(revenue, id));
        return id;
    }
}
