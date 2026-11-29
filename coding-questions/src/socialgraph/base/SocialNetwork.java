package socialgraph.base;

import java.util.*;

public class SocialNetwork {
    // follower -> followee -> (version -> following?). A change is written under the CURRENT version, i.e. the
    // id the next snapshot will get, so createSnapshot() is O(1) and a query is one floorEntry().
    private final Map<Integer, Map<Integer, TreeMap<Integer, Boolean>>> out = new HashMap<>();
    private int snapshots = 0;                                       // = current working version

    public SocialNetwork() {}

    public void follow(int followerId, int followeeId) { set(followerId, followeeId, true); }

    public void unfollow(int followerId, int followeeId) { set(followerId, followeeId, false); }

    public int createSnapshot() { return snapshots++; }

    public boolean isFollowing(int followerId, int followeeId, int snapId) {
        if (snapId < 0 || snapId >= snapshots) return false;        // that snapshot doesn't exist (yet)
        return at(out.getOrDefault(followerId, Map.of()).get(followeeId), snapId);
    }

    private void set(int followerId, int followeeId, boolean following) {
        out.computeIfAbsent(followerId, k -> new HashMap<>())
           .computeIfAbsent(followeeId, k -> new TreeMap<>())
           .put(snapshots, following);                               // several changes before a snapshot: last wins
    }

    /** The edge's state as of snapshot snapId (false if it never existed by then). */
    private static boolean at(TreeMap<Integer, Boolean> history, int snapId) {
        if (history == null) return false;
        Map.Entry<Integer, Boolean> e = history.floorEntry(snapId);
        return e != null && e.getValue();
    }
}
