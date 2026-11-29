package chatbot.base;

import java.util.*;

public class ChatApp {
    private final Channel channel = new Channel();                   // the one shared channel

    public ChatApp() {}

    public void sendMessage(String name, String text) { channel.sendMessage(name, text); }

    public List<String> getMessages() { return channel.getMessages(); }
}
