package deploywindow.fu1;

import deploywindow.Brute;
import testutil.Check;
import java.util.*;
import static deploywindow.DeployWindowSuite.thrown;

public final class DeploymentWindowsTest {
    public static void main(String[] args) { run(); }

    static String go(String... lines) { return Arrays.deepToString(DeploymentWindows.schedule(List.of(lines))); }

    public static void run() {
        Check.section("Deployment window FU1 (time zones, lead, min length, k)");
        Check.eq("fu1: offset converts to UTC", () -> go("0,0,1,10", "600,700,allowed,60"), "[[540, 640]]");
        Check.eq("fu1: negative offset", () -> go("0,0,1,10", "600,700,allowed,-60"), "[[660, 760]]");
        Check.eq("fu1: freeze in another zone", () -> go("0,0,1,10", "0,999,allowed,0", "160,259,freeze,-240"), "[[0, 399], [500, 999]]");
        Check.eq("fu1: conversion wraps into one window", () -> go("0,0,1,10", "0,59,allowed,60"), "[[10020, 10079]]");
        Check.eq("fu1: windows joined across week end", () -> go("5000,0,1,10", "10000,10079,allowed,0", "0,30,allowed,0"), "[[10000, 30]]");
        Check.eq("fu1: ordered from earliest start, wrapping", () -> go("500,100,1,10", "100,199,allowed,0", "700,799,allowed,0", "400,449,allowed,0"),
            "[[700, 799], [100, 199], [400, 449]]");
        Check.eq("fu1: window open at earliest is dropped", () -> go("150,0,1,10", "100,199,allowed,0", "300,399,allowed,0"),
            "[[300, 399]]");
        Check.eq("fu1: wrapped window open at earliest is dropped", () -> go("10,0,1,10", "10000,59,allowed,0", "300,399,allowed,0"),
            "[[300, 399]]");
        Check.eq("fu1: header line before parameters skipped", () -> go("utc_now,lead,min,k", "0,0,1,10", "5,9,allowed,0"), "[[5, 9]]");
        Check.eq("fu1: non-numeric data line rejected", () -> thrown(() -> go("0,0,1,10", "a,b,allowed,x")), "IllegalArgumentException");
        Check.eq("fu1: min length 0 keeps everything", () -> go("0,0,0,10", "5,5,allowed,0"), "[[5, 5]]");
        Check.eq("fu1: window starting exactly at earliest kept first", () -> go("90,10,1,10", "100,199,allowed,0", "300,399,allowed,0"),
            "[[100, 199], [300, 399]]");
        Check.eq("fu1: min length uses joined window", () -> go("5000,0,50,10", "10050,10079,allowed,0", "0,29,allowed,0", "100,140,allowed,0"),
            "[[10050, 29]]");
        Check.eq("fu1: k caps the result", () -> go("0,0,1,2", "10,19,allowed,0", "30,39,allowed,0", "50,59,allowed,0"), "[[10, 19], [30, 39]]");
        Check.eq("fu1: k = 0", () -> go("0,0,1,0", "10,19,allowed,0"), "[]");
        Check.eq("fu1: whole week allowed", () -> go("5000,0,100,3", "0,10079,allowed,120"), "[[0, 10079]]");
        Check.eq("fu1: lead time past a week wraps", () -> go("0,10180,1,10", "50,59,allowed,0", "150,159,allowed,0"), "[[150, 159], [50, 59]]");
        Check.eq("fu1: missing parameters rejected", () -> thrown(() -> go()), "IllegalArgumentException");
        Check.eq("fu1: missing offset rejected", () -> thrown(() -> go("0,0,1,1", "1,2,allowed")), "IllegalArgumentException");
        Check.eq("fu1: negative k rejected", () -> thrown(() -> go("0,0,1,-1")), "IllegalArgumentException");
        Check.eq("fu1: random against brute force", DeploymentWindowsTest::random, "ok");
    }

    static String random() {
        Random rnd = new Random(11);
        int W = Brute.WEEK;
        for (int iter = 0; iter < 400; iter++) {
            boolean[] allowed = new boolean[W], freeze = new boolean[W];
            int now = rnd.nextInt(W), lead = rnd.nextInt(2 * W), minLen = rnd.nextInt(1500), k = rnd.nextInt(6);
            List<String> lines = new ArrayList<>(List.of(now + "," + lead + "," + minLen + "," + k));
            int n = rnd.nextInt(12);
            for (int i = 0; i < n; i++) {
                int s = rnd.nextInt(W), e = rnd.nextInt(4) == 0 ? rnd.nextInt(W) : Math.min(W - 1, s + rnd.nextInt(3000));
                int off = rnd.nextInt(2 * 840 + 1) - 840;
                boolean a = rnd.nextInt(3) > 0;
                Brute.paint(a ? allowed : freeze, Math.floorMod(s - off, W), Math.floorMod(e - off, W), true);
                lines.add(s + "," + e + "," + (a ? "allowed" : "freeze") + "," + off);
            }
            for (int m = 0; m < W; m++) allowed[m] &= !freeze[m];
            int earliest = (now + lead) % W;
            List<int[]> runs = new ArrayList<>();
            for (int[] r : Brute.cyclicRuns(allowed)) {
                boolean open = Brute.length(r) < W && r[0] != earliest && Math.floorMod(earliest - r[0], W) < Brute.length(r);
                if (Brute.length(r) >= minLen && !open) runs.add(r);
            }
            runs.sort(Comparator.comparingInt(r -> Math.floorMod(r[0] - earliest, W)));
            String want = Brute.show(runs.subList(0, Math.min(k, runs.size())));
            String got = Arrays.deepToString(DeploymentWindows.schedule(lines));
            if (!want.equals(got)) return "mismatch on " + lines + "\nwant " + want + "\ngot  " + got;
        }
        return "ok";
    }
}
