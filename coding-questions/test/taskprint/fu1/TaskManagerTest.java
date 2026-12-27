package taskprint.fu1;

import java.util.*;
import testutil.Check;
import taskprint.fu1.TaskManager.Task;
import static taskprint.TaskPrintSuite.thrown;

public final class TaskManagerTest {
    public static void main(String[] args) { run(); }

    static Task t(int id, String d, int due, boolean pri, int created, String who, boolean done, int parent) {
        return new Task(id, d, due, pri, created, who, done, parent);
    }
    static Task open(int id, String d, int due, int parent) { return t(id, d, due, false, id, null, false, parent); }

    public static void run() {
        Check.section("Task print FU1");
        Check.eq("fu1: children under parent, sorted, indented", () -> {
            TaskManager m = new TaskManager();
            m.addTask(open(1, "Launch", 10, 0));
            m.addTask(open(2, "Ops", 3, 0));
            m.addTask(open(3, "Docs", 9, 1));
            m.addTask(open(4, "Code", 5, 1));
            m.addTask(open(5, "Tests", 6, 4));
            return m.printTasks();
        }, List.of("2: Ops", "1: Launch", "  4: Code", "    5: Tests", "  3: Docs"));
        Check.eq("fu1: child does not repeat at top level", () -> {
            TaskManager m = new TaskManager();
            m.addTask(open(1, "P", 10, 0));
            m.addTask(open(2, "C", 1, 1));                      // earlier than every root, still nested
            return m.printTasks();
        }, List.of("1: P", "  2: C"));
        Check.eq("fu1: hidden child not printed", () -> {
            TaskManager m = new TaskManager();
            m.addTask(open(1, "P", 10, 0));
            m.addTask(t(2, "C", 1, false, 2, "zoe", false, 1));
            m.addTask(t(3, "D", 1, false, 3, null, true, 1));
            return m.printTasks();
        }, List.of("1: P"));
        Check.eq("fu1: visible child of hidden parent promoted with parent format", () -> {
            TaskManager m = new TaskManager();
            m.addTask(open(1, "Top", 5, 0));
            m.addTask(t(2, "Hidden", 1, false, 2, null, true, 0));
            m.addTask(open(3, "Orphan", 4, 2));
            m.addTask(open(4, "Leaf", 9, 3));
            return m.printTasks();
        }, List.of("3: Orphan: 2: Hidden", "  4: Leaf", "1: Top"));
        Check.eq("fu1: visible grandchild of hidden child is promoted", () -> {
            TaskManager m = new TaskManager();
            m.addTask(open(1, "Root", 5, 0));
            m.addTask(t(2, "Mid", 5, false, 2, "al", false, 1));
            m.addTask(open(3, "Low", 1, 2));
            return m.printTasks();
        }, List.of("3: Low: 2: Mid", "1: Root"));
        Check.eq("fu1: children ordered by priority and created", () -> {
            TaskManager m = new TaskManager();
            m.addTask(open(1, "P", 1, 0));
            m.addTask(t(2, "A", -1, false, 7, null, false, 1));
            m.addTask(t(3, "B", 4, false, 9, null, false, 1));
            m.addTask(t(4, "C", 4, true, 9, null, false, 1));
            m.addTask(t(5, "D", 4, false, 8, null, false, 1));
            return m.printTasks();
        }, List.of("1: P", "  4: C", "  5: D", "  3: B", "  2: A"));
        Check.eq("fu1: validation unchanged", thrown(() -> new TaskManager().addTask(open(1, "X", 1, 9))),
                "IAE: unknown parent 9");
        Check.eq("fu1: rejected child leaves no link", () -> {
            TaskManager m = new TaskManager();
            m.addTask(open(1, "P", 1, 0));
            thrown(() -> m.addTask(t(2, " ", 1, false, 2, null, false, 1)));
            return m.printTasks();
        }, List.of("1: P"));
        Check.eq("fu1: forest of several roots", () -> {
            TaskManager m = new TaskManager();
            m.addTask(open(1, "R1", 2, 0));
            m.addTask(open(2, "R2", 1, 0));
            m.addTask(open(3, "a", 5, 1));
            m.addTask(open(4, "b", 5, 2));
            return m.printTasks();
        }, List.of("2: R2", "  4: b", "1: R1", "  3: a"));
        Check.eq("fu1: 3,000-deep chain, no stack overflow", () -> {
            TaskManager m = new TaskManager();
            m.addTask(open(1, "n1", 1, 0));
            for (int i = 2; i <= 3000; i++) m.addTask(open(i, "n" + i, 1, i - 1));
            List<String> out = m.printTasks();
            return out.size() + "|" + out.get(2999).length();
        }, "3000|" + (2 * 2999 + "3000: n3000".length()));
        Check.eq("fu1: 50,000 tasks under one parent", () -> {
            TaskManager m = new TaskManager();
            m.addTask(open(1, "P", 1, 0));
            for (int i = 2; i <= 50_000; i++) m.addTask(t(i, "c", 60_000 - i, false, i, null, false, 1));
            List<String> out = m.printTasks();
            return out.size() + " " + out.get(1);
        }, "50000   50000: c");
    }
}
