package versioncheck;

import java.util.*;
import testutil.Check;

public class VersionCheckTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        base();
        fu1();
        randomHierarchical();
    }

    static class Checker implements VersionChecker {
        final Set<String> supported;
        int calls = 0;
        Checker(Collection<String> s) { supported = new HashSet<>(s); }
        public boolean isSupported(String v) { calls++; return supported.contains(v); }
    }

    /** Everything from `first` on is supported (base problem). */
    static Checker from(List<String> versions, String first) {
        return new Checker(versions.subList(versions.indexOf(first), versions.size()));
    }

    static String base(List<String> versions, Checker c) {
        return new versioncheck.base.Solution(c).findEarliestSupported(versions) + " in " + c.calls + " calls";
    }

    static String fu(List<String> versions, Checker c) {
        return new versioncheck.fu1.Solution(c).findEarliestSupported(versions) + " in " + c.calls + " calls";
    }

    static int ceilLog2(int n) { return n <= 1 ? 0 : 32 - Integer.numberOfLeadingZeros(n - 1); }

    static void base() {
        Check.section("Version check: base (monotonic)");
        List<String> ex = List.of("101.1.2", "101.1.3", "101.2.1", "102.0.1", "103.3.2", "103.3.3");
        Check.eq("ex", () -> base(ex, from(ex, "103.3.2")), "103.3.2 in 3 calls");
        Check.eq("single version: no calls needed", () -> base(List.of("1.0.0"), new Checker(List.of("1.0.0"))), "1.0.0 in 0 calls");
        Check.eq("first version supported", () -> base(ex, from(ex, "101.1.2")).split(" ")[0], "101.1.2");
        Check.eq("only the last version supported", () -> base(ex, from(ex, "103.3.3")).split(" ")[0], "103.3.3");
        Check.eq("two versions", () -> base(List.of("1.0.0", "2.0.0"), new Checker(List.of("2.0.0"))), "2.0.0 in 1 calls");
        Check.eq("versions with big numbers", () -> base(List.of("99999.0.0", "100000.99999.100000"), new Checker(List.of("99999.0.0", "100000.99999.100000"))).split(" ")[0], "99999.0.0");
        for (int n : new int[]{7, 1000, 100_000}) {
            Check.eq(n + " versions: every answer position within ceil(log2 n) calls", () -> {
                List<String> v = new ArrayList<>();
                for (int i = 0; i < n; i++) v.add(i / 1000 + "." + i % 1000 / 10 + "." + i % 10);
                Random r = new Random(n);
                for (int t = 0; t < 200; t++) {
                    String first = v.get(r.nextInt(n));
                    Checker c = from(v, first);
                    String got = new versioncheck.base.Solution(c).findEarliestSupported(v);
                    if (!got.equals(first)) return "wrong: " + got + " vs " + first;
                    if (c.calls > ceilLog2(n)) return c.calls + " calls";
                }
                return "ok";
            }, "ok");
        }
        Check.eq("never calls isSupported on the last version", () -> {
            List<String> v = List.of("1.0.0", "1.0.1", "1.0.2", "1.0.3");
            Checker c = new Checker(List.of("1.0.3")) {
                @Override public boolean isSupported(String s) { if (s.equals("1.0.3")) throw new IllegalStateException("asked about the last one"); return super.isSupported(s); }
            };
            return new versioncheck.base.Solution(c).findEarliestSupported(v);
        }, "1.0.3");
    }

    static void fu1() {
        Check.section("Version check: FU1 (hierarchical monotonicity)");
        List<String> ex = List.of("1.0.0", "1.0.1", "1.0.2", "1.0.3", "1.1.0", "2.0.0");
        Check.eq("ex", () -> fu(ex, new Checker(List.of("1.0.1", "1.0.2", "1.0.3", "1.1.0", "2.0.0"))).split(" ")[0], "1.0.1");
        Check.eq("ex: few calls", () -> {
            Checker c = new Checker(List.of("1.0.1", "1.0.2", "1.0.3", "1.1.0", "2.0.0"));
            new versioncheck.fu1.Solution(c).findEarliestSupported(ex);
            return c.calls <= 1 + 1 + 2;
        }, true);
        List<String> v = List.of("1.0.0", "1.0.1", "1.1.0", "1.1.1", "2.0.0", "2.0.1", "2.1.0", "3.0.0");
        Check.eq("not globally monotonic: earlier minor without support", () ->
                fu(v, new Checker(List.of("1.1.1", "2.0.1", "2.1.0", "3.0.0"))).split(" ")[0], "1.1.1");
        Check.eq("a later major may have an unsupported first version", () ->
                fu(v, new Checker(List.of("2.0.1", "2.1.0", "3.0.0"))).split(" ")[0], "2.0.1");
        Check.eq("only the last major: one call (to the middle major)", () -> fu(v, new Checker(List.of("3.0.0"))), "3.0.0 in 1 calls");
        Check.eq("first version supported", () -> fu(v, new Checker(v)).split(" ")[0], "1.0.0");
        Check.eq("single version", () -> fu(List.of("5.5.5"), new Checker(List.of("5.5.5"))), "5.5.5 in 0 calls");
        Check.eq("one major, many minors", () -> {
            List<String> w = new ArrayList<>();
            for (int mi = 0; mi < 50; mi++) for (int pa = 0; pa < 3; pa++) w.add("7." + mi + "." + pa);
            List<String> sup = new ArrayList<>();
            for (int mi = 20; mi < 50; mi++) for (int pa = mi == 20 ? 2 : 1; pa < 3; pa++) sup.add("7." + mi + "." + pa);
            return fu(w, new Checker(sup)).split(" ")[0];
        }, "7.20.2");
        Check.eq("multi-digit numbers group correctly (1.10 vs 1.1)", () -> {
            List<String> w = List.of("1.1.0", "1.1.1", "1.10.0", "1.10.1", "10.0.0");
            return fu(w, new Checker(List.of("1.10.1", "10.0.0"))).split(" ")[0];
        }, "1.10.1");
        Check.eq("calls = ceil(log2 majors) + ceil(log2 minors) + ceil(log2 patches) at most", () -> {
            List<String> w = new ArrayList<>();
            for (int ma = 0; ma < 30; ma++) for (int mi = 0; mi < 30; mi++) for (int pa = 0; pa < 30; pa++) w.add(ma + "." + mi + "." + pa);
            List<String> sup = new ArrayList<>();
            for (String s : w) { String[] p = s.split("\\."); int ma = Integer.parseInt(p[0]), mi = Integer.parseInt(p[1]), pa = Integer.parseInt(p[2]);
                if (ma > 12 || (ma == 12 && (mi > 7 || (mi == 7 && pa >= 19)))) sup.add(s); }
            Checker c = new Checker(sup);
            String got = new versioncheck.fu1.Solution(c).findEarliestSupported(w);
            return got + " " + (c.calls <= 3 * ceilLog2(30));
        }, "12.7.19 true");
    }

    /** Random version lists + support sets that follow the hierarchical rule; compared with a linear scan. */
    static void randomHierarchical() {
        Check.section("Version check: random hierarchical support sets");
        Random r = new Random(161);
        int bad = 0, over = 0;
        String first = null;
        for (int it = 0; it < 3000; it++) {
            // build sorted versions
            List<String> v = new ArrayList<>();
            List<int[]> majors = new ArrayList<>();
            int major = r.nextInt(3);
            for (int a = 0, na = 1 + r.nextInt(4); a < na; a++, major += 1 + r.nextInt(3)) {
                int start = v.size(), minor = r.nextInt(3);
                for (int b = 0, nb = 1 + r.nextInt(4); b < nb; b++, minor += 1 + r.nextInt(2))
                    for (int c = 0, nc = 1 + r.nextInt(4), patch = r.nextInt(2); c < nc; c++, patch += 1 + r.nextInt(2)) v.add(major + "." + minor + "." + patch);
                majors.add(new int[]{start, v.size()});
            }
            // support: pick a first major with support; every later major has some support, starting at a random minor,
            // and in every supported minor group, a random suffix of patches
            Set<String> sup = new HashSet<>();
            int firstMajor = r.nextInt(majors.size());
            for (int a = firstMajor; a < majors.size(); a++) {
                List<int[]> minors = versioncheck.fu1.Solution.groups(v, majors.get(a)[0], majors.get(a)[1], 2);
                for (int b = r.nextInt(minors.size()); b < minors.size(); b++) {
                    int[] g = minors.get(b);
                    for (int i = g[0] + r.nextInt(g[1] - g[0]); i < g[1]; i++) sup.add(v.get(i));
                    // sometimes add an isolated extra in a later minor (doesn't break the rule: later groups still have support)
                }
            }
            String expected = null;
            for (String s : v) if (sup.contains(s)) { expected = s; break; }
            Checker c = new Checker(sup);
            String got = new versioncheck.fu1.Solution(c).findEarliestSupported(v);
            int majorsN = majors.size();
            if (!got.equals(expected) && bad++ == 0) first = v + " supported " + new TreeSet<>(sup) + ": expected " + expected + " got " + got;
            if (c.calls > 3 * ceilLog2(Math.max(majorsN, v.size()))) over++;
        }
        if (bad == 0) Check.eq("FU1: random version lists", 0, 0);
        else Check.fail("FU1: random version lists", bad + " wrong. First: " + first);
        Check.eq("FU1: call count stays logarithmic", over, 0);
    }
}
