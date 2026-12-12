package robotgrid;

import java.util.*;
import testutil.Check;

public class RobotGridTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        base();
        fu1Parse();
        fu1Fleet();
        fu1Deadlock();
        fu2Path();
        fu2RandomVsReference();
    }

    static String err(Runnable r) {
        try { r.run(); return "ok"; } catch (RuntimeException e) { return e.getMessage(); }
    }

    // ---------------------------------------------------------------- base

    static robotgrid.base.RobotGrid.Pos bp(int x, int y) { return new robotgrid.base.RobotGrid.Pos(x, y); }

    static void base() {
        Check.section("base: one robot, obstacles, walls");
        var N = robotgrid.base.RobotGrid.Dir.N;
        var g = new robotgrid.base.RobotGrid(5, 5, Set.of(bp(2, 2)));
        Check.eq("no commands", g.run(bp(0, 0), N, "").toString(), "(0,0) N blocked=[]");
        Check.eq("forward", g.run(bp(0, 0), N, "F").toString(), "(0,1) N blocked=[]");
        Check.eq("turns", g.run(bp(0, 0), N, "R").heading(), robotgrid.base.RobotGrid.Dir.E);
        Check.eq("left wraps N -> W", g.run(bp(0, 0), N, "L").heading(), robotgrid.base.RobotGrid.Dir.W);
        Check.eq("count on F", g.run(bp(0, 0), N, "F3").pos(), bp(0, 3));
        Check.eq("R2 turns around", g.run(bp(0, 0), N, "R2").heading(), robotgrid.base.RobotGrid.Dir.S);
        Check.eq("R5 = R", g.run(bp(0, 0), N, "R5").heading(), robotgrid.base.RobotGrid.Dir.E);
        Check.eq("whitespace ignored", g.run(bp(0, 0), N, " R F2\tL F ").pos(), bp(2, 1));
        Check.eq("wall stops, rest of F skipped, later commands run",
                g.run(bp(0, 0), N, "F9 R F").toString(), "(1,4) E blocked=[#0 at (0,4): wall]");
        Check.eq("obstacle", g.run(bp(2, 0), N, "F3").toString(), "(2,1) N blocked=[#0 at (2,1): obstacle]");
        Check.eq("several blocked moves", g.run(bp(0, 0), robotgrid.base.RobotGrid.Dir.S, "F L2 F5 F").blocked().toString(),
                "[#0 at (0,0): wall, #2 at (0,4): wall, #3 at (0,4): wall]");
        Check.eq("walk around the obstacle", g.run(bp(2, 0), N, "F R F L F2 L F R").toString(), "(2,3) N blocked=[]");
        Check.eq("1x1 grid", new robotgrid.base.RobotGrid(1, 1, Set.of()).run(bp(0, 0), N, "F R F").blocked().size(), 2);

        Check.section("base: bad input");
        Check.eq("unknown command", err(() -> g.run(bp(0, 0), N, "FX")), "unknown command 'X' at 1");
        Check.eq("lowercase rejected", err(() -> g.run(bp(0, 0), N, "f")), "unknown command 'f' at 0");
        Check.eq("F0 rejected", err(() -> g.run(bp(0, 0), N, "F0")), "count must be 1..1000000 at 1");
        Check.eq("huge count rejected, no overflow", err(() -> g.run(bp(0, 0), N, "F99999999999999999999")),
                "count must be 1..1000000 at 1");
        Check.eq("start on obstacle", err(() -> g.run(bp(2, 2), N, "F")), "bad start (2,2)");
        Check.eq("start outside", err(() -> g.run(bp(5, 0), N, "F")), "bad start (5,0)");
        Check.eq("obstacle outside grid", err(() -> new robotgrid.base.RobotGrid(2, 2, Set.of(bp(2, 0)))),
                "obstacle outside grid: (2,0)");
        Check.eq("empty grid", err(() -> new robotgrid.base.RobotGrid(0, 3, Set.of())), "grid must be at least 1x1");
    }

    // ---------------------------------------------------------------- FU1

    static robotgrid.fu1.RobotGrid.Pos p1(int x, int y) { return new robotgrid.fu1.RobotGrid.Pos(x, y); }

    static String parse1(String s) {
        try { return robotgrid.fu1.Commands.parse(s).toString(); }
        catch (robotgrid.fu1.Commands.CommandException e) { return "error@" + e.position + ": " + e.getMessage(); }
    }

    static void fu1Parse() {
        Check.section("FU1: command parser");
        Check.eq("ok", parse1("F3 L R2"), "[Command[op=F, count=3], Command[op=L, count=1], Command[op=R, count=2]]");
        Check.eq("empty", parse1("   "), "[]");
        Check.eq("bad letter has its position", parse1("F2 Q"), "error@3: unknown command 'Q' at 3");
        Check.eq("leading digit", parse1("3F"), "error@0: count without a command at 0");
        Check.eq("zero count", parse1("LF00"), "error@2: count must be 1..1000000 at 2");
        Check.eq("null program", parse1(null), "error@0: missing program at 0");
        Check.eq("space between letter and count is two tokens", parse1("F 3"), "error@2: count without a command at 2");
    }

    static void fu1Fleet() {
        Check.section("FU1: fleet in turns");
        var N = robotgrid.fu1.RobotGrid.Dir.N;
        var E = robotgrid.fu1.RobotGrid.Dir.E;
        var g = new robotgrid.fu1.RobotGrid(6, 6, Set.of(p1(3, 3)));
        var f = new robotgrid.fu1.Fleet(g);
        f.addRobot("a", p1(0, 1), N);
        f.addRobot("b", p1(0, 0), N);
        Check.eq("duplicate id", err(() -> f.addRobot("a", p1(5, 5), N)), "duplicate robot a");
        Check.eq("occupied start", err(() -> f.addRobot("c", p1(0, 0), N)), "(0,0) is taken by b");
        Check.eq("start on obstacle", err(() -> f.addRobot("c", p1(3, 3), N)), "bad start (3,3)");

        var r = f.run(Map.of("a", "F2", "b", "F2"));
        Check.eq("follower moves into the freed cell in the same turn", r.robots().toString(), "{a=(0,3) N, b=(0,2) N}");
        Check.eq("no waiting needed", r.blocked(), List.of());
        Check.eq("two turns", r.turns(), 2);

        var f2 = new robotgrid.fu1.Fleet(g);
        f2.addRobot("lead", p1(0, 0), E);                          // added first, so moves first
        f2.addRobot("tail", p1(1, 1), robotgrid.fu1.RobotGrid.Dir.S);
        var r2 = f2.run(Map.of("lead", "F F", "tail", "F"));
        // turn 1: lead -> (1,0); tail wants (1,0): waits. turn 2: lead -> (2,0); tail -> (1,0)
        Check.eq("blocked robot waits, then moves", r2.robots().toString(), "{lead=(2,0) E, tail=(1,0) S}");
        Check.eq("waiting is not a blocked move", r2.blocked(), List.of());
        Check.eq("took two turns", r2.turns(), 2);

        var f3 = new robotgrid.fu1.Fleet(g);
        f3.addRobot("a", p1(2, 2), E);
        f3.addRobot("b", p1(0, 0), N);
        var r3 = f3.run(new LinkedHashMap<>(Map.of("a", "F2", "b", "F5 X", "ghost", "F")));
        Check.eq("parse error and unknown robot reported", r3.errors().toString(),
                "{b=unknown command 'X' at 3, ghost=unknown robot}");
        Check.eq("robot with a bad program stays put, others run", r3.robots().toString(), "{a=(4,2) E, b=(0,0) N}");

        var r4 = f3.run(Map.of("a", "L F"));
        Check.eq("turn then step, nothing blocked", r4.blocked(), List.of());
        Check.eq("position after", f3.robots().get("a").toString(), "(4,3) N");
        var r5 = f3.run(Map.of("a", "L F2 R"));
        Check.eq("obstacle, rest of F2 skipped, R still runs", r5.blocked().toString(), "[t2 a #1 at (4,3): obstacle]");
        Check.eq("heading after", f3.robots().get("a").toString(), "(4,3) N");
        Check.eq("wall", f3.run(Map.of("a", "F9")).blocked().toString(), "[t3 a #0 at (4,5): wall]");
        var big = f3.run(Map.of("a", "R F1000000 L1000000"));
        Check.eq("huge counts are not expanded up front", big.blocked().toString() + " " + f3.robots().get("a"),
                "[t3 a #1 at (5,5): wall] (5,5) E");
    }

    static void fu1Deadlock() {
        Check.section("FU1: deadlocks end");
        var g = new robotgrid.fu1.RobotGrid(5, 1, Set.of());
        var f = new robotgrid.fu1.Fleet(g);
        f.addRobot("a", p1(1, 0), robotgrid.fu1.RobotGrid.Dir.E);
        f.addRobot("b", p1(2, 0), robotgrid.fu1.RobotGrid.Dir.W);
        var r = f.run(Map.of("a", "F", "b", "F"));
        Check.eq("head-on: first waiting robot gives up, then the other",
                r.blocked().toString(), "[t1 a #0 at (1,0): robot b, t2 b #0 at (2,0): robot a]");
        Check.eq("nobody moved", r.robots().toString(), "{a=(1,0) E, b=(2,0) W}");
        Check.eq("nobody passed through anybody", r.turns(), 2);

        var f2 = new robotgrid.fu1.Fleet(g);
        f2.addRobot("a", p1(1, 0), robotgrid.fu1.RobotGrid.Dir.E);
        f2.addRobot("b", p1(2, 0), robotgrid.fu1.RobotGrid.Dir.W);
        var r2 = f2.run(Map.of("a", "F R2 F", "b", "F"));
        Check.eq("a gives up, turns away, b then follows", r2.robots().toString(), "{a=(0,0) W, b=(1,0) W}");
        Check.eq("only a's first move was blocked", r2.blocked().toString(), "[t1 a #0 at (1,0): robot b]");

        var f3 = new robotgrid.fu1.Fleet(g);
        f3.addRobot("a", p1(0, 0), robotgrid.fu1.RobotGrid.Dir.E);
        f3.addRobot("parked", p1(1, 0), robotgrid.fu1.RobotGrid.Dir.E);
        var r3 = f3.run(Map.of("a", "F3"));
        Check.eq("waiting on a robot that never moves ends", r3.blocked().toString(), "[t1 a #0 at (0,0): robot parked]");

        // stress: many robots shuffling on a small grid; must end, never overlap
        Random rnd = new Random(7);
        boolean ok = true;
        for (int trial = 0; trial < 50 && ok; trial++) {
            var g4 = new robotgrid.fu1.RobotGrid(4, 4, Set.of(p1(1, 1)));
            var f4 = new robotgrid.fu1.Fleet(g4);
            Map<String, String> progs = new LinkedHashMap<>();
            int id = 0;
            for (int x = 0; x < 4; x++) for (int y = 0; y < 4; y++) {
                if ((x == 1 && y == 1) || rnd.nextInt(3) != 0) continue;
                String name = "r" + id++;
                f4.addRobot(name, p1(x, y), robotgrid.fu1.RobotGrid.Dir.values()[rnd.nextInt(4)]);
                StringBuilder sb = new StringBuilder();
                for (int k = 0; k < 8; k++) sb.append("FFLR".charAt(rnd.nextInt(4)));
                progs.put(name, sb.toString());
            }
            var out = Check.attempt(() -> f4.run(progs));
            if (out.error != null) { ok = false; break; }
            Set<Object> cells = new HashSet<>();
            for (var s : f4.robots().values()) ok &= cells.add(s.pos()) && g4.inBounds(s.pos()) && !g4.isObstacle(s.pos());
        }
        Check.eq("random crowds end with no two robots in one cell", ok, true);
    }

    // ---------------------------------------------------------------- FU2

    static robotgrid.fu2.RobotGrid.Pos p2(int x, int y) { return new robotgrid.fu2.RobotGrid.Pos(x, y); }

    static void fu2Path() {
        Check.section("FU2: shortest path");
        var N = robotgrid.fu2.RobotGrid.Dir.N;
        var E = robotgrid.fu2.RobotGrid.Dir.E;
        var g = new robotgrid.fu2.RobotGrid(5, 5, Set.of(p2(1, 0), p2(1, 1), p2(1, 2), p2(1, 3)));
        var f = new robotgrid.fu2.Fleet(g);
        f.addRobot("a", p2(0, 0), N);
        Check.eq("already there", f.pathTo("a", p2(0, 0)), Optional.of(""));
        Check.eq("straight line, compressed", f.pathTo("a", p2(0, 3)), Optional.of("F3"));
        Check.eq("around the wall of obstacles", f.pathTo("a", p2(2, 0)), Optional.of("F4RF2RF4"));
        Check.eq("turn around uses the fewest turns", new robotgrid.fu2.Fleet(g) {{ addRobot("z", p2(4, 4), N); }}
                .pathTo("z", p2(4, 2)), Optional.of("L2F2"));
        Check.eq("target is an obstacle", f.pathTo("a", p2(1, 1)), Optional.empty());
        Check.eq("target outside", f.pathTo("a", p2(9, 9)), Optional.empty());
        Check.eq("unknown robot", err(() -> f.pathTo("nope", p2(0, 1))), "unknown robot nope");

        f.addRobot("b", p2(1, 4), E);                              // plugs the only gap
        Check.eq("other robot blocks the only route", f.pathTo("a", p2(2, 0)), Optional.empty());
        Check.eq("target occupied by another robot", f.pathTo("a", p2(1, 4)), Optional.empty());
        Check.eq("other robot can still reach", f.pathTo("b", p2(2, 0)), Optional.of("FRF4"));

        var path = f.pathTo("b", p2(4, 0)).orElseThrow();
        var r = f.run(Map.of("b", path));
        Check.eq("running the plan reaches the target with no blocks", r.robots().get("b").pos() + " " + r.blocked(), "(4,0) []");
        Check.eq("compress", robotgrid.fu2.Fleet.compress("FFFLFFRRF"), "F3LF2R2F");
    }

    /** Reference: plain BFS over (x, y, dir) on int arrays, unit cost per step / turn. */
    static int refDistance(int w, int h, boolean[][] blocked, int sx, int sy, int sd, int tx, int ty) {
        int[] dx = {0, 1, 0, -1}, dy = {1, 0, -1, 0};
        int[][][] dist = new int[w][h][4];
        for (int[][] a : dist) for (int[] b : a) Arrays.fill(b, -1);
        ArrayDeque<int[]> q = new ArrayDeque<>();
        dist[sx][sy][sd] = 0;
        q.add(new int[]{sx, sy, sd});
        while (!q.isEmpty()) {
            int[] s = q.poll();
            int d0 = dist[s[0]][s[1]][s[2]];
            if (s[0] == tx && s[1] == ty) return d0;
            int nx = s[0] + dx[s[2]], ny = s[1] + dy[s[2]];
            int[][] next = {{nx, ny, s[2]}, {s[0], s[1], (s[2] + 1) % 4}, {s[0], s[1], (s[2] + 3) % 4}};
            for (int[] n : next) {
                if (n[0] < 0 || n[1] < 0 || n[0] >= w || n[1] >= h || blocked[n[0]][n[1]]) continue;
                if (dist[n[0]][n[1]][n[2]] >= 0) continue;
                dist[n[0]][n[1]][n[2]] = d0 + 1;
                q.add(n);
            }
        }
        return -1;
    }

    static int units(String compressed) {
        var cmds = robotgrid.fu2.Commands.parse(compressed);
        int n = 0;
        for (var c : cmds) n += c.count();
        return n;
    }

    static void fu2RandomVsReference() {
        Check.section("FU2: random grids vs reference BFS");
        Random rnd = new Random(42);
        int mismatches = 0, reachable = 0, trials = 300;
        String firstBad = null;
        for (int t = 0; t < trials; t++) {
            int w = 2 + rnd.nextInt(7), h = 2 + rnd.nextInt(7);
            boolean[][] blocked = new boolean[w][h];
            Set<robotgrid.fu2.RobotGrid.Pos> obstacles = new HashSet<>();
            for (int x = 0; x < w; x++) for (int y = 0; y < h; y++)
                if (rnd.nextInt(4) == 0) { blocked[x][y] = true; obstacles.add(p2(x, y)); }
            int sx = rnd.nextInt(w), sy = rnd.nextInt(h), tx = rnd.nextInt(w), ty = rnd.nextInt(h);
            obstacles.remove(p2(sx, sy)); blocked[sx][sy] = false;
            var g = new robotgrid.fu2.RobotGrid(w, h, obstacles);
            var f = new robotgrid.fu2.Fleet(g);
            int sd = rnd.nextInt(4);
            f.addRobot("r", p2(sx, sy), robotgrid.fu2.RobotGrid.Dir.values()[sd]);
            int other = -1;
            if (rnd.nextBoolean()) {                               // a second robot acts as an obstacle
                int ox = rnd.nextInt(w), oy = rnd.nextInt(h);
                if (!blocked[ox][oy] && !(ox == sx && oy == sy)) { f.addRobot("o", p2(ox, oy), robotgrid.fu2.RobotGrid.Dir.N); blocked[ox][oy] = true; }
            }
            int want = blocked[tx][ty] ? -1 : refDistance(w, h, blocked, sx, sy, sd, tx, ty);
            var got = f.pathTo("r", p2(tx, ty));
            int gotUnits = got.map(RobotGridTest::units).orElse(-1);
            boolean ok = gotUnits == want;
            if (ok && got.isPresent()) {
                reachable++;
                var r = f.run(Map.of("r", got.get()));
                ok = r.blocked().isEmpty() && r.robots().get("r").pos().equals(p2(tx, ty));
            }
            if (!ok) { mismatches++; if (firstBad == null) firstBad = "trial " + t + ": got " + got + ", want " + want; }
        }
        Check.eq("plans are optimal and drive the robot to the target", firstBad == null ? "all ok" : firstBad, "all ok");
        Check.eq("mismatches", mismatches, 0);
        Check.eq("enough reachable cases tested", reachable > 150, true);
    }
}
