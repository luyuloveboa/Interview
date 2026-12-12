package logattack.base;

import java.util.*;

/**
 * Flags every IP with more than {@code maxFailures} failed logins (status 401) inside a sliding window
 * of {@code windowSec} seconds. The window ending at time t is (t - W, t]: an event exactly W seconds
 * old has left it.
 *
 * Per IP a deque of the times of its 401s still in the window. Each new 401 first pops times
 * <= t - W from the front, then pushes t; more than maxFailures left means the IP is flagged.
 */
public class BruteForceDetector {
    private final int maxFailures;
    private final long windowSec;

    public BruteForceDetector(int maxFailures, long windowSec) {
        if (maxFailures < 0 || windowSec <= 0) throw new IllegalArgumentException("bad threshold or window");
        this.maxFailures = maxFailures;
        this.windowSec = windowSec;
    }

    /** IPs flagged anywhere in the log, sorted. Lines need not be in time order. */
    public List<String> detect(List<String> lines) {
        List<Event> events = new ArrayList<>();
        for (String line : lines) events.add(Event.parse(line));
        events.sort(Comparator.comparingLong(Event::time));        // stable: equal times keep file order

        Map<String, Deque<Long>> recent = new HashMap<>();
        Set<String> flagged = new TreeSet<>();
        for (Event e : events) {
            if (e.status() != 401) continue;
            Deque<Long> q = recent.computeIfAbsent(e.ip(), k -> new ArrayDeque<>());
            while (!q.isEmpty() && q.peekFirst() <= e.time() - windowSec) q.pollFirst();
            q.addLast(e.time());
            if (q.size() > maxFailures) flagged.add(e.ip());
        }
        return new ArrayList<>(flagged);
    }
}
