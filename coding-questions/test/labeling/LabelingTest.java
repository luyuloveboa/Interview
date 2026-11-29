package labeling;

import java.util.*;
import testutil.Check;

public class LabelingTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        base();
        fu1();
    }

    /** "" if the schedule meets the base rules, else what's wrong. */
    static String validate(List<List<String>> s, int T, int M, int H, int k, boolean prefixBalanced) {
        Map<String, Integer> perHuman = new HashMap<>();
        Set<String> humanTask = new HashSet<>();
        Map<String, int[]> taskModel = new HashMap<>(), humanModel = new HashMap<>();
        for (int x = 0; x < s.size(); x++) {
            List<String> a = s.get(x);
            if (a.size() != 3) return "assignment " + x + " has " + a.size() + " fields";
            int t = id(a.get(0), "t"), m = id(a.get(1), "m"), h = id(a.get(2), "h");
            if (t < 1 || t > T || m < 1 || m > M || h < 1 || h > H) return "assignment " + a + " uses an invalid id";
            if (!humanTask.add(h + ":" + t)) return "human h" + h + " annotates t" + t + " twice";
            perHuman.merge("h" + h, 1, Integer::sum);
            if (prefixBalanced) {
                int[] tm = taskModel.computeIfAbsent("t" + t, z -> new int[M]), hm = humanModel.computeIfAbsent("h" + h, z -> new int[M]);
                tm[m - 1]++;
                hm[m - 1]++;
                if (spread(tm) > 1) return "prefix " + (x + 1) + ": task t" + t + " model counts " + Arrays.toString(tm);
                if (spread(hm) > 1) return "prefix " + (x + 1) + ": human h" + h + " model counts " + Arrays.toString(hm);
            }
        }
        for (int h = 1; h <= H; h++) if (perHuman.getOrDefault("h" + h, 0) < k) return "h" + h + " has fewer than " + k + " assignments";
        return "";
    }

    static int spread(int[] c) { return Arrays.stream(c).max().getAsInt() - Arrays.stream(c).min().getAsInt(); }

    static int id(String s, String prefix) {
        if (!s.startsWith(prefix)) return -1;
        try { return Integer.parseInt(s.substring(1)); } catch (NumberFormatException e) { return -1; }
    }

    static void b(String name, int T, int M, int H, int k) {
        Check.eq(name + " (" + T + "," + M + "," + H + "," + k + ")", () -> validate(new labeling.base.Scheduler().schedule(T, M, H, k), T, M, H, k, false), "");
    }

    static void f(String name, int T, int M, int H, int k) {
        Check.eq(name + " (" + T + "," + M + "," + H + "," + k + ")", () -> validate(new labeling.fu1.Scheduler().schedule(T, M, H, k), T, M, H, k, true), "");
    }

    static void base() {
        Check.section("Data labeling: base");
        b("ex1", 3, 1, 2, 2);
        b("ex2", 1, 1, 1, 1);
        b("ex3", 2, 3, 3, 2);
        Check.eq("k = 0: the empty schedule", () -> new labeling.base.Scheduler().schedule(5, 5, 5, 0), List.of());
        b("k = totalTask: every human does every task", 4, 2, 3, 4);
        b("more humans than tasks", 2, 1, 10, 2);
        b("one task, many humans", 1, 3, 7, 1);
        b("largest input", 100, 100, 100, 100);
        Check.eq("exactly k per human (no wasted assignments)", () -> new labeling.base.Scheduler().schedule(5, 2, 4, 3).size(), 12);
        Check.eq("every (T, M, H, k) up to 12", () -> {
            for (int T = 1; T <= 12; T++) for (int M = 1; M <= 12; M++) for (int H = 1; H <= 12; H++) for (int k = 0; k <= T; k++) {
                String err = validate(new labeling.base.Scheduler().schedule(T, M, H, k), T, M, H, k, false);
                if (!err.isEmpty()) return "(" + T + "," + M + "," + H + "," + k + "): " + err;
            }
            return "ok";
        }, "ok");
    }

    static void fu1() {
        Check.section("Data labeling: FU1 (prefix-balanced)");
        f("ex1", 3, 2, 4, 2);
        f("ex2", 1, 1, 1, 1);
        f("ex3", 3, 1, 3, 2);
        Check.eq("ex3 matches the sample output exactly", () -> new labeling.fu1.Scheduler().schedule(3, 1, 3, 2), List.of(
                List.of("t1", "m1", "h1"), List.of("t1", "m1", "h2"), List.of("t1", "m1", "h3"),
                List.of("t2", "m1", "h1"), List.of("t2", "m1", "h2"), List.of("t2", "m1", "h3")));
        Check.eq("ex1 matches the sample output exactly", () -> new labeling.fu1.Scheduler().schedule(3, 2, 4, 2), List.of(
                List.of("t1", "m1", "h1"), List.of("t1", "m2", "h2"), List.of("t1", "m1", "h3"), List.of("t1", "m2", "h4"),
                List.of("t2", "m2", "h1"), List.of("t2", "m1", "h2"), List.of("t2", "m2", "h3"), List.of("t2", "m1", "h4")));
        f("more models than humans", 3, 7, 2, 3);
        f("more models than tasks", 2, 10, 10, 2);
        f("one model", 10, 1, 10, 10);
        Check.eq("k = 0: the empty schedule", () -> new labeling.fu1.Scheduler().schedule(3, 3, 3, 0), List.of());
        Check.eq("every (T, M, H, k) up to 10, every prefix checked", () -> {
            for (int T = 1; T <= 10; T++) for (int M = 1; M <= 10; M++) for (int H = 1; H <= 10; H++) for (int k = 0; k <= T; k++) {
                String err = validate(new labeling.fu1.Scheduler().schedule(T, M, H, k), T, M, H, k, true);
                if (!err.isEmpty()) return "(" + T + "," + M + "," + H + "," + k + "): " + err;
            }
            return "ok";
        }, "ok");
        Check.eq("the validator catches an unbalanced schedule", () -> validate(List.of(List.of("t1", "m1", "h1"), List.of("t2", "m1", "h1")), 2, 2, 1, 2, true).isEmpty(), false);
    }
}
