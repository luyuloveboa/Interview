package chatevents;

import java.lang.reflect.Method;
import java.util.*;
import testutil.Check;

public class ChatEventsTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        base();
        fu1();
        fu2();
        randomVsReference();
    }

    static void base() {
        Check.section("Chat events: base (events in the window)");
        steps("ex", new chatevents.base.ChatEventAggregator(5), new Object[][]{
                {"processEvent", "u-1", "c-101", 10, null},
                {"processEvent", "u-1", "c-102", 11, null},
                {"processEvent", "u-1", "c-101", 14, null},
                {"getChatCount", "u-1", 14, 3},
                {"getChatCount", "u-1", 15, 2},
                {"getChatCount", "u-2", 15, 0},
                {"processEvent", "u-1", "c-103", 16, null},
                {"getChatCount", "u-1", 16, 2},
                {"processEvent", "u-1", "c-104", 19, null},
                {"getChatCount", "u-1", 19, 2},
        });
        chatevents.base.ChatEventAggregator a = new chatevents.base.ChatEventAggregator(3);
        steps("edge", a, new Object[][]{
                {"processEvent", "a", "x", 1, null},
                {"processEvent", "b", "x", 2, null},                                // users are independent
                {"getChatCount", "a", 3, 1},                                        // window [1, 3] is inclusive
                {"getChatCount", "a", 4, 0},
                {"getChatCount", "b", 4, 1},
                {"getChatCount", "a", 1, 1},                                        // earlier query (still >= last event): data kept
                {"processEvent", "a", "x", 2, null},                                // same chat counts again
                {"processEvent", "a", "y", 3, null},
                {"getChatCount", "a", 3, 3},
                {"getChatCount", "a", 1000, 0},
        });
        steps("window of 1", new chatevents.base.ChatEventAggregator(1), new Object[][]{
                {"processEvent", "u", "c", 5, null},
                {"getChatCount", "u", 5, 1},
                {"getChatCount", "u", 6, 0},
        });
        Check.eq("memory stays bounded by the window (1e5 events, m = 10)", () -> {
            chatevents.base.ChatEventAggregator big = new chatevents.base.ChatEventAggregator(10);
            for (int t = 0; t < 100_000; t++) big.processEvent("u" + (t % 3), "c", t);
            return big.retainedEvents() <= 3 * 10;
        }, true);
    }

    static void fu1() {
        Check.section("Chat events: FU1 (active chats)");
        steps("ex", new chatevents.fu1.ChatEventAggregator(5), new Object[][]{
                {"processEvent", "u-1", "c-101", 10, "INTERACT", null},
                {"getActiveChatCount", "u-1", 10, 1},
                {"processEvent", "u-1", "c-102", 11, "INTERACT", null},
                {"getActiveChatCount", "u-1", 11, 2},
                {"processEvent", "u-1", "c-101", 12, "END_CHAT", null},
                {"getActiveChatCount", "u-1", 12, 1},
                {"processEvent", "u-1", "c-103", 14, "INTERACT", null},
                {"getActiveChatCount", "u-1", 14, 2},
                {"getActiveChatCount", "u-1", 15, 2},
        });
        steps("edge", new chatevents.fu1.ChatEventAggregator(4), new Object[][]{
                {"getActiveChatCount", "nobody", 1, 0},
                {"processEvent", "u", "a", 1, "INTERACT", null},
                {"processEvent", "u", "a", 2, "INTERACT", null},                    // same chat twice: counted once
                {"getActiveChatCount", "u", 2, 1},
                {"processEvent", "u", "b", 3, "END_CHAT", null},                    // END without INTERACT
                {"getActiveChatCount", "u", 3, 1},
                {"processEvent", "u", "a", 4, "END_CHAT", null},
                {"processEvent", "u", "a", 5, "INTERACT", null},                    // re-opened
                {"getActiveChatCount", "u", 5, 1},
                {"getActiveChatCount", "u", 8, 1},                                  // window [5, 8]
                {"getActiveChatCount", "u", 9, 0},                                  // its INTERACT left the window
                {"processEvent", "v", "a", 9, "INTERACT", null},                    // same chat id, other user
                {"getActiveChatCount", "v", 9, 1},
                {"getActiveChatCount", "u", 9, 0},
        });
        Check.eq("memory stays bounded (1e5 events over 1000 chats, m = 10)", () -> {
            chatevents.fu1.ChatEventAggregator big = new chatevents.fu1.ChatEventAggregator(10);
            for (int t = 0; t < 100_000; t++) big.processEvent("u", "c" + (t % 1000), t, t % 7 == 0 ? "END_CHAT" : "INTERACT");
            return big.retainedEvents() <= 2 * 10;
        }, true);
    }

    static void fu2() {
        Check.section("Chat events: FU2 (out-of-order, bounded lateness)");
        steps("ex", new chatevents.fu2.ChatEventAggregator(5), new Object[][]{
                {"processEvent", "u-1", "c-101", 12, "END_CHAT", null},
                {"getActiveChatCount", "u-1", 12, 0},
                {"processEvent", "u-1", "c-101", 10, "INTERACT", null},
                {"getActiveChatCount", "u-1", 12, 0},
                {"processEvent", "u-1", "c-102", 11, "INTERACT", null},
                {"getActiveChatCount", "u-1", 12, 1},
                {"processEvent", "u-1", "c-103", 14, "INTERACT", null},
                {"getActiveChatCount", "u-1", 14, 2},
        });
        steps("edge", new chatevents.fu2.ChatEventAggregator(5), new Object[][]{
                {"processEvent", "u", "a", 20, "INTERACT", null},
                {"processEvent", "u", "b", 15, "INTERACT", null},                   // too late: 15 < 20 - 5 + 1
                {"getActiveChatCount", "u", 20, 1},
                {"processEvent", "u", "b", 16, "INTERACT", null},                   // exactly at the boundary: accepted
                {"getActiveChatCount", "u", 20, 2},
                {"processEvent", "u", "a", 18, "END_CHAT", null},                   // older than a's INTERACT at 20
                {"getActiveChatCount", "u", 20, 2},                                 // ...so a stays active
                {"processEvent", "u", "b", 19, "END_CHAT", null},                   // newer than b's 16
                {"getActiveChatCount", "u", 20, 1},
                {"processEvent", "u", "c", 1, "INTERACT", null},                    // far too late
                {"getActiveChatCount", "u", 20, 1},
                {"processEvent", "u", "d", 17, "INTERACT", null},                   // a late arrival can come after...
                {"getActiveChatCount", "u", 18, 2},                                 // ...query at 18, window [14, 18]: b@16, d@17
                                                                                    //    active; a's latest there is END@18
                {"getActiveChatCount", "u", 24, 1},                                 // [20, 24]: a's INTERACT at 20 only
        });
        Check.eq("memory stays bounded (1e5 shuffled-nearby events, m = 10)", () -> {
            chatevents.fu2.ChatEventAggregator big = new chatevents.fu2.ChatEventAggregator(10);
            Random r = new Random(3);
            for (int t = 0; t < 100_000; t += 5) {
                List<Integer> block = new ArrayList<>(List.of(t, t + 1, t + 2, t + 3, t + 4));
                Collections.shuffle(block, r);
                for (int x : block) big.processEvent("u", "c" + (x % 50), x, "INTERACT");
            }
            return big.retainedEvents() <= 2 * 10;
        }, true);
    }

    static void steps(String label, Object target, Object[][] steps) {
        for (Object[] s : steps) {
            Object[] args = Arrays.copyOfRange(s, 1, s.length - 1);
            Check.eq(label + ": " + s[0] + Arrays.deepToString(args), () -> call(target, (String) s[0], args), s[s.length - 1]);
        }
    }

    static Object call(Object target, String method, Object[] args) {
        for (Method mm : target.getClass().getMethods()) {
            if (mm.getName().equals(method) && mm.getParameterCount() == args.length) {
                try {
                    return mm.invoke(target, args);
                } catch (java.lang.reflect.InvocationTargetException e) {
                    throw e.getCause() instanceof RuntimeException ? (RuntimeException) e.getCause() : new RuntimeException(e.getCause());
                } catch (IllegalAccessException e) {
                    throw new RuntimeException(e);
                }
            }
        }
        throw new IllegalArgumentException("no method " + method + "/" + args.length + " on " + target.getClass().getName());
    }

    /** Naive reference: keeps every accepted event forever and rescans. */
    public static class Ref {
        final int m;
        final Map<String, List<Object[]>> ev = new HashMap<>();          // {ts, chat, type}
        final Map<String, Integer> maxSeen = new HashMap<>();
        Ref(int m) { this.m = m; }
        public void processEvent(String u, String c, int ts) { processEvent(u, c, ts, "INTERACT"); }
        public void processEvent(String u, String c, int ts, String type) {
            int max = maxSeen.getOrDefault(u, 0);
            if (ts < max - m + 1) return;
            maxSeen.put(u, Math.max(max, ts));
            ev.computeIfAbsent(u, k -> new ArrayList<>()).add(new Object[]{ts, c, type});
        }
        public int getChatCount(String u, int q) {
            int n = 0;
            for (Object[] e : ev.getOrDefault(u, List.of())) if ((int) e[0] >= q - m + 1 && (int) e[0] <= q) n++;
            return n;
        }
        public int getActiveChatCount(String u, int q) {
            Map<String, Object[]> latest = new HashMap<>();
            for (Object[] e : ev.getOrDefault(u, List.of())) {
                int t = (int) e[0];
                if (t < q - m + 1 || t > q) continue;
                Object[] cur = latest.get((String) e[1]);
                if (cur == null || (int) cur[0] < t) latest.put((String) e[1], e);
            }
            int n = 0;
            for (Object[] e : latest.values()) if (e[2].equals("INTERACT")) n++;
            return n;
        }
    }

    static void randomVsReference() {
        Check.section("Chat events: random streams vs reference");
        Random rnd = new Random(101);
        int cases = 800;
        String[] names = {"base", "FU1", "FU2"};
        for (int v = 0; v < 3; v++) {
            int mismatches = 0;
            String first = null;
            for (int it = 0; it < cases; it++) {
                int m = 1 + rnd.nextInt(6);
                Object agg = v == 0 ? new chatevents.base.ChatEventAggregator(m) : v == 1 ? new chatevents.fu1.ChatEventAggregator(m) : new chatevents.fu2.ChatEventAggregator(m);
                Ref ref = new Ref(m);
                Map<String, Integer> lastEvent = new HashMap<>();             // for in-order versions: the last event; FU2: the last accepted one
                Map<String, Set<Integer>> used = new HashMap<>();
                StringBuilder log = new StringBuilder("m = " + m + "\n");
                for (int step = 0; step < 40; step++) {
                    String u = "u" + rnd.nextInt(2);
                    int last = lastEvent.getOrDefault(u, 0);
                    Object[] args;
                    String op;
                    if (rnd.nextInt(5) < 3) {
                        op = "processEvent";
                        int ts;
                        if (v < 2) ts = last + 1 + rnd.nextInt(3);                  // strictly increasing per user
                        else {
                            int max = ref.maxSeen.getOrDefault(u, 0);
                            do ts = Math.max(1, max - m - 2 + rnd.nextInt(m + 6)); while (used.computeIfAbsent(u, k -> new HashSet<>()).contains(ts));
                        }
                        used.computeIfAbsent(u, k -> new HashSet<>()).add(ts);
                        String c = "c" + rnd.nextInt(3);
                        args = v == 0 ? new Object[]{u, c, ts} : new Object[]{u, c, ts, rnd.nextInt(3) == 0 ? "END_CHAT" : "INTERACT"};
                        int max = ref.maxSeen.getOrDefault(u, 0);
                        if (ts >= max - m + 1) lastEvent.put(u, ts);
                    } else {
                        op = v == 0 ? "getChatCount" : "getActiveChatCount";
                        args = new Object[]{u, last + rnd.nextInt(m + 3)};
                    }
                    Object exp = call(ref, op, args);
                    log.append("  ").append(op).append(Arrays.toString(args)).append(" -> expected ").append(exp).append('\n');
                    Object[] fa = args;
                    Check.Outcome got = Check.attempt(() -> call(agg, op, fa));
                    if (!got.matches(exp)) {
                        if (mismatches++ == 0) first = log + "  got: " + got;
                        break;
                    }
                }
            }
            String name = names[v] + ": random streams";
            if (mismatches == 0) Check.eq(name, 0, 0);
            else Check.fail(name, mismatches + " of " + cases + " random streams went wrong. First one:\n" + first);
        }
    }
}
