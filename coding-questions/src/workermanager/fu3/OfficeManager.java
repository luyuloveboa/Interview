package workermanager.fu3;

import java.util.*;

public class OfficeManager {
    static class Worker {
        String position;
        int compensation;
        Integer enteredAt;                                           // null = outside the office
        long totalTime;                                              // finished sessions only, all positions
        long positionTime;                                           // finished sessions in the current position
        List<long[]> sessions = new ArrayList<>();                   // {start, end, compensation}
        String pendingPosition;                                      // promotion not applied yet (null = none)
        int pendingCompensation, pendingStart;
    }

    private final Map<String, Worker> workers = new HashMap<>();
    private final List<int[]> doublePaid = new ArrayList<>();        // [FU3 NEW] may overlap; merged when used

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
            if (w.pendingPosition != null && timestamp >= w.pendingStart) {   // first entry on/after the start
                w.position = w.pendingPosition;
                w.compensation = w.pendingCompensation;
                w.positionTime = 0;
                w.pendingPosition = null;
            }
            w.enteredAt = timestamp;
        } else {
            w.totalTime += timestamp - w.enteredAt;
            w.positionTime += timestamp - w.enteredAt;
            w.sessions.add(new long[]{w.enteredAt, timestamp, w.compensation});
            w.enteredAt = null;
        }
        return "registered";
    }

    public int get(String workerId) {
        Worker w = workers.get(workerId);
        return w == null ? -1 : Math.toIntExact(w.totalTime);           // throws instead of wrapping past int
    }

    /** "id1(time1), id2(time2)": time descending, then id; "" if nobody has that position. */
    public String topNWorkers(int n, String position) {
        List<String> ids = new ArrayList<>();
        for (Map.Entry<String, Worker> e : workers.entrySet()) if (e.getValue().position.equals(position)) ids.add(e.getKey());
        ids.sort(Comparator.<String>comparingLong(id -> -rankTime(workers.get(id))).thenComparing(Comparator.naturalOrder()));
        List<String> parts = new ArrayList<>();
        for (String id : ids.subList(0, Math.min(Math.max(n, 0), ids.size()))) parts.add(id + "(" + rankTime(workers.get(id)) + ")");
        return String.join(", ", parts);
    }

    /** Takes effect on the first office entry at or after startTimestamp. */
    public String promote(String workerId, String newPosition, String newCompensation, int startTimestamp) {
        Worker w = workers.get(workerId);
        if (w == null || w.pendingPosition != null) return "invalid_request";
        w.pendingPosition = newPosition;
        w.pendingCompensation = Integer.parseInt(newCompensation);
        w.pendingStart = startTimestamp;
        return "success";
    }

    /** [FU3 NEW] */
    public void setDoublePaid(int startTimestamp, int endTimestamp) {
        doublePaid.add(new int[]{startTimestamp, endTimestamp});
    }

    /** Pay for the part of each finished session inside [startTimestamp, endTimestamp]. */
    public int calcSalary(String workerId, int startTimestamp, int endTimestamp) {
        Worker w = workers.get(workerId);
        if (w == null) return -1;
        List<int[]> bonus = merged(doublePaid);                       // [FU3 NEW]
        long pay = 0;
        for (long[] s : w.sessions) {
            long from = Math.max(s[0], startTimestamp), to = Math.min(s[1], endTimestamp);
            if (from >= to) continue;
            pay += (to - from) * s[2];
            for (int[] b : bonus) pay += Math.max(0, Math.min(to, b[1]) - Math.max(from, b[0])) * s[2];   // [FU3 NEW] paid once more
        }
        return Math.toIntExact(pay);                                 // the API returns int: throw, don't wrap, if it overflows
    }

    /** [FU3 NEW] Union of the intervals as sorted, non-overlapping intervals (overlaps are still only double). */
    private static List<int[]> merged(List<int[]> intervals) {
        List<int[]> sorted = new ArrayList<>(intervals);
        sorted.sort(Comparator.comparingInt(i -> i[0]));
        List<int[]> res = new ArrayList<>();
        for (int[] i : sorted) {
            if (!res.isEmpty() && i[0] <= res.get(res.size() - 1)[1]) {
                int[] last = res.get(res.size() - 1);
                last[1] = Math.max(last[1], i[1]);
            } else {
                res.add(new int[]{i[0], i[1]});
            }
        }
        return res;
    }

    /** The time topNWorkers ranks by. */
    private static long rankTime(Worker w) { return w.positionTime; }    // current position only
}
