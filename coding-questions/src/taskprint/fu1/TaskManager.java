package taskprint.fu1;

import java.util.*;

/**
 * Rippling task manager, Part 2: printTasks also prints each task's children.
 *
 * Same validation, filter and order as base. Children are kept as a list per parent that is
 * built from parentTaskId, so parentTaskId and the child lists can never disagree.
 * Output (format proposed here; confirm with the interviewer):
 *   - top level: every visible task whose parent is absent or not visible, ordered by ORDER,
 *     printed in the base format (a promoted child keeps the "id: desc: parentId: parentDesc" form,
 *     so a visible subtask of a done or assigned parent never disappears);
 *   - under a printed task, its visible children, same order, indented two spaces per level,
 *     as "id: description" (the parent is the line just above); grandchildren and deeper print too.
 * Every visible task prints exactly once. A parent must exist before its child is added, so the
 * links form a forest with no cycles. The walk uses an explicit stack, so a very deep chain
 * does not overflow the Java call stack.
 */
public final class TaskManager {
    public static final int NO_DUE_DATE = -1;
    public static final int NO_PARENT = 0;
    static final String INDENT = "  ";                                       // [FU1 NEW]

    public record Task(int id, String description, int dueDate, boolean isPriorityTask,
                       int createdDate, String assignee, boolean done, int parentTaskId) {}

    /** dueDate (−1 last), priority first, createdDate, id. */
    public static final Comparator<Task> ORDER = Comparator
            .comparingLong((Task t) -> t.dueDate() == NO_DUE_DATE ? Long.MAX_VALUE : t.dueDate())
            .thenComparing(t -> !t.isPriorityTask())
            .thenComparingInt(Task::createdDate)
            .thenComparingInt(Task::id);

    private final Map<Integer, Task> tasks = new HashMap<>();
    private final Map<Integer, List<Integer>> children = new HashMap<>();   // [FU1 NEW] parent id -> child ids

    /** Validates, normalises and stores the task. Throws IllegalArgumentException with the reason. */
    public void addTask(Task t) {
        Task clean = validate(t);
        tasks.put(clean.id(), clean);
        if (clean.parentTaskId() != NO_PARENT)                              // [FU1 NEW]
            children.computeIfAbsent(clean.parentTaskId(), k -> new ArrayList<>()).add(clean.id());
    }

    /** All checks in one place; returns the normalised task (trimmed description, null for no assignee). */
    Task validate(Task t) {
        if (t == null) throw new IllegalArgumentException("task is null");
        if (t.id() <= 0) throw new IllegalArgumentException("id must be positive: " + t.id());
        if (tasks.containsKey(t.id())) throw new IllegalArgumentException("duplicate id: " + t.id());
        String desc = t.description() == null ? "" : t.description().trim();
        if (desc.isEmpty()) throw new IllegalArgumentException("description is empty: " + t.id());
        if (t.dueDate() < NO_DUE_DATE) throw new IllegalArgumentException("dueDate < -1: " + t.id());
        if (t.createdDate() <= 0) throw new IllegalArgumentException("createdDate must be positive: " + t.id());
        int p = t.parentTaskId();
        if (p < 0) throw new IllegalArgumentException("parentTaskId negative: " + t.id());
        if (p == t.id()) throw new IllegalArgumentException("task is its own parent: " + t.id());
        if (p != NO_PARENT && !tasks.containsKey(p)) throw new IllegalArgumentException("unknown parent " + p);
        String who = t.assignee() == null || t.assignee().isBlank() ? null : t.assignee().trim();
        return new Task(t.id(), desc, t.dueDate(), t.isPriorityTask(), t.createdDate(), who, t.done(), p);
    }

    static boolean visible(Task t) { return t.assignee() == null && !t.done(); }

    /** [FU1 CHANGED] Top-level tasks in order, each followed by its visible subtree. O(n log n). */
    public List<String> printTasks() {
        List<Task> roots = new ArrayList<>();
        for (Task t : tasks.values())
            if (visible(t) && (t.parentTaskId() == NO_PARENT || !visible(tasks.get(t.parentTaskId()))))
                roots.add(t);
        roots.sort(ORDER);
        List<String> out = new ArrayList<>();
        Deque<int[]> stack = new ArrayDeque<>();                            // {id, depth}
        for (int r = roots.size() - 1; r >= 0; r--) stack.push(new int[]{roots.get(r).id(), 0});
        while (!stack.isEmpty()) {
            int[] top = stack.pop();
            Task t = tasks.get(top[0]);
            int depth = top[1];
            out.add(depth == 0 ? line(t) : INDENT.repeat(depth) + t.id() + ": " + t.description());
            List<Task> kids = visibleChildren(t.id());
            for (int k = kids.size() - 1; k >= 0; k--) stack.push(new int[]{kids.get(k).id(), depth + 1});
        }
        return out;
    }

    /** [FU1 NEW] Visible children of a task, in ORDER. */
    List<Task> visibleChildren(int id) {
        List<Task> kids = new ArrayList<>();
        for (int c : children.getOrDefault(id, List.of())) {
            Task k = tasks.get(c);
            if (visible(k)) kids.add(k);
        }
        kids.sort(ORDER);
        return kids;
    }

    String line(Task t) {
        if (t.parentTaskId() == NO_PARENT) return t.id() + ": " + t.description();
        Task p = tasks.get(t.parentTaskId());
        return t.id() + ": " + t.description() + ": " + p.id() + ": " + p.description();
    }
}
