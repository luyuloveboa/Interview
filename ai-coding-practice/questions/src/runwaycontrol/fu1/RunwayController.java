package runwaycontrol.fu1;

import java.util.*;

/**
 * Several runways and emergency landings. Requests are added over time and {@link #schedule()} recomputes
 * the plan from all of them with the same greedy simulation as the base version:
 * <ul>
 *   <li>at each step take the earliest time t a runway is free, but not before the previous step (an idle
 *       runway cannot serve the past) and jumping ahead when nothing waits; give t to the lowest-numbered
 *       runway free at t;</li>
 *   <li>serve the best waiting request: EMERGENCY, then LAND, then TAKEOFF; then earlier requested time,
 *       then the order the requests were added;</li>
 *   <li>separation applies per runway; runways are independent.</li>
 * </ul>
 * Preemption: an emergency requested at time e is served before every operation that has not started by e,
 * so adding it pushes those operations later. The greedy decides in time order and a decision at time t only
 * looks at requests made by t, so operations that start before e keep their slots: the past never changes.
 */
public class RunwayController {
    public enum Type { EMERGENCY, LAND, TAKEOFF }                                    // [FU1 CHANGED] in priority order

    public record Request(String id, Type type, long time) {}

    /** [FU1 CHANGED] adds the runway. */
    public record Slot(String id, Type type, long requested, long start, int runway) {
        @Override public String toString() { return id + "@" + start + "/r" + runway; }
    }

    private record Item(Request req, int seq) {}

    private final int runways;                                                       // [FU1 NEW]
    private final long separation;
    private final List<Item> requests = new ArrayList<>();                           // [FU1 NEW] stateful controller
    private final Set<String> ids = new HashSet<>();

    public RunwayController(int runways, long separation) {
        if (runways < 1) throw new IllegalArgumentException("need at least one runway");
        if (separation < 0) throw new IllegalArgumentException("negative separation");
        this.runways = runways;
        this.separation = separation;
    }

    public void request(String id, Type type, long time) {                           // [FU1 NEW]
        Objects.requireNonNull(type, "type");
        if (!ids.add(id)) throw new IllegalArgumentException("duplicate id: " + id);
        requests.add(new Item(new Request(id, type, time), requests.size()));
    }

    /** Slots sorted by start, then runway. O(n log n + n x runways). */
    public List<Slot> schedule() {
        List<Item> arrivals = new ArrayList<>(requests);
        arrivals.sort(Comparator.comparingLong((Item it) -> it.req().time()).thenComparingInt(Item::seq));
        PriorityQueue<Item> waiting = new PriorityQueue<>(                           // [FU1 CHANGED] one queue, priority first
                Comparator.comparingInt((Item it) -> it.req().type().ordinal())
                        .thenComparingLong(it -> it.req().time())
                        .thenComparingInt(Item::seq));
        long[] free = new long[runways];
        Arrays.fill(free, Long.MIN_VALUE);
        List<Slot> out = new ArrayList<>();
        int next = 0;
        long last = Long.MIN_VALUE;                                // decisions are made in time order
        while (out.size() < arrivals.size()) {
            long t = Long.MAX_VALUE;
            for (long f : free) t = Math.min(t, f);
            t = Math.max(t, last);                                 // an idle runway cannot serve the past
            if (waiting.isEmpty()) t = Math.max(t, arrivals.get(next).req().time());
            while (next < arrivals.size() && arrivals.get(next).req().time() <= t) waiting.add(arrivals.get(next++));
            int r = 0;
            while (free[r] > t) r++;                                                // lowest-numbered runway free at t
            Item pick = waiting.poll();
            out.add(new Slot(pick.req().id(), pick.req().type(), pick.req().time(), t, r));
            free[r] = t + separation;
            last = t;
        }
        out.sort(Comparator.comparingLong(Slot::start).thenComparingInt(Slot::runway));
        return out;
    }
}
