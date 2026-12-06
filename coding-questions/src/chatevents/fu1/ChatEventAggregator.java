package chatevents.fu1;

import java.util.*;

public class ChatEventAggregator {
    private final int m;
    // [FU1 CHANGED] userId -> (chatId -> timestamp of its latest event), only if that event is INTERACT. A chat is
    // re-inserted on every event, so the map stays in time order (oldest first) and expiry trims from the front.
    private final Map<String, LinkedHashMap<String, Integer>> latest = new HashMap<>();

    public ChatEventAggregator(int m) { this.m = m; }

    public void processEvent(String userId, String chatId, int timestamp, String eventType) {   // [FU1 CHANGED] + eventType
        LinkedHashMap<String, Integer> chats = latest.computeIfAbsent(userId, k -> new LinkedHashMap<>());
        chats.remove(chatId);                                        // [FU1 NEW] its previous event no longer decides
        if (eventType.equals("INTERACT")) chats.put(chatId, timestamp);   // [FU1 NEW] END_CHAT: just leave it out
        // Every later query is at or after this event, so its window starts at or after timestamp - m + 1:
        // anything older can never be counted again.
        Iterator<Integer> it = chats.values().iterator();
        while (it.hasNext() && it.next() < timestamp - m + 1) it.remove();
    }

    /** Active chats: latest event is INTERACT and falls in [timestamp - m + 1, timestamp]. */
    public int getActiveChatCount(String userId, int timestamp) {    // [FU1 CHANGED] renamed
        Map<String, Integer> chats = latest.getOrDefault(userId, new LinkedHashMap<>());
        return (int) chats.values().stream().filter(t -> t >= timestamp - m + 1 && t <= timestamp).count();
    }

    /** For tests: how many chat entries are kept in memory. */
    public int retainedEvents() {
        int n = 0;
        for (Map<String, Integer> chats : latest.values()) n += chats.size();
        return n;
    }
}
