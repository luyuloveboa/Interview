package socialgraph;

import java.lang.reflect.Method;
import java.util.*;
import testutil.Check;

public class SocialGraphTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        base();
        fu1();
        fu2();
        randomVsReference();
    }

    static List<Integer> L(Integer... v) { return new ArrayList<>(Arrays.asList(v)); }

    static void base() {
        Check.section("Social graph: base (isFollowing at a snapshot)");
        steps("ex", new socialgraph.base.SocialNetwork(), new Object[][]{
                {"follow", 1, 2, null},
                {"follow", 2, 1, null},
                {"createSnapshot", 0},
                {"unfollow", 1, 2, null},
                {"isFollowing", 1, 2, 0, true},
                {"isFollowing", 2, 1, 0, true},
                {"isFollowing", 1, 2, 1, false},
        });
        steps("edge", new socialgraph.base.SocialNetwork(), new Object[][]{
                {"isFollowing", 1, 2, 0, false},                                    // no snapshot yet
                {"createSnapshot", 0},                                              // empty snapshot
                {"follow", 1, 2, null},
                {"isFollowing", 1, 2, 0, false},                                    // happened after snapshot 0
                {"isFollowing", 1, 2, 1, false},                                    // snapshot 1 not created yet
                {"createSnapshot", 1},
                {"isFollowing", 1, 2, 1, true},
                {"isFollowing", 2, 1, 1, false},                                    // direction matters
                {"unfollow", 1, 2, null},
                {"follow", 1, 2, null},                                             // several changes: last wins
                {"unfollow", 1, 2, null},
                {"createSnapshot", 2},
                {"createSnapshot", 3},                                              // nothing changed in between
                {"isFollowing", 1, 2, 2, false},
                {"isFollowing", 1, 2, 3, false},
                {"isFollowing", 1, 2, 1, true},                                     // old snapshots untouched
                {"unfollow", 5, 6, null},                                           // unfollow without a follow
                {"createSnapshot", 4},
                {"isFollowing", 5, 6, 4, false},
                {"isFollowing", 1, 2, -1, false},
        });
        Check.eq("5000 snapshots, one edge toggled each time", () -> {
            socialgraph.base.SocialNetwork sn = new socialgraph.base.SocialNetwork();
            for (int i = 0; i < 5000; i++) {
                if (i % 2 == 0) sn.follow(7, 8); else sn.unfollow(7, 8);
                sn.createSnapshot();
            }
            return sn.isFollowing(7, 8, 0) + " " + sn.isFollowing(7, 8, 4999) + " " + sn.isFollowing(7, 8, 2500);
        }, "true false true");
    }

    static void fu1() {
        Check.section("Social graph: FU1 (followers / followees at a snapshot)");
        steps("ex", new socialgraph.fu1.SocialNetwork(), new Object[][]{
                {"follow", 1, 2, null},
                {"follow", 3, 2, null},
                {"createSnapshot", 0},
                {"getFollowers", 2, 0, L(1, 3)},
                {"getFollowees", 1, 0, L(2)},
        });
        steps("edge", new socialgraph.fu1.SocialNetwork(), new Object[][]{
                {"getFollowers", 1, 0, L()},                                        // no snapshot yet
                {"follow", 1, 2, null},
                {"follow", 1, 3, null},
                {"follow", 4, 1, null},
                {"createSnapshot", 0},
                {"unfollow", 1, 2, null},
                {"follow", 5, 1, null},
                {"createSnapshot", 1},
                {"getFollowees", 1, 0, L(2, 3)},
                {"getFollowees", 1, 1, L(3)},
                {"getFollowers", 1, 0, L(4)},
                {"getFollowers", 1, 1, L(4, 5)},
                {"getFollowers", 2, 1, L()},                                        // had a follower before
                {"getFollowees", 99, 1, L()},                                       // unknown user
                {"getFollowees", 1, 2, L()},                                        // snapshot 2 not created
                {"isFollowing", 1, 2, 0, true},                                     // base behaviour unchanged
        });
    }

    static void fu2() {
        Check.section("Social graph: FU2 (recommendUsers)");
        steps("ex", new socialgraph.fu2.SocialNetwork(), new Object[][]{
                {"follow", 1, 2, null},
                {"follow", 1, 3, null},
                {"follow", 2, 4, null},
                {"follow", 3, 4, null},
                {"createSnapshot", 0},
                {"recommendUsers", 1, 0, 1, L(4)},
        });
        steps("edge", new socialgraph.fu2.SocialNetwork(), new Object[][]{
                {"follow", 1, 2, null},
                {"follow", 1, 3, null},
                {"follow", 2, 1, null},                                             // back to the user: excluded
                {"follow", 2, 3, null},                                             // already followed: excluded
                {"follow", 2, 9, null},
                {"follow", 3, 9, null},
                {"follow", 2, 5, null},
                {"follow", 3, 6, null},
                {"follow", 4, 7, null},                                             // 4 is not followed by 1
                {"createSnapshot", 0},
                {"recommendUsers", 1, 0, 10, L(9, 5, 6)},                           // 9 scores 2; 5 and 6 tie on 1
                {"recommendUsers", 1, 0, 2, L(9, 5)},
                {"recommendUsers", 4, 0, 5, L()},                                   // 7 follows nobody
                {"recommendUsers", 8, 0, 5, L()},                                   // user follows nobody
                {"unfollow", 1, 3, null},
                {"follow", 1, 9, null},
                {"createSnapshot", 1},
                {"recommendUsers", 1, 1, 10, L(3, 5)},                              // 3 is no longer followed
                {"recommendUsers", 1, 0, 10, L(9, 5, 6)},                           // snapshot 0 unchanged
                {"recommendUsers", 1, 5, 10, L()},                                  // snapshot doesn't exist
        });
    }

    static void steps(String label, Object target, Object[][] steps) {
        for (Object[] s : steps) {
            Object[] args = Arrays.copyOfRange(s, 1, s.length - 1);
            boolean anyOrder = s[0].equals("getFollowers") || s[0].equals("getFollowees");
            Check.eq(label + ": " + s[0] + Arrays.deepToString(args), () -> norm(call(target, (String) s[0], args), anyOrder), norm(s[s.length - 1], anyOrder));
        }
    }

    @SuppressWarnings("unchecked")
    static Object norm(Object v, boolean anyOrder) {
        if (!anyOrder || !(v instanceof List)) return v;
        List<Integer> l = new ArrayList<>((List<Integer>) v);
        Collections.sort(l);
        return l;
    }

    static Object call(Object target, String method, Object[] args) {
        for (Method m : target.getClass().getMethods()) {
            if (m.getName().equals(method) && m.getParameterCount() == args.length) {
                try {
                    return m.invoke(target, args);
                } catch (java.lang.reflect.InvocationTargetException e) {
                    throw e.getCause() instanceof RuntimeException ? (RuntimeException) e.getCause() : new RuntimeException(e.getCause());
                } catch (IllegalAccessException e) {
                    throw new RuntimeException(e);
                }
            }
        }
        throw new IllegalArgumentException("no method " + method + "/" + args.length + " on " + target.getClass().getName());
    }

    /** Naive reference: a full copy of the edge set at every snapshot. */
    public static class Ref {
        final Set<List<Integer>> edges = new HashSet<>();
        final List<Set<List<Integer>>> snaps = new ArrayList<>();
        public void follow(int a, int b) { edges.add(List.of(a, b)); }
        public void unfollow(int a, int b) { edges.remove(List.of(a, b)); }
        public int createSnapshot() { snaps.add(new HashSet<>(edges)); return snaps.size() - 1; }
        Set<List<Integer>> at(int s) { return s >= 0 && s < snaps.size() ? snaps.get(s) : Set.of(); }
        public boolean isFollowing(int a, int b, int s) { return at(s).contains(List.of(a, b)); }
        public List<Integer> getFollowers(int u, int s) { List<Integer> r = new ArrayList<>(); for (List<Integer> e : at(s)) if (e.get(1) == u) r.add(e.get(0)); return r; }
        public List<Integer> getFollowees(int u, int s) { List<Integer> r = new ArrayList<>(); for (List<Integer> e : at(s)) if (e.get(0) == u) r.add(e.get(1)); return r; }
        public List<Integer> recommendUsers(int u, int s, int k) {
            Set<List<Integer>> g = at(s);
            Map<Integer, Integer> score = new TreeMap<>();
            for (List<Integer> e1 : g) if (e1.get(0) == u)
                for (List<Integer> e2 : g) if (e2.get(0).equals(e1.get(1))) {
                    int c = e2.get(1);
                    if (c != u && !g.contains(List.of(u, c))) score.merge(c, 1, Integer::sum);
                }
            List<Integer> r = new ArrayList<>(score.keySet());
            r.sort((x, y) -> !score.get(x).equals(score.get(y)) ? score.get(y) - score.get(x) : x - y);
            return new ArrayList<>(r.subList(0, Math.min(k, r.size())));
        }
    }

    static void randomVsReference() {
        Check.section("Social graph: random operation streams vs reference");
        String[][] ops = {
                {"follow", "follow", "unfollow", "createSnapshot", "isFollowing", "isFollowing"},
                {"follow", "follow", "unfollow", "createSnapshot", "isFollowing", "getFollowers", "getFollowees"},
                {"follow", "follow", "unfollow", "createSnapshot", "isFollowing", "getFollowers", "getFollowees", "recommendUsers", "recommendUsers"},
        };
        String[] names = {"base", "FU1", "FU2"};
        Random rnd = new Random(91);
        int cases = 800;
        for (int v = 0; v < 3; v++) {
            int mismatches = 0;
            String first = null;
            for (int it = 0; it < cases; it++) {
                Object sn = v == 0 ? new socialgraph.base.SocialNetwork() : v == 1 ? new socialgraph.fu1.SocialNetwork() : new socialgraph.fu2.SocialNetwork();
                Ref ref = new Ref();
                StringBuilder log = new StringBuilder();
                for (int step = 0; step < 50; step++) {
                    String op = ops[v][rnd.nextInt(ops[v].length)];
                    int a = 1 + rnd.nextInt(5), b = 1 + rnd.nextInt(5), s = rnd.nextInt(ref.snaps.size() + 2) - 1;
                    Object[] args;
                    switch (op) {
                        case "follow": case "unfollow": args = new Object[]{a, b}; break;
                        case "createSnapshot": args = new Object[0]; break;
                        case "isFollowing": args = new Object[]{a, b, s}; break;
                        case "recommendUsers": args = new Object[]{a, s, 1 + rnd.nextInt(4)}; break;
                        default: args = new Object[]{a, s};
                    }
                    boolean anyOrder = op.equals("getFollowers") || op.equals("getFollowees");
                    Object exp = norm(call(ref, op, args), anyOrder);
                    log.append("  ").append(op).append(Arrays.toString(args)).append(" -> expected ").append(exp).append('\n');
                    Object[] fa = args;
                    Check.Outcome got = Check.attempt(() -> norm(call(sn, op, fa), anyOrder));
                    if (!got.matches(exp)) {
                        if (mismatches++ == 0) first = log + "  got: " + got;
                        break;
                    }
                }
            }
            String name = names[v] + ": random operation streams";
            if (mismatches == 0) Check.eq(name, 0, 0);
            else Check.fail(name, mismatches + " of " + cases + " random streams went wrong. First one:\n" + first);
        }
    }
}
