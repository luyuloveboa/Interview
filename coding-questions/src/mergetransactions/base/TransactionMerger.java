package mergetransactions.base;

import java.util.*;

/**
 * Merge duplicate transactions, Part 1 (Ramp, reported Nov 25, 2026).
 *
 * Input records are [user_id, amount, merchant, timestamp], all strings.
 * Two records are duplicates when user, amount and merchant match and the timestamps differ
 * by at most 60 seconds. Duplicates chain: A~B and B~C put A, B, C in one group even if A and
 * C are further apart. Each group becomes [user_id, amount, merchant, earliest_timestamp].
 * Output order: timestamp, then user_id (string), then merchant (string), then amount (number).
 *
 * Idea: group by (user, amount, merchant). Inside a key, sort the timestamps; a new group
 * starts exactly where the gap to the previous timestamp is more than 60. Chaining is then
 * free: sorted neighbours are the only pairs that matter.
 *
 * Cost: O(n log n) time, O(n) space.
 */
public final class TransactionMerger {
    public static final long WINDOW_SECONDS = 60;

    private TransactionMerger() { }

    public static List<List<String>> merge(List<List<String>> transactions) {
        Objects.requireNonNull(transactions, "transactions");
        Map<Key, List<Long>> byKey = new HashMap<>();
        for (List<String> t : transactions) {
            if (t == null || t.size() != 4 || t.stream().anyMatch(Objects::isNull)) {
                throw new IllegalArgumentException("record must have 4 non-null fields: " + t);
            }
            Key k = new Key(t.get(0), Long.parseLong(t.get(1)), t.get(2));
            byKey.computeIfAbsent(k, x -> new ArrayList<>()).add(Long.parseLong(t.get(3)));
        }

        List<Group> groups = new ArrayList<>();
        for (Map.Entry<Key, List<Long>> e : byKey.entrySet()) {
            List<Long> ts = e.getValue();
            Collections.sort(ts);
            long start = ts.get(0);
            long last = start;
            for (int i = 1; i < ts.size(); i++) {
                long t = ts.get(i);
                if (t - last > WINDOW_SECONDS || t - last < 0) {   // < 0 only on overflow: gap is huge
                    groups.add(new Group(e.getKey(), start));
                    start = t;
                }
                last = t;
            }
            groups.add(new Group(e.getKey(), start));
        }

        groups.sort(ORDER);
        List<List<String>> out = new ArrayList<>(groups.size());
        for (Group g : groups) {
            out.add(List.of(g.key.user, Long.toString(g.key.amount), g.key.merchant, Long.toString(g.earliest)));
        }
        return out;
    }

    static final Comparator<Group> ORDER = Comparator
        .comparingLong((Group g) -> g.earliest)
        .thenComparing(g -> g.key.user)
        .thenComparing(g -> g.key.merchant)
        .thenComparingLong(g -> g.key.amount);

    record Key(String user, long amount, String merchant) { }

    record Group(Key key, long earliest) { }
}
