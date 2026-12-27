package taskprint.base;

import java.util.*;

/**
 * Rippling task manager, Part 1: addTask with validation, printTasks with filter, order and format.
 *
 * printTasks shows only tasks with no assignee that are not done, ordered by
 *   1. dueDate ascending, with -1 (no due date) after every real date,
 *   2. priority tasks before non-priority tasks,
 *   3. createdDate ascending,
 *   4. id ascending (final tie-break so the output is deterministic).
 * Lines: "id: description" or, for a task with a parent, "id: description: parentId: parentDescription".
 *
 * Assumptions (the prompt is silent; confirm with the interviewer):
 *   - invalid input is rejected with IllegalArgumentException and nothing is stored;
 *   - a duplicate id is rejected (not overwritten), so an earlier task never changes silently;
 *   - descriptions are trimmed; a blank one is invalid;
 *   - a null or blank assignee means "no assignee";
 *   - parentTaskId 0 means "no parent"; the parent must already exist and differ from the task.
 */
public final class TaskManager {
    public static final int NO_DUE_DATE = -1;
    public static final int NO_PARENT = 0;

    public record Task(int id, String description, int dueDate, boolean isPriorityTask,
                       int createdDate, String assignee, boolean done, int parentTaskId) {}

    /** dueDate (−1 last), priority first, createdDate, id. */
    public static final Comparator<Task> ORDER = Comparator
            .comparingLong((Task t) -> t.dueDate() == NO_DUE_DATE ? Long.MAX_VALUE : t.dueDate())
            .thenComparing(t -> !t.isPriorityTask())
            .thenComparingInt(Task::createdDate)
            .thenComparingInt(Task::id);

    private final Map<Integer, Task> tasks = new HashMap<>();

    /** Validates, normalises and stores the task. Throws IllegalArgumentException with the reason. */
    public void addTask(Task t) {
        Task clean = validate(t);
        tasks.put(clean.id(), clean);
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

    /** Returns the lines in print order (the caller prints them). O(n log n). */
    public List<String> printTasks() {
        List<Task> shown = new ArrayList<>();
        for (Task t : tasks.values()) if (visible(t)) shown.add(t);
        shown.sort(ORDER);
        List<String> out = new ArrayList<>(shown.size());
        for (Task t : shown) out.add(line(t));
        return out;
    }

    String line(Task t) {
        if (t.parentTaskId() == NO_PARENT) return t.id() + ": " + t.description();
        Task p = tasks.get(t.parentTaskId());
        return t.id() + ": " + t.description() + ": " + p.id() + ": " + p.description();
    }
}
