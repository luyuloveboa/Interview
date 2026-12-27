package taskprint.fu2;

import java.util.*;
import testutil.Check;
import taskprint.fu2.TaskManager.Task;
import static taskprint.TaskPrintSuite.thrown;

public final class TaskManagerTest {
    public static void main(String[] args) { run(); }

    static Task t(int id, String d, int due, boolean pri, int created, String who, boolean done, int parent) {
        return new Task(id, d, due, pri, created, who, done, parent);
    }
    static Task open(int id, String d, int due, int parent) { return t(id, d, due, false, id, null, false, parent); }

    public static void run() {
        Check.section("Task print FU2");
        Check.eq("fu2: earlier child before parent, later and equal after", () -> {
            TaskManager m = new TaskManager();
            m.addTask(open(1, "P", 10, 0));
            m.addTask(open(2, "early", 5, 1));
            m.addTask(open(3, "same", 10, 1));
            m.addTask(open(4, "late", 12, 1));
            m.addTask(open(5, "earliest", 2, 1));
            return m.printTasks();
        }, List.of("5: earliest: 1: P", "2: early: 1: P", "1: P", "3: same: 1: P", "4: late: 1: P"));
        Check.eq("fu2: whole subtree moves with an early child", () -> {
            TaskManager m = new TaskManager();
            m.addTask(open(1, "P", 10, 0));
            m.addTask(open(2, "C", 5, 1));
            m.addTask(open(3, "G", 20, 2));                       // later than P, but stays in C's block
            return m.printTasks();
        }, List.of("2: C: 1: P", "3: G: 2: C", "1: P"));
        Check.eq("fu2: rule applies recursively inside a block", () -> {
            TaskManager m = new TaskManager();
            m.addTask(open(1, "P", 10, 0));
            m.addTask(open(2, "C", 15, 1));
            m.addTask(open(3, "G", 12, 2));                       // earlier than C: before C, still after P
            return m.printTasks();
        }, List.of("1: P", "3: G: 2: C", "2: C: 1: P"));
        Check.eq("fu2: undated parent puts dated children first", () -> {
            TaskManager m = new TaskManager();
            m.addTask(open(1, "P", -1, 0));
            m.addTask(open(2, "C", 3, 1));
            m.addTask(open(3, "U", -1, 1));
            return m.printTasks();
        }, List.of("2: C: 1: P", "1: P", "3: U: 1: P"));
        Check.eq("fu2: undated child of a dated parent goes after", () -> {
            TaskManager m = new TaskManager();
            m.addTask(open(1, "P", 4, 0));
            m.addTask(open(2, "U", -1, 1));
            return m.printTasks();
        }, List.of("1: P", "2: U: 1: P"));
        Check.eq("fu2: root blocks in ORDER", () -> {
            TaskManager m = new TaskManager();
            m.addTask(open(1, "late root", 9, 0));
            m.addTask(open(2, "early root", 3, 0));
            m.addTask(open(3, "child", 1, 1));                    // earlier than both roots, stays in its block
            return m.printTasks();
        }, List.of("2: early root", "3: child: 1: late root", "1: late root"));
        Check.eq("fu2: markDone hides a task, cache refreshed", () -> {
            TaskManager m = new TaskManager();
            m.addTask(open(1, "A", 1, 0));
            m.addTask(open(2, "B", 2, 0));
            List<String> first = m.printTasks();
            m.markDone(1);
            return first + " " + m.printTasks();
        }, "[1: A, 2: B] [2: B]");
        Check.eq("fu2: assign hides, unassign shows again", () -> {
            TaskManager m = new TaskManager();
            m.addTask(open(1, "A", 1, 0));
            m.assign(1, "kim");
            List<String> mid = m.printTasks();
            m.assign(1, "  ");
            return mid + " " + m.printTasks();
        }, "[] [1: A]");
        Check.eq("fu2: done parent promotes its children", () -> {
            TaskManager m = new TaskManager();
            m.addTask(open(1, "P", 5, 0));
            m.addTask(open(2, "C", 1, 1));
            m.markDone(1);
            return m.printTasks();
        }, List.of("2: C: 1: P"));
        Check.eq("fu2: returned list is a copy", () -> {
            TaskManager m = new TaskManager();
            m.addTask(open(1, "A", 1, 0));
            m.printTasks().clear();
            return m.printTasks();
        }, List.of("1: A"));
        Check.eq("fu2: repeated markDone keeps output", () -> {
            TaskManager m = new TaskManager();
            m.addTask(open(1, "A", 1, 0));
            m.addTask(open(2, "B", 2, 0));
            m.markDone(1);
            m.markDone(1);
            return m.printTasks();
        }, List.of("2: B"));
        Check.eq("fu2: unknown id on markDone", thrown(() -> new TaskManager().markDone(7)), "IAE: unknown task 7");
        Check.eq("fu2: unknown id on assign", thrown(() -> new TaskManager().assign(7, "x")), "IAE: unknown task 7");
        Check.eq("fu2: add after print invalidates cache", () -> {
            TaskManager m = new TaskManager();
            m.addTask(open(1, "A", 5, 0));
            m.printTasks();
            m.addTask(open(2, "B", 1, 0));
            return m.printTasks();
        }, List.of("2: B", "1: A"));
        Check.eq("fu2: 100,000-deep chain of earlier children", () -> {
            TaskManager m = new TaskManager();
            m.addTask(open(1, "n1", 200_000, 0));
            for (int i = 2; i <= 100_000; i++) m.addTask(open(i, "n" + i, 200_001 - i, i - 1));
            List<String> out = m.printTasks();
            return out.size() + " " + out.get(0) + " " + out.get(99_999);
        }, "100000 100000: n100000: 99999: n99999 1: n1");
        Check.eq("fu2: every visible task printed once (random forest)", () -> {
            Random rnd = new Random(7);
            TaskManager m = new TaskManager();
            Map<Integer, Task> tasks = new HashMap<>();
            int visible = 0;
            for (int i = 1; i <= 2000; i++) {
                int parent = i == 1 || rnd.nextInt(4) == 0 ? 0 : 1 + rnd.nextInt(i - 1);
                boolean done = rnd.nextInt(5) == 0;
                if (!done) visible++;
                Task task = t(i, "t" + i, rnd.nextInt(30) - 1, rnd.nextBoolean(), 1 + rnd.nextInt(9), null, done, parent);
                tasks.put(i, task);
                m.addTask(task);
            }
            List<String> out = m.printTasks();
            Map<Integer, Integer> pos = new HashMap<>();
            for (int i = 0; i < out.size(); i++) pos.put(Integer.parseInt(out.get(i).substring(0, out.get(i).indexOf(':'))), i);
            boolean placed = true;
            for (int id : pos.keySet()) {
                Task c = tasks.get(id);
                if (c.parentTaskId() == 0 || !pos.containsKey(c.parentTaskId())) continue;
                Task p = tasks.get(c.parentTaskId());
                boolean before = pos.get(id) < pos.get(p.id());
                if (before != (TaskManager.dueKey(c) < TaskManager.dueKey(p))) placed = false;
            }
            return (out.size() == visible) + " " + (pos.size() == visible) + " " + placed;
        }, "true true true");
        Check.eq("fu2: ORDER holds inside the before group", () -> {
            TaskManager m = new TaskManager();
            m.addTask(open(1, "P", 10, 0));
            m.addTask(t(2, "a", 3, false, 5, null, false, 1));
            m.addTask(t(3, "b", 3, true, 9, null, false, 1));
            m.addTask(t(4, "c", 3, false, 4, null, false, 1));
            return m.printTasks();
        }, List.of("3: b: 1: P", "4: c: 1: P", "2: a: 1: P", "1: P"));
        Check.eq("fu2: grandchild of a hidden middle task is its own root block", () -> {
            TaskManager m = new TaskManager();
            m.addTask(open(1, "Root", 5, 0));
            m.addTask(t(2, "Mid", 5, false, 2, "al", false, 1));
            m.addTask(open(3, "Low", 9, 2));
            return m.printTasks();
        }, List.of("1: Root", "3: Low: 2: Mid"));
    }
}
