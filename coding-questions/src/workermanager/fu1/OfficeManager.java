package workermanager.fu1;

import java.util.*;

public class OfficeManager {
    static class Worker {
        String position;
        int compensation;
        Integer enteredAt;                                           // null = outside the office
        long totalTime;                                              // finished sessions only
    }

    private final Map<String, Worker> workers = new HashMap<>();

    public OfficeManager() {}

    public boolean addWorker(String workerId, String position, int compensation) {
        if (workers.containsKey(workerId)) return false;
        Worker w = new Worker();
        w.position = position;
        w.compensation = compensation;
        workers.put(workerId, w);
        return true;
    }

    /** Toggles: outside -> enter, inside -> leave (and the session counts). */
    public String registerWorker(String workerId, int timestamp) {
        Worker w = workers.get(workerId);
        if (w == null) return "invalid_request";
        if (w.enteredAt == null) {
            w.enteredAt = timestamp;
        } else {
            w.totalTime += timestamp - w.enteredAt;
            w.enteredAt = null;
        }
        return "registered";
    }

    public int get(String workerId) {
        Worker w = workers.get(workerId);
        return w == null ? -1 : Math.toIntExact(w.totalTime);           // throws instead of wrapping past int
    }

    /** [FU1 NEW] "id1(time1), id2(time2)": time descending, then id; "" if nobody has that position. */
    public String topNWorkers(int n, String position) {
        List<String> ids = new ArrayList<>();
        for (Map.Entry<String, Worker> e : workers.entrySet()) if (e.getValue().position.equals(position)) ids.add(e.getKey());
        ids.sort(Comparator.<String>comparingLong(id -> -rankTime(workers.get(id))).thenComparing(Comparator.naturalOrder()));
        List<String> parts = new ArrayList<>();
        for (String id : ids.subList(0, Math.min(Math.max(n, 0), ids.size()))) parts.add(id + "(" + rankTime(workers.get(id)) + ")");
        return String.join(", ", parts);
    }

    /** [FU1 NEW] The time topNWorkers ranks by. */
    private static long rankTime(Worker w) { return w.totalTime; }
}
