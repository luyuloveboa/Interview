package workqueue.fu1;

import java.util.*;

public class WorkQueue {
    enum State { BLOCKED, READY, RESERVED, DONE, DEAD }               // [FU1 CHANGED] + BLOCKED

    static class Task {
        final int id;
        State state = State.READY;
        int attempts;                                                // reservations used so far
        int token;                                                   // current reservation (0 = none)
        final int order;                                             // [FU1 NEW] index in taskIds
        int waitingFor;                                              // [FU1 NEW] prerequisites not completed yet
        final List<Task> dependents = new ArrayList<>();             // [FU1 NEW]
        Task(int id, int order) { this.id = id; this.order = order; }   // [FU1 CHANGED]
    }

    private final int leaseDuration, maxAttempts;
    private final Map<Integer, Task> tasks = new HashMap<>();
    private final Deque<Task> ready = new ArrayDeque<>();
    private final List<Integer> deadLetters = new ArrayList<>();
    // Every lease is now + leaseDuration and `now` never decreases, so leases expire in the order they were
    // granted = (expiration time, token) order. A FIFO queue is enough; no heap needed.
    private final Deque<long[]> leases = new ArrayDeque<>();        // {expiresAt, token, taskId}
    private int lastToken = 0;

    public WorkQueue(int[] taskIds, int[][] dependencies, int leaseDuration, int maxAttempts) {   // [FU1 CHANGED]
        this.leaseDuration = leaseDuration;
        this.maxAttempts = maxAttempts;
        for (int i = 0; i < taskIds.length; i++) tasks.put(taskIds[i], new Task(taskIds[i], i));
        for (int[] d : dependencies) {                               // [FU1 NEW] d = {prerequisite, dependent}
            tasks.get(d[0]).dependents.add(tasks.get(d[1]));
            tasks.get(d[1]).waitingFor++;
        }
        for (int id : taskIds) {
            Task t = tasks.get(id);
            if (t.waitingFor == 0) ready.addLast(t);                 // [FU1 CHANGED] others start blocked
            else t.state = State.BLOCKED;
        }
    }

    public int[] reserve(int now) {
        expire(now);
        Task t = ready.pollFirst();
        if (t == null) return new int[0];
        t.state = State.RESERVED;
        t.attempts++;
        t.token = ++lastToken;
        leases.addLast(new long[]{(long) now + leaseDuration, t.token, t.id});
        return new int[]{t.id, t.token};
    }

    public boolean complete(int taskId, int reservationToken, int now) {
        expire(now);
        Task t = tasks.get(taskId);
        if (!holds(t, reservationToken)) return false;
        t.state = State.DONE;
        t.token = 0;
        List<Task> released = new ArrayList<>();                     // [FU1 NEW] unblock dependents
        for (Task d : t.dependents) if (--d.waitingFor == 0) released.add(d);
        released.sort(Comparator.comparingInt(d -> d.order));        // several at once: taskIds order
        for (Task d : released) {
            d.state = State.READY;
            ready.addLast(d);
        }
        return true;
    }

    public boolean fail(int taskId, int reservationToken, int now) {
        expire(now);
        Task t = tasks.get(taskId);
        if (!holds(t, reservationToken)) return false;
        retryOrDeadLetter(t);
        return true;
    }

    public int[] getDeadLetterTaskIds(int now) {
        expire(now);
        return deadLetters.stream().mapToInt(Integer::intValue).toArray();
    }

    /** Process every lease expiring at or before now, oldest first. */
    private void expire(int now) {
        while (!leases.isEmpty() && leases.peekFirst()[0] <= now) {
            long[] l = leases.pollFirst();
            Task t = tasks.get((int) l[2]);
            if (t.state == State.RESERVED && t.token == l[1]) retryOrDeadLetter(t);   // else: already completed/failed
        }
    }

    /**
     * Is `token` the task's current reservation? No time check needed: every caller ran expire(now) first, and a
     * lease that ran out by now has already been retried or dead-lettered, which cleared its token.
     */
    private boolean holds(Task t, int token) {
        return t != null && t.state == State.RESERVED && t.token == token;
    }

    /** Same rule for an explicit failure and an expired lease. A dead prerequisite leaves its dependents blocked. */
    private void retryOrDeadLetter(Task t) {
        t.token = 0;
        if (t.attempts < maxAttempts) {
            t.state = State.READY;
            ready.addLast(t);
        } else {
            t.state = State.DEAD;
            deadLetters.add(t.id);
        }
    }
}
