package friendrec.fu2;

import java.util.*;

/**
 * FU1 plus removeFriendship and a per-user cache of two-hop scores that is patched, not thrown away,
 * when a friendship changes. Not thread-safe; see ConcurrentFriendRec.
 *
 * The cache holds raw(u)[c] = sum over u's friends m of w(u, m) * w(m, c), for every c != u reachable
 * in two hops, friends of u included. Exclusions (friends, blocks, sent requests) are applied at query
 * time, so block() and sendRequest() never touch the cache.
 *
 * Adding edge a-b with weight w only creates two-hop paths that use it:
 *   x - a - b  for x in N(a):  raw(x)[b] += w(x, a) * w
 *   x - b - a  for x in N(b):  raw(x)[a] += w(x, b) * w
 *   a - b - c  for c in N(b):  raw(a)[c] += w * w(b, c)
 *   b - a - c  for c in N(a):  raw(b)[c] += w * w(a, c)
 * (N taken without the new edge.) Removing is the same with -=. Only cached users are patched, so an
 * update costs O(deg(a) + deg(b)).
 */
public class FriendRec {
    private final Map<Integer, Map<Integer, Integer>> adj = new HashMap<>();
    private final Map<Integer, Set<Integer>> blocked = new HashMap<>();
    private final Map<Integer, Set<Integer>> sent = new HashMap<>();
    private final Map<Integer, Map<Integer, Long>> cache = new HashMap<>();  // [FU2 NEW] user -> raw two-hop scores

    public record Rec(int id, long score) {}

    public void addFriendship(int a, int b) { addFriendship(a, b, 1); }

    /** Adds the friendship, or changes its weight (a weight change is remove + add). */
    public void addFriendship(int a, int b, int weight) {          // [FU2 CHANGED]
        if (a == b) throw new IllegalArgumentException("self-friendship: " + a);
        if (weight <= 0) throw new IllegalArgumentException("weight must be positive: " + weight);
        Integer old = weight(a, b);
        if (old != null && old == weight) return;
        if (old != null) removeFriendship(a, b);
        patch(a, b, weight, +1);                                    // before linking: N(a), N(b) exclude each other
        adj.computeIfAbsent(a, x -> new HashMap<>()).put(b, weight);
        adj.computeIfAbsent(b, x -> new HashMap<>()).put(a, weight);
    }

    /** [FU2 NEW] Removes the friendship; returns false if there was none. */
    public boolean removeFriendship(int a, int b) {
        Integer w = weight(a, b);
        if (w == null) return false;
        adj.get(a).remove(b);
        adj.get(b).remove(a);
        patch(a, b, w, -1);                                         // after unlinking: same neighbour sets as at add time
        return true;
    }

    /** [FU2 NEW] Applies the four path families above with sign +1 or -1. */
    private void patch(int a, int b, int w, int sign) {
        Map<Integer, Integer> na = adj.getOrDefault(a, Map.of()), nb = adj.getOrDefault(b, Map.of());
        for (Map.Entry<Integer, Integer> x : na.entrySet()) bump(x.getKey(), b, sign * (long) x.getValue() * w);
        for (Map.Entry<Integer, Integer> x : nb.entrySet()) bump(x.getKey(), a, sign * (long) x.getValue() * w);
        if (cache.containsKey(a)) for (Map.Entry<Integer, Integer> c : nb.entrySet()) bump(a, c.getKey(), sign * (long) w * c.getValue());
        if (cache.containsKey(b)) for (Map.Entry<Integer, Integer> c : na.entrySet()) bump(b, c.getKey(), sign * (long) w * c.getValue());
    }

    private void bump(int user, int cand, long delta) {
        Map<Integer, Long> raw = cache.get(user);
        if (raw == null) return;                                    // not cached: nothing to patch
        long v = raw.getOrDefault(cand, 0L) + delta;
        if (v == 0) raw.remove(cand); else raw.put(cand, v);        // weights are positive, so 0 means no path left
    }

    public void block(int user, int target) {
        blocked.computeIfAbsent(user, x -> new HashSet<>()).add(target);
    }

    public void sendRequest(int from, int to) {
        sent.computeIfAbsent(from, x -> new HashSet<>()).add(to);
    }

    public boolean areFriends(int a, int b) { return weight(a, b) != null; }

    private Integer weight(int a, int b) {
        return adj.getOrDefault(a, Map.of()).get(b);
    }

    boolean excluded(int u, int c) {
        return c == u
                || areFriends(u, c)
                || blocked.getOrDefault(u, Set.of()).contains(c)
                || blocked.getOrDefault(c, Set.of()).contains(u)
                || sent.getOrDefault(u, Set.of()).contains(c);
    }

    /** [FU2 NEW] Raw two-hop scores computed from scratch (c != u, no exclusions). */
    Map<Integer, Long> computeRaw(int user) {
        Map<Integer, Long> raw = new HashMap<>();
        for (Map.Entry<Integer, Integer> m : adj.getOrDefault(user, Map.of()).entrySet()) {
            for (Map.Entry<Integer, Integer> c : adj.get(m.getKey()).entrySet()) {
                if (c.getKey() != user) raw.merge(c.getKey(), (long) m.getValue() * c.getValue(), Long::sum);
            }
        }
        return raw;
    }

    public boolean isCached(int user) { return cache.containsKey(user); }

    public int cachedUsers() { return cache.size(); }

    public List<Integer> recommend(int user, int k) {
        List<Integer> ids = new ArrayList<>();
        for (Rec r : recommendWithScores(user, k)) ids.add(r.id());
        return ids;
    }

    /** [FU2 CHANGED] Uses (and on a miss fills) the cache. A hit only reads, which ConcurrentFriendRec relies on. */
    public List<Rec> recommendWithScores(int user, int k) {
        Map<Integer, Long> raw = cache.get(user);
        if (raw == null) {
            raw = computeRaw(user);
            cache.put(user, raw);
        }
        return topK(user, raw, k);
    }

    /** [FU2 NEW] Same answer without touching the cache; the tests compare the two. */
    public List<Rec> recommendUncached(int user, int k) {
        return topK(user, computeRaw(user), k);
    }

    private List<Rec> topK(int user, Map<Integer, Long> raw, int k) {
        if (k <= 0) return new ArrayList<>();
        Comparator<Rec> better = Comparator.comparingLong(Rec::score).reversed().thenComparingInt(Rec::id);
        PriorityQueue<Rec> heap = new PriorityQueue<>(better.reversed());
        for (Map.Entry<Integer, Long> e : raw.entrySet()) {
            if (excluded(user, e.getKey())) continue;
            heap.offer(new Rec(e.getKey(), e.getValue()));
            if (heap.size() > k) heap.poll();
        }
        List<Rec> out = new ArrayList<>(heap);
        out.sort(better);
        return out;
    }
}
