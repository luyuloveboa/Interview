package robotgrid.base;

import java.util.*;

/**
 * One robot on a width x height grid. x grows east, y grows north, (0,0) is the south-west corner.
 *
 * Commands: F (one step forward), L / R (turn 90 degrees), each optionally followed by a count:
 * "F3" = three steps, "R2" = turn around. Whitespace between commands is ignored.
 * A step into a wall or an obstacle is not taken: the robot stays where it is, the move is recorded as
 * blocked, and the rest of that command (the remaining steps of "F3") is skipped. Later commands still run.
 */
public class RobotGrid {
    public enum Dir {
        N(0, 1), E(1, 0), S(0, -1), W(-1, 0);
        public final int dx, dy;
        Dir(int dx, int dy) { this.dx = dx; this.dy = dy; }
        public Dir left() { return values()[(ordinal() + 3) % 4]; }
        public Dir right() { return values()[(ordinal() + 1) % 4]; }
    }

    public record Pos(int x, int y) {
        public Pos step(Dir d) { return new Pos(x + d.dx, y + d.dy); }
        @Override public String toString() { return "(" + x + "," + y + ")"; }
    }

    /** command = index of the command in the parsed program; at = where the robot stood. */
    public record Blocked(int command, Pos at, String reason) {
        @Override public String toString() { return "#" + command + " at " + at + ": " + reason; }
    }

    public record Result(Pos pos, Dir heading, List<Blocked> blocked) {
        @Override public String toString() { return pos + " " + heading + " blocked=" + blocked; }
    }

    record Command(char op, int count) {}

    static final int MAX_COUNT = 1_000_000;

    private final int width, height;
    private final Set<Pos> obstacles;

    public RobotGrid(int width, int height, Set<Pos> obstacles) {
        if (width <= 0 || height <= 0) throw new IllegalArgumentException("grid must be at least 1x1");
        this.width = width;
        this.height = height;
        this.obstacles = Set.copyOf(obstacles);
        for (Pos p : this.obstacles) if (!inBounds(p)) throw new IllegalArgumentException("obstacle outside grid: " + p);
    }

    public boolean inBounds(Pos p) { return p.x() >= 0 && p.y() >= 0 && p.x() < width && p.y() < height; }

    public boolean isObstacle(Pos p) { return obstacles.contains(p); }

    public Result run(Pos start, Dir heading, String program) {
        if (!inBounds(start) || isObstacle(start)) throw new IllegalArgumentException("bad start " + start);
        List<Command> cmds = parse(program);                       // parse everything first: a typo moves nothing
        Pos pos = start;
        Dir dir = heading;
        List<Blocked> blocked = new ArrayList<>();
        for (int i = 0; i < cmds.size(); i++) {
            Command c = cmds.get(i);
            if (c.op() == 'L') { for (int k = 0; k < c.count() % 4; k++) dir = dir.left(); continue; }
            if (c.op() == 'R') { for (int k = 0; k < c.count() % 4; k++) dir = dir.right(); continue; }
            for (int k = 0; k < c.count(); k++) {
                Pos next = pos.step(dir);
                String why = !inBounds(next) ? "wall" : isObstacle(next) ? "obstacle" : null;
                if (why != null) { blocked.add(new Blocked(i, pos, why)); break; }   // skip the rest of this command
                pos = next;
            }
        }
        return new Result(pos, dir, blocked);
    }

    /** Throws IllegalArgumentException naming the index of the first bad character. */
    static List<Command> parse(String program) {
        List<Command> out = new ArrayList<>();
        int i = 0, n = program.length();
        while (i < n) {
            char c = program.charAt(i);
            if (Character.isWhitespace(c)) { i++; continue; }
            if (c != 'F' && c != 'L' && c != 'R') throw new IllegalArgumentException("unknown command '" + c + "' at " + i);
            int start = ++i;
            long count = 0;
            while (i < n && program.charAt(i) >= '0' && program.charAt(i) <= '9') {
                count = Math.min(count * 10 + (program.charAt(i) - '0'), MAX_COUNT + 1L);
                i++;
            }
            if (i == start) count = 1;
            else if (count < 1 || count > MAX_COUNT)
                throw new IllegalArgumentException("count must be 1.." + MAX_COUNT + " at " + start);
            out.add(new Command(c, (int) count));
        }
        return out;
    }
}
