package graphstore.base;

import testutil.Check;
import java.util.*;

public final class GraphStoreTest {
    private static int passed = 0;

    public static void main(String[] args) { run(); }

    /** Runs every test method of this version; each is one check. */
    public static void run() {
        Check.section("base");
        Check.eq("base: duplicateConnectKeepsOneEdge", () -> { try { duplicateConnectKeepsOneEdge(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("base: severalRelationsBetweenSamePair", () -> { try { severalRelationsBetweenSamePair(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("base: disconnectMissingIsFalse", () -> { try { disconnectMissingIsFalse(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("base: unknownObjectsRejected", () -> { try { unknownObjectsRejected(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("base: outgoingOrderAndFilter", () -> { try { outgoingOrderAndFilter(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("base: callersCannotMutateStore", () -> { try { callersCannotMutateStore(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("base: upsertReplacesProperties", () -> { try { upsertReplacesProperties(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("base: selfLoop", () -> { try { selfLoop(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
    }

    static GraphStore abc() {
        GraphStore g = new GraphStore();
        for (String id : List.of("a", "b", "c")) g.upsert(new GraphStore.GraphObject(id, Map.of()));
        return g;
    }

    static void duplicateConnectKeepsOneEdge() {
        GraphStore g = abc();
        eq(true, g.connect("a", "follows", "b", Map.of("since", 2020)), "created");
        eq(false, g.connect("a", "follows", "b", Map.of("since", 2024)), "updated");
        eq(1, g.outgoing("a").size(), "one edge");
        eq(2024, g.getEdge("a", "follows", "b").orElseThrow().properties().get("since"), "overwritten");
        passed++;
    }

    static void severalRelationsBetweenSamePair() {
        GraphStore g = abc();
        g.connect("a", "follows", "b", Map.of());
        g.connect("a", "likes", "b", Map.of());
        eq(true, g.hasEdge("a", "follows", "b"), "follows");
        eq(true, g.hasEdge("a", "likes", "b"), "likes");
        eq(false, g.hasEdge("b", "follows", "a"), "directed");
        eq(2, g.outgoing("a").size(), "two edges");
        passed++;
    }

    static void disconnectMissingIsFalse() {
        GraphStore g = abc();
        eq(false, g.disconnect("a", "follows", "b"), "nothing there");
        g.connect("a", "follows", "b", Map.of());
        eq(true, g.disconnect("a", "follows", "b"), "removed");
        eq(false, g.disconnect("a", "follows", "b"), "second time");
        eq(false, g.hasEdge("a", "follows", "b"), "gone");
        eq(0, g.outgoing("a").size(), "empty");
        passed++;
    }

    static void unknownObjectsRejected() {
        GraphStore g = abc();
        expectIae(() -> g.connect("a", "follows", "zzz", Map.of()));
        expectIae(() -> g.connect("zzz", "follows", "a", Map.of()));
        expectIae(() -> g.outgoing("zzz"));
        eq(false, g.hasEdge("zzz", "r", "a"), "hasEdge on unknown is just false");
        passed++;
    }

    static void outgoingOrderAndFilter() {
        GraphStore g = abc();
        g.connect("a", "likes", "c", Map.of());
        g.connect("a", "follows", "b", Map.of());
        g.connect("a", "likes", "b", Map.of());
        List<String> order = new ArrayList<>();
        for (GraphStore.Edge e : g.outgoing("a")) order.add(e.relation() + ">" + e.targetId());
        eq(List.of("likes>c", "likes>b", "follows>b"), order, "relation first-use, then connect order");
        eq(2, g.outgoing("a", "likes").size(), "filter");
        eq(0, g.outgoing("a", "blocks").size(), "missing relation");
        passed++;
    }

    static void callersCannotMutateStore() {
        GraphStore g = abc();
        Map<String, Object> props = new HashMap<>();
        props.put("w", 1);
        g.connect("a", "r", "b", props);
        props.put("w", 999);
        eq(1, g.getEdge("a", "r", "b").orElseThrow().properties().get("w"), "input copied");
        expectUoe(() -> g.outgoing("a").clear());
        expectUoe(() -> g.outgoing("a").get(0).properties().put("x", 1));
        passed++;
    }

    static void upsertReplacesProperties() {
        GraphStore g = abc();
        g.upsert(new GraphStore.GraphObject("a", Map.of("name", "A", "age", 3)));
        g.upsert(new GraphStore.GraphObject("a", Map.of("name", "A2")));
        eq(Map.of("name", "A2"), g.get("a").orElseThrow().properties(), "replaced, not merged");
        passed++;
    }

    static void selfLoop() {
        GraphStore g = abc();
        g.connect("a", "knows", "a", Map.of());
        eq(true, g.hasEdge("a", "knows", "a"), "self loop");
        eq(true, g.disconnect("a", "knows", "a"), "removed");
        passed++;
    }

    static void expectIae(Runnable r) {
        try {
            r.run();
            throw new AssertionError("expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // ok
        }
    }

    static void expectUoe(Runnable r) {
        try {
            r.run();
            throw new AssertionError("expected UnsupportedOperationException");
        } catch (UnsupportedOperationException expected) {
            // ok
        }
    }

    static void eq(Object expected, Object actual, String what) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError(what + ": expected " + expected + " but was " + actual);
        }
    }
}
