package chatbot;

import java.util.*;
import testutil.Check;

public class ChatBotTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        base();
        fu1();
    }

    static final List<String> EXPECTED_GENERAL = List.of(
            "Alice: Hello",
            "Bob: Hi",
            "Alice: Nice job on your presentations",
            "Cindy: /givetaco @justin",
            "TacoBot: @Cindy gave @justin 1 taco. @justin now has 1 taco.",
            "Bob: /givetaco @justin 2",
            "TacoBot: @Bob gave @justin 2 tacos. @justin now has 3 tacos.",
            "Alice: Bob let's meet",
            "Bob: /meet Alice",
            "MeetBot: Google Meet with @Bob, and Alice starting at /abc-def-123",
            "David: /away out for lunch",
            "AwayBot: David is away: out for lunch",
            "Emily: Anyone around?",
            "Frank: /meet David",
            "AwayBot: David is away: out for lunch",
            "MeetBot: Google Meet with @Frank, and David starting at /abc-def-123");

    static final String[][] EX = {{"Alice", "Hello"}, {"Bob", "Hi"}, {"Alice", "Nice job on your presentations"}, {"Cindy", "/givetaco @justin"},
            {"Bob", "/givetaco @justin 2"}, {"Alice", "Bob let's meet"}, {"Bob", "/meet Alice"}, {"David", "/away out for lunch"},
            {"Emily", "Anyone around?"}, {"Frank", "/meet David"}};

    static List<String> chat(String[]... msgs) {
        chatbot.base.ChatApp app = new chatbot.base.ChatApp();
        for (String[] m : msgs) app.sendMessage(m[0], m[1]);
        return app.getMessages();
    }

    static void base() {
        Check.section("Chat bots: base (one channel)");
        Check.eq("ex: the full log", () -> chat(EX), EXPECTED_GENERAL);
        Check.eq("no messages: empty log", () -> new chatbot.base.ChatApp().getMessages(), List.of());
        Check.eq("plain message: no bot reacts", () -> chat(new String[]{"A", "hi /away not a command"}), List.of("A: hi /away not a command"));
        Check.eq("taco: singular and plural", () -> chat(new String[]{"A", "/givetaco @B"}, new String[]{"C", "/givetaco @B 1"}).get(3),
                "TacoBot: @C gave @B 1 taco. @B now has 2 tacos.");
        Check.eq("taco: big count", () -> chat(new String[]{"A", "/givetaco @B 10"}).get(1), "TacoBot: @A gave @B 10 tacos. @B now has 10 tacos.");
        Check.eq("taco totals are per recipient", () -> chat(new String[]{"A", "/givetaco @B 2"}, new String[]{"A", "/givetaco @C"}).get(3),
                "TacoBot: @A gave @C 1 taco. @C now has 1 taco.");
        Check.eq("away: reason with spaces", () -> chat(new String[]{"Ann", "/away at the dentist, back at 3"}).get(1), "AwayBot: Ann is away: at the dentist, back at 3");
        Check.eq("meet marks both users away (with the meeting reason)", () -> chat(new String[]{"Bob", "/meet Alice"}, new String[]{"Carl", "/meet Bob"}, new String[]{"Dan", "/meet Alice"}),
                List.of("Bob: /meet Alice", "MeetBot: Google Meet with @Bob, and Alice starting at /abc-def-123",
                        "Carl: /meet Bob", "AwayBot: Bob is away: @Bob may be in a meeting right now", "MeetBot: Google Meet with @Carl, and Bob starting at /abc-def-123",
                        "Dan: /meet Alice", "AwayBot: Alice is away: @Alice may be in a meeting right now", "MeetBot: Google Meet with @Dan, and Alice starting at /abc-def-123"));
        Check.eq("a new /away replaces the old reason", () -> chat(new String[]{"A", "/away lunch"}, new String[]{"A", "/away gym"}, new String[]{"B", "/meet A"}).get(5),
                "AwayBot: A is away: gym");
        Check.eq("bot messages are not commands themselves", () -> chat(new String[]{"A", "/givetaco @B"}).size(), 2);
        Check.eq("new bot types plug in through the Bot interface", () -> {
            chatbot.base.Channel ch = new chatbot.base.Channel();
            chatbot.base.Bot echo = (c, user, text) -> { if (text.equals("/ping")) c.post("PingBot: pong"); };
            echo.onMessage(ch, "A", "/ping");
            return ch.getMessages();
        }, List.of("PingBot: pong"));
    }

    static void fu1() {
        Check.section("Chat bots: FU1 (many isolated channels)");
        chatbot.fu1.ChatApp app = new chatbot.fu1.ChatApp();
        app.createChannel("general");
        app.createChannel("dev");
        for (String[] m : EX) app.sendMessage("general", m[0], m[1]);
        app.sendMessage("dev", "Alice", "/givetaco @justin 2");
        Check.eq("ex: general", () -> app.getMessages("general"), EXPECTED_GENERAL);
        Check.eq("ex: dev (taco count isolated)", () -> app.getMessages("dev"),
                List.of("Alice: /givetaco @justin 2", "TacoBot: @Alice gave @justin 2 tacos. @justin now has 2 tacos."));
        Check.eq("away status is per channel", () -> {
            chatbot.fu1.ChatApp a = new chatbot.fu1.ChatApp();
            a.createChannel("x");
            a.createChannel("y");
            a.sendMessage("x", "D", "/away lunch");
            a.sendMessage("y", "F", "/meet D");
            return a.getMessages("y");
        }, List.of("F: /meet D", "MeetBot: Google Meet with @F, and D starting at /abc-def-123"));
        Check.eq("meeting away status is per channel", () -> {
            chatbot.fu1.ChatApp a = new chatbot.fu1.ChatApp();
            a.createChannel("x");
            a.createChannel("y");
            a.sendMessage("x", "B", "/meet A");
            a.sendMessage("y", "C", "/meet A");
            a.sendMessage("x", "C", "/meet A");
            return a.getMessages("y").size() + " " + a.getMessages("x").get(3);
        }, "2 AwayBot: A is away: @A may be in a meeting right now");
        Check.eq("logs are separate", () -> {
            chatbot.fu1.ChatApp a = new chatbot.fu1.ChatApp();
            a.createChannel("x");
            a.createChannel("y");
            a.sendMessage("x", "A", "hi");
            return a.getMessages("y");
        }, List.of());
        Check.eq("unknown channel: empty log", () -> new chatbot.fu1.ChatApp().getMessages("nope"), List.of());
        Check.eq("message to an unknown channel is ignored", () -> {
            chatbot.fu1.ChatApp a = new chatbot.fu1.ChatApp();
            a.sendMessage("nope", "A", "hi");
            a.createChannel("nope");
            return a.getMessages("nope");
        }, List.of());
        Check.eq("creating a channel twice keeps its history", () -> {
            chatbot.fu1.ChatApp a = new chatbot.fu1.ChatApp();
            a.createChannel("x");
            a.sendMessage("x", "A", "hi");
            a.createChannel("x");
            return a.getMessages("x");
        }, List.of("A: hi"));
        Check.eq("1000 channels", () -> {
            chatbot.fu1.ChatApp a = new chatbot.fu1.ChatApp();
            for (int i = 0; i < 1000; i++) { a.createChannel("c" + i); a.sendMessage("c" + i, "U", "/givetaco @V " + (i + 1)); }
            return a.getMessages("c999").get(1);
        }, "TacoBot: @U gave @V 1000 tacos. @V now has 1000 tacos.");
        Check.eq("returned list is a copy", () -> {
            chatbot.fu1.ChatApp a = new chatbot.fu1.ChatApp();
            a.createChannel("x");
            a.getMessages("x").add("tampered");
            return a.getMessages("x");
        }, List.of());
    }
}
