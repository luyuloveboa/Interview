package friendrec.base;

import java.util.*;

/**
 * Friend recommendation on an undirected friendship graph.
 *
 * recommend(user, k): the k non-friends with the most mutual friends, most first, ties by smaller id.
 * Only friends-of-friends are candidates (0 mutual friends = not recommended); the user and their
 * current friends are never recommended.
 */
public class FriendRec {
    private final Map<Integer, Set<Integer>> friends = new HashMap<>();

    /** Adds an undirected friendship. Adding it twice is a no-op; a self-friendship is rejected. */
    public void addFriendship(int a, int b) {
        if (a == b) throw new IllegalArgumentException("self-friendship: " + a);
        friends.computeIfAbsent(a, x -> new HashSet<>()).add(b);
        friends.computeIfAbsent(b, x -> new HashSet<>()).add(a);
    }

    public boolean areFriends(int a, int b) {
        return friends.getOrDefault(a, Set.of()).contains(b);
    }

    public int mutualCount(int a, int b) {
        Set<Integer> fa = friends.getOrDefault(a, Set.of()), fb = friends.getOrDefault(b, Set.of());
        if (fa.size() > fb.size()) { Set<Integer> t = fa; fa = fb; fb = t; }
        int n = 0;
        for (int x : fa) if (fb.contains(x)) n++;
        return n;
    }

    /** The k best candidates for {@code user}; an unknown user gets an empty list. */
    public List<Integer> recommend(int user, int k) {
        Set<Integer> mine = friends.getOrDefault(user, Set.of());
        // Walk two hops: every friend-of-friend gets +1 per mutual friend.
        Map<Integer, Integer> mutual = new HashMap<>();
        for (int f : mine) {
            for (int c : friends.get(f)) {
                if (c != user && !mine.contains(c)) mutual.merge(c, 1, Integer::sum);
            }
        }
        List<Integer> cands = new ArrayList<>(mutual.keySet());
        cands.sort((x, y) -> {
            int byCount = Integer.compare(mutual.get(y), mutual.get(x));
            return byCount != 0 ? byCount : Integer.compare(x, y);
        });
        return new ArrayList<>(cands.subList(0, Math.min(Math.max(k, 0), cands.size())));
    }
}
