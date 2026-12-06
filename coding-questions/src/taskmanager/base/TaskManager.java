package taskmanager.base;

import java.util.*;

public class TaskManager {
    static class Task {
        String name;
        int priority;
    }

    private final Map<String, Task> tasks = new LinkedHashMap<>();    // insertion order = creation order
    private int created = 0;

    public TaskManager() {}

    public String addTask(int timestamp, String name, int priority) {
        Task t = new Task();
        t.name = name;
        t.priority = priority;
        String id = "taskId" + (++created);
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
}
