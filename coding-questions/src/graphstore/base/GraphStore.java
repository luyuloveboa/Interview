package graphstore.base;

import java.util.*;

/**
 * GraphStore, Part 1 (OpenAI, reported Nov 2026).
 *
 * Objects have a string id and a property map. Edges are typed and directed, with their
 * own properties, and there is at most one edge per (source, relation, target).
 *
 * Decisions (state them in the interview):
 * - upsert replaces the object's properties (a full write, like PUT).
 * - connect on an existing triple overwrites that edge's properties; returns false
 *   ("updated") instead of true ("created").
 * - connect / outgoing on an object that was never upserted throws IllegalArgumentException.
 * - disconnect of a missing edge returns false (idempotent delete).
 * - outgoing order: relations in first-use order, then targets in connect order.
 * - Callers get immutable copies; nothing they hold can change the store.
 *
 * Index: source -> relation -> target -> Edge (LinkedHashMaps). hasEdge / connect /
 * disconnect are O(1) expected; outgoing(source) is O(edges returned + relations of that
 * source); outgoing(source, relation) is O(edges returned).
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

    public void upsert(GraphObject obj) {
        objects.put(obj.id(), obj); // GraphObject is already an immutable copy
    }

    public Optional<GraphObject> get(String id) {
        return Optional.ofNullable(objects.get(id));
    }

    /** @return true if a new edge was created, false if an existing edge's properties were replaced. */
    public boolean connect(String sourceId, String relation, String targetId, Map<String, Object> properties) {
        requireObject(sourceId);
        requireObject(targetId);
        Edge e = new Edge(sourceId, relation, targetId, properties);
        Edge prev = out.computeIfAbsent(sourceId, k -> new LinkedHashMap<>())
            .computeIfAbsent(relation, k -> new LinkedHashMap<>())
            .put(targetId, e);
        return prev == null;
    }

    /** @return true if an edge was removed. */
    public boolean disconnect(String sourceId, String relation, String targetId) {
        Map<String, LinkedHashMap<String, Edge>> byRel = out.get(sourceId);
        if (byRel == null) return false;
        LinkedHashMap<String, Edge> targets = byRel.get(relation);
        if (targets == null || targets.remove(targetId) == null) return false;
        if (targets.isEmpty()) byRel.remove(relation);
        if (byRel.isEmpty()) out.remove(sourceId);
        return true;
    }

    public boolean hasEdge(String sourceId, String relation, String targetId) {
        Map<String, LinkedHashMap<String, Edge>> byRel = out.get(sourceId);
        if (byRel == null) return false;
        LinkedHashMap<String, Edge> targets = byRel.get(relation);
        return targets != null && targets.containsKey(targetId);
    }

    public Optional<Edge> getEdge(String sourceId, String relation, String targetId) {
        Map<String, LinkedHashMap<String, Edge>> byRel = out.get(sourceId);
        if (byRel == null) return Optional.empty();
        LinkedHashMap<String, Edge> targets = byRel.get(relation);
        return targets == null ? Optional.empty() : Optional.ofNullable(targets.get(targetId));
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

    private void requireObject(String id) {
        if (!objects.containsKey(id)) throw new IllegalArgumentException("unknown object: " + id);
    }
}
