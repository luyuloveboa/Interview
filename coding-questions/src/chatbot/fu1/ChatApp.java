package chatbot.fu1;

import java.util.*;

public class ChatApp {
    // [FU1 CHANGED] many channels; each Channel builds its own bots, so away status and tacos never leak across
    private final Map<String, Channel> channels = new HashMap<>();

    public ChatApp() {}

    /** [FU1 NEW] */
    public void createChannel(String channelName) { channels.putIfAbsent(channelName, new Channel()); }

    /** [FU1 CHANGED] + channelName. Messages to a channel that was never created are ignored. */
    public void sendMessage(String channelName, String name, String text) {
        Channel c = channels.get(channelName);
        if (c != null) c.sendMessage(name, text);
    }

    /** [FU1 CHANGED] + channelName; empty for an unknown channel. */
    public List<String> getMessages(String channelName) {
        Channel c = channels.get(channelName);
        return c == null ? new ArrayList<>() : c.getMessages();
    }
}
