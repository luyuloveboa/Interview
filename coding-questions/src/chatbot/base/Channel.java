package chatbot.base;

import java.util.*;

/** A channel owns its log and its own bot instances, so every piece of bot state is per channel. */
public class Channel {
    private final List<String> log = new ArrayList<>();
    private final List<Bot> bots = new ArrayList<>();

    public Channel() {
        AwayBot away = new AwayBot();
        bots.add(away);
        bots.add(new TacoBot());
        bots.add(new MeetBot(away));                                 // MeetBot works together with this channel's AwayBot
    }

    public void sendMessage(String user, String text) {
        log.add(user + ": " + text);                                 // the message first, then the bots react
        for (Bot b : bots) b.onMessage(this, user, text);
    }

    public void post(String line) { log.add(line); }

    public List<String> getMessages() { return new ArrayList<>(log); }
}
