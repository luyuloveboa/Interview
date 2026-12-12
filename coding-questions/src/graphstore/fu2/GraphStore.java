package graphstore.fu2;

import java.util.*;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * GraphStore, follow-ups on top of Part 2:
 *
 * 1. deleteObject(id): no edge, forward or reverse, may still point at a deleted object.
 *    We keep an incoming index (target -> relation -> source -> Edge) next to the outgoing
 *    one, so deleting an object costs O(its degree), not O(all edges).
 * 2. incoming(x, r): answered from the incoming index in O(result), whether or not r has
 *    a registered reverse.
 * 3. Concurrent readers and writers: one ReentrantReadWriteLock around the store.
 *    Reads share the lock; every mutating method takes the write lock for its whole body,
 *    so the forward/reverse invariant is never visible half-done. Returned objects are
 *    immutable, so callers can use them after the lock is released.
 *    (Lock striping per object is the next step if writes become the bottleneck, but a
 *    connect touches two objects, so striping needs ordered locking to avoid deadlock.)
 *
 * Both indexes are updated only inside put/remove, so they cannot drift apart.
 */
public final class GraphStore {

    public record GraphObject(String id, Map<String, Object> properties) {
        public GraphObject {
            Objects.requireNonNull(id, "id");
            properties = Map.copyOf(properties);
        }
    }

    public record Edge(String sourceId, String relation, String targetId, Map<String, Object> properties) {
        public Edge {
            Objects.requireNonNull(sourceId, "sourceId");
            Objects.requireNonNull(relation, "relation");
            Objects.requireNonNull(targetId, "targetId");
            properties = Map.copyOf(properties);
        }
    }

    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
    private final Map<String, GraphObject> objects = new HashMap<>();
    private final Map<String, Map<String, LinkedHashMap<String, Edge>>> out = new HashMap<>();
    private final Map<String, Map<String, LinkedHashMap<String, Edge>>> in = new HashMap<>();
    private final Map<String, String> reverseOf = new HashMap<>();
    private final Map<String, Integer> edgeCountByRelation = new HashMap<>();

    public void upsert(GraphObject obj) {
        lock.writeLock().lock();
        try {
            objects.put(obj.id(), obj);
        } finally {
            lock.writeLock().unlock();
        }
    }

    public Optional<GraphObject> get(String id) {
        lock.readLock().lock();
        try {
            return Optional.ofNullable(objects.get(id));
        } finally {
            lock.readLock().unlock();
        }
    }

    public void registerReverse(String a, String b) {
        Objects.requireNonNull(a);
        Objects.requireNonNull(b);
        lock.writeLock().lock();
        try {
            String ra = reverseOf.get(a);
            String rb = reverseOf.get(b);
            if (b.equals(ra) && a.equals(rb)) return;
            if (ra != null || rb != null) {
                throw new IllegalStateException("conflicting reverse declaration for " + a + " / " + b);
            }
            if (edgeCountByRelation.getOrDefault(a, 0) > 0 || edgeCountByRelation.getOrDefault(b, 0) > 0) {
                throw new IllegalStateException("register reverses before creating edges of " + a + " / " + b);
            }
            reverseOf.put(a, b);
            reverseOf.put(b, a);
        } finally {
            lock.writeLock().unlock();
        }
    }

    public boolean connect(String sourceId, String relation, String targetId, Map<String, Object> properties) {
        Edge forward = new Edge(sourceId, relation, targetId, properties); // copy outside the lock
        lock.writeLock().lock();
        try {
            requireObject(sourceId);
            requireObject(targetId);
            boolean created = put(forward);
            String rev = reverseOf.get(relation);
            if (rev != null && !(rev.equals(relation) && sourceId.equals(targetId))) {
                put(new Edge(targetId, rev, sourceId, forward.properties()));
            }
            return created;
        } finally {
            lock.writeLock().unlock();
        }
    }

    public boolean disconnect(String sourceId, String relation, String targetId) {
        lock.writeLock().lock();
        try {
            boolean removed = remove(sourceId, relation, targetId);
            String rev = reverseOf.get(relation);
            if (removed && rev != null) remove(targetId, rev, sourceId);
            return removed;
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Deletes the object and every edge that starts or ends at it (reverse edges included,
     * because a reverse edge also starts or ends at the object). @return false if unknown.
     */
    public boolean deleteObject(String id) {
        lock.writeLock().lock();
        try {
            if (objects.remove(id) == null) return false;
            for (Edge e : collect(out.get(id))) remove(e.sourceId(), e.relation(), e.targetId());
            for (Edge e : collect(in.get(id))) remove(e.sourceId(), e.relation(), e.targetId());
            return true;
        } finally {
            lock.writeLock().unlock();
        }
    }

    public boolean hasEdge(String sourceId, String relation, String targetId) {
        lock.readLock().lock();
        try {
            return find(out, sourceId, relation, targetId) != null;
        } finally {
            lock.readLock().unlock();
        }
    }

    public Optional<Edge> getEdge(String sourceId, String relation, String targetId) {
        lock.readLock().lock();
        try {
            return Optional.ofNullable(find(out, sourceId, relation, targetId));
        } finally {
            lock.readLock().unlock();
        }
    }

    public List<Edge> outgoing(String sourceId) {
        lock.readLock().lock();
        try {
            requireObject(sourceId);
            return Collections.unmodifiableList(collect(out.get(sourceId)));
        } finally {
            lock.readLock().unlock();
        }
    }

    public List<Edge> outgoing(String sourceId, String relation) {
        lock.readLock().lock();
        try {
            requireObject(sourceId);
            return slice(out, sourceId, relation);
        } finally {
            lock.readLock().unlock();
        }
    }

    /** All edges of type {@code relation} that end at {@code targetId}. O(result). */
    public List<Edge> incoming(String targetId, String relation) {
        lock.readLock().lock();
        try {
            requireObject(targetId);
            return slice(in, targetId, relation);
        } finally {
            lock.readLock().unlock();
        }
    }

    /** Test hook: both indexes agree, reverse invariant holds, no edge touches a missing object. */
    void checkInvariant() {
        lock.readLock().lock();
        try {
            int outCount = 0;
            for (Edge e : allEdges(out)) {
                outCount++;
                if (!objects.containsKey(e.sourceId()) || !objects.containsKey(e.targetId())) {
                    throw new AssertionError("dangling edge " + e);
                }
                if (find(in, e.targetId(), e.relation(), e.sourceId()) != e) {
                    throw new AssertionError("incoming index missing " + e);
                }
                String rev = reverseOf.get(e.relation());
                if (rev != null) {
                    Edge back = find(out, e.targetId(), rev, e.sourceId());
                    if (back == null || !back.properties().equals(e.properties())) {
                        throw new AssertionError("missing or different reverse for " + e);
                    }
                }
            }
            int inCount = 0;
            for (Edge ignored : allEdges(in)) inCount++;
            if (inCount != outCount) throw new AssertionError("index sizes differ: " + outCount + " vs " + inCount);
        } finally {
            lock.readLock().unlock();
        }
    }

    // ---- internals, caller holds the write lock (or read lock for lookups) ----

    private boolean put(Edge e) {
        Edge prev = out.computeIfAbsent(e.sourceId(), k -> new LinkedHashMap<>())
            .computeIfAbsent(e.relation(), k -> new LinkedHashMap<>())
            .put(e.targetId(), e);
        in.computeIfAbsent(e.targetId(), k -> new LinkedHashMap<>())
            .computeIfAbsent(e.relation(), k -> new LinkedHashMap<>())
            .put(e.sourceId(), e);
        if (prev == null) edgeCountByRelation.merge(e.relation(), 1, Integer::sum);
        return prev == null;
    }

    private boolean remove(String s, String r, String t) {
        if (!removeFrom(out, s, r, t)) return false;
        removeFrom(in, t, r, s);
        if (edgeCountByRelation.merge(r, -1, Integer::sum) == 0) edgeCountByRelation.remove(r);
        return true;
    }

    private static boolean removeFrom(Map<String, Map<String, LinkedHashMap<String, Edge>>> index,
                                      String k1, String r, String k2) {
        Map<String, LinkedHashMap<String, Edge>> byRel = index.get(k1);
        if (byRel == null) return false;
        LinkedHashMap<String, Edge> m = byRel.get(r);
        if (m == null || m.remove(k2) == null) return false;
        if (m.isEmpty()) byRel.remove(r);
        if (byRel.isEmpty()) index.remove(k1);
        return true;
    }

    private static Edge find(Map<String, Map<String, LinkedHashMap<String, Edge>>> index,
                             String k1, String r, String k2) {
        Map<String, LinkedHashMap<String, Edge>> byRel = index.get(k1);
        if (byRel == null) return null;
        LinkedHashMap<String, Edge> m = byRel.get(r);
        return m == null ? null : m.get(k2);
    }

    private static List<Edge> slice(Map<String, Map<String, LinkedHashMap<String, Edge>>> index,
                                    String k1, String r) {
        Map<String, LinkedHashMap<String, Edge>> byRel = index.get(k1);
        LinkedHashMap<String, Edge> m = byRel == null ? null : byRel.get(r);
        return m == null ? List.of() : List.copyOf(m.values());
    }

    private static List<Edge> collect(Map<String, LinkedHashMap<String, Edge>> byRel) {
        List<Edge> result = new ArrayList<>();
        if (byRel != null) for (LinkedHashMap<String, Edge> m : byRel.values()) result.addAll(m.values());
        return result;
    }

    private static List<Edge> allEdges(Map<String, Map<String, LinkedHashMap<String, Edge>>> index) {
        List<Edge> result = new ArrayList<>();
        for (Map<String, LinkedHashMap<String, Edge>> byRel : index.values()) result.addAll(collect(byRel));
        return result;
    }

    private void requireObject(String id) {
        if (!objects.containsKey(id)) throw new IllegalArgumentException("unknown object: " + id);
    }
}
