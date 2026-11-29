package socialgraph.fu1;

import java.util.*;

public class SocialNetwork {
    // follower -> followee -> (version -> following?). A change is written under the CURRENT version, i.e. the
    // id the next snapshot will get, so createSnapshot() is O(1) and a query is one floorEntry().
    private final Map<Integer, Map<Integer, TreeMap<Integer, Boolean>>> out = new HashMap<>();
    // [FU1 NEW] the same histories, indexed from the followee's side: followee -> follower -> history
    private final Map<Integer, Map<Integer, TreeMap<Integer, Boolean>>> in = new HashMap<>();
    private int snapshots = 0;                                       // = current working version

    public SocialNetwork() {}

    public void follow(int followerId, int followeeId) { set(followerId, followeeId, true); }

    public void unfollow(int followerId, int followeeId) { set(followerId, followeeId, false); }

    public int createSnapshot() { return snapshots++; }

    public boolean isFollowing(int followerId, int followeeId, int snapId) {
        if (snapId < 0 || snapId >= snapshots) return false;        // that snapshot doesn't exist (yet)
        return at(out.getOrDefault(followerId, Map.of()).get(followeeId), snapId);
    }

    /** [FU1 NEW] Users following userId at snapId (any order). */
    public List<Integer> getFollowers(int userId, int snapId) { return connected(in.get(userId), snapId); }

    /** [FU1 NEW] Users userId follows at snapId (any order). */
    public List<Integer> getFollowees(int userId, int snapId) { return connected(out.get(userId), snapId); }

    /** [FU1 NEW] The other ends whose edge was on at snapId. */
    private List<Integer> connected(Map<Integer, TreeMap<Integer, Boolean>> edges, int snapId) {
        List<Integer> res = new ArrayList<>();
        if (edges == null || snapId < 0 || snapId >= snapshots) return res;
        for (Map.Entry<Integer, TreeMap<Integer, Boolean>> e : edges.entrySet())
            if (at(e.getValue(), snapId)) res.add(e.getKey());
        return res;
    }

    private void set(int followerId, int followeeId, boolean following) {
        TreeMap<Integer, Boolean> history = out.computeIfAbsent(followerId, k -> new HashMap<>())
                .computeIfAbsent(followeeId, k -> new TreeMap<>());
        history.put(snapshots, following);                           // several changes before a snapshot: last wins
        in.computeIfAbsent(followeeId, k -> new HashMap<>()).put(followerId, history);   // [FU1 NEW] shared, not copied
    }

    /** The edge's state as of snapshot snapId (false if it never existed by then). */
    private static boolean at(TreeMap<Integer, Boolean> history, int snapId) {
        if (history == null) return false;
        Map.Entry<Integer, Boolean> e = history.floorEntry(snapId);
        return e != null && e.getValue();
    }
}
