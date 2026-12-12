package graphstore.fu1;

import java.util.*;

/**
 * GraphStore, Part 2: automatic reverse edges.
 *
 * Reverse pairs are declared explicitly with {@link #registerReverse(String, String)}.
 * A relation may be its own reverse (symmetric, e.g. "friend").
 *
 * Invariant (checked after every mutating call, see {@link #checkInvariant()}):
 *   for every stored edge (s, r, t) where r has a reverse r',
 *   the edge (t, r', s) is stored too, with equal properties.
 *
 * How each method keeps it:
 * - connect writes both directions with the same immutable property map.
 * - disconnect from either side removes both directions.
 * - All validation happens before the first write, and the writes themselves cannot
 *   fail, so no call can leave only one direction written.
 * - registerReverse is refused while either relation already has edges (no backfill),
 *   and refused if it conflicts with an existing pairing. Re-registering the same pair
 *   is a no-op.
 * - A symmetric self-loop (a friend a) is one edge that is its own reverse. A
 *   non-symmetric self-loop (a parent_of a) stores two edges: (a parent_of a) and (a child_of a).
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

    private final Map<String, GraphObject> objects = new HashMap<>();
    private final Map<String, Map<String, LinkedHashMap<String, Edge>>> out = new HashMap<>();
    private final Map<String, String> reverseOf = new HashMap<>();
    private final Map<String, Integer> edgeCountByRelation = new HashMap<>();

    public void upsert(GraphObject obj) {
        objects.put(obj.id(), obj);
    }

    public Optional<GraphObject> get(String id) {
        return Optional.ofNullable(objects.get(id));
    }

    /** Declares that {@code a} and {@code b} are reverses of each other ({@code a == b}: symmetric). */
    public void registerReverse(String a, String b) {
        Objects.requireNonNull(a);
        Objects.requireNonNull(b);
        String ra = reverseOf.get(a);
        String rb = reverseOf.get(b);
        if (b.equals(ra) && a.equals(rb)) return; // already registered
        if (ra != null || rb != null) {
            throw new IllegalStateException("conflicting reverse declaration for " + a + " / " + b);
        }
        if (edgeCountByRelation.getOrDefault(a, 0) > 0 || edgeCountByRelation.getOrDefault(b, 0) > 0) {
            throw new IllegalStateException("register reverses before creating edges of " + a + " / " + b);
        }
        reverseOf.put(a, b);
        reverseOf.put(b, a);
    }

    public Optional<String> reverseOf(String relation) {
        return Optional.ofNullable(reverseOf.get(relation));
    }

    /** @return true if the forward edge was created, false if it existed and its properties were replaced. */
    public boolean connect(String sourceId, String relation, String targetId, Map<String, Object> properties) {
        requireObject(sourceId);
        requireObject(targetId);
        Edge forward = new Edge(sourceId, relation, targetId, properties); // copies props once
        boolean created = put(forward);
        String rev = reverseOf.get(relation);
        if (rev != null && !(rev.equals(relation) && sourceId.equals(targetId))) {
            put(new Edge(targetId, rev, sourceId, forward.properties()));
        }
        return created;
    }

    /** Removes the edge and, if the relation has a reverse, its reverse. Works from either side. */
    public boolean disconnect(String sourceId, String relation, String targetId) {
        boolean removed = remove(sourceId, relation, targetId);
        String rev = reverseOf.get(relation);
        if (removed && rev != null) remove(targetId, rev, sourceId); // no-op for symmetric self-loop
        return removed;
    }

    public boolean hasEdge(String sourceId, String relation, String targetId) {
        return find(sourceId, relation, targetId) != null;
    }

    public Optional<Edge> getEdge(String sourceId, String relation, String targetId) {
        return Optional.ofNullable(find(sourceId, relation, targetId));
    }

    public List<Edge> outgoing(String sourceId) {
        requireObject(sourceId);
        List<Edge> result = new ArrayList<>();
        Map<String, LinkedHashMap<String, Edge>> byRel = out.get(sourceId);
        if (byRel != null) {
            for (LinkedHashMap<String, Edge> targets : byRel.values()) result.addAll(targets.values());
        }
        return Collections.unmodifiableList(result);
    }

    public List<Edge> outgoing(String sourceId, String relation) {
        requireObject(sourceId);
        Map<String, LinkedHashMap<String, Edge>> byRel = out.get(sourceId);
        LinkedHashMap<String, Edge> targets = byRel == null ? null : byRel.get(relation);
        return targets == null ? List.of() : List.copyOf(targets.values());
    }

    /** Test hook: throws if the forward/reverse invariant is broken. O(E). */
    void checkInvariant() {
        for (Map<String, LinkedHashMap<String, Edge>> byRel : out.values()) {
            for (LinkedHashMap<String, Edge> targets : byRel.values()) {
                for (Edge e : targets.values()) {
                    String rev = reverseOf.get(e.relation());
                    if (rev == null) continue;
                    Edge back = find(e.targetId(), rev, e.sourceId());
                    if (back == null || !back.properties().equals(e.properties())) {
                        throw new AssertionError("missing or different reverse for " + e);
                    }
                }
            }
        }
    }

    private boolean put(Edge e) {
        Edge prev = out.computeIfAbsent(e.sourceId(), k -> new LinkedHashMap<>())
            .computeIfAbsent(e.relation(), k -> new LinkedHashMap<>())
            .put(e.targetId(), e);
        if (prev == null) edgeCountByRelation.merge(e.relation(), 1, Integer::sum);
        return prev == null;
    }

    private boolean remove(String s, String r, String t) {
        Map<String, LinkedHashMap<String, Edge>> byRel = out.get(s);
        if (byRel == null) return false;
        LinkedHashMap<String, Edge> targets = byRel.get(r);
        if (targets == null || targets.remove(t) == null) return false;
        if (targets.isEmpty()) byRel.remove(r);
        if (byRel.isEmpty()) out.remove(s);
        if (edgeCountByRelation.merge(r, -1, Integer::sum) == 0) edgeCountByRelation.remove(r);
        return true;
    }

    private Edge find(String s, String r, String t) {
        Map<String, LinkedHashMap<String, Edge>> byRel = out.get(s);
        if (byRel == null) return null;
        LinkedHashMap<String, Edge> targets = byRel.get(r);
        return targets == null ? null : targets.get(t);
    }

    private void requireObject(String id) {
        if (!objects.containsKey(id)) throw new IllegalArgumentException("unknown object: " + id);
    }
}
