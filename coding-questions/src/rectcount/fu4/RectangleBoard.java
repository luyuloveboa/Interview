package rectcount.fu4;

import java.util.*;

public class RectangleBoard {
    private final Map<String, int[]> rects = new HashMap<>();         // id -> {x1, y1, x2, y2}, corners normalized
    private final int[][] count;
    // one entry per successful modification: its changes {id, before, after} (null = absent)
    private final Deque<List<Object[]>> history = new ArrayDeque<>();
    private List<Object[]> recording;                                // the operation being recorded right now                                     // count[x][y] = rectangles covering it

    public RectangleBoard(int width, int height) { count = new int[width][height]; }

    /** An existing id is replaced. */
    public void addRectangle(String id, int x1, int y1, int x2, int y2) {
        begin();
        set(id, new int[]{Math.min(x1, x2), Math.min(y1, y2), Math.max(x1, x2), Math.max(y1, y2)});
        commit();                                                    // a replace records {id, old, new}
    }

    /** false if the id is unknown. */
    public boolean removeRectangle(String id) {
        if (!rects.containsKey(id)) return false;                    // failed: no history
        begin();
        set(id, null);
        commit();
        return true;
    }

    /** The only place the set of rectangles changes (rect == null: remove). */
    /** [FU4 NEW] Remove every rectangle covering (x, y) as ONE history entry; returns how many. */
    public int removeAllAt(int x, int y) {
        List<String> ids = new ArrayList<>();
        for (Map.Entry<String, int[]> e : rects.entrySet()) if (covers(e.getValue(), x, y)) ids.add(e.getKey());
        begin();
        for (String id : ids) set(id, null);
        commit();                                                    // nothing removed -> nothing recorded
        return ids.size();
    }

    /**
     * [FU4 NEW] The phone-screen interface: "ADD id x1 y1 x2 y2", "REMOVE id", "REMOVE_ALL_AT x y", "UNDO",
     * "COUNT_AT x y". Returns the COUNT_AT answers in order.
     */
    public static int[] processRectangleOperations(int width, int height, String[] operations) {
        RectangleBoard b = new RectangleBoard(width, height);
        List<Integer> out = new ArrayList<>();
        for (String op : operations) {
            String[] p = op.trim().split("\\s+");
            switch (p[0]) {
                case "ADD": b.addRectangle(p[1], Integer.parseInt(p[2]), Integer.parseInt(p[3]), Integer.parseInt(p[4]), Integer.parseInt(p[5])); break;
                case "REMOVE": b.removeRectangle(p[1]); break;
                case "REMOVE_ALL_AT": b.removeAllAt(Integer.parseInt(p[1]), Integer.parseInt(p[2])); break;
                case "UNDO": b.undo(); break;
                case "COUNT_AT": out.add(b.countAt(Integer.parseInt(p[1]), Integer.parseInt(p[2]))); break;
                default: throw new IllegalArgumentException("unknown operation: " + op);
            }
        }
        return out.stream().mapToInt(Integer::intValue).toArray();
    }

    /** Revert the last successful modification (all of its changes); undo itself is not recorded. */
    public boolean undo() {
        if (history.isEmpty()) return false;
        List<Object[]> changes = history.pop();
        for (int i = changes.size() - 1; i >= 0; i--) apply((String) changes.get(i)[0], (int[]) changes.get(i)[1]);
        return true;
    }

    private void begin() { recording = new ArrayList<>(); }

    private void commit() {
        if (!recording.isEmpty()) history.push(recording);
        recording = null;
    }

    /** Every change is recorded as {id, before, after} for undo. */
    private void set(String id, int[] rect) {
        recording.add(new Object[]{id, rects.get(id), rect});
        apply(id, rect);
    }

    /** The change itself (also used by undo, which must not record anything). */
    private void apply(String id, int[] rect) {
        int[] old = rects.get(id);
        if (old != null) paint(old, -1);                             // O(area) per change
        if (rect == null) rects.remove(id); else rects.put(id, rect);
        if (rect != null) paint(rect, +1);
    }

    private void paint(int[] r, int delta) {
        for (int x = r[0]; x <= r[2]; x++) for (int y = r[1]; y <= r[3]; y++) count[x][y] += delta;
    }

    /** O(1). */
    public int countAt(int x, int y) {
        return count[x][y];
    }

    static boolean covers(int[] r, int x, int y) { return r[0] <= x && x <= r[2] && r[1] <= y && y <= r[3]; }
}
