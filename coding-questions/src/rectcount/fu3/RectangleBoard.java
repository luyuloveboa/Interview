package rectcount.fu3;

import java.util.*;

public class RectangleBoard {
    private final Map<String, int[]> rects = new HashMap<>();         // id -> {x1, y1, x2, y2}, corners normalized
    private final int[][] count;                                     // count[x][y] = rectangles covering it
    // [FU3 NEW] one entry per successful modification: its changes {id, before} (null = absent)
    private final Deque<List<Object[]>> history = new ArrayDeque<>();

    public RectangleBoard(int width, int height) { count = new int[width][height]; }

    /** An existing id is replaced. */
    public void addRectangle(String id, int x1, int y1, int x2, int y2) {
        int[] rect = {Math.min(x1, x2), Math.min(y1, y2), Math.max(x1, x2), Math.max(y1, y2)};
        history.push(Collections.singletonList(set(id, rect)));    // [FU3 NEW] a replace records {id, old rect}
    }

    /** false if the id is unknown. */
    public boolean removeRectangle(String id) {
        if (!rects.containsKey(id)) return false;                    // failed: no history
        history.push(Collections.singletonList(set(id, null)));    // [FU3 NEW]
        return true;
    }

    /** [FU3 NEW] Revert the last successful modification (all of its changes); undo itself is not recorded. */
    public boolean undo() {
        if (history.isEmpty()) return false;
        List<Object[]> changes = history.pop();
        for (int i = changes.size() - 1; i >= 0; i--) apply((String) changes.get(i)[0], (int[]) changes.get(i)[1]);
        return true;
    }

    /** [FU3 CHANGED] The only place the set of rectangles changes (rect == null: remove). Returns {id, before}, the record undo needs. */
    private Object[] set(String id, int[] rect) {
        Object[] undo = {id, rects.get(id)};
        apply(id, rect);
        return undo;
    }

    /** [FU3 NEW] The change itself (also used by undo, which must not record anything). */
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
