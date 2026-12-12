package robotgrid.fu1;

import java.util.*;
import robotgrid.fu1.RobotGrid.Dir;
import robotgrid.fu1.RobotGrid.Pos;

/**
 * [FU1 NEW] Several robots on one grid that must never share a cell.
 *
 * Programs run in turns. Each turn every robot that still has work does one unit: one 90-degree turn or
 * one step ("F3" is three units), in the order the robots were added, so a robot that moves away frees
 * its cell for the robots after it in the same turn.
 * - A step into a wall or obstacle is blocked and the rest of that command is skipped (as in base).
 * - A step into another robot is not taken: the robot waits and retries next turn.
 * - If a whole turn passes in which nobody could do anything (everyone left is waiting, e.g. two robots
 *   facing each other, or waiting on a robot that has finished), the first waiting robot gives up its
 *   current command, recorded as blocked by that robot. That guarantees the run ends.
 * A program that does not parse is reported in errors and that robot does not move; the others still run.
 */
public class Fleet {
    public record RobotState(Pos pos, Dir heading) {
        @Override public String toString() { return pos + " " + heading; }
    }

    public record Event(int turn, String robot, int command, Pos at, String reason) {
        @Override public String toString() { return "t" + turn + " " + robot + " #" + command + " at " + at + ": " + reason; }
    }

    public record Report(Map<String, RobotState> robots, List<Event> blocked, Map<String, String> errors, int turns) {}

    /** One parsed command with the units still to do ("F3" starts with left = 3); expanded lazily. */
    private static final class Unit {
        final char op;
        final int command;
        int left;
        Unit(char op, int command, int left) { this.op = op; this.command = command; this.left = left; }
    }

    private final RobotGrid grid;
    private final Map<String, RobotState> robots = new LinkedHashMap<>();   // insertion order = turn order

    public Fleet(RobotGrid grid) { this.grid = grid; }

    public void addRobot(String id, Pos at, Dir heading) {
        if (robots.containsKey(id)) throw new IllegalArgumentException("duplicate robot " + id);
        if (!grid.inBounds(at) || grid.isObstacle(at)) throw new IllegalArgumentException("bad start " + at);
        if (occupant(at) != null) throw new IllegalArgumentException(at + " is taken by " + occupant(at));
        robots.put(id, new RobotState(at, heading));
    }

    public Map<String, RobotState> robots() { return Collections.unmodifiableMap(robots); }

    /** Runs every robot's program; robots without a program stay put. Positions persist across runs. */
    public Report run(Map<String, String> programs) {
        Map<String, String> errors = new TreeMap<>();
        Map<String, Deque<Unit>> queues = new LinkedHashMap<>();
        for (String id : programs.keySet()) if (!robots.containsKey(id)) errors.put(id, "unknown robot");
        for (String id : robots.keySet()) {
            if (!programs.containsKey(id)) continue;
            try {
                queues.put(id, expand(Commands.parse(programs.get(id))));
            } catch (Commands.CommandException e) {
                errors.put(id, e.getMessage());
            }
        }

        List<Event> blocked = new ArrayList<>();
        int turn = 0;
        while (queues.values().stream().anyMatch(q -> !q.isEmpty())) {
            turn++;
            boolean progress = false;
            String firstWaiting = null;
            for (Map.Entry<String, Deque<Unit>> e : queues.entrySet()) {
                String id = e.getKey();
                Deque<Unit> q = e.getValue();
                if (q.isEmpty()) continue;
                RobotState s = robots.get(id);
                Unit u = q.peek();
                if (u.op != 'F') {
                    done(q);
                    robots.put(id, new RobotState(s.pos(), u.op == 'L' ? s.heading().left() : s.heading().right()));
                    progress = true;
                    continue;
                }
                Pos next = s.pos().step(s.heading());
                String why = !grid.inBounds(next) ? "wall" : grid.isObstacle(next) ? "obstacle" : null;
                if (why != null) {
                    blocked.add(new Event(turn, id, u.command, s.pos(), why));
                    q.poll();                                      // skip the rest of this command
                    progress = true;
                } else if (occupant(next) != null) {
                    if (firstWaiting == null) firstWaiting = id;   // wait, keep the unit
                } else {
                    done(q);
                    robots.put(id, new RobotState(next, s.heading()));
                    progress = true;
                }
            }
            if (!progress) {                                       // deadlock: everyone left is waiting
                RobotState s = robots.get(firstWaiting);
                Deque<Unit> q = queues.get(firstWaiting);
                String other = occupant(s.pos().step(s.heading()));
                blocked.add(new Event(turn, firstWaiting, q.peek().command, s.pos(), "robot " + other));
                q.poll();
            }
        }
        return new Report(new LinkedHashMap<>(robots), blocked, errors, turn);
    }

    private static Deque<Unit> expand(List<RobotGrid.Command> cmds) {
        Deque<Unit> q = new ArrayDeque<>();
        for (int i = 0; i < cmds.size(); i++) {
            RobotGrid.Command c = cmds.get(i);
            int n = c.op() == 'F' ? c.count() : c.count() % 4;    // R5 = R1
            if (n > 0) q.add(new Unit(c.op(), i, n));
        }
        return q;
    }

    /** One unit of the head command is done. */
    private static void done(Deque<Unit> q) {
        if (--q.peek().left == 0) q.poll();
    }

    private String occupant(Pos p) {
        for (Map.Entry<String, RobotState> e : robots.entrySet()) if (e.getValue().pos().equals(p)) return e.getKey();
        return null;
    }
}
