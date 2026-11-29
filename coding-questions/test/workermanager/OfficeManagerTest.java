package workermanager;

import java.lang.reflect.Method;
import java.util.*;
import testutil.Check;

public class OfficeManagerTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        base();
        fu1();
        fu2();
        fu3();
        randomVsReference();
    }

    static void base() {
        Check.section("Worker manager: base");
        steps("ex", new workermanager.base.OfficeManager(), new Object[][]{
                {"addWorker", "Ashley", "Middle Developer", 150, true},
                {"addWorker", "Ashley", "Junior Developer", 100, false},
                {"registerWorker", "Ashley", 10, "registered"},
                {"registerWorker", "Ashley", 25, "registered"},
                {"get", "Ashley", 15},
                {"registerWorker", "Ashley", 40, "registered"},
                {"registerWorker", "Ashley", 67, "registered"},
                {"registerWorker", "Ashley", 100, "registered"},
                {"get", "Ashley", 42},
                {"get", "Walter", -1},
                {"registerWorker", "Walter", 120, "invalid_request"},
        });
        steps("edge", new workermanager.base.OfficeManager(), new Object[][]{
                {"addWorker", "A B", "Dev", 1, true},
                {"get", "A B", 0},                                                  // exists, nothing finished
                {"registerWorker", "A B", 5, "registered"},
                {"get", "A B", 0},                                                  // still inside: doesn't count
                {"addWorker", "a b", "Dev", 1, true},                               // ids are case-sensitive
                {"registerWorker", "a b", 6, "registered"},
                {"registerWorker", "A B", 7, "registered"},
                {"registerWorker", "a b", 16, "registered"},
                {"get", "A B", 2},
                {"get", "a b", 10},
        });
    }

    static void fu1() {
        Check.section("Worker manager: FU1 (topNWorkers)");
        steps("ex", new workermanager.fu1.OfficeManager(), new Object[][]{
                {"addWorker", "John", "Junior Developer", 120, true},
                {"addWorker", "Jason", "Junior Developer", 120, true},
                {"addWorker", "Ashley", "Junior Developer", 120, true},
                {"registerWorker", "John", 100, "registered"},
                {"registerWorker", "John", 150, "registered"},
                {"registerWorker", "Jason", 200, "registered"},
                {"registerWorker", "Jason", 250, "registered"},
                {"registerWorker", "Jason", 275, "registered"},
                // the problem prints two spaces after each comma here; its other outputs use one
                {"topNWorkers", 5, "Junior Developer", "Jason(50), John(50), Ashley(0)"},
                {"topNWorkers", 1, "Junior Developer", "Jason(50)"},
                {"registerWorker", "Ashley", 400, "registered"},
                {"registerWorker", "Ashley", 500, "registered"},
                {"registerWorker", "Jason", 575, "registered"},
                {"topNWorkers", 5, "Junior Developer", "Jason(350), Ashley(100), John(50)"},
                {"topNWorkers", 5, "Middle Developer", ""},
        });
        steps("edge", new workermanager.fu1.OfficeManager(), new Object[][]{
                {"topNWorkers", 3, "Dev", ""},                                      // nobody at all
                {"addWorker", "b", "Dev", 1, true},
                {"addWorker", "a", "Dev", 1, true},
                {"addWorker", "c", "QA", 1, true},
                {"topNWorkers", 3, "Dev", "a(0), b(0)"},                            // all zero: alphabetical
                {"topNWorkers", 0, "Dev", ""},
                {"topNWorkers", 3, "dev", ""},                                      // position is exact
                {"registerWorker", "b", 1, "registered"},
                {"registerWorker", "b", 2, "registered"},
                {"topNWorkers", 1, "Dev", "b(1)"},
                {"topNWorkers", 3, "QA", "c(0)"},
        });
    }

    static void fu2() {
        Check.section("Worker manager: FU2 (promote + calcSalary)");
        steps("ex", new workermanager.fu2.OfficeManager(), new Object[][]{
                {"addWorker", "John", "Middle Developer", 200, true},
                {"registerWorker", "John", 100, "registered"},
                {"registerWorker", "John", 125, "registered"},
                {"promote", "John", "Senior Developer", "500", 200, "success"},
                {"registerWorker", "John", 150, "registered"},
                {"promote", "John", "Senior Developer", "350", 250, "invalid_request"},
                {"registerWorker", "John", 300, "registered"},
                {"registerWorker", "John", 325, "registered"},
                {"calcSalary", "John", 0, 500, 35000},
                {"topNWorkers", 3, "Senior Developer", "John(0)"},
                {"registerWorker", "John", 400, "registered"},
                {"get", "John", 250},
                {"topNWorkers", 10, "Senior Developer", "John(75)"},
                {"topNWorkers", 10, "Middle Developer", ""},
                {"calcSalary", "John", 110, 350, 45500},
                {"calcSalary", "John", 900, 1400, 0},
        });
        steps("edge", new workermanager.fu2.OfficeManager(), new Object[][]{
                {"promote", "ghost", "X", "1", 10, "invalid_request"},
                {"calcSalary", "ghost", 0, 10, -1},
                {"addWorker", "w", "Junior", 10, true},
                {"promote", "w", "Mid", "20", 50, "success"},
                {"topNWorkers", 5, "Junior", "w(0)"},                               // pending: position unchanged
                {"registerWorker", "w", 49, "registered"},                          // enters before the start time
                {"registerWorker", "w", 60, "registered"},                          // whole session paid as Junior
                {"topNWorkers", 5, "Junior", "w(11)"},
                {"registerWorker", "w", 70, "registered"},                          // first entry after 50: promoted
                {"registerWorker", "w", 80, "registered"},
                {"topNWorkers", 5, "Mid", "w(10)"},
                {"promote", "w", "Senior", "30", 90, "success"},                    // allowed again once applied
                {"registerWorker", "w", 95, "registered"},
                {"registerWorker", "w", 100, "registered"},
                {"get", "w", 26},                                                   // all positions
                {"calcSalary", "w", 0, 1000, 11 * 10 + 10 * 20 + 5 * 30},
                {"calcSalary", "w", 55, 75, 5 * 10 + 5 * 20},                       // partial sessions
                {"calcSalary", "w", 60, 70, 0},                                     // only touches two sessions
        });
    }

    static void fu3() {
        Check.section("Worker manager: FU3 (double-paid periods)");
        // The problem's FU3 "Input" lines are garbled (they repeat the FU2 output); rebuilt from its explanation.
        steps("ex", new workermanager.fu3.OfficeManager(), new Object[][]{
                {"addWorker", "John", "Middle Developer", 100, true},
                {"registerWorker", "John", 100, "registered"},
                {"registerWorker", "John", 200, "registered"},
                {"registerWorker", "John", 500, "registered"},
                {"registerWorker", "John", 600, "registered"},
                {"registerWorker", "John", 900, "registered"},
                {"registerWorker", "John", 1000, "registered"},
                {"setDoublePaid", 50, 170, null},
                {"setDoublePaid", 530, 650, null},
                {"setDoublePaid", 580, 900, null},
                {"calcSalary", "John", 0, 250, 17000},
                {"calcSalary", "John", 0, 1500, 44000},
        });
        steps("edge", new workermanager.fu3.OfficeManager(), new Object[][]{
                {"addWorker", "w", "Dev", 10, true},
                {"registerWorker", "w", 0, "registered"},
                {"registerWorker", "w", 100, "registered"},
                {"calcSalary", "w", 0, 100, 1000},                                  // no double pay yet
                {"setDoublePaid", 200, 300, null},
                {"calcSalary", "w", 0, 100, 1000},                                  // outside any session
                {"setDoublePaid", 10, 20, null},
                {"setDoublePaid", 10, 20, null},                                    // same period twice: still double
                {"setDoublePaid", 15, 30, null},                                    // overlapping: still double
                {"setDoublePaid", 12, 14, null},                                    // nested
                {"calcSalary", "w", 0, 100, 1000 + 20 * 10},
                {"calcSalary", "w", 25, 50, 250 + 5 * 10},                          // window cuts the bonus period
                {"setDoublePaid", 30, 40, null},                                    // touching [15,30)
                {"calcSalary", "w", 0, 100, 1000 + 30 * 10},
                {"promote", "w", "Lead", "100", 150, "success"},
                {"registerWorker", "w", 150, "registered"},
                {"registerWorker", "w", 250, "registered"},
                {"calcSalary", "w", 100, 300, 100 * 100 + 50 * 100},                // new rate, doubled for [200,250]
                {"calcSalary", "ghost", 0, 1, -1},
        });
    }

    static void steps(String label, Object target, Object[][] steps) {
        for (Object[] s : steps) {
            Object[] args = Arrays.copyOfRange(s, 1, s.length - 1);
            Check.eq(label + ": " + s[0] + Arrays.deepToString(args), () -> call(target, (String) s[0], args), s[s.length - 1]);
        }
    }

    static Object call(Object target, String method, Object[] args) {
        for (Method m : target.getClass().getMethods()) {
            if (m.getName().equals(method) && m.getParameterCount() == args.length) {
                try {
                    return m.invoke(target, args);
                } catch (java.lang.reflect.InvocationTargetException e) {
                    throw e.getCause() instanceof RuntimeException ? (RuntimeException) e.getCause() : new RuntimeException(e.getCause());
                } catch (IllegalAccessException e) {
                    throw new RuntimeException(e);
                }
            }
        }
        throw new IllegalArgumentException("no method " + method + "/" + args.length + " on " + target.getClass().getName());
    }

    // ------------------------------------------------------------------------------------------
    // Naive reference: pays one time unit at a time; a unit [t, t+1] is doubled if any double-paid
    // period [a, b] contains it (a <= t and t + 1 <= b).
    // ------------------------------------------------------------------------------------------

    public static class Ref {
        static class W { String pos; int comp; Integer in; List<int[]> sessions = new ArrayList<>(); int posStartIdx; String pPos; int pComp, pStart; }
        final Map<String, W> ws = new HashMap<>();
        final List<int[]> dp = new ArrayList<>();

        public boolean addWorker(String id, String pos, int comp) { if (ws.containsKey(id)) return false; W w = new W(); w.pos = pos; w.comp = comp; ws.put(id, w); return true; }
        public String registerWorker(String id, int ts) {
            W w = ws.get(id);
            if (w == null) return "invalid_request";
            if (w.in == null) {
                if (w.pPos != null && ts >= w.pStart) { w.pos = w.pPos; w.comp = w.pComp; w.pPos = null; w.posStartIdx = w.sessions.size(); }
                w.in = ts;
            } else { w.sessions.add(new int[]{w.in, ts, w.comp}); w.in = null; }
            return "registered";
        }
        public int get(String id) { W w = ws.get(id); if (w == null) return -1; int t = 0; for (int[] s : w.sessions) t += s[1] - s[0]; return t; }
        int posTime(W w) { int t = 0; for (int i = w.posStartIdx; i < w.sessions.size(); i++) t += w.sessions.get(i)[1] - w.sessions.get(i)[0]; return t; }
        int timeForRank(W w, boolean currentOnly) { return currentOnly ? posTime(w) : get(idOf(w)); }
        String idOf(W w) { for (Map.Entry<String, W> e : ws.entrySet()) if (e.getValue() == w) return e.getKey(); return null; }
        public String topNWorkers(int n, String pos) { return top(n, pos, true); }
        String top(int n, String pos, boolean currentOnly) {
            List<String> ids = new ArrayList<>();
            for (String id : ws.keySet()) if (ws.get(id).pos.equals(pos)) ids.add(id);
            ids.sort((a, b) -> {
                int ta = timeForRank(ws.get(a), currentOnly), tb = timeForRank(ws.get(b), currentOnly);
                return ta != tb ? Integer.compare(tb, ta) : a.compareTo(b);
            });
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < Math.min(Math.max(n, 0), ids.size()); i++)
                sb.append(i > 0 ? ", " : "").append(ids.get(i)).append('(').append(timeForRank(ws.get(ids.get(i)), currentOnly)).append(')');
            return sb.toString();
        }
        public String promote(String id, String pos, String comp, int start) {
            W w = ws.get(id);
            if (w == null || w.pPos != null) return "invalid_request";
            w.pPos = pos; w.pComp = Integer.parseInt(comp); w.pStart = start;
            return "success";
        }
        public void setDoublePaid(int a, int b) { dp.add(new int[]{a, b}); }
        public int calcSalary(String id, int s, int e) {
            W w = ws.get(id);
            if (w == null) return -1;
            long pay = 0;
            for (int[] x : w.sessions)
                for (int t = Math.max(x[0], s); t + 1 <= Math.min(x[1], e); t++) {
                    boolean dbl = false;
                    for (int[] d : dp) if (d[0] <= t && t + 1 <= d[1]) dbl = true;
                    pay += (long) x[2] * (dbl ? 2 : 1);
                }
            return (int) pay;
        }
    }

    /** base and FU1 rank by total time; the reference's topNWorkers ranks by current-position time (FU2+). */
    public static class RefTotal extends Ref {
        @Override public String topNWorkers(int n, String pos) { return top(n, pos, false); }
    }

    static void randomVsReference() {
        Check.section("Worker manager: random operation streams vs reference");
        String[][] ops = {
                {"addWorker", "registerWorker", "registerWorker", "get"},
                {"addWorker", "registerWorker", "registerWorker", "get", "topNWorkers"},
                {"addWorker", "registerWorker", "registerWorker", "get", "topNWorkers", "promote", "calcSalary"},
                {"addWorker", "registerWorker", "registerWorker", "get", "topNWorkers", "promote", "calcSalary", "setDoublePaid"},
        };
        String[] names = {"base", "FU1", "FU2", "FU3"};
        Random rnd = new Random(71);
        int cases = 600;
        for (int v = 0; v < 4; v++) {
            int mismatches = 0;
            String first = null;
            for (int it = 0; it < cases; it++) {
                Object om = v == 0 ? new workermanager.base.OfficeManager() : v == 1 ? new workermanager.fu1.OfficeManager()
                        : v == 2 ? new workermanager.fu2.OfficeManager() : new workermanager.fu3.OfficeManager();
                Ref ref = v <= 1 ? new RefTotal() : new Ref();
                StringBuilder log = new StringBuilder();
                int t = 0;
                for (int step = 0; step < 40; step++) {
                    String op = ops[v][rnd.nextInt(ops[v].length)];
                    if (op.equals("registerWorker")) t += 1 + rnd.nextInt(5);       // calls come in increasing time order
                    Object[] args = randomArgs(op, rnd, t);
                    Object exp = call(ref, op, args);
                    log.append("  ").append(op).append(Arrays.deepToString(args)).append(" -> expected ").append(exp).append('\n');
                    Check.Outcome got = Check.attempt(() -> call(om, op, args));
                    if (!got.matches(exp)) {
                        if (mismatches++ == 0) first = log + "  got: " + got;
                        break;
                    }
                }
            }
            String name = names[v] + ": random operation streams";
            if (mismatches == 0) Check.eq(name, 0, 0);
            else Check.fail(name, mismatches + " of " + cases + " random streams went wrong. First one:\n" + first);
        }
    }

    static Object[] randomArgs(String op, Random rnd, int t) {
        String[] ids = {"Ann", "Bob", "Cy"};
        String[] positions = {"Dev", "QA", "Lead"};
        String id = ids[rnd.nextInt(3)];
        switch (op) {
            case "addWorker": return new Object[]{id, positions[rnd.nextInt(3)], 1 + rnd.nextInt(5)};
            case "registerWorker": return new Object[]{id, t};
            case "get": return new Object[]{id};
            case "topNWorkers": return new Object[]{rnd.nextInt(4), positions[rnd.nextInt(3)]};
            case "promote": return new Object[]{id, positions[rnd.nextInt(3)], String.valueOf(1 + rnd.nextInt(5)), t + 1 + rnd.nextInt(10)};
            case "calcSalary": { int a = rnd.nextInt(t + 5); return new Object[]{id, a, a + rnd.nextInt(t + 5)}; }
            default: { int a = rnd.nextInt(t + 5); return new Object[]{a, a + 1 + rnd.nextInt(10)}; }
        }
    }
}
