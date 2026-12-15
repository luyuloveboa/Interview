package deploywindow;

import java.util.*;

/** Minute-by-minute painting over the 10080-minute week, used by the randomized tests. */
public final class Brute {
    private Brute() {}

    public static final int WEEK = 10080;

    public static void paint(boolean[] cells, int start, int end, boolean value) {
        for (int m = start; ; m = (m + 1) % WEEK) {
            cells[m] = value;
            if (m == end) break;
        }
    }

    /** Runs inside the week (split at 10079/0). */
    public static List<int[]> linearRuns(boolean[] c) {
        List<int[]> out = new ArrayList<>();
        for (int m = 0; m < WEEK; m++) {
            if (!c[m] || (m > 0 && c[m - 1])) continue;
            int e = m;
            while (e + 1 < WEEK && c[e + 1]) e++;
            out.add(new int[]{m, e});
        }
        return out;
    }

    /** Runs on the cycle, sorted by start; all-true gives [0, 10079]. */
    public static List<int[]> cyclicRuns(boolean[] c) {
        List<int[]> out = new ArrayList<>();
        boolean all = true;
        for (boolean b : c) all &= b;
        if (all) { out.add(new int[]{0, WEEK - 1}); return out; }
        for (int m = 0; m < WEEK; m++) {
            if (!c[m] || c[(m + WEEK - 1) % WEEK]) continue;
            int e = m;
            while (c[(e + 1) % WEEK]) e = (e + 1) % WEEK;
            out.add(new int[]{m, e});
        }
        return out;
    }

    public static int length(int[] w) {
        return w[0] <= w[1] ? w[1] - w[0] + 1 : WEEK - w[0] + w[1] + 1;
    }

    public static String show(List<int[]> ws) {
        return Arrays.deepToString(ws.toArray(new int[0][]));
    }
}
