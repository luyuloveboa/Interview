package friendrec.fu1;

import java.util.*;

/**
 * Friend recommendation with interaction weights, exclusions and a size-k heap.
 *
 * Every friendship has a positive integer weight (interaction score, default 1). A candidate c's score
 * for user u is the sum over mutual friends m of w(u, m) * w(m, c): a mutual friend counts more when
 * u talks to them a lot and they talk to c a lot. With all weights 1 this is the mutual-friend count.
 *
 * Excluded: u itself, u's friends, anyone u blocked or who blocked u, anyone u already sent a request to.
 * Ranking: higher score first, ties by smaller id.
 */
public class FriendRec {
    private final Map<Integer, Map<Integer, Integer>> adj = new HashMap<>();  // [FU1 CHANGED] neighbour -> weight
    private final Map<Integer, Set<Integer>> blocked = new HashMap<>();       // [FU1 NEW] user -> users they blocked
    private final Map<Integer, Set<Integer>> sent = new HashMap<>();          // [FU1 NEW] user -> requests they sent

    /** A recommended user and its score. */
    public record Rec(int id, long score) {}                       // [FU1 NEW]

    public void addFriendship(int a, int b) { addFriendship(a, b, 1); }

    /** Adds the friendship, or sets its weight if it already exists. */
    public void addFriendship(int a, int b, int weight) {          // [FU1 CHANGED]
        if (a == b) throw new IllegalArgumentException("self-friendship: " + a);
        if (weight <= 0) throw new IllegalArgumentException("weight must be positive: " + weight);
        adj.computeIfAbsent(a, x -> new HashMap<>()).put(b, weight);
        adj.computeIfAbsent(b, x -> new HashMap<>()).put(a, weight);
    }

    public void block(int user, int target) {                      // [FU1 NEW]
        blocked.computeIfAbsent(user, x -> new HashSet<>()).add(target);
    }

    public void sendRequest(int from, int to) {                    // [FU1 NEW]
        sent.computeIfAbsent(from, x -> new HashSet<>()).add(to);
    }

    public boolean areFriends(int a, int b) {
        return adj.getOrDefault(a, Map.of()).containsKey(b);
    }

    /** [FU1 NEW] True when c must never be recommended to u. */
    boolean excluded(int u, int c) {
        return c == u
                || areFriends(u, c)
                || blocked.getOrDefault(u, Set.of()).contains(c)
                || blocked.getOrDefault(c, Set.of()).contains(u)   // blocking works both ways
                || sent.getOrDefault(u, Set.of()).contains(c);
    }

    /** Score of every non-excluded friend-of-friend. */
    Map<Integer, Long> scores(int user) {                          // [FU1 CHANGED]
        Map<Integer, Integer> mine = adj.getOrDefault(user, Map.of());
        Map<Integer, Long> score = new HashMap<>();
        for (Map.Entry<Integer, Integer> m : mine.entrySet()) {
            for (Map.Entry<Integer, Integer> c : adj.get(m.getKey()).entrySet()) {
                if (!excluded(user, c.getKey())) score.merge(c.getKey(), (long) m.getValue() * c.getValue(), Long::sum);
            }
        }
        return score;
    }

    public List<Integer> recommend(int user, int k) {
        List<Integer> ids = new ArrayList<>();
        for (Rec r : recommendWithScores(user, k)) ids.add(r.id());
        return ids;
    }

    /** [FU1 CHANGED] Top k by a min-heap of size k: O(C log k) instead of sorting all C candidates. */
    public List<Rec> recommendWithScores(int user, int k) {
        if (k <= 0) return new ArrayList<>();
        return topK(scores(user), k);
    }

    /** [FU1 NEW] Keeps the k best in a min-heap whose head is the worst of them, then sorts them best first. */
    static List<Rec> topK(Map<Integer, Long> score, int k) {
        Comparator<Rec> better = Comparator.comparingLong(Rec::score).reversed().thenComparingInt(Rec::id);
        PriorityQueue<Rec> heap = new PriorityQueue<>(better.reversed());
        for (Map.Entry<Integer, Long> e : score.entrySet()) {
            heap.offer(new Rec(e.getKey(), e.getValue()));
            if (heap.size() > k) heap.poll();
        }
        List<Rec> out = new ArrayList<>(heap);
        out.sort(better);
        return out;
    }
}
