package chatbot.base;

import java.util.*;

/** "/givetaco @<recipient> [count]" (count defaults to 1); totals are per channel. */
public class TacoBot implements Bot {
    private final Map<String, Integer> tacos = new HashMap<>();

    public void onMessage(Channel channel, String user, String text) {
        if (!text.startsWith("/givetaco ")) return;
        String[] parts = text.split(" ");
        String to = parts[1].substring(1);                           // drop the '@'
        int count = parts.length > 2 ? Integer.parseInt(parts[2]) : 1;
        int total = tacos.merge(to, count, Integer::sum);
        channel.post("TacoBot: @" + user + " gave @" + to + " " + tacos(count) + ". @" + to + " now has " + tacos(total) + ".");
    }

    private static String tacos(int n) { return n + (n == 1 ? " taco" : " tacos"); }
}
