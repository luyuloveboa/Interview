package chatbot.base;

/** "/meet <target>": AwayBot's notice first (if the target is away), the meeting, then both are marked away. */
public class MeetBot implements Bot {
    private final AwayBot away;

    public MeetBot(AwayBot away) { this.away = away; }

    public void onMessage(Channel channel, String user, String text) {
        if (!text.startsWith("/meet ")) return;
        String target = text.substring("/meet ".length());
        if (away.isAway(target)) away.announce(channel, target);
        channel.post("MeetBot: Google Meet with @" + user + ", and " + target + " starting at /abc-def-123");
        away.setAway(user, "@" + user + " may be in a meeting right now");
        away.setAway(target, "@" + target + " may be in a meeting right now");
    }
}
