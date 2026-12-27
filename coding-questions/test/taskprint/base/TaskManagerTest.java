package taskprint.base;

import java.util.*;
import testutil.Check;
import taskprint.base.TaskManager.Task;
import static taskprint.TaskPrintSuite.thrown;

public final class TaskManagerTest {
    public static void main(String[] args) { run(); }

    /** id, desc, due, priority, created, assignee, done, parent */
    static Task t(int id, String d, int due, boolean pri, int created, String who, boolean done, int parent) {
        return new Task(id, d, due, pri, created, who, done, parent);
    }
    static Task open(int id, String d, int due, boolean pri, int created) { return t(id, d, due, pri, created, null, false, 0); }

    public static void run() {
        Check.section("Task print base");
        Check.eq("base: prompt-style example", () -> {
            TaskManager m = new TaskManager();
            m.addTask(open(1, "Write spec", 10, false, 1));
            m.addTask(open(2, "Fix bug", 5, false, 2));
            m.addTask(t(3, "Review", 5, false, 3, "ana", false, 0));      // assigned: hidden
            m.addTask(t(4, "Deploy", 1, true, 4, null, true, 0));          // done: hidden
            m.addTask(t(5, "Add tests", 10, true, 5, null, false, 1));
            return m.printTasks();
        }, List.of("2: Fix bug", "5: Add tests: 1: Write spec", "1: Write spec"));
        Check.eq("base: no due date goes last", () -> {
            TaskManager m = new TaskManager();
            m.addTask(open(1, "A", -1, true, 1));
            m.addTask(open(2, "B", 100, false, 2));
            m.addTask(open(3, "C", 0, false, 3));
            return m.printTasks();
        }, List.of("3: C", "2: B", "1: A"));
        Check.eq("base: priority before non-priority on the same date", () -> {
            TaskManager m = new TaskManager();
            m.addTask(open(1, "A", 7, false, 1));
            m.addTask(open(2, "B", 7, true, 9));
            return m.printTasks();
        }, List.of("2: B", "1: A"));
        Check.eq("base: createdDate then id break ties", () -> {
            TaskManager m = new TaskManager();
            m.addTask(open(9, "A", 7, false, 3));
            m.addTask(open(4, "B", 7, false, 3));
            m.addTask(open(5, "C", 7, false, 1));
            return m.printTasks();
        }, List.of("5: C", "4: B", "9: A"));
        Check.eq("base: two undated tasks ordered by priority then created", () -> {
            TaskManager m = new TaskManager();
            m.addTask(open(1, "A", -1, false, 1));
            m.addTask(open(2, "B", -1, true, 5));
            m.addTask(open(3, "C", -1, false, 2));
            return m.printTasks();
        }, List.of("2: B", "1: A", "3: C"));
        Check.eq("base: description trimmed, blank assignee means none", () -> {
            TaskManager m = new TaskManager();
            m.addTask(t(1, "  Plan  ", 3, false, 1, "   ", false, 0));
            return m.printTasks();
        }, List.of("1: Plan"));
        Check.eq("base: parent shown even if parent is hidden", () -> {
            TaskManager m = new TaskManager();
            m.addTask(t(1, "Parent", 3, false, 1, null, true, 0));
            m.addTask(t(2, "Child", 4, false, 2, null, false, 1));
            return m.printTasks();
        }, List.of("2: Child: 1: Parent"));
        Check.eq("base: empty manager", () -> new TaskManager().printTasks(), List.of());
        Check.eq("base: everything filtered out", () -> {
            TaskManager m = new TaskManager();
            m.addTask(t(1, "A", 3, false, 1, "bo", false, 0));
            m.addTask(t(2, "B", 3, false, 1, null, true, 0));
            return m.printTasks();
        }, List.of());

        // validation
        TaskManager v = new TaskManager();
        v.addTask(open(1, "First", 1, false, 1));
        Check.eq("base: null task", thrown(() -> v.addTask(null)), "IAE: task is null");
        Check.eq("base: id 0", thrown(() -> v.addTask(open(0, "X", 1, false, 1))), "IAE: id must be positive: 0");
        Check.eq("base: negative id", thrown(() -> v.addTask(open(-3, "X", 1, false, 1))), "IAE: id must be positive: -3");
        Check.eq("base: duplicate id rejected", thrown(() -> v.addTask(open(1, "Other", 1, false, 1))), "IAE: duplicate id: 1");
        Check.eq("base: null description", thrown(() -> v.addTask(open(2, null, 1, false, 1))), "IAE: description is empty: 2");
        Check.eq("base: blank description", thrown(() -> v.addTask(open(2, "  \t ", 1, false, 1))), "IAE: description is empty: 2");
        Check.eq("base: dueDate -2", thrown(() -> v.addTask(open(2, "X", -2, false, 1))), "IAE: dueDate < -1: 2");
        Check.eq("base: createdDate 0", thrown(() -> v.addTask(open(2, "X", 1, false, 0))), "IAE: createdDate must be positive: 2");
        Check.eq("base: createdDate negative", thrown(() -> v.addTask(open(2, "X", 1, false, -5))), "IAE: createdDate must be positive: 2");
        Check.eq("base: unknown parent", thrown(() -> v.addTask(t(2, "X", 1, false, 1, null, false, 42))), "IAE: unknown parent 42");
        Check.eq("base: own parent", thrown(() -> v.addTask(t(2, "X", 1, false, 1, null, false, 2))), "IAE: task is its own parent: 2");
        Check.eq("base: negative parent", thrown(() -> v.addTask(t(2, "X", 1, false, 1, null, false, -1))), "IAE: parentTaskId negative: 2");
        Check.eq("base: rejected tasks are not stored", v.printTasks(), List.of("1: First"));
        Check.eq("base: id freed after a rejected add can be used", () -> {
            v.addTask(open(2, "Second", 2, false, 2));
            return v.printTasks();
        }, List.of("1: First", "2: Second"));
        Check.eq("base: dueDate 0 is a real date", () -> {
            TaskManager m = new TaskManager();
            m.addTask(open(1, "A", -1, false, 1));
            m.addTask(open(2, "B", 0, false, 1));
            return m.printTasks();
        }, List.of("2: B", "1: A"));
        Check.eq("base: 50,000 tasks sorted", () -> {
            TaskManager m = new TaskManager();
            for (int i = 1; i <= 50_000; i++) m.addTask(open(i, "T" + i, 50_001 - i, false, 1));
            List<String> out = m.printTasks();
            return out.size() + " " + out.get(0) + " " + out.get(out.size() - 1);
        }, "50000 50000: T50000 1: T1");
    }
}
