package mergetransactions.fu2;

import java.util.*;

/**
 * Merge duplicate transactions, Part 3 (follow-up): records arrive out of order, but never
 * more than {@code maxLateness} seconds behind the newest record seen so far.
 *
 * Watermark = newest timestamp seen - maxLateness. By the promise, every record before the
 * watermark has already arrived; one exactly at it may still come, which is safe because
 * Part 2 accepts equal timestamps. So records wait in a min-heap and are released to the
 * Part 2 StreamingMerger in timestamp order once they are at or behind the watermark.
 *
 * A record that breaks the promise (it arrives already behind the watermark) cannot be merged
 * safely: its group may have been emitted. It is not dropped. It goes to a late list for a
 * reconciliation pass (for example, rerun Part 1 over that user's day and correct the output).
 *
 * Trade-off: a bigger maxLateness tolerates more disorder but holds results back longer and
 * keeps more records in memory. A group is emitted as soon as the watermark is more than 60 s
 * past its newest record, so output lags the newest data by about maxLateness + 60 seconds.
 *
 * Cost: accept O(log h) per record for h held records, plus what Part 2 does on release.
 */
public final class LateTolerantMerger {
    private final long maxLateness;
    private final StreamingMerger merger = new StreamingMerger();
    private record Held(long t, List<String> record) { }

    private final PriorityQueue<Held> held = new PriorityQueue<>(Comparator.comparingLong(Held::t));
    private final List<List<String>> late = new ArrayList<>();
    private long newest = Long.MIN_VALUE;
    private boolean flushed = false;

    public LateTolerantMerger(long maxLateness) {
        if (maxLateness < 0) throw new IllegalArgumentException("maxLateness must be >= 0");
        this.maxLateness = maxLateness;
    }

    /** Adds one record; returns the groups that became final. Not allowed after flush(). */
    public List<List<String>> accept(List<String> record) {
        if (flushed) throw new IllegalStateException("stream already flushed");
        if (record == null || record.size() != 4 || record.stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException("record must have 4 non-null fields: " + record);
        }
        record = List.copyOf(record);                      // the caller may reuse its list
        long t = Long.parseLong(record.get(3));
        Long.parseLong(record.get(1));                     // fail now, not later inside the heap
        if (newest != Long.MIN_VALUE && t < watermarkFor(newest)) {
            late.add(record);
            return List.of();
        }
        held.add(new Held(t, record));
        newest = Math.max(newest, t);
        long watermark = watermarkFor(newest);
        List<List<String>> out = new ArrayList<>();
        while (!held.isEmpty() && held.peek().t() <= watermark) {
            out.addAll(merger.accept(held.poll().record()));
        }
        out.addAll(merger.advanceTo(watermark));          // close groups that are final by the watermark alone
        return out;
    }

    /** newest - maxLateness, clamped so a huge maxLateness ("never late") cannot overflow. */
    private long watermarkFor(long n) {
        return n < Long.MIN_VALUE + maxLateness ? Long.MIN_VALUE : n - maxLateness;
    }

    /** End of stream: release everything held and close every group. Later accepts fail. */
    public List<List<String>> flush() {
        flushed = true;
        List<List<String>> out = new ArrayList<>();
        while (!held.isEmpty()) out.addAll(merger.accept(held.poll().record()));
        out.addAll(merger.flush());
        return out;
    }

    /** Records that arrived later than promised, oldest arrival first. Clears the list. */
    public List<List<String>> drainLate() {
        List<List<String>> copy = new ArrayList<>(late);
        late.clear();
        return copy;
    }

    public int heldCount() { return held.size(); }
}
