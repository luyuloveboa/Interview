package taskprint.fu2;

import java.util.*;

/**
 * Rippling task manager, follow-ups: subtasks placed around the parent by due date, plus
 * markDone / assign on immutable records, and printTasks cached between changes.
 *
 * Display order (Rippling technical screen, Nov 2026): each parent's subtree stays one block.
 * Within a block, the child blocks whose child is due strictly earlier than the parent come
 * first, then the parent, then the remaining child blocks (equal dates go after). No due date
 * (-1) counts as later than any real date, so a dated child of an undated parent goes before
 * it, and an undated child of a dated parent goes after it. The rule applies at every level to
 * whole child-subtree blocks. Within each group, siblings keep ORDER.
 *
 * Output is flat (no indentation, since an early child is printed above its parent): every line
 * uses the base format, "id: desc" for a root and "id: desc: parentId: parentDesc" for a subtask.
 * Filter and roots as in FU1: a visible task whose parent is hidden becomes a root block.
 *
 * Changes: markDone(id) and assign(id, who) replace the record (records stay immutable) and
 * drop the cached output. printTasks rebuilds only after a change, so frequent prints of an
 * unchanged list are O(n) copies instead of O(n log n) sorts.
 */
public final class TaskManager {
    public static final int NO_DUE_DATE = -1;
    public static final int NO_PARENT = 0;

    public record Task(int id, String description, int dueDate, boolean isPriorityTask,
                       int createdDate, String assignee, boolean done, int parentTaskId) {}

    /** dueDate (−1 last), priority first, createdDate, id. */
    public static final Comparator<Task> ORDER = Comparator          // [FU2 CHANGED] uses dueKey
            .comparingLong((Task t) -> dueKey(t))
            .thenComparing(t -> !t.isPriorityTask())
            .thenComparingInt(Task::createdDate)
            .thenComparingInt(Task::id);

    private final Map<Integer, Task> tasks = new HashMap<>();
    private final Map<Integer, List<Integer>> children = new HashMap<>();
    private List<String> cache;                                             // [FU2 NEW] null = stale

    /** [FU2 NEW] No due date sorts after every real date. */
    static long dueKey(Task t) { return t.dueDate() == NO_DUE_DATE ? Long.MAX_VALUE : t.dueDate(); }

    /** Validates, normalises and stores the task. Throws IllegalArgumentException with the reason. */
    public void addTask(Task t) {
        Task clean = validate(t);
        tasks.put(clean.id(), clean);
        if (clean.parentTaskId() != NO_PARENT)
            children.computeIfAbsent(clean.parentTaskId(), k -> new ArrayList<>()).add(clean.id());
        cache = null;                                                       // [FU2 NEW]
    }

    /** [FU2 NEW] Marks a task done. Throws if the id is unknown. */
    public void markDone(int id) {
        Task t = existing(id);
        replace(new Task(t.id(), t.description(), t.dueDate(), t.isPriorityTask(), t.createdDate(),
                t.assignee(), true, t.parentTaskId()));
    }

    /** [FU2 NEW] Sets or clears (null or blank) the assignee. Throws if the id is unknown. */
    public void assign(int id, String who) {
        Task t = existing(id);
        String w = who == null || who.isBlank() ? null : who.trim();
        replace(new Task(t.id(), t.description(), t.dueDate(), t.isPriorityTask(), t.createdDate(),
                w, t.done(), t.parentTaskId()));
    }

    private Task existing(int id) {
        Task t = tasks.get(id);
        if (t == null) throw new IllegalArgumentException("unknown task " + id);
        return t;
    }

    private void replace(Task t) {
        if (t.equals(tasks.get(t.id()))) return;                        // no real change: keep the cache
        tasks.put(t.id(), t);
        cache = null;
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

    /** [FU2 CHANGED] Flat display order with early children above their parent. Cached until a change. */
    public List<String> printTasks() {
        if (cache == null) cache = List.copyOf(build());
        return new ArrayList<>(cache);
    }

    /** [FU2 NEW] The EXPAND/EMIT walk that lays out the blocks. */
    private List<String> build() {
        List<Task> roots = new ArrayList<>();
        for (Task t : tasks.values())
            if (visible(t) && (t.parentTaskId() == NO_PARENT || !visible(tasks.get(t.parentTaskId()))))
                roots.add(t);
        roots.sort(ORDER);
        List<String> out = new ArrayList<>();
        // Explicit stack of steps. EXPAND id: lay out its block; EMIT id: print the task itself.
        Deque<int[]> stack = new ArrayDeque<>();
        final int EXPAND = 0, EMIT = 1;
        for (int r = roots.size() - 1; r >= 0; r--) stack.push(new int[]{EXPAND, roots.get(r).id()});
        while (!stack.isEmpty()) {
            int[] step = stack.pop();
            Task t = tasks.get(step[1]);
            if (step[0] == EMIT) { out.add(line(t)); continue; }
            List<Task> before = new ArrayList<>(), after = new ArrayList<>();
            for (Task k : visibleChildren(t.id())) (dueKey(k) < dueKey(t) ? before : after).add(k);
            // push in reverse of the wanted order: after blocks, the task, before blocks
            for (int i = after.size() - 1; i >= 0; i--) stack.push(new int[]{EXPAND, after.get(i).id()});
            stack.push(new int[]{EMIT, t.id()});
            for (int i = before.size() - 1; i >= 0; i--) stack.push(new int[]{EXPAND, before.get(i).id()});
        }
        return out;
    }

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
