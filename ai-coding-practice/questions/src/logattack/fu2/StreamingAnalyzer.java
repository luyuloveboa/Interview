package logattack.fu2;

import java.util.*;

/**
 * [FU2 NEW] Streaming version: lines arrive one at a time, possibly out of order by up to
 * {@code latenessSec} seconds. Reports, per (rule, ip), the time of the first event that set it off.
 *
 * Watermark: wm = (largest time seen) - lateness. Events wait in a min-heap (by time, then arrival)
 * and are released to the rules once their time <= wm, so the rules still see time order and keep
 * their simple deques. An event that arrives with time < wm is too late: releasing it would break the
 * order the rules rely on, so it is dropped and counted. finish() (end of stream) releases the rest.
 *
 * Memory: the heap holds about lateness seconds of traffic; each rule holds W seconds per active IP.
 */
public class StreamingAnalyzer {
    public record Detection(String rule, String ip, long firstTime) {}

    private record Pending(Event e, long seq) {}

    private final List<WindowRule> rules;
    private final long latenessSec;
    private final LogParser parser = new LogParser();
    private final PriorityQueue<Pending> buffer = new PriorityQueue<>(
            Comparator.comparingLong((Pending p) -> p.e().time()).thenComparingLong(Pending::seq));
    private final Map<String, Detection> first = new HashMap<>(); // "rule|ip" -> first detection
    private long seq = 0, maxSeen = Long.MIN_VALUE, droppedLate = 0;

    public StreamingAnalyzer(List<WindowRule> rules, long latenessSec) {
        if (latenessSec < 0) throw new IllegalArgumentException("negative lateness");
        this.rules = rules;
        this.latenessSec = latenessSec;
    }

    /** Feeds one raw line. Malformed lines are counted; too-late events are dropped and counted. */
    public void accept(String line) {
        parser.parse(line).ifPresent(this::accept);
    }

    public void accept(Event e) {
        if (maxSeen != Long.MIN_VALUE && e.time() < maxSeen - latenessSec) {
            droppedLate++;
            return;
        }
        buffer.add(new Pending(e, seq++));
        maxSeen = Math.max(maxSeen, e.time());
        release(maxSeen - latenessSec);
    }

    /** End of stream: everything still buffered is processed. */
    public void finish() {
        release(Long.MAX_VALUE);
    }

    private void release(long watermark) {
        while (!buffer.isEmpty() && buffer.peek().e().time() <= watermark) {
            Event e = buffer.poll().e();
            for (WindowRule r : rules) {
                if (r.onEvent(e)) first.putIfAbsent(r.name() + "|" + e.ip(), new Detection(r.name(), e.ip(), e.time()));
            }
        }
    }

    /** First detections so far, ordered by time, then rule, then ip. Call finish() first for the full picture. */
    public List<Detection> detections() {
        List<Detection> out = new ArrayList<>(first.values());
        out.sort(Comparator.comparingLong(Detection::firstTime).thenComparing(Detection::rule).thenComparing(Detection::ip));
        return out;
    }

    public long droppedLate() { return droppedLate; }

    public int malformed() { return parser.malformed(); }

    /** Events waiting for the watermark to pass them. */
    public int buffered() { return buffer.size(); }
}
