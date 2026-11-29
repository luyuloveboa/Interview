package workqueue;

import java.lang.reflect.Method;
import java.util.*;
import testutil.Check;

public class WorkQueueTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        base();
        fu1();
        randomVsReference();
    }

    static List<Integer> L(Integer... v) { return new ArrayList<>(Arrays.asList(v)); }

    static void base() {
        Check.section("Work queue: base (leases, retries, DLQ)");
        steps("ex", new workqueue.base.WorkQueue(new int[]{10, 20}, 3, 2), new Object[][]{
                {"reserve", 0, L(10, 1)},
                {"reserve", 0, L(20, 2)},
                {"complete", 20, 2, 1, true},
                {"reserve", 3, L(10, 3)},
                {"complete", 10, 1, 3, false},
                {"fail", 10, 3, 4, true},
                {"getDeadLetterTaskIds", 4, L(10)},
                {"reserve", 4, L()},
        });
        steps("edge", new workqueue.base.WorkQueue(new int[]{1, 2, 3}, 5, 3), new Object[][]{
                {"complete", 1, 1, 0, false},                                       // never reserved
                {"reserve", 0, L(1, 1)},
                {"complete", 1, 2, 1, false},                                       // wrong token
                {"complete", 2, 1, 1, false},                                       // token of another task
                {"complete", 99, 1, 1, false},                                      // unknown task
                {"fail", 1, 1, 2, true},                                            // retried: back of the queue
                {"reserve", 2, L(2, 2)},
                {"reserve", 2, L(3, 3)},
                {"reserve", 2, L(1, 4)},
                {"fail", 1, 4, 3, true},
                {"complete", 2, 2, 7, false},                                       // expires at 7: not valid at 7
                {"reserve", 7, L(1, 5)},                                            // 1 was retried at t=3
                {"reserve", 7, L(2, 6)},                                            // 2 and 3 both expired at 7:
                {"reserve", 7, L(3, 7)},                                            //   tie broken by token (2 before 3)
                {"reserve", 7, L()},
                {"fail", 1, 5, 8, true},                                            // 3rd attempt used: dead letter
                {"complete", 1, 5, 8, false},                                       // stale now
                {"getDeadLetterTaskIds", 8, L(1)},
                {"complete", 3, 7, 11, true},                                       // lease runs until 12
                {"getDeadLetterTaskIds", 12, L(1)},                                 // 2's lease expired: 2 of 3 attempts, retried
                {"reserve", 12, L(2, 8)},
                {"getDeadLetterTaskIds", 17, L(1, 2)},                              // its 3rd lease expired: dead
                {"reserve", 17, L()},
        });
        steps("lease ties by token", new workqueue.base.WorkQueue(new int[]{5, 6, 7}, 2, 1), new Object[][]{
                {"reserve", 0, L(5, 1)},
                {"reserve", 0, L(6, 2)},
                {"reserve", 1, L(7, 3)},
                {"getDeadLetterTaskIds", 3, L(5, 6, 7)},                            // expiry 2, 2, 3
        });
    }

    static void fu1() {
        Check.section("Work queue: FU1 (dependencies)");
        steps("ex", new workqueue.fu1.WorkQueue(new int[]{1, 2, 3, 4}, new int[][]{{1, 2}, {1, 3}, {2, 4}, {3, 4}}, 5, 2), new Object[][]{
                {"reserve", 0, L(1, 1)},
                {"complete", 1, 1, 1, true},
                {"reserve", 1, L(2, 2)},
                {"reserve", 1, L(3, 3)},
                {"complete", 2, 2, 2, true},
                {"reserve", 2, L()},
                {"complete", 3, 3, 2, true},
                {"reserve", 2, L(4, 4)},
        });
        steps("edge", new workqueue.fu1.WorkQueue(new int[]{9, 8, 7, 6, 5}, new int[][]{{5, 8}, {5, 9}, {7, 6}}, 3, 1), new Object[][]{
                {"reserve", 0, L(7, 1)},                                            // ready in taskIds order: 7, 5
                {"reserve", 0, L(5, 2)},
                {"reserve", 0, L()},                                                // 9, 8, 6 blocked
                {"complete", 8, 1, 1, false},                                       // blocked task was never reserved
                {"complete", 5, 2, 1, true},                                        // releases 9 and 8 in taskIds order
                {"reserve", 1, L(9, 3)},
                {"reserve", 1, L(8, 4)},
                {"fail", 7, 1, 2, true},                                            // maxAttempts 1: dead, never completed
                {"getDeadLetterTaskIds", 2, L(7)},                                  // 6 stays blocked, not dead-lettered
                {"reserve", 2, L()},
                {"getDeadLetterTaskIds", 10, L(7, 9, 8)},                           // leases of 9 and 8 expired at 4
        });
        steps("no dependencies = base", new workqueue.fu1.WorkQueue(new int[]{10, 20}, new int[0][], 3, 2), new Object[][]{
                {"reserve", 0, L(10, 1)},
                {"reserve", 0, L(20, 2)},
                {"complete", 20, 2, 1, true},
                {"reserve", 3, L(10, 3)},
                {"complete", 10, 1, 3, false},
                {"fail", 10, 3, 4, true},
                {"getDeadLetterTaskIds", 4, L(10)},
                {"reserve", 4, L()},
        });
        steps("expired prerequisite retries before releasing", new workqueue.fu1.WorkQueue(new int[]{1, 2}, new int[][]{{1, 2}}, 2, 2), new Object[][]{
                {"reserve", 0, L(1, 1)},
                {"reserve", 2, L(1, 2)},                                            // expired at 2, second attempt
                {"complete", 1, 1, 2, false},                                       // stale token does not release 2
                {"reserve", 2, L()},
                {"complete", 1, 2, 3, true},
                {"reserve", 3, L(2, 3)},
        });
        Check.eq("long chain of 10^4 tasks", () -> {
            int n = 10_000;
            int[] ids = new int[n];
            int[][] deps = new int[n - 1][];
            for (int i = 0; i < n; i++) ids[i] = i;
            for (int i = 0; i + 1 < n; i++) deps[i] = new int[]{i, i + 1};
            workqueue.fu1.WorkQueue q = new workqueue.fu1.WorkQueue(ids, deps, 10, 1);
            int done = 0;
            for (int now = 0; ; now++) {
                int[] r = q.reserve(now);
                if (r.length == 0) break;
                if (q.complete(r[0], r[1], now)) done++;
            }
            return done;
        }, 10_000);
    }

    static void steps(String label, Object target, Object[][] steps) {
        for (Object[] s : steps) {
            Object[] args = Arrays.copyOfRange(s, 1, s.length - 1);
            Check.eq(label + ": " + s[0] + Arrays.deepToString(args), () -> norm(call(target, (String) s[0], args)), s[s.length - 1]);
        }
    }

    static Object norm(Object v) {
        if (!(v instanceof int[])) return v;
        List<Integer> l = new ArrayList<>();
        for (int x : (int[]) v) l.add(x);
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
    // Naive reference: rescans every reservation on every call and sorts the expired ones;
    // re-checks all prerequisites of every blocked task after each completion.
    // ------------------------------------------------------------------------------------------

    public static class Ref {
        final int[] ids;
        final int lease, max;
        final Map<Integer, String> state = new HashMap<>();
        final Map<Integer, Integer> attempts = new HashMap<>();
        final List<int[]> res = new ArrayList<>();                     // {taskId, token, expiresAt, live 1/0}
        final List<Integer> ready = new ArrayList<>(), dead = new ArrayList<>();
        final Map<Integer, List<Integer>> prereqs = new HashMap<>();
        int tok = 0;

        Ref(int[] ids, int[][] deps, int lease, int max) {
            this.ids = ids; this.lease = lease; this.max = max;
            for (int id : ids) { prereqs.put(id, new ArrayList<>()); attempts.put(id, 0); }
            for (int[] d : deps) prereqs.get(d[1]).add(d[0]);
            for (int id : ids) { if (prereqs.get(id).isEmpty()) { state.put(id, "ready"); ready.add(id); } else state.put(id, "blocked"); }
        }

        void expire(int now) {
            List<int[]> ex = new ArrayList<>();
            for (int[] r : res) if (r[3] == 1 && r[2] <= now) ex.add(r);
            ex.sort((a, b) -> a[2] != b[2] ? Integer.compare(a[2], b[2]) : Integer.compare(a[1], b[1]));
            for (int[] r : ex) { r[3] = 0; retry(r[0]); }
        }
        void retry(int id) {
            if (attempts.get(id) < max) { state.put(id, "ready"); ready.add(id); } else { state.put(id, "dead"); dead.add(id); }
        }
        int[] current(int id, int token, int now) {
            for (int[] r : res) if (r[0] == id && r[1] == token && r[3] == 1 && now < r[2]) return r;
            return null;
        }
        public List<Integer> reserve(int now) {
            expire(now);
            if (ready.isEmpty()) return L();
            int id = ready.remove(0);
            state.put(id, "reserved");
            attempts.put(id, attempts.get(id) + 1);
            res.add(new int[]{id, ++tok, now + lease, 1});
            return L(id, tok);
        }
        public boolean complete(int id, int token, int now) {
            expire(now);
            int[] r = current(id, token, now);
            if (r == null) return false;
            r[3] = 0;
            state.put(id, "done");
            for (int x : ids) {
                if (!state.get(x).equals("blocked")) continue;
                boolean all = true;
                for (int p : prereqs.get(x)) if (!state.get(p).equals("done")) all = false;
                if (all) { state.put(x, "ready"); ready.add(x); }
            }
            return true;
        }
        public boolean fail(int id, int token, int now) {
            expire(now);
            int[] r = current(id, token, now);
            if (r == null) return false;
            r[3] = 0;
            retry(id);
            return true;
        }
        public List<Integer> getDeadLetterTaskIds(int now) { expire(now); return new ArrayList<>(dead); }
    }

    static void randomVsReference() {
        Check.section("Work queue: random operation streams vs reference");
        Random rnd = new Random(81);
        int cases = 800;
        for (int v = 0; v < 2; v++) {
            int mismatches = 0;
            String first = null;
            for (int it = 0; it < cases; it++) {
                int n = 1 + rnd.nextInt(6), lease = 1 + rnd.nextInt(4), max = 1 + rnd.nextInt(3);
                int[] ids = new int[n];
                List<Integer> pool = new ArrayList<>();
                for (int i = 0; i < 20; i++) pool.add(i * 3);
                Collections.shuffle(pool, rnd);
                for (int i = 0; i < n; i++) ids[i] = pool.get(i);
                List<int[]> deps = new ArrayList<>();
                if (v == 1) for (int i = 0; i < n; i++) for (int j = i + 1; j < n; j++) if (rnd.nextInt(4) == 0) deps.add(new int[]{ids[i], ids[j]});
                int[][] d = deps.toArray(new int[0][]);
                Object q = v == 0 ? new workqueue.base.WorkQueue(ids, lease, max) : new workqueue.fu1.WorkQueue(ids, d, lease, max);
                Ref ref = new Ref(ids, d, lease, max);
                StringBuilder log = new StringBuilder("ids " + Arrays.toString(ids) + " deps " + Arrays.deepToString(d) + " lease " + lease + " max " + max + "\n");
                int now = 0, tokens = 0;
                for (int step = 0; step < 40; step++) {
                    now += rnd.nextInt(3);
                    String op = new String[]{"reserve", "reserve", "complete", "complete", "fail", "getDeadLetterTaskIds"}[rnd.nextInt(6)];
                    Object[] args = op.equals("reserve") || op.equals("getDeadLetterTaskIds") ? new Object[]{now}
                            : new Object[]{ids[rnd.nextInt(n)], 1 + rnd.nextInt(tokens + 1), now};
                    Object exp = call(ref, op, args);
                    if (op.equals("reserve") && !((List<?>) exp).isEmpty()) tokens++;
                    log.append("  ").append(op).append(Arrays.toString(args)).append(" -> expected ").append(exp).append('\n');
                    Check.Outcome got = Check.attempt(() -> norm(call(q, op, args)));
                    if (!got.matches(exp)) {
                        if (mismatches++ == 0) first = log + "  got: " + got;
                        break;
                    }
                }
            }
            String name = (v == 0 ? "base" : "FU1") + ": random operation streams";
            if (mismatches == 0) Check.eq(name, 0, 0);
            else Check.fail(name, mismatches + " of " + cases + " random streams went wrong. First one:\n" + first);
        }
    }
}
