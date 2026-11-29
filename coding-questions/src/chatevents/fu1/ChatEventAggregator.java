package chatevents.fu1;

import java.util.*;

public class ChatEventAggregator {
    private final int m;
    // userId -> (timestamp -> chatId), now holding ONE entry per chat: its latest event, and only if that
    // event is INTERACT. So the active count is still just "entries in the window".     [FU1 CHANGED]
    private final Map<String, TreeMap<Integer, String>> events = new HashMap<>();
    private final Map<String, Map<String, Integer>> latestAt = new HashMap<>();   // [FU1 NEW] userId -> chat -> its entry's timestamp

    public ChatEventAggregator(int m) { this.m = m; }

    public void processEvent(String userId, String chatId, int timestamp, String eventType) {   // [FU1 CHANGED] + eventType
        TreeMap<Integer, String> e = events.computeIfAbsent(userId, k -> new TreeMap<>());
        Map<String, Integer> latest = latestAt.computeIfAbsent(userId, k -> new HashMap<>());
        Integer old = latest.remove(chatId);                         // [FU1 NEW] the chat's previous event no longer decides
        if (old != null) e.remove(old);
        if (eventType.equals("INTERACT")) {                          // [FU1 NEW] END_CHAT: just leave it out
            e.put(timestamp, chatId);
            latest.put(chatId, timestamp);
        }
        // Every later query is at or after this event, so its window starts at or after timestamp - m + 1:
        // anything older can never be counted again.
        SortedMap<Integer, String> expired = e.headMap(timestamp - m + 1);
        for (String chat : expired.values()) latest.remove(chat);    // [FU1 NEW] forget expired chats entirely
        expired.clear();
    }

    /** Active chats: latest event is INTERACT and falls in [timestamp - m + 1, timestamp]. */
    public int getActiveChatCount(String userId, int timestamp) {    // [FU1 CHANGED] renamed
        TreeMap<Integer, String> e = events.get(userId);
        return e == null ? 0 : e.subMap(timestamp - m + 1, true, timestamp, true).size();
    }

    /** For tests: how many entries (events + chat index) are kept in memory. */
    public int retainedEvents() {
        int n = 0;
        for (TreeMap<Integer, String> e : events.values()) n += e.size();
        for (Map<String, Integer> l : latestAt.values()) n += l.size();
        return n;
    }
}
