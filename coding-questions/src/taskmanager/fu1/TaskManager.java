package taskmanager.fu1;

import java.util.*;

public class TaskManager {
    static class Task {
        final int num;                                               // n in "taskId<n>": creation order
        String name;
        int priority;
        Task(int num) { this.num = num; }
    }

    private final Map<String, Task> tasks = new HashMap<>();
    private int created = 0;

    public TaskManager() {}

    public String addTask(int timestamp, String name, int priority) {
        Task t = new Task(++created);
        t.name = name;
        t.priority = priority;
        String id = "taskId" + t.num;
        tasks.put(id, t);
        return id;
    }

    public boolean updateTask(int timestamp, String taskId, String name, int priority) {
        Task t = tasks.get(taskId);
        if (t == null) return false;
        t.name = name;
        t.priority = priority;
        return true;
    }

    public String getTask(int timestamp, String taskId) {
        Task t = tasks.get(taskId);
        return t == null ? "" : "name:" + t.name + ", priority:" + t.priority;
    }

    /** [FU1 NEW] Case-sensitive substring match ("" matches everything), best first, at most maxResults. */
    public List<String> searchTasks(int timestamp, String nameFilter, int maxResults) {
        List<String> ids = new ArrayList<>();
        for (Map.Entry<String, Task> e : tasks.entrySet())
            if (e.getValue().name.contains(nameFilter)) ids.add(e.getKey());
        return top(ids, maxResults);
    }

    /** [FU1 NEW] */
    public List<String> listTasksSorted(int timestamp, int limit) {
        return top(new ArrayList<>(tasks.keySet()), limit);
    }

    /** [FU1 NEW] Priority descending, then creation order (taskId2 before taskId10); first `limit`. */
    private List<String> top(List<String> ids, int limit) {
        if (limit <= 0) return new ArrayList<>();
        ids.sort(Comparator.<String>comparingInt(id -> -tasks.get(id).priority).thenComparingInt(id -> tasks.get(id).num));
        return new ArrayList<>(ids.subList(0, Math.min(limit, ids.size())));
    }
}
