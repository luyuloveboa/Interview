package deploywindow.base;

import java.util.*;

/**
 * Deployment window scheduler, part 1: allowed windows minus freeze windows over one week.
 *
 * Time is minute-of-week in [0, 10079]. Records are "start,end,type" with type allowed or
 * freeze. Both ends are inclusive (a window covers minutes start..end, length end - start + 1);
 * start > end means the window runs past the end of the week and continues from minute 0.
 * An optional first line with no numeric field (a column header) and blank lines are skipped;
 * anything else malformed is rejected.
 *
 * Output: the deployable minutes as disjoint [start, end] windows inside the week, sorted by
 * start; touching windows are merged and a window that crosses the week end is split at 10079/0.
 *
 * Normalize each list (split wrapped windows, sort, merge), then subtract with two pointers:
 * O(n log n) for n records.
 */
public final class DeploymentWindows {
    private DeploymentWindows() {}

    public static final int WEEK = 10080;

    public static int[][] allowedMinusFreeze(List<String> csv) {
        List<int[]> allowed = new ArrayList<>(), freeze = new ArrayList<>();
        boolean first = true;
        for (String raw : csv) {
            if (raw == null) throw new IllegalArgumentException("null record");
            String line = raw.trim();
            if (line.isEmpty()) continue;
            String[] f = line.split(",", -1);
            if (first && isHeader(f)) { first = false; continue; }       // column header
            first = false;
            if (f.length != 3) throw bad(raw);
            int start = minute(f[0], raw), end = minute(f[1], raw);
            String type = f[2].trim().toLowerCase(Locale.ROOT);
            if (type.equals("allowed")) addPieces(allowed, start, end);
            else if (type.equals("freeze")) addPieces(freeze, start, end);
            else throw bad(raw);
        }
        return subtract(merge(allowed), merge(freeze)).toArray(new int[0][]);
    }

    /** Adds [start, end], split in two if it wraps past the end of the week. */
    static void addPieces(List<int[]> out, int start, int end) {
        if (start <= end) out.add(new int[]{start, end});
        else { out.add(new int[]{start, WEEK - 1}); out.add(new int[]{0, end}); }
    }

    /** Sorts and merges overlapping or touching windows. */
    static List<int[]> merge(List<int[]> windows) {
        windows.sort(Comparator.comparingInt(w -> w[0]));
        List<int[]> out = new ArrayList<>();
        for (int[] w : windows) {
            int[] last = out.isEmpty() ? null : out.get(out.size() - 1);
            if (last != null && w[0] <= last[1] + 1) last[1] = Math.max(last[1], w[1]);
            else out.add(new int[]{w[0], w[1]});
        }
        return out;
    }

    /** a minus f, both sorted, merged and non-wrapping. */
    static List<int[]> subtract(List<int[]> a, List<int[]> f) {
        List<int[]> out = new ArrayList<>();
        int fi = 0;
        for (int[] w : a) {
            while (fi < f.size() && f.get(fi)[1] < w[0]) fi++;        // freezes wholly before this window
            int cur = w[0];
            for (int j = fi; j < f.size() && f.get(j)[0] <= w[1]; j++) {
                if (f.get(j)[0] > cur) out.add(new int[]{cur, f.get(j)[0] - 1});
                cur = Math.max(cur, f.get(j)[1] + 1);
            }
            if (cur <= w[1]) out.add(new int[]{cur, w[1]});
        }
        return out;
    }

    /** A header line has no numeric field at all, so a malformed data line is not skipped by mistake. */
    static boolean isHeader(String[] f) {
        for (String s : f) if (s.trim().matches("[+-]?\\d+")) return false;
        return true;
    }

    static int minute(String s, String raw) {
        s = s.trim();
        if (!s.matches("\\d{1,5}")) throw bad(raw);
        int m = Integer.parseInt(s);
        if (m >= WEEK) throw bad(raw);
        return m;
    }

    static IllegalArgumentException bad(String raw) {
        return new IllegalArgumentException("malformed record: " + raw);
    }
}
