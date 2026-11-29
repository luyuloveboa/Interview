package chatbot.base;

import java.util.*;

/** "/away <reason>" marks the sender away (in this channel). */
public class AwayBot implements Bot {
    private final Map<String, String> reason = new HashMap<>();

    public void onMessage(Channel channel, String user, String text) {
        if (!text.startsWith("/away ")) return;
        setAway(user, text.substring("/away ".length()));
        announce(channel, user);
    }

    public void setAway(String user, String why) { reason.put(user, why); }

    public boolean isAway(String user) { return reason.containsKey(user); }

    public void announce(Channel channel, String user) {
        channel.post("AwayBot: " + user + " is away: " + reason.get(user));
    }
}
