package deploywindow.fu2;

import java.util.*;

/**
 * Deployment window scheduler, follow-ups: freeze windows are added and removed while the service
 * runs, and many queries ask for the earliest window that starts at or after minute t and has at
 * least m continuous minutes.
 *
 * All times are UTC minute-of-week, ends inclusive, start > end wraps past the week end. Windows
 * follow part 2's rules: one week repeating, joined across the week end, and a window that is
 * already open at t counts from its next start (next week). A query that finds nothing before
 * the week end keeps looking from minute 0, so the answer is the next start within one week.
 *
 * Changes only mark the window list stale (O(1) plus a map update). The next query rebuilds it
 * in O(n log n) and builds a max segment tree over window lengths; each query is then a binary
 * search for the first start at or after t plus one tree descent for the first long-enough
 * window: O(log w).
 */
public final class DeploymentScheduler {
    public static final int WEEK = 10080;

    private final List<int[]> allowed = new ArrayList<>();
    private final Map<String, int[]> freezes = new HashMap<>();
    private boolean stale = true;
    private int[][] windows = new int[0][];      // sorted by start
    private int[] starts = new int[0];
    private int[] tree = new int[0];             // max length, 1-based segment tree
    private int size;

    /** @param allowedWindows allowed [start, end] windows in UTC */
    public DeploymentScheduler(List<int[]> allowedWindows) {
        for (int[] w : allowedWindows) allowed.add(check(w));
    }

    public void addFreeze(String id, int start, int end) {
        if (id == null) throw new IllegalArgumentException("null id");
        int[] w = check(new int[]{start, end});
        if (freezes.putIfAbsent(id, w) != null) throw new IllegalArgumentException("duplicate freeze id: " + id);
        stale = true;
    }

    public boolean removeFreeze(String id) {
        boolean removed = freezes.remove(id) != null;
        if (removed) stale = true;
        return removed;
    }

    /** The current deployable windows, sorted by start (a wrapped window sorts by its start). */
    public int[][] windows() {
        rebuild();
        int[][] copy = new int[windows.length][];
        for (int i = 0; i < windows.length; i++) copy[i] = windows[i].clone();
        return copy;
    }

    /** Earliest window starting at or after t (within the coming week) with length >= m, or null. */
    public int[] earliest(int t, int m) {
        if (t < 0 || t >= WEEK) throw new IllegalArgumentException("bad minute: " + t);
        if (m < 0) throw new IllegalArgumentException("negative length: " + m);
        rebuild();
        int from = lowerBound(starts, t);
        int i = firstAtLeast(from, size - 1, m);
        if (i < 0) i = firstAtLeast(0, from - 1, m);
        return i < 0 ? null : windows[i].clone();
    }

    // ---- rebuild ----

    private void rebuild() {
        if (!stale) return;
        List<int[]> a = new ArrayList<>(), f = new ArrayList<>();
        for (int[] w : allowed) addPieces(a, w[0], w[1]);
        for (int[] w : freezes.values()) addPieces(f, w[0], w[1]);
        List<int[]> list = new ArrayList<>(joinAcrossWeekEnd(subtract(merge(a), merge(f))));
        list.sort(Comparator.comparingInt(w -> w[0]));
        windows = list.toArray(new int[0][]);
        size = windows.length;
        starts = new int[size];
        for (int i = 0; i < size; i++) starts[i] = windows[i][0];
        tree = new int[4 * Math.max(1, size)];
        if (size > 0) build(1, 0, size - 1);
        stale = false;
    }

    private void build(int node, int lo, int hi) {
        if (lo == hi) { tree[node] = length(windows[lo]); return; }
        int mid = (lo + hi) >>> 1;
        build(2 * node, lo, mid);
        build(2 * node + 1, mid + 1, hi);
        tree[node] = Math.max(tree[2 * node], tree[2 * node + 1]);
    }

    /** First index in [from, to] whose length is at least m, or -1. */
    private int firstAtLeast(int from, int to, int m) {
        if (from > to || size == 0) return -1;
        return descend(1, 0, size - 1, from, to, m);
    }

    private int descend(int node, int lo, int hi, int from, int to, int m) {
        if (hi < from || lo > to || tree[node] < m) return -1;
        if (lo == hi) return lo;
        int mid = (lo + hi) >>> 1;
        int left = descend(2 * node, lo, mid, from, to, m);
        return left >= 0 ? left : descend(2 * node + 1, mid + 1, hi, from, to, m);
    }

    private static int lowerBound(int[] a, int key) {
        int lo = 0, hi = a.length;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (a[mid] < key) lo = mid + 1; else hi = mid;
        }
        return lo;
    }

    // ---- interval helpers (same as part 2) ----

    static int[] check(int[] w) {
        if (w == null || w.length != 2 || w[0] < 0 || w[0] >= WEEK || w[1] < 0 || w[1] >= WEEK)
            throw new IllegalArgumentException("bad window: " + Arrays.toString(w));
        return w.clone();
    }

    static List<int[]> joinAcrossWeekEnd(List<int[]> w) {
        if (w.size() < 2) return w;
        int[] first = w.get(0), last = w.get(w.size() - 1);
        if (first[0] != 0 || last[1] != WEEK - 1) return w;
        List<int[]> out = new ArrayList<>(w.subList(1, w.size() - 1));
        out.add(new int[]{last[0], first[1]});
        return out;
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
}
