package rectcount;

import java.lang.reflect.Method;
import java.util.*;
import testutil.Check;

public class RectCountTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        base();
        fu1();
        fu2();
        fu3();
        fu4();
        randomVsReference();
    }

    static Object call(Object t, String name, Object... args) {
        for (Method m : t.getClass().getMethods())
            if (m.getName().equals(name) && m.getParameterCount() == args.length) {
                try { return m.invoke(t, args); }
                catch (java.lang.reflect.InvocationTargetException e) { throw e.getCause() instanceof RuntimeException ? (RuntimeException) e.getCause() : new RuntimeException(e.getCause()); }
                catch (IllegalAccessException e) { throw new RuntimeException(e); }
            }
        throw new IllegalArgumentException(name);
    }

    static void steps(String label, Object board, Object[][] steps) {
        for (Object[] s : steps) {
            Object[] args = Arrays.copyOfRange(s, 1, s.length - 1);
            Check.eq(label + ": " + s[0] + Arrays.toString(args), () -> call(board, (String) s[0], args), s[s.length - 1]);
        }
    }

    static Object[][] ex1(boolean withRemove) {
        List<Object[]> l = new ArrayList<>(List.of(
                new Object[]{"addRectangle", "a", 0, 0, 2, 1, null},
                new Object[]{"addRectangle", "b", 1, 1, 4, 3, null},
                new Object[]{"countAt", 1, 1, 2},
                new Object[]{"countAt", 2, 0, 1},
                new Object[]{"countAt", 4, 3, 1},
                new Object[]{"countAt", 0, 3, 0}));
        if (withRemove) { l.add(new Object[]{"removeRectangle", "a", true}); l.add(new Object[]{"countAt", 1, 1, 1}); }
        return l.toArray(new Object[0][]);
    }

    static void base() {
        Check.section("Rectangle count: Part 1 (add + count)");
        steps("ex1", new rectcount.base.RectangleBoard(5, 4), ex1(false));
        steps("edge", new rectcount.base.RectangleBoard(3, 3), new Object[][]{
                {"countAt", 0, 0, 0},
                {"addRectangle", "a", 2, 2, 0, 0, null},                            // corners in any order
                {"countAt", 1, 1, 1},
                {"addRectangle", "b", 0, 0, 2, 2, null},                            // identical area: each counts
                {"countAt", 2, 2, 2},
                {"addRectangle", "c", 1, 1, 1, 1, null},                            // a single cell
                {"countAt", 1, 1, 3},
                {"countAt", 0, 1, 2},
        });
    }

    static void fu1() {
        Check.section("Rectangle count: Part 2 (replace + remove)");
        steps("ex1", new rectcount.fu1.RectangleBoard(5, 4), ex1(true));
        steps("edge", new rectcount.fu1.RectangleBoard(5, 5), new Object[][]{
                {"addRectangle", "a", 0, 0, 1, 1, null},
                {"addRectangle", "a", 2, 2, 3, 3, null},                            // replace
                {"countAt", 0, 0, 0},
                {"countAt", 2, 2, 1},
                {"removeRectangle", "zz", false},
                {"removeRectangle", "A", false},                                    // ids are case-sensitive
                {"removeRectangle", "a", true},
                {"removeRectangle", "a", false},
                {"addRectangle", "a", 0, 0, 0, 0, null},                            // id free again
                {"countAt", 0, 0, 1},
        });
    }

    static void fu2() {
        Check.section("Rectangle count: Part 3 (countAt in O(1))");
        steps("ex1", new rectcount.fu2.RectangleBoard(5, 4), ex1(true));
        steps("edge", new rectcount.fu2.RectangleBoard(4, 4), new Object[][]{
                {"addRectangle", "a", 0, 0, 3, 3, null},
                {"addRectangle", "b", 0, 0, 3, 3, null},
                {"countAt", 3, 3, 2},
                {"addRectangle", "a", 3, 3, 3, 3, null},                            // replace shrinks a
                {"countAt", 0, 0, 1},
                {"countAt", 3, 3, 2},
                {"removeRectangle", "b", true},
                {"countAt", 0, 0, 0},
        });
        Check.eq("10^5 countAt calls after a few big rectangles are instant", () -> {
            rectcount.fu2.RectangleBoard bd = new rectcount.fu2.RectangleBoard(500, 500);
            for (int i = 0; i < 10; i++) bd.addRectangle("r" + i, 0, 0, 499, 499);
            long t = System.nanoTime();
            long sum = 0;
            for (int i = 0; i < 100_000; i++) sum += bd.countAt(i % 500, (i * 7) % 500);
            return sum == 1_000_000 && (System.nanoTime() - t) / 1_000_000 < 500;
        }, true);
    }

    static void fu3() {
        Check.section("Rectangle count: Part 4 (undo)");
        steps("ex2", new rectcount.fu3.RectangleBoard(5, 5), new Object[][]{
                {"addRectangle", "a", 0, 0, 1, 1, null},
                {"addRectangle", "a", 2, 2, 3, 3, null},
                {"countAt", 0, 0, 0},
                {"countAt", 2, 2, 1},
                {"undo", true},
                {"countAt", 0, 0, 1},
                {"countAt", 2, 2, 0},
                {"undo", true},
                {"countAt", 0, 0, 0},
                {"undo", false},
        });
        steps("edge", new rectcount.fu3.RectangleBoard(3, 3), new Object[][]{
                {"addRectangle", "x", 0, 0, 2, 2, null},
                {"removeRectangle", "nope", false},                                 // failed: no history entry
                {"removeRectangle", "x", true},
                {"countAt", 1, 1, 0},
                {"undo", true},                                                     // restores x
                {"countAt", 1, 1, 1},
                {"undo", true},                                                     // undoes the add
                {"countAt", 1, 1, 0},
                {"undo", false},                                                    // undo is not undoable
        });
        steps("ex1 still works", new rectcount.fu3.RectangleBoard(5, 4), ex1(true));
    }

    static void fu4() {
        Check.section("Rectangle count: Part 5 (removeAllAt)");
        steps("ex3", new rectcount.fu4.RectangleBoard(5, 5), new Object[][]{
                {"addRectangle", "a", 0, 0, 2, 2, null},
                {"addRectangle", "c", 1, 1, 3, 3, null},
                {"addRectangle", "d", 4, 4, 4, 4, null},
                {"removeAllAt", 1, 1, 2},
                {"countAt", 1, 1, 0},
                {"countAt", 4, 4, 1},
                {"undo", true},
                {"countAt", 1, 1, 2},
                {"countAt", 0, 0, 1},
        });
        steps("edge", new rectcount.fu4.RectangleBoard(3, 3), new Object[][]{
                {"addRectangle", "a", 0, 0, 0, 0, null},
                {"removeAllAt", 2, 2, 0},                                           // nothing there: no history
                {"undo", true},                                                     // ...so this undoes the add
                {"countAt", 0, 0, 0},
                {"undo", false},
        });
        Check.eq("operations-string interface", () -> Arrays.toString(rectcount.fu4.RectangleBoard.processRectangleOperations(5, 5, new String[]{
                "ADD a 0 0 2 2", "ADD c 1 1 3 3", "ADD d 4 4 4 4", "COUNT_AT 1 1", "REMOVE_ALL_AT 1 1", "COUNT_AT 1 1", "COUNT_AT 4 4",
                "UNDO", "COUNT_AT 1 1", "REMOVE a", "COUNT_AT 0 0", "UNDO", "COUNT_AT 0 0"})), "[2, 0, 1, 2, 0, 1]");
    }

    /** Reference: full snapshot of the rectangle map before every change; countAt scans. */
    static void randomVsReference() {
        Check.section("Rectangle count: random operation streams vs snapshot reference");
        Random rnd = new Random(181);
        int cases = 1500, bad = 0;
        String first = null;
        for (int it = 0; it < cases; it++) {
            rectcount.fu4.RectangleBoard bd = new rectcount.fu4.RectangleBoard(6, 6);
            Map<String, int[]> ref = new HashMap<>();
            Deque<Map<String, int[]>> snaps = new ArrayDeque<>();
            StringBuilder log = new StringBuilder();
            for (int step = 0; step < 40; step++) {
                int op = rnd.nextInt(6), x = rnd.nextInt(6), y = rnd.nextInt(6);
                String id = "r" + rnd.nextInt(4);
                Object exp, got;
                switch (op) {
                    case 0: case 1: {
                        int x2 = rnd.nextInt(6), y2 = rnd.nextInt(6);
                        snaps.push(new HashMap<>(ref));
                        ref.put(id, new int[]{Math.min(x, x2), Math.min(y, y2), Math.max(x, x2), Math.max(y, y2)});
                        bd.addRectangle(id, x, y, x2, y2);
                        exp = got = null;
                        log.append("add ").append(id).append(' ').append(x).append(y).append(x2).append(y2).append('\n');
                        break;
                    }
                    case 2: {
                        boolean ok = ref.containsKey(id);
                        if (ok) { snaps.push(new HashMap<>(ref)); ref.remove(id); }
                        exp = ok; got = bd.removeRectangle(id);
                        log.append("remove ").append(id).append('\n');
                        break;
                    }
                    case 3: {
                        boolean ok = !snaps.isEmpty();
                        if (ok) ref = snaps.pop();
                        exp = ok; got = bd.undo();
                        log.append("undo\n");
                        break;
                    }
                    case 4: {
                        List<String> ids = new ArrayList<>();
                        for (Map.Entry<String, int[]> e : ref.entrySet()) { int[] r = e.getValue(); if (r[0] <= x && x <= r[2] && r[1] <= y && y <= r[3]) ids.add(e.getKey()); }
                        if (!ids.isEmpty()) { snaps.push(new HashMap<>(ref)); for (String s : ids) ref.remove(s); }
                        exp = ids.size(); got = bd.removeAllAt(x, y);
                        log.append("removeAllAt ").append(x).append(y).append('\n');
                        break;
                    }
                    default: {
                        int n = 0;
                        for (int[] r : ref.values()) if (r[0] <= x && x <= r[2] && r[1] <= y && y <= r[3]) n++;
                        exp = n; got = bd.countAt(x, y);
                        log.append("count ").append(x).append(y).append('\n');
                    }
                }
                if (!Objects.equals(exp, got)) {
                    if (bad++ == 0) first = log + "expected " + exp + " got " + got;
                    break;
                }
            }
        }
        if (bad == 0) Check.eq("Part 5: random operation streams", 0, 0);
        else Check.fail("Part 5: random operation streams", bad + " of " + cases + " wrong. First:\n" + first);
    }
}
