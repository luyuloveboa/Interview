package taskmanager;

import java.lang.reflect.Method;
import java.util.*;
import testutil.Check;

public class TaskManagerTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        base();
        fu1();
        fu2();
        fu3();
        randomVsReference();
    }

    static List<String> L(String... s) { return new ArrayList<>(Arrays.asList(s)); }

    static void base() {
        Check.section("Task manager: base");
        steps("ex", new taskmanager.base.TaskManager(), new Object[][]{
                {"addTask", 0, "deploy", 3, "taskId1"},
                {"addTask", 0, "test", 5, "taskId2"},
                {"addTask", 0, "deploy", 3, "taskId3"},
                {"getTask", 0, "taskId1", "name:deploy, priority:3"},
                {"getTask", 0, "taskId99", ""},
                {"updateTask", 0, "taskId1", "deploy-v2", 4, true},
                {"updateTask", 0, "taskId99", "x", 1, false},
                {"getTask", 0, "taskId1", "name:deploy-v2, priority:4"},
        });
        steps("edge", new taskmanager.base.TaskManager(), new Object[][]{
                {"getTask", 1, "taskId1", ""},
                {"addTask", 2, "a b, c:d", 0, "taskId1"},                           // any characters, priority 0
                {"getTask", 3, "taskId1", "name:a b, c:d, priority:0"},
                {"addTask", 4, "big", 1_000_000_000, "taskId2"},
                {"getTask", 5, "taskId2", "name:big, priority:1000000000"},
                {"updateTask", 6, "taskId2", "big", 1_000_000_000, true},          // no-op update still true
                {"updateTask", 7, "taskid1", "x", 1, false},                        // ids are exact
                {"getTask", 8, "taskId3", ""},
        });
    }

    static void fu1() {
        Check.section("Task manager: FU1 (search + list)");
        steps("ex", new taskmanager.fu1.TaskManager(), new Object[][]{
                {"addTask", 0, "deploy", 3, "taskId1"},
                {"addTask", 0, "test", 5, "taskId2"},
                {"addTask", 0, "deploy", 3, "taskId3"},
                {"updateTask", 0, "taskId1", "deploy-v2", 4, true},
                {"searchTasks", 0, "deploy", 10, L("taskId1", "taskId3")},
                {"searchTasks", 0, "Deploy", 5, L()},
                {"searchTasks", 0, "deploy", 0, L()},
                {"searchTasks", 0, "deploy", 1, L("taskId1")},
                {"listTasksSorted", 0, 2, L("taskId2", "taskId1")},
                {"listTasksSorted", 0, 10, L("taskId2", "taskId1", "taskId3")},
        });
        taskmanager.fu1.TaskManager tm = new taskmanager.fu1.TaskManager();
        for (int i = 1; i <= 11; i++) tm.addTask(0, "job" + i, i == 10 || i == 2 ? 7 : 1);
        steps("edge", tm, new Object[][]{
                {"listTasksSorted", 0, 3, L("taskId2", "taskId10", "taskId1")},     // tie: numeric order, not string
                {"searchTasks", 0, "", 2, L("taskId2", "taskId10")},                // "" matches everything
                {"searchTasks", 0, "job1", 10, L("taskId10", "taskId1", "taskId11")},   // substring
                {"searchTasks", 0, "zzz", 10, L()},
                {"searchTasks", 0, "job", -5, L()},
                {"listTasksSorted", 0, 0, L()},
                {"listTasksSorted", 0, -1, L()},
                {"updateTask", 0, "taskId11", "job11", 100, true},
                {"listTasksSorted", 0, 2, L("taskId11", "taskId2")},                // reflects the update
        });
        Check.eq("empty store", () -> new taskmanager.fu1.TaskManager().listTasksSorted(0, 5), L());
    }

    static void fu2() {
        Check.section("Task manager: FU2 (users + quota)");
        steps("ex", new taskmanager.fu2.TaskManager(), new Object[][]{
                {"addTask", 0, "deploy-v2", 4, "taskId1"},
                {"addTask", 0, "test", 5, "taskId2"},
                {"addTask", 0, "deploy", 3, "taskId3"},
                {"addUser", 0, "alice", 2, true},
                {"addUser", 0, "alice", 3, false},
                {"addUser", 0, "bob", 1, true},
                {"assignTask", 10, "taskId1", "alice", 20, true},
                {"assignTask", 10, "taskId2", "alice", 30, true},
                {"assignTask", 10, "taskId3", "alice", 15, false},
                {"assignTask", 10, "taskId1", "bob", 25, true},
                {"getUserTasks", 15, "alice", L("taskId1", "taskId2")},
                {"getUserTasks", 20, "alice", L("taskId2")},
                {"getUserTasks", 30, "alice", L()},
        });
        steps("edge", new taskmanager.fu2.TaskManager(), new Object[][]{
                {"addTask", 0, "a", 1, "taskId1"},
                {"addTask", 0, "b", 1, "taskId2"},
                {"addTask", 0, "c", 1, "taskId3"},
                {"addUser", 0, "zero", 0, true},
                {"assignTask", 1, "taskId1", "zero", 5, false},                     // quota 0: never
                {"addUser", 0, "u", 2, true},
                {"assignTask", 1, "taskId9", "u", 5, false},                        // unknown task
                {"assignTask", 1, "taskId1", "ghost", 5, false},                    // unknown user
                {"assignTask", 10, "taskId1", "u", 20, true},
                {"assignTask", 15, "taskId1", "u", 25, false},                      // same pair overlaps
                {"assignTask", 20, "taskId1", "u", 30, true},                       // touching [10,20) is fine
                {"assignTask", 0, "taskId2", "u", 100, true},                       // [10,20) and [20,30) only touch: 1 + 1 <= 2
                {"assignTask", 5, "taskId3", "u", 12, false},                       // busiest point is t=10, an existing start
                {"assignTask", 0, "taskId3", "u", 10, true},                        // ends exactly when taskId1 starts
                {"getUserTasks", 9, "u", L("taskId2", "taskId3")},
                {"getUserTasks", 10, "u", L("taskId1", "taskId2")},
                {"getUserTasks", 50, "ghost", L()},
        });
    }

    static void fu3() {
        Check.section("Task manager: FU3 (complete + overdue)");
        steps("ex", new taskmanager.fu3.TaskManager(), new Object[][]{
                {"addTask", 0, "deploy-v2", 4, "taskId1"},
                {"addTask", 0, "test", 5, "taskId2"},
                {"addTask", 0, "fix", 3, "taskId3"},
                {"addUser", 0, "alice", 2, true},
                {"assignTask", 10, "taskId1", "alice", 20, true},
                {"assignTask", 10, "taskId2", "alice", 30, true},
                {"completeTask", 15, "taskId1", "alice", true},
                {"completeTask", 15, "taskId1", "alice", false},
                {"assignTask", 16, "taskId3", "alice", 25, true},
                {"completeTask", 25, "taskId2", "alice", true},
                {"getOverdueAssignments", 25, "alice", L("taskId3")},
                {"getOverdueAssignments", 30, "alice", L("taskId3")},
        });
        steps("edge", new taskmanager.fu3.TaskManager(), new Object[][]{
                {"addTask", 0, "a", 1, "taskId1"},
                {"addTask", 0, "b", 1, "taskId2"},
                {"addUser", 0, "u", 1, true},
                {"completeTask", 5, "taskId1", "u", false},                         // nothing assigned
                {"assignTask", 10, "taskId1", "u", 20, true},
                {"completeTask", 9, "taskId1", "u", false},                         // before it starts
                {"completeTask", 20, "taskId1", "u", false},                        // finish is exclusive
                {"completeTask", 12, "taskId9", "u", false},
                {"completeTask", 12, "taskId1", "nobody", false},
                {"assignTask", 12, "taskId2", "u", 15, false},                      // quota 1 still in use
                {"completeTask", 12, "taskId1", "u", true},
                {"getUserTasks", 12, "u", L()},                                     // no longer active
                {"assignTask", 12, "taskId2", "u", 15, true},                       // slot freed immediately
                {"assignTask", 13, "taskId1", "u", 14, false},                      // quota: taskId2 is active
                {"assignTask", 15, "taskId1", "u", 18, true},                       // the completed [10,12) doesn't block the pair
                {"assignTask", 18, "taskId1", "u", 19, true},
                {"getOverdueAssignments", 19, "u", L("taskId2", "taskId1", "taskId1")},   // same task twice
                {"getOverdueAssignments", 14, "u", L()},
                {"getOverdueAssignments", 50, "nobody", L()},
        });
    }

    static void steps(String label, Object target, Object[][] steps) {
        for (Object[] s : steps) {
            Object[] args = Arrays.copyOfRange(s, 1, s.length - 1);
            Object exp = s[s.length - 1];
            boolean anyOrder = s[0].equals("getUserTasks") || s[0].equals("getOverdueAssignments");
            Check.eq(label + ": " + s[0] + Arrays.deepToString(args), () -> norm(call(target, (String) s[0], args), anyOrder), norm(exp, anyOrder));
        }
    }

    @SuppressWarnings("unchecked")
    static Object norm(Object v, boolean anyOrder) {
        if (!anyOrder || !(v instanceof List)) return v;
        List<String> l = new ArrayList<>((List<String>) v);
        Collections.sort(l);
        return l;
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
    // Naive reference: checks the quota by counting active assignments at EVERY time unit.
    // ------------------------------------------------------------------------------------------

    public static class Ref {
        final Map<String, Object[]> tasks = new HashMap<>();               // id -> {num, name, priority}
        final Map<String, Integer> quota = new HashMap<>();
        final Map<String, List<int[]>> asg = new HashMap<>();              // user -> {taskNum, start, finish, completedAt or -1}
        int created = 0;

        public String addTask(int ts, String name, int p) { tasks.put("taskId" + (++created), new Object[]{created, name, p}); return "taskId" + created; }
        public boolean updateTask(int ts, String id, String name, int p) {
            Object[] t = tasks.get(id);
            if (t == null) return false;
            t[1] = name; t[2] = p;
            return true;
        }
        public String getTask(int ts, String id) { Object[] t = tasks.get(id); return t == null ? "" : "name:" + t[1] + ", priority:" + t[2]; }
        List<String> sorted(List<String> ids, int limit) {
            if (limit <= 0) return new ArrayList<>();
            ids.sort((a, b) -> {
                Object[] x = tasks.get(a), y = tasks.get(b);
                if (!x[2].equals(y[2])) return Integer.compare((Integer) y[2], (Integer) x[2]);
                return Integer.compare((Integer) x[0], (Integer) y[0]);
            });
            return new ArrayList<>(ids.subList(0, Math.min(limit, ids.size())));
        }
        public List<String> searchTasks(int ts, String f, int max) {
            List<String> ids = new ArrayList<>();
            for (String id : tasks.keySet()) if (((String) tasks.get(id)[1]).contains(f)) ids.add(id);
            return sorted(ids, max);
        }
        public List<String> listTasksSorted(int ts, int limit) { return sorted(new ArrayList<>(tasks.keySet()), limit); }
        public boolean addUser(int ts, String u, int q) { if (quota.containsKey(u)) return false; quota.put(u, q); asg.put(u, new ArrayList<>()); return true; }
        static int end(int[] a) { return a[3] >= 0 ? a[3] : a[2]; }
        public boolean assignTask(int ts, String id, String u, int fin) {
            if (!tasks.containsKey(id) || !quota.containsKey(u)) return false;
            int num = (Integer) tasks.get(id)[0];
            for (int[] a : asg.get(u)) if (a[0] == num && Math.max(a[1], ts) < Math.min(end(a), fin)) return false;
            for (int t = ts; t < fin; t++) {
                int c = 1;
                for (int[] a : asg.get(u)) if (a[1] <= t && t < end(a)) c++;
                if (c > quota.get(u)) return false;
            }
            asg.get(u).add(new int[]{num, ts, fin, -1});
            return true;
        }
        public List<String> getUserTasks(int ts, String u) {
            List<String> r = new ArrayList<>();
            if (asg.containsKey(u)) for (int[] a : asg.get(u)) if (a[1] <= ts && ts < end(a)) r.add("taskId" + a[0]);
            return r;
        }
        public boolean completeTask(int ts, String id, String u) {
            if (!tasks.containsKey(id) || !quota.containsKey(u)) return false;
            int num = (Integer) tasks.get(id)[0];
            for (int[] a : asg.get(u)) if (a[0] == num && a[3] < 0 && a[1] <= ts && ts < a[2]) { a[3] = ts; return true; }
            return false;
        }
        public List<String> getOverdueAssignments(int ts, String u) {
            List<String> r = new ArrayList<>();
            if (asg.containsKey(u)) for (int[] a : asg.get(u)) if (a[3] < 0 && a[2] <= ts) r.add("taskId" + a[0]);
            return r;
        }
    }

    static void randomVsReference() {
        Check.section("Task manager: random operation streams vs reference");
        String[][] ops = {
                {"addTask", "updateTask", "getTask"},
                {"addTask", "updateTask", "getTask", "searchTasks", "listTasksSorted"},
                {"addTask", "updateTask", "getTask", "searchTasks", "listTasksSorted", "addUser", "assignTask", "assignTask", "assignTask", "getUserTasks"},
                {"addTask", "updateTask", "getTask", "searchTasks", "listTasksSorted", "addUser", "assignTask", "assignTask", "assignTask", "getUserTasks",
                        "completeTask", "completeTask", "getOverdueAssignments"},
        };
        String[] names = {"base", "FU1", "FU2", "FU3"};
        Random rnd = new Random(61);
        int cases = 600;
        for (int v = 0; v < 4; v++) {
            int mismatches = 0;
            String first = null;
            for (int it = 0; it < cases; it++) {
                Object tm = v == 0 ? new taskmanager.base.TaskManager() : v == 1 ? new taskmanager.fu1.TaskManager()
                        : v == 2 ? new taskmanager.fu2.TaskManager() : new taskmanager.fu3.TaskManager();
                Ref ref = new Ref();
                StringBuilder log = new StringBuilder();
                for (int step = 0; step < 40; step++) {
                    String op = ops[v][rnd.nextInt(ops[v].length)];
                    Object[] args = randomArgs(op, rnd);
                    boolean anyOrder = op.equals("getUserTasks") || op.equals("getOverdueAssignments");
                    Object exp = norm(call(ref, op, args), anyOrder);
                    log.append("  ").append(op).append(Arrays.deepToString(args)).append(" -> expected ").append(exp).append('\n');
                    Check.Outcome got = Check.attempt(() -> norm(call(tm, op, args), anyOrder));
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

    static Object[] randomArgs(String op, Random rnd) {
        String[] taskNames = {"deploy", "deploy-v2", "test", "Deploy", "fix"};
        String[] filters = {"deploy", "Deploy", "", "x", "e"};
        String[] userIds = {"alice", "bob", "carol"};
        String id = "taskId" + (1 + rnd.nextInt(5)), u = userIds[rnd.nextInt(3)];
        int t = rnd.nextInt(20);
        switch (op) {
            case "addTask": return new Object[]{0, taskNames[rnd.nextInt(taskNames.length)], rnd.nextInt(4)};
            case "updateTask": return new Object[]{0, id, taskNames[rnd.nextInt(taskNames.length)], rnd.nextInt(4)};
            case "getTask": return new Object[]{0, id};
            case "searchTasks": return new Object[]{0, filters[rnd.nextInt(filters.length)], rnd.nextInt(5) - 1};
            case "listTasksSorted": return new Object[]{0, rnd.nextInt(5) - 1};
            case "addUser": return new Object[]{0, u, rnd.nextInt(3)};
            case "assignTask": return new Object[]{t, id, u, t + 1 + rnd.nextInt(8)};
            case "completeTask": return new Object[]{t, id, u};
            default: return new Object[]{t, u};
        }
    }
}
