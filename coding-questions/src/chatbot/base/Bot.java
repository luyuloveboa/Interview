package chatbot.base;

/** A new bot type = a new class implementing this; nothing else has to change. */
public interface Bot {
    /** Called after the user's message has been logged; may post into the channel. */
    void onMessage(Channel channel, String user, String text);
}
