package notificationsender.fu2;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * FU2: many request threads, many users, bounded memory.
 *
 * Changes from FU1:
 * 1. Thread safety. All work for one user runs inside {@code ConcurrentHashMap.compute}
 *    for that user's key, so two sends for the same user can never both see "2 of 3"
 *    and both be accepted. Different users proceed in parallel.
 * 2. No global clock. With many threads, timestamps are only roughly ordered. Each user
 *    keeps its own clock = the largest timestamp seen for that user. An operation that
 *    arrives with an older timestamp is evaluated and recorded at the user's clock.
 *    So the recorded history always satisfies every cap; the cost is that a late send
 *    is judged slightly later than it happened (more lenient by at most the delay).
 * 3. Memory. A user whose windows are all empty after eviction is removed from the map
 *    in the same compute call. {@link #sweep(long)} evicts users that went quiet, so
 *    memory is O(users with something in their longest window).
 *    Dropping a user must not forget its clock, or a late send could land inside a window
 *    we already evicted. So every drop raises one global watermark, and a user who comes
 *    back (or a new one) starts with clock = watermark. Late operations are therefore
 *    judged no earlier than any eviction already done. {@code sweep(now)} also moves each
 *    user's clock to {@code now} for the same reason.
 * 4. {@code get(user, t)} with t older than the user's clock returns the window as of the
 *    user's clock, the same rule as for late sends.
 */
public final class NotificationSender {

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

    public static List<Rule> defaultRules() {
        return List.of(new Rule(86_400L, 10, 3));
    }

    public record Sent(long timestamp, long notificationId, long promotionId) {}

    private static final class Window {
        final ArrayDeque<Sent> records = new ArrayDeque<>();
        final Map<Long, Integer> perPromotion = new HashMap<>();
    }

    private static final class UserState {
        final Window[] windows;
        long clock = Long.MIN_VALUE;

        UserState(int n) {
            windows = new Window[n];
            for (int i = 0; i < n; i++) windows[i] = new Window();
        }

        boolean isEmpty() {
            for (Window w : windows) if (!w.records.isEmpty()) return false;
            return true;
        }
    }

    private final List<Rule> rules;
    private final int longest;
    private final ConcurrentHashMap<Long, UserState> users = new ConcurrentHashMap<>();
    /** Largest clock of any user dropped so far; new or returning users start here. */
    private final AtomicLong dropWatermark = new AtomicLong(Long.MIN_VALUE);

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
        boolean[] accepted = new boolean[1];
        users.compute(userId, (k, st) -> {
            if (st == null) {
                st = new UserState(rules.size());
                st.clock = dropWatermark.get();
            }
            long now = st.clock = Math.max(st.clock, timestamp);
            accepted[0] = tryRecord(st, notificationId, promotionId, now);
            return keepOrDrop(st);
        });
        return accepted[0];
    }

    public List<long[]> get(long userId, long timestamp) {
        List<long[]> out = new ArrayList<>();
        users.computeIfPresent(userId, (k, st) -> {
            long now = st.clock = Math.max(st.clock, timestamp);
            Window w = st.windows[longest];
            evictAll(st, now);
            for (Sent s : w.records) out.add(new long[] {s.timestamp(), s.notificationId()});
            return keepOrDrop(st);
        });
        return out;
    }

    /** Evicts every user's expired records as of {@code now}; drops users left empty. */
    public void sweep(long now) {
        for (Long userId : users.keySet()) {
            users.computeIfPresent(userId, (k, st) -> {
                st.clock = Math.max(st.clock, now);
                evictAll(st, st.clock);
                return keepOrDrop(st);
            });
        }
    }

    /** Number of users currently held in memory (for tests and metrics). */
    public int trackedUsers() {
        return users.size();
    }

    /** Called inside compute: returns null to drop an empty user, after saving its clock. */
    private UserState keepOrDrop(UserState st) {
        if (!st.isEmpty()) return st;
        long c = st.clock;
        dropWatermark.accumulateAndGet(c, Math::max);
        return null;
    }

    private boolean tryRecord(UserState st, long notificationId, long promotionId, long now) {
        evictAll(st, now);
        for (int i = 0; i < rules.size(); i++) {
            Rule r = rules.get(i);
            Window w = st.windows[i];
            if (w.records.size() >= r.totalCap()) return false;
            if (w.perPromotion.getOrDefault(promotionId, 0) >= r.capFor(promotionId)) return false;
        }
        Sent s = new Sent(now, notificationId, promotionId);
        for (Window w : st.windows) {
            w.records.addLast(s);
            w.perPromotion.merge(promotionId, 1, Integer::sum);
        }
        return true;
    }

    private void evictAll(UserState st, long now) {
        for (int i = 0; i < rules.size(); i++) {
            Window w = st.windows[i];
            long cutoff = now - rules.get(i).windowSeconds();
            while (!w.records.isEmpty() && w.records.peekFirst().timestamp() <= cutoff) {
                Sent old = w.records.pollFirst();
                int left = w.perPromotion.merge(old.promotionId(), -1, Integer::sum);
                if (left == 0) w.perPromotion.remove(old.promotionId());
            }
        }
    }
}
