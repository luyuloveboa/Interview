package rectcount.fu2;

import java.util.*;

public class RectangleBoard {
    private final Map<String, int[]> rects = new HashMap<>();         // id -> {x1, y1, x2, y2}, corners normalized
    private final int[][] count;                                     // [FU2 NEW] count[x][y] = rectangles covering it

    public RectangleBoard(int width, int height) { count = new int[width][height]; }   // [FU2 CHANGED]

    /** An existing id is replaced. */
    public void addRectangle(String id, int x1, int y1, int x2, int y2) {
        set(id, new int[]{Math.min(x1, x2), Math.min(y1, y2), Math.max(x1, x2), Math.max(y1, y2)});
    }

    /** false if the id is unknown. */
    public boolean removeRectangle(String id) {
        if (!rects.containsKey(id)) return false;
        set(id, null);
        return true;
    }

    /** The only place the set of rectangles changes (rect == null: remove). */
    private void set(String id, int[] rect) {
        int[] old = rects.get(id);
        if (old != null) paint(old, -1);                             // [FU2 NEW] O(area) per change
        if (rect == null) rects.remove(id); else rects.put(id, rect);
        if (rect != null) paint(rect, +1);                           // [FU2 NEW]
    }

    /** [FU2 NEW] */
    private void paint(int[] r, int delta) {
        for (int x = r[0]; x <= r[2]; x++) for (int y = r[1]; y <= r[3]; y++) count[x][y] += delta;
    }

    /** [FU2 CHANGED] O(1). */
    public int countAt(int x, int y) {
        return count[x][y];
    }

    static boolean covers(int[] r, int x, int y) { return r[0] <= x && x <= r[2] && r[1] <= y && y <= r[3]; }
}
