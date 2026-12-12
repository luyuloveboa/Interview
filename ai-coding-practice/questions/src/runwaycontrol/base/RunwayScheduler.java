package runwaycontrol.base;

import java.util.*;

/**
 * One runway. Each request asks to land or take off no earlier than {@code time}. Consecutive operations
 * must start at least {@code separation} apart. Whenever the runway is free, it serves the best request that
 * is already waiting: landings before takeoffs (a plane in the air cannot wait for ever), then the earlier
 * requested time, then the input order. An operation that has started is never interrupted, so a landing
 * that arrives just after a takeoff started waits for the separation.
 */
public class RunwayScheduler {
    public enum Type { LAND, TAKEOFF }

    public record Request(String id, Type type, long time) {}

    /** {@code start} is when the operation gets the runway. */
    public record Slot(String id, Type type, long requested, long start) {
        @Override public String toString() { return id + "@" + start; }
    }

    private final long separation;

    public RunwayScheduler(long separation) {
        if (separation < 0) throw new IllegalArgumentException("negative separation");
        this.separation = separation;
    }

    private record Item(Request req, int seq) {}

    /** Returns the slots in start order. Simulates the runway: O(n log n). */
    public List<Slot> schedule(List<Request> requests) {
        Set<String> ids = new HashSet<>();
        List<Item> arrivals = new ArrayList<>();
        for (Request r : requests) {
            if (!ids.add(r.id())) throw new IllegalArgumentException("duplicate id: " + r.id());
            arrivals.add(new Item(r, arrivals.size()));
        }
        arrivals.sort(Comparator.comparingLong((Item it) -> it.req().time()).thenComparingInt(Item::seq));

        Comparator<Item> order = Comparator.comparingLong((Item it) -> it.req().time()).thenComparingInt(Item::seq);
        PriorityQueue<Item> landings = new PriorityQueue<>(order), takeoffs = new PriorityQueue<>(order);
        List<Slot> out = new ArrayList<>();
        long free = Long.MIN_VALUE;                                // when the runway can take the next operation
        int next = 0;
        while (out.size() < arrivals.size()) {
            long t = free;
            if (landings.isEmpty() && takeoffs.isEmpty()) t = Math.max(t, arrivals.get(next).req().time());  // idle: jump ahead
            while (next < arrivals.size() && arrivals.get(next).req().time() <= t) {
                Item it = arrivals.get(next++);
                (it.req().type() == Type.LAND ? landings : takeoffs).add(it);
            }
            Item pick = !landings.isEmpty() ? landings.poll() : takeoffs.poll();
            out.add(new Slot(pick.req().id(), pick.req().type(), pick.req().time(), t));
            free = t + separation;
        }
        return out;
    }
}
