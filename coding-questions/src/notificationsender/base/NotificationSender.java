package notificationsender.base;

import java.util.*;

/**
 * Notification Sender with daily per-user and per-promotion caps (OpenAI, reported Dec 2026).
 *
 * A send is accepted when, inside the trailing window (T - 86400, T], the user has
 * fewer than 10 accepted notifications in total and fewer than 3 from that promotion.
 * Rejected sends are not recorded. Timestamps are nondecreasing across all operations.
 *
 * Per user we keep a FIFO of accepted records still in the window plus a count per
 * promotion. Each operation first evicts records that left the window. Every record is
 * added once and evicted once, so each operation is amortized O(1) (get is O(result)).
 */
public final class NotificationSender {
    public static final long WINDOW_SECONDS = 86_400L;
    public static final int USER_CAP = 10;
    public static final int PROMOTION_CAP = 3;

    /** One accepted notification. */
    public record Sent(long timestamp, long notificationId, long promotionId) {}

    private static final class UserState {
        final ArrayDeque<Sent> window = new ArrayDeque<>();
        final Map<Long, Integer> perPromotion = new HashMap<>();
    }

    private final Map<Long, UserState> users = new HashMap<>();
    private long lastTimestamp = Long.MIN_VALUE;

    public boolean send(long userId, long notificationId, long promotionId, long timestamp) {
        advance(timestamp);
        UserState u = users.computeIfAbsent(userId, k -> new UserState());
        evict(u, timestamp);
        int promo = u.perPromotion.getOrDefault(promotionId, 0);
        if (u.window.size() >= USER_CAP || promo >= PROMOTION_CAP) {
            return false;
        }
        u.window.addLast(new Sent(timestamp, notificationId, promotionId));
        u.perPromotion.put(promotionId, promo + 1);
        return true;
    }

    /** Accepted notifications in the window at {@code timestamp}, oldest first, as [timestamp, id]. */
    public List<long[]> get(long userId, long timestamp) {
        advance(timestamp);
        UserState u = users.get(userId);
        if (u == null) return new ArrayList<>();
        evict(u, timestamp);
        List<long[]> out = new ArrayList<>(u.window.size());
        for (Sent s : u.window) out.add(new long[] {s.timestamp(), s.notificationId()});
        return out;
    }

    /**
     * Batch form matching the prompt: each op is ["send", user, nid, promo, ts] or ["get", user, ts].
     * Numbers may be any {@link Number}. Returns Boolean for send and List<long[]> for get.
     */
    public static List<Object> process(List<Object[]> operations) {
        NotificationSender s = new NotificationSender();
        List<Object> out = new ArrayList<>(operations.size());
        for (Object[] op : operations) {
            String kind = (String) op[0];
            switch (kind) {
                case "send" -> out.add(s.send(n(op[1]), n(op[2]), n(op[3]), n(op[4])));
                case "get" -> out.add(s.get(n(op[1]), n(op[2])));
                default -> throw new IllegalArgumentException("unknown operation: " + kind);
            }
        }
        return out;
    }

    private static long n(Object o) {
        return ((Number) o).longValue();
    }

    private void advance(long timestamp) {
        if (timestamp < lastTimestamp) {
            throw new IllegalArgumentException(
                "timestamps must be nondecreasing: " + timestamp + " < " + lastTimestamp);
        }
        lastTimestamp = timestamp;
    }

    private static void evict(UserState u, long now) {
        long cutoff = now - WINDOW_SECONDS; // records with t <= cutoff are outside (cutoff, now]
        while (!u.window.isEmpty() && u.window.peekFirst().timestamp() <= cutoff) {
            Sent old = u.window.pollFirst();
            u.perPromotion.merge(old.promotionId(), -1, Integer::sum);
            if (u.perPromotion.get(old.promotionId()) == 0) u.perPromotion.remove(old.promotionId());
        }
    }
}
