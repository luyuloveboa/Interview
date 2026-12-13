package mergetransactions.fu1;

import java.util.*;

/**
 * Merge duplicate transactions, Part 2 (follow-up): the records arrive as a stream in
 * timestamp order, and a merged transaction should be emitted as soon as it is final.
 *
 * A group whose newest record is at time L is final once the stream reaches a time t with
 * t - L > 60: no later record can be within 60 seconds of any record in it.
 *
 * State: open groups only, in a LinkedHashMap ordered by their newest timestamp. Because
 * input times never go down, re-inserting a group on every update keeps the map sorted, so
 * the groups to close are always at the head. Memory is the number of keys seen in the last
 * 60 seconds, not the whole stream.
 *
 * Groups close when a record arrives or when advanceTo(now) says time has moved on. A global output order across calls is impossible without
 * holding results back (a long chain that started earlier can close later).
 *
 * Cost: accept O(1) amortised plus O(c log c) to sort the c groups it closes; flush O(g log g).
 * The rows are the same as Part 1 for the same input; each call returns its rows in Part 1 order.
 */
public final class StreamingMerger {
    public static final long WINDOW_SECONDS = 60;

    record Key(String user, long amount, String merchant) { }

    private static final class Open {
        final Key key;
        final long earliest;
        long newest;

        Open(Key key, long t) {
            this.key = key;
            this.earliest = t;
            this.newest = t;
        }
    }

    private final LinkedHashMap<Key, Open> open = new LinkedHashMap<>();
    private long lastTime = Long.MIN_VALUE;

    /** Adds one record and returns the groups that became final, in output order. */
    public List<List<String>> accept(List<String> record) {
        if (record == null || record.size() != 4 || record.stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException("record must have 4 non-null fields: " + record);
        }
        long t = Long.parseLong(record.get(3));
        Key k = new Key(record.get(0), Long.parseLong(record.get(1)), record.get(2));   // parse everything first
        if (t < lastTime) {
            throw new IllegalArgumentException("timestamp " + t + " is before " + lastTime + "; input must be in time order");
        }
        lastTime = t;                                   // state changes only after the record is valid

        List<Open> closed = closeBefore(t);

        Open g = open.remove(k);                      // remove + put moves it to the tail
        if (g == null) g = new Open(k, t);
        g.newest = t;
        open.put(k, g);
        return format(closed);
    }

    /**
     * Time has reached {@code now} with no new record (a quiet stream, or a watermark moving):
     * returns the groups that are final. Later records must not be older than {@code now}.
     */
    public List<List<String>> advanceTo(long now) {
        if (now < lastTime) throw new IllegalArgumentException("time cannot go back: " + now + " < " + lastTime);
        lastTime = now;
        return format(closeBefore(now));
    }

    /** Removes and returns open groups whose newest record is more than 60 s before t. */
    private List<Open> closeBefore(long t) {
        List<Open> closed = new ArrayList<>();
        Iterator<Open> it = open.values().iterator();
        while (it.hasNext()) {
            Open g = it.next();
            long gap = t - g.newest;                     // t >= g.newest, so gap < 0 only on overflow
            if (gap >= 0 && gap <= WINDOW_SECONDS) break; // the map is sorted by newest: stop here
            closed.add(g);
            it.remove();
        }
        return closed;
    }

    /** End of stream: every open group is final. */
    public List<List<String>> flush() {
        List<Open> all = new ArrayList<>(open.values());
        open.clear();
        return format(all);
    }

    public int openGroups() { return open.size(); }

    private static List<List<String>> format(List<Open> groups) {
        groups.sort(Comparator.comparingLong((Open g) -> g.earliest)
            .thenComparing(g -> g.key.user)
            .thenComparing(g -> g.key.merchant)
            .thenComparingLong(g -> g.key.amount));
        List<List<String>> out = new ArrayList<>(groups.size());
        for (Open g : groups) {
            out.add(List.of(g.key.user, Long.toString(g.key.amount), g.key.merchant, Long.toString(g.earliest)));
        }
        return out;
    }
}
