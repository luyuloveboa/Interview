package chatevents.fu2;

import java.util.*;

public class ChatEventAggregator {
    private final int m;
    // [FU2 CHANGED] A late event can land BEFORE a chat's newest event, so "one entry per chat" no longer works.
    // Keep every accepted event in event-time order: userId -> (timestamp -> {chatId, eventType}).
    private final Map<String, TreeMap<Integer, String[]>> events = new HashMap<>();
    private final Map<String, Integer> maxSeen = new HashMap<>();    // [FU2 NEW]

    public ChatEventAggregator(int m) { this.m = m; }

    public void processEvent(String userId, String chatId, int timestamp, String eventType) {
        int max = maxSeen.getOrDefault(userId, 0);
        if (timestamp < max - m + 1) return;                         // [FU2 NEW] too late: ignored
        max = Math.max(max, timestamp);
        maxSeen.put(userId, max);
        TreeMap<Integer, String[]> e = events.computeIfAbsent(userId, k -> new TreeMap<>());
        e.put(timestamp, new String[]{chatId, eventType});
        // [FU2 CHANGED] Any later accepted event is >= max - m + 1, and queries are at or after one, so no future
        // window starts before max - 2m + 2. Older events can never matter again.
        e.headMap(max - 2 * m + 2).clear();
    }

    /** [FU2 CHANGED] Walk the window newest-first; each chat's first (= latest) event decides. */
    public int getActiveChatCount(String userId, int timestamp) {
        TreeMap<Integer, String[]> e = events.get(userId);
        if (e == null) return 0;
        Set<String> seen = new HashSet<>();
        int active = 0;
        for (String[] ev : e.subMap(timestamp - m + 1, true, timestamp, true).descendingMap().values())
            if (seen.add(ev[0]) && ev[1].equals("INTERACT")) active++;
        return active;
    }

    /** For tests: how many events are kept in memory. */
    public int retainedEvents() {
        int n = 0;
        for (TreeMap<Integer, String[]> e : events.values()) n += e.size();
        return n;
    }
}
