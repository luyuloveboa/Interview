package rectcount.fu1;

import java.util.*;

public class RectangleBoard {
    private final Map<String, int[]> rects = new HashMap<>();         // id -> {x1, y1, x2, y2}, corners normalized

    public RectangleBoard(int width, int height) {}

    /** An existing id is replaced. */
    public void addRectangle(String id, int x1, int y1, int x2, int y2) {
        set(id, new int[]{Math.min(x1, x2), Math.min(y1, y2), Math.max(x1, x2), Math.max(y1, y2)});
    }

    /** [FU1 NEW] false if the id is unknown. */
    public boolean removeRectangle(String id) {
        if (!rects.containsKey(id)) return false;
        set(id, null);
        return true;
    }

    /** [FU1 NEW] The only place the set of rectangles changes (rect == null: remove). */
    private void set(String id, int[] rect) {
        if (rect == null) rects.remove(id); else rects.put(id, rect);
    }

    /** O(number of rectangles). */
    public int countAt(int x, int y) {
        int n = 0;
        for (int[] r : rects.values()) if (covers(r, x, y)) n++;
        return n;
    }

    static boolean covers(int[] r, int x, int y) { return r[0] <= x && x <= r[2] && r[1] <= y && y <= r[3]; }
}
