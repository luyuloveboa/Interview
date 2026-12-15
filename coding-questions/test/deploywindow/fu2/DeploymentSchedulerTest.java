package deploywindow.fu2;

import deploywindow.Brute;
import testutil.Check;
import java.util.*;
import static deploywindow.DeployWindowSuite.thrown;

public final class DeploymentSchedulerTest {
    public static void main(String[] args) { run(); }

    static DeploymentScheduler make(int[]... allowed) { return new DeploymentScheduler(List.of(allowed)); }

    public static void run() {
        Check.section("Deployment window FU2 (live freezes, earliest query)");
        Check.eq("fu2: earliest start at or after t", () -> Arrays.toString(make(new int[]{100, 199}, new int[]{300, 399}).earliest(150, 1)), "[300, 399]");
        Check.eq("fu2: query wraps to next week", () -> Arrays.toString(make(new int[]{100, 199}, new int[]{300, 399}).earliest(500, 1)), "[100, 199]");
        Check.eq("fu2: skips too-short windows", () -> Arrays.toString(make(new int[]{0, 9}, new int[]{20, 99}, new int[]{200, 209}).earliest(0, 50)), "[20, 99]");
        Check.eq("fu2: nothing long enough -> null", () -> make(new int[]{0, 9}).earliest(0, 11), null);
        Check.eq("fu2: empty schedule -> null", () -> make().earliest(0, 1), null);
        Check.eq("fu2: freeze added splits window", () -> {
            DeploymentScheduler s = make(new int[]{0, 999});
            s.addFreeze("f", 400, 599);
            return Arrays.deepToString(s.windows()) + " " + Arrays.toString(s.earliest(1, 1));
        }, "[[0, 399], [600, 999]] [600, 999]");
        Check.eq("fu2: freeze removed restores window", () -> {
            DeploymentScheduler s = make(new int[]{0, 999});
            s.addFreeze("f", 400, 599);
            s.earliest(0, 1);
            boolean r = s.removeFreeze("f");
            return r + " " + Arrays.deepToString(s.windows());
        }, "true [[0, 999]]");
        Check.eq("fu2: remove unknown freeze", () -> make(new int[]{0, 9}).removeFreeze("x"), false);
        Check.eq("fu2: duplicate freeze id rejected", () -> thrown(() -> {
            DeploymentScheduler s = make();
            s.addFreeze("f", 1, 2);
            s.addFreeze("f", 3, 4);
        }), "IllegalArgumentException");
        Check.eq("fu2: joined across week end", () -> Arrays.deepToString(make(new int[]{10000, 50}, new int[]{60, 70}).windows()), "[[60, 70], [10000, 50]]");
        Check.eq("fu2: wrapped window found from t after its start", () -> Arrays.toString(make(new int[]{10000, 50}, new int[]{60, 70}).earliest(9000, 100)), "[10000, 50]");
        Check.eq("fu2: overlapping freezes, one removed", () -> {
            DeploymentScheduler s = make(new int[]{0, 99});
            s.addFreeze("a", 10, 30);
            s.addFreeze("b", 20, 40);
            s.removeFreeze("a");
            return Arrays.deepToString(s.windows());
        }, "[[0, 19], [41, 99]]");
        Check.eq("fu2: m = 0 takes the next window", () -> Arrays.toString(make(new int[]{5, 5}).earliest(0, 0)), "[5, 5]");
        Check.eq("fu2: negative m rejected", () -> thrown(() -> make().earliest(0, -1)), "IllegalArgumentException");
        Check.eq("fu2: bad minute rejected", () -> thrown(() -> make().earliest(10080, 1)), "IllegalArgumentException");
        Check.eq("fu2: bad window rejected", () -> thrown(() -> make(new int[]{0, 10080})), "IllegalArgumentException");
        Check.eq("fu2: random against brute force", DeploymentSchedulerTest::random, "ok");
    }

    static String random() {
        Random rnd = new Random(23);
        int W = Brute.WEEK;
        for (int iter = 0; iter < 150; iter++) {
            List<int[]> allowed = new ArrayList<>();
            boolean many = rnd.nextBoolean();
            for (int i = rnd.nextInt(many ? 200 : 8); i > 0; i--) {
                int s = rnd.nextInt(W);
                allowed.add(new int[]{s, rnd.nextInt(4) == 0 ? rnd.nextInt(W) : (s + rnd.nextInt(many ? 60 : 2500)) % W});
            }
            DeploymentScheduler sched = new DeploymentScheduler(allowed);
            Map<String, int[]> freezes = new HashMap<>();
            for (int step = 0; step < 25; step++) {
                int op = rnd.nextInt(3);
                if (op == 0) {
                    String id = "f" + rnd.nextInt(6);
                    int s = rnd.nextInt(W), e = (s + rnd.nextInt(1500)) % W;
                    if (!freezes.containsKey(id)) { freezes.put(id, new int[]{s, e}); sched.addFreeze(id, s, e); }
                } else if (op == 1) {
                    String id = "f" + rnd.nextInt(6);
                    if ((freezes.remove(id) != null) != sched.removeFreeze(id)) return "remove result differs";
                } else {
                    boolean[] c = new boolean[W];
                    for (int[] a : allowed) Brute.paint(c, a[0], a[1], true);
                    for (int[] f : freezes.values()) Brute.paint(c, f[0], f[1], false);
                    List<int[]> runs = Brute.cyclicRuns(c);
                    int t = rnd.nextInt(W), m = rnd.nextInt(many ? 80 : 2000);
                    int[] want = null;
                    int best = Integer.MAX_VALUE;
                    for (int[] r : runs) {
                        int d = Math.floorMod(r[0] - t, W);
                        if (Brute.length(r) >= m && d < best) { best = d; want = r; }
                    }
                    String ws = Brute.show(runs), gs = Arrays.deepToString(sched.windows());
                    if (!ws.equals(gs)) return "windows differ: want " + ws + " got " + gs;
                    if (!Arrays.toString(want).equals(Arrays.toString(sched.earliest(t, m))))
                        return "earliest(" + t + "," + m + ") want " + Arrays.toString(want) + " got " + Arrays.toString(sched.earliest(t, m));
                }
            }
        }
        return "ok";
    }
}
