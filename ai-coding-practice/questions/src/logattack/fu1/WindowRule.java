package logattack.fu1;

import java.util.*;
import java.util.function.*;

/**
 * [FU1 NEW] One sliding-window rule. Every detector in this problem is the same shape:
 * "per IP, among the matching events of the last W seconds, more than N (or more than N distinct keys)".
 *   brute force:  status 401,               count events
 *   path scan:    status 404,               count distinct paths
 *   burst:        every request,            count events
 * so one class with a filter and an optional distinct key replaces three detectors.
 *
 * Events must arrive in non-decreasing time order per rule (the Analyzer sorts them first).
 */
public class WindowRule {
    private final String name;
    private final Predicate<Event> matches;
    private final Function<Event, String> distinctKey;             // null = count events, not distinct keys
    private final int threshold;
    private final long windowSec;

    private static final class IpState {
        final Deque<Event> events = new ArrayDeque<>();
        final Map<String, Integer> keyCounts = new HashMap<>();    // key -> occurrences in the window
    }
    private final Map<String, IpState> state = new HashMap<>();

    public WindowRule(String name, Predicate<Event> matches, Function<Event, String> distinctKey, int threshold, long windowSec) {
        if (threshold < 0 || windowSec <= 0) throw new IllegalArgumentException("bad threshold or window");
        this.name = name;
        this.matches = matches;
        this.distinctKey = distinctKey;
        this.threshold = threshold;
        this.windowSec = windowSec;
    }

    public static WindowRule bruteForce(int maxFailures, long windowSec) {
        return new WindowRule("brute-force", e -> e.status() == 401, null, maxFailures, windowSec);
    }

    public static WindowRule pathScan(int maxDistinctPaths, long windowSec) {
        return new WindowRule("path-scan", e -> e.status() == 404, Event::path, maxDistinctPaths, windowSec);
    }

    public static WindowRule burst(int maxRequests, long windowSec) {
        return new WindowRule("burst", e -> true, null, maxRequests, windowSec);
    }

    public String name() { return name; }

    /** Forgets all per-IP state, so a rule object can be reused for another log. */
    public void reset() { state.clear(); }

    /** Feeds one event; true when the event's IP is over the threshold right after it. */
    public boolean onEvent(Event e) {
        if (!matches.test(e)) return false;
        IpState s = state.computeIfAbsent(e.ip(), k -> new IpState());
        while (!s.events.isEmpty() && s.events.peekFirst().time() <= e.time() - windowSec) {
            Event old = s.events.pollFirst();
            if (distinctKey != null) s.keyCounts.merge(distinctKey.apply(old), -1, (a, b) -> a + b == 0 ? null : a + b);
        }
        s.events.addLast(e);
        if (distinctKey != null) s.keyCounts.merge(distinctKey.apply(e), 1, Integer::sum);
        int size = distinctKey == null ? s.events.size() : s.keyCounts.size();
        return size > threshold;
    }
}
