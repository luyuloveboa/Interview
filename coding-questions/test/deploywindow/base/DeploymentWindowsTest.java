package deploywindow.base;

import deploywindow.Brute;
import testutil.Check;
import java.util.*;
import static deploywindow.DeployWindowSuite.thrown;

public final class DeploymentWindowsTest {
    public static void main(String[] args) { run(); }

    static String go(String... lines) { return Arrays.deepToString(DeploymentWindows.allowedMinusFreeze(List.of(lines))); }

    public static void run() {
        Check.section("Deployment window base");
        Check.eq("base: freeze splits a window", () -> go("0,100,allowed", "40,59,freeze"), "[[0, 39], [60, 100]]");
        Check.eq("base: partial overlap left and right", () -> go("100,200,allowed", "50,120,freeze", "180,300,freeze"), "[[121, 179]]");
        Check.eq("base: freeze contains window", () -> go("100,200,allowed", "0,500,freeze"), "[]");
        Check.eq("base: one freeze spans several windows", () -> go("0,10,allowed", "20,30,allowed", "40,50,allowed", "5,45,freeze"), "[[0, 4], [46, 50]]");
        Check.eq("base: overlapping allowed merged", () -> go("0,10,allowed", "5,20,allowed", "21,25,allowed"), "[[0, 25]]");
        Check.eq("base: touching freeze ends", () -> go("0,10,allowed", "0,0,freeze", "10,10,freeze"), "[[1, 9]]");
        Check.eq("base: header and blank lines skipped", () -> go("start,end,type", "", "  ", "7,9,ALLOWED"), "[[7, 9]]");
        Check.eq("base: wrapped window split at week end", () -> go("10000,20,allowed"), "[[0, 20], [10000, 10079]]");
        Check.eq("base: wrapped freeze", () -> go("0,10079,allowed", "10070,9,freeze"), "[[10, 10069]]");
        Check.eq("base: no allowed windows", () -> go("1,5,freeze"), "[]");
        Check.eq("base: single minute", () -> go("5,5,allowed"), "[[5, 5]]");
        Check.eq("base: minute 10080 rejected", () -> thrown(() -> go("0,10080,allowed")), "IllegalArgumentException");
        Check.eq("base: bad type rejected", () -> thrown(() -> go("0,1,open")), "IllegalArgumentException");
        Check.eq("base: missing field rejected", () -> thrown(() -> go("0,1")), "IllegalArgumentException");
        Check.eq("base: malformed first data line not taken as header", () -> thrown(() -> go("x5,10,allowed")), "IllegalArgumentException");
        Check.eq("base: second header rejected", () -> thrown(() -> go("start,end,type", "a,b,allowed")), "IllegalArgumentException");
        Check.eq("base: random against brute force", DeploymentWindowsTest::random, "ok");
    }

    static String random() {
        Random rnd = new Random(3);
        for (int iter = 0; iter < 400; iter++) {
            boolean[] allowed = new boolean[Brute.WEEK], freeze = new boolean[Brute.WEEK];
            List<String> lines = new ArrayList<>();
            int n = rnd.nextInt(12);
            for (int i = 0; i < n; i++) {
                int s = rnd.nextInt(Brute.WEEK), e = rnd.nextInt(5) == 0 ? rnd.nextInt(Brute.WEEK) : Math.min(Brute.WEEK - 1, s + rnd.nextInt(2000));
                boolean a = rnd.nextBoolean();
                Brute.paint(a ? allowed : freeze, s, e, true);
                lines.add(s + "," + e + "," + (a ? "allowed" : "freeze"));
            }
            for (int m = 0; m < Brute.WEEK; m++) allowed[m] &= !freeze[m];
            String want = Brute.show(Brute.linearRuns(allowed));
            String got = Arrays.deepToString(DeploymentWindows.allowedMinusFreeze(lines));
            if (!want.equals(got)) return "mismatch on " + lines + "\nwant " + want + "\ngot  " + got;
        }
        return "ok";
    }
}
