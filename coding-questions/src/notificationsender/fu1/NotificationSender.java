package notificationsender.fu1;

import java.util.*;

/**
 * FU1: configurable caps.
 *
 * The product wants more than one window ("10 a day, but at most 2 in any hour") and
 * per-promotion overrides ("the launch promotion may send 5 a day"). A {@link Rule} is
 * (window length, total cap, default per-promotion cap, per-promotion overrides).
 * A send is accepted only if every rule allows it; an accepted send is recorded in
 * every rule's window, a rejected one in none.
 *
 * Each rule keeps its own FIFO and counts per user, so eviction stays amortized O(1)
 * per record per rule. Cost per send: O(R) for R rules. Memory: O(R x records in window).
 * get returns the records inside the longest window.
 */
public final class NotificationSender {

    /** A cap of Integer.MAX_VALUE means "no cap". */
    public record Rule(long windowSeconds, int totalCap, int perPromotionCap,
                       Map<Long, Integer> promotionOverrides) {
        public Rule {
            if (windowSeconds <= 0) throw new IllegalArgumentException("windowSeconds must be > 0");
            if (totalCap < 0 || perPromotionCap < 0) throw new IllegalArgumentException("caps must be >= 0");
            promotionOverrides = Map.copyOf(promotionOverrides);
            for (int v : promotionOverrides.values()) {
                if (v < 0) throw new IllegalArgumentException("override caps must be >= 0");
            }
        }

        public Rule(long windowSeconds, int totalCap, int perPromotionCap) {
            this(windowSeconds, totalCap, perPromotionCap, Map.of());
        }

        int capFor(long promotionId) {
            return promotionOverrides.getOrDefault(promotionId, perPromotionCap);
        }
    }

    /** The original prompt as a policy. */
    public static List<Rule> defaultRules() {
        return List.of(new Rule(86_400L, 10, 3));
    }

    public record Sent(long timestamp, long notificationId, long promotionId) {}

    private static final class Window {
        final ArrayDeque<Sent> records = new ArrayDeque<>();
        final Map<Long, Integer> perPromotion = new HashMap<>();
    }

    private final List<Rule> rules;
    private final int longest; // index of the rule with the longest window
    private final Map<Long, Window[]> users = new HashMap<>();
    private long lastTimestamp = Long.MIN_VALUE;

    public NotificationSender(List<Rule> rules) {
        if (rules.isEmpty()) throw new IllegalArgumentException("need at least one rule");
        this.rules = List.copyOf(rules);
        int best = 0;
        for (int i = 1; i < this.rules.size(); i++) {
            if (this.rules.get(i).windowSeconds() > this.rules.get(best).windowSeconds()) best = i;
        }
        this.longest = best;
    }

    public boolean send(long userId, long notificationId, long promotionId, long timestamp) {
        advance(timestamp);
        Window[] w = users.computeIfAbsent(userId, k -> newWindows());
        for (int i = 0; i < rules.size(); i++) {
            Rule r = rules.get(i);
            evict(w[i], r, timestamp);
            if (w[i].records.size() >= r.totalCap()) return false;
            if (w[i].perPromotion.getOrDefault(promotionId, 0) >= r.capFor(promotionId)) return false;
        }
        Sent s = new Sent(timestamp, notificationId, promotionId);
        for (Window win : w) {
            win.records.addLast(s);
            win.perPromotion.merge(promotionId, 1, Integer::sum);
        }
        return true;
    }

    public List<long[]> get(long userId, long timestamp) {
        advance(timestamp);
        Window[] w = users.get(userId);
        if (w == null) return new ArrayList<>();
        Window win = w[longest];
        evict(win, rules.get(longest), timestamp);
        List<long[]> out = new ArrayList<>(win.records.size());
        for (Sent s : win.records) out.add(new long[] {s.timestamp(), s.notificationId()});
        return out;
    }

    private Window[] newWindows() {
        Window[] w = new Window[rules.size()];
        for (int i = 0; i < w.length; i++) w[i] = new Window();
        return w;
    }

    private void advance(long timestamp) {
        if (timestamp < lastTimestamp) {
            throw new IllegalArgumentException(
                "timestamps must be nondecreasing: " + timestamp + " < " + lastTimestamp);
        }
        lastTimestamp = timestamp;
    }

    private static void evict(Window w, Rule r, long now) {
        long cutoff = now - r.windowSeconds();
        while (!w.records.isEmpty() && w.records.peekFirst().timestamp() <= cutoff) {
            Sent old = w.records.pollFirst();
            int left = w.perPromotion.merge(old.promotionId(), -1, Integer::sum);
            if (left == 0) w.perPromotion.remove(old.promotionId());
        }
    }
}
