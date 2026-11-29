package chatevents.base;

import java.util.*;

public class ChatEventAggregator {
    private final int m;
    // userId -> (timestamp -> chatId). A user's timestamps are unique, so the timestamp can be the key.
    private final Map<String, TreeMap<Integer, String>> events = new HashMap<>();

    public ChatEventAggregator(int m) { this.m = m; }

    public void processEvent(String userId, String chatId, int timestamp) {
        TreeMap<Integer, String> e = events.computeIfAbsent(userId, k -> new TreeMap<>());
        e.put(timestamp, chatId);
        // Every later query is at or after this event, so its window starts at or after timestamp - m + 1:
        // anything older can never be counted again.
        e.headMap(timestamp - m + 1).clear();
    }

    /** Events in [timestamp - m + 1, timestamp]. */
    public int getChatCount(String userId, int timestamp) {
        TreeMap<Integer, String> e = events.get(userId);
        return e == null ? 0 : e.subMap(timestamp - m + 1, true, timestamp, true).size();
    }

    /** For tests: how many events are kept in memory. */
    public int retainedEvents() {
        int n = 0;
        for (TreeMap<Integer, String> e : events.values()) n += e.size();
        return n;
    }
}
