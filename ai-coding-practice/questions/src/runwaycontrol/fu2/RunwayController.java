package runwaycontrol.fu2;

import java.util.*;

/**
 * Thread-safe runway controller with cancellation and delays.
 *
 * <p>Every call passes the caller's current time {@code now}; the controller keeps a clock = the largest
 * {@code now} seen, so calls that arrive slightly out of order cannot move time backwards. On each call it
 * first COMMITS every planned operation that started before the clock: those are history and never move
 * again (they cannot be cancelled, delayed or preempted). It then applies the change and re-plans only the
 * pending operations, starting from when each runway is free after the committed ones and no earlier than
 * the clock, with the FU1 greedy (EMERGENCY > LAND > TAKEOFF, then requested time, then arrival order).
 *
 * <p>An operation planned to start exactly at the clock is not committed yet, so a request made at that
 * same moment (an emergency) can still take its place.
 *
 * <p>Concurrency: one lock (every public method is synchronized). Re-planning is O(p log p) for p pending
 * operations, small for one airport; a single writer lock keeps the commit-then-replan step atomic.
 */
public class RunwayController {
    public enum Type { EMERGENCY, LAND, TAKEOFF }

    public record Request(String id, Type type, long time) {}

    public record Slot(String id, Type type, long requested, long start, int runway) {
        @Override public String toString() { return id + "@" + start + "/r" + runway; }
    }

    private record Item(Request req, long seq) {}

    private final int runways;
    private final long separation;
    private final Map<String, Item> pending = new HashMap<>();                       // [FU2 NEW] not started yet
    private final List<Slot> committed = new ArrayList<>();                          // [FU2 NEW] started, frozen
    private final Set<String> ids = new HashSet<>();                                 // every id ever used
    private final long[] runwayFree;                                                 // [FU2 NEW] after committed ops
    private List<Slot> plan = List.of();                                             // [FU2 NEW] pending ops, by start
    private long clock = Long.MIN_VALUE;                                             // [FU2 NEW]
    private long seq = 0;

    public RunwayController(int runways, long separation) {
        if (runways < 1) throw new IllegalArgumentException("need at least one runway");
        if (separation < 0) throw new IllegalArgumentException("negative separation");
        this.runways = runways;
        this.separation = separation;
        this.runwayFree = new long[runways];
        Arrays.fill(runwayFree, Long.MIN_VALUE);
    }

    /** Adds a request and returns its planned slot. A time in the past means "as soon as possible". [FU2 CHANGED] */
    public synchronized Slot request(String id, Type type, long time, long now) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(type, "type");
        advance(now);
        if (!ids.add(id)) throw new IllegalArgumentException("duplicate id: " + id);
        pending.put(id, new Item(new Request(id, type, time), seq++));
        replan();
        return slotOf(id);
    }

    /** Cancels an operation that has not started. False if unknown, already cancelled or already started. [FU2 NEW] */
    public synchronized boolean cancel(String id, long now) {
        advance(now);
        if (pending.remove(id) == null) return false;
        replan();
        return true;
    }

    /**
     * Pushes an operation that has not started back: its earliest time becomes its current planned start
     * + {@code by}. Returns the new slot. [FU2 NEW]
     */
    public synchronized Slot delay(String id, long by, long now) {
        if (by <= 0) throw new IllegalArgumentException("delay must be positive");
        advance(now);
        Item it = pending.get(id);
        if (it == null) throw new IllegalStateException("not pending (unknown, cancelled or already started): " + id);
        long newTime = slotOf(id).start() + by;
        pending.put(id, new Item(new Request(id, it.req().type(), newTime), it.seq()));  // keeps its arrival order
        replan();
        return slotOf(id);
    }

    /** Committed operations followed by the current plan, by start then runway. */
    public synchronized List<Slot> schedule(long now) {
        advance(now);
        List<Slot> all = new ArrayList<>(committed);
        all.addAll(plan);
        all.sort(Comparator.comparingLong(Slot::start).thenComparingInt(Slot::runway));
        return Collections.unmodifiableList(all);
    }

    public synchronized long clock() { return clock; }

    // ---------------- internals (lock held) ----------------

    /** Moves time forward and freezes every planned operation that started before it. [FU2 NEW] */
    private void advance(long now) {
        if (now <= clock) return;                                  // late caller: time never goes back
        clock = now;
        int i = 0;
        while (i < plan.size() && plan.get(i).start() < clock) {
            Slot s = plan.get(i++);
            committed.add(s);
            pending.remove(s.id());
            runwayFree[s.runway()] = Math.max(runwayFree[s.runway()], s.start() + separation);
        }
        if (i > 0) plan = List.copyOf(plan.subList(i, plan.size()));
    }

    /** FU1's greedy over the pending operations, starting from the runways' free times, never before the clock. */
    private void replan() {
        List<Item> arrivals = new ArrayList<>(pending.values());
        arrivals.sort(Comparator.comparingLong((Item it) -> it.req().time()).thenComparingLong(Item::seq));
        PriorityQueue<Item> waiting = new PriorityQueue<>(
                Comparator.comparingInt((Item it) -> it.req().type().ordinal())
                        .thenComparingLong(it -> it.req().time())
                        .thenComparingLong(Item::seq));
        long[] free = new long[runways];
        for (int r = 0; r < runways; r++) free[r] = Math.max(runwayFree[r], clock);
        List<Slot> out = new ArrayList<>();
        int next = 0;
        long last = clock;                                         // decisions are made in time order
        while (out.size() < arrivals.size()) {
            long t = Long.MAX_VALUE;
            for (long f : free) t = Math.min(t, f);
            t = Math.max(t, last);                                 // an idle runway cannot serve the past
            if (waiting.isEmpty()) t = Math.max(t, arrivals.get(next).req().time());
            while (next < arrivals.size() && arrivals.get(next).req().time() <= t) waiting.add(arrivals.get(next++));
            int r = 0;
            while (free[r] > t) r++;
            Item pick = waiting.poll();
            out.add(new Slot(pick.req().id(), pick.req().type(), pick.req().time(), t, r));
            free[r] = t + separation;
            last = t;
        }
        out.sort(Comparator.comparingLong(Slot::start).thenComparingInt(Slot::runway));
        plan = List.copyOf(out);
    }

    private Slot slotOf(String id) {
        for (Slot s : plan) if (s.id().equals(id)) return s;
        for (Slot s : committed) if (s.id().equals(id)) return s;
        throw new IllegalStateException("no slot for " + id);
    }
}
