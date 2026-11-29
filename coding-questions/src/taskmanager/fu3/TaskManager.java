package taskmanager.fu3;

import java.util.*;

public class TaskManager {
    static class Task {
        final int num;                                               // n in "taskId<n>": creation order
        String name;
        int priority;
        Task(int num) { this.num = num; }
    }

    /** One assignment of a task to a user, active during [start, end()). */
    static class Assignment {
        final String taskId;
        final int start, finish;
        Integer completedAt;                                         // [FU3 NEW] null = not completed
        Assignment(String taskId, int start, int finish) { this.taskId = taskId; this.start = start; this.finish = finish; }
        int end() { return completedAt != null ? completedAt : finish; }   // [FU3 CHANGED] completing ends it early
        boolean activeAt(int t) { return start <= t && t < end(); }
    }

    static class User {
        final int quota;
        final List<Assignment> assignments = new ArrayList<>();
        User(int quota) { this.quota = quota; }
    }

    private final Map<String, Task> tasks = new HashMap<>();
    private int created = 0;
    private final Map<String, User> users = new HashMap<>();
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

    /** Case-sensitive substring match ("" matches everything), best first, at most maxResults. */
    public List<String> searchTasks(int timestamp, String nameFilter, int maxResults) {
        List<String> ids = new ArrayList<>();
        for (Map.Entry<String, Task> e : tasks.entrySet())
            if (e.getValue().name.contains(nameFilter)) ids.add(e.getKey());
        return top(ids, maxResults);
    }

    public List<String> listTasksSorted(int timestamp, int limit) {
        return top(new ArrayList<>(tasks.keySet()), limit);
    }

    /** false if the user already exists (the old quota stays). */
    public boolean addUser(int timestamp, String userId, int quota) {
        if (users.containsKey(userId)) return false;
        users.put(userId, new User(quota));
        return true;
    }

    /** Assign for [timestamp, finishTime) unless the same pair overlaps or the quota would be exceeded. */
    public boolean assignTask(int timestamp, String taskId, String userId, int finishTime) {
        User u = users.get(userId);
        if (!tasks.containsKey(taskId) || u == null) return false;
        for (Assignment a : u.assignments)                           // same (task, user) pair must not overlap
            if (a.taskId.equals(taskId) && a.start < finishTime && timestamp < a.end()) return false;
        // The busiest moment inside [timestamp, finishTime) is at its start or at some assignment's start.
        List<Integer> points = new ArrayList<>(List.of(timestamp));
        for (Assignment a : u.assignments) if (timestamp < a.start && a.start < finishTime) points.add(a.start);
        for (int p : points) {
            int active = 0;
            for (Assignment a : u.assignments) if (a.activeAt(p)) active++;
            if (active + 1 > u.quota) return false;
        }
        u.assignments.add(new Assignment(taskId, timestamp, finishTime));
        return true;
    }

    /** Tasks with an assignment active at timestamp (any order). */
    public List<String> getUserTasks(int timestamp, String userId) {
        List<String> res = new ArrayList<>();
        User u = users.get(userId);
        if (u != null) for (Assignment a : u.assignments) if (a.activeAt(timestamp)) res.add(a.taskId);
        return res;
    }

    /** [FU3 NEW] Complete the not-yet-completed assignment of (task, user) that covers timestamp. */
    public boolean completeTask(int timestamp, String taskId, String userId) {
        User u = users.get(userId);
        if (!tasks.containsKey(taskId) || u == null) return false;
        for (Assignment a : u.assignments)
            if (a.taskId.equals(taskId) && a.completedAt == null && a.activeAt(timestamp)) {
                a.completedAt = timestamp;                           // frees the quota slot from now on
                return true;
            }
        return false;
    }

    /** [FU3 NEW] Assignments that reached finishTime without being completed (a task may repeat). */
    public List<String> getOverdueAssignments(int timestamp, String userId) {
        List<String> res = new ArrayList<>();
        User u = users.get(userId);
        if (u != null) for (Assignment a : u.assignments) if (a.completedAt == null && a.finish <= timestamp) res.add(a.taskId);
        return res;
    }

    /** Priority descending, then creation order (taskId2 before taskId10); first `limit`. */
    private List<String> top(List<String> ids, int limit) {
        if (limit <= 0) return new ArrayList<>();
        ids.sort(Comparator.<String>comparingInt(id -> -tasks.get(id).priority).thenComparingInt(id -> tasks.get(id).num));
        return new ArrayList<>(ids.subList(0, Math.min(limit, ids.size())));
    }
}
