package robotgrid.fu1;

import java.util.*;

/** [FU1 NEW] Command parser with positioned errors: "F3 L R2", counts 1..MAX_COUNT, whitespace ignored. */
public final class Commands {
    public static final int MAX_COUNT = 1_000_000;

    public static class CommandException extends IllegalArgumentException {
        public final int position;
        public CommandException(int position, String message) {
            super(message + " at " + position);
            this.position = position;
        }
    }

    private Commands() {}

    public static List<RobotGrid.Command> parse(String program) {
        if (program == null) throw new CommandException(0, "missing program");
        List<RobotGrid.Command> out = new ArrayList<>();
        int i = 0, n = program.length();
        while (i < n) {
            char c = program.charAt(i);
            if (Character.isWhitespace(c)) { i++; continue; }
            if (Character.isDigit(c)) throw new CommandException(i, "count without a command");
            if (c != 'F' && c != 'L' && c != 'R') throw new CommandException(i, "unknown command '" + c + "'");
            int start = ++i;
            long count = 0;
            while (i < n && program.charAt(i) >= '0' && program.charAt(i) <= '9') {
                count = Math.min(count * 10 + (program.charAt(i) - '0'), MAX_COUNT + 1L);   // saturate, no overflow
                i++;
            }
            if (i == start) count = 1;
            else if (count < 1 || count > MAX_COUNT) throw new CommandException(start, "count must be 1.." + MAX_COUNT);
            out.add(new RobotGrid.Command(c, (int) count));
        }
        return out;
    }
}
