package deploywindow.fu1;

import java.util.*;

/**
 * Deployment window scheduler, part 2: time zones, lead time, minimum length and a cap of k.
 *
 * Input (blank lines, and column-header lines with no numeric field before the parameter line,
 * are skipped): the first data line is "utc_now,lead_time,min_continuous_minutes,k"; every other
 * non-blank line is "start,end,type,timezone_offset" in local minute-of-week, with the offset in
 * minutes and utc = local - offset (taken mod 10080, so a window can wrap into the next week).
 * Ends are inclusive and start > end wraps past the week end, as in part 1.
 *
 * The week repeats, so the deployable windows are found on a cycle: a window that ends at 10079
 * and one that starts at 0 are one continuous window, reported as [start, end] with start > end.
 * If every minute is deployable the answer is the single window [0, 10079].
 *
 * Filtering (choices stated because the prompt leaves them open):
 *   - earliest = (utc_now + lead_time) mod 10080. A window "starts at or after earliest" in the
 *     coming week; windows are ordered by how long after earliest they start. A window that is
 *     already open at earliest (started before it) is dropped, not trimmed: its start is in the
 *     past. (The whole-week window is the exception: deployable at any time.)
 *   - keep windows at least min_continuous_minutes long, measured on the joined window;
 *   - return the first k in that order.
 */
public final class DeploymentWindows {
    private DeploymentWindows() {}

    public static final int WEEK = 10080;

    public static int[][] schedule(List<String> csv) {
        long[] params = null;
        List<int[]> allowed = new ArrayList<>(), freeze = new ArrayList<>();
        for (String raw : csv) {
            if (raw == null) throw new IllegalArgumentException("null record");
            String line = raw.trim();
            if (line.isEmpty()) continue;
            String[] f = line.split(",", -1);
            if (params == null && isHeader(f)) continue;                // column header before the parameter line
            if (params == null) {
                if (f.length != 4) throw bad(raw);
                params = new long[]{minute(f[0], raw), nonNegative(f[1], raw), nonNegative(f[2], raw), nonNegative(f[3], raw)};
                continue;
            }
            if (f.length != 4) throw bad(raw);
            int start = minute(f[0], raw), end = minute(f[1], raw);
            long offset = integer(f[3], raw);
            int us = (int) Math.floorMod(start - offset, (long) WEEK), ue = (int) Math.floorMod(end - offset, (long) WEEK);
            String type = f[2].trim().toLowerCase(Locale.ROOT);
            if (type.equals("allowed")) addPieces(allowed, us, ue);
            else if (type.equals("freeze")) addPieces(freeze, us, ue);
            else throw bad(raw);
        }
        if (params == null) throw new IllegalArgumentException("missing parameter line");
        int earliest = (int) Math.floorMod(params[0] + params[1], (long) WEEK);
        long minLen = params[2], k = params[3];

        List<int[]> windows = joinAcrossWeekEnd(subtract(merge(allowed), merge(freeze)));
        List<int[]> kept = new ArrayList<>();
        for (int[] w : windows)
            if (length(w) >= minLen && !openAt(w, earliest)) kept.add(w);
        kept.sort(Comparator.comparingInt(w -> Math.floorMod(w[0] - earliest, WEEK)));
        return kept.subList(0, (int) Math.min(k, kept.size())).toArray(new int[0][]);
    }

    /** Joins the window ending at 10079 with the one starting at 0 (sorted, non-wrapping input). */
    static List<int[]> joinAcrossWeekEnd(List<int[]> w) {
        if (w.size() < 2) return w;
        int[] first = w.get(0), last = w.get(w.size() - 1);
        if (first[0] != 0 || last[1] != WEEK - 1) return w;
        List<int[]> out = new ArrayList<>(w.subList(1, w.size() - 1));
        out.add(new int[]{last[0], first[1]});
        return out;
    }

    /** True if w is already running at minute t but did not start at t (and is not the whole week). */
    static boolean openAt(int[] w, int t) {
        if (length(w) == WEEK || w[0] == t) return false;
        return Math.floorMod(t - w[0], WEEK) < length(w);
    }

    static boolean isHeader(String[] f) {
        for (String s : f) if (s.trim().matches("[+-]?\\d+")) return false;
        return true;
    }

    static int length(int[] w) {
        return w[0] <= w[1] ? w[1] - w[0] + 1 : WEEK - w[0] + w[1] + 1;
    }

    static void addPieces(List<int[]> out, int start, int end) {
        if (start <= end) out.add(new int[]{start, end});
        else { out.add(new int[]{start, WEEK - 1}); out.add(new int[]{0, end}); }
    }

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

    static List<int[]> subtract(List<int[]> a, List<int[]> f) {
        List<int[]> out = new ArrayList<>();
        int fi = 0;
        for (int[] w : a) {
            while (fi < f.size() && f.get(fi)[1] < w[0]) fi++;
            int cur = w[0];
            for (int j = fi; j < f.size() && f.get(j)[0] <= w[1]; j++) {
                if (f.get(j)[0] > cur) out.add(new int[]{cur, f.get(j)[0] - 1});
                cur = Math.max(cur, f.get(j)[1] + 1);
            }
            if (cur <= w[1]) out.add(new int[]{cur, w[1]});
        }
        return out;
    }

    static int minute(String s, String raw) {
        s = s.trim();
        if (!s.matches("\\d{1,5}")) throw bad(raw);
        int m = Integer.parseInt(s);
        if (m >= WEEK) throw bad(raw);
        return m;
    }

    static long integer(String s, String raw) {
        s = s.trim();
        if (!s.matches("[+-]?\\d{1,9}")) throw bad(raw);
        return Long.parseLong(s);
    }

    static long nonNegative(String s, String raw) {
        long v = integer(s, raw);
        if (v < 0) throw bad(raw);
        return v;
    }

    static IllegalArgumentException bad(String raw) {
        return new IllegalArgumentException("malformed record: " + raw);
    }
}
