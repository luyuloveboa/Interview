package graphstore.fu1;

import testutil.Check;
import java.util.*;

public final class GraphStoreTest {
    private static int passed = 0;

    public static void main(String[] args) { run(); }

    /** Runs every test method of this version; each is one check. */
    public static void run() {
        Check.section("fu1");
        Check.eq("fu1: reverseCreatedAndVisible", () -> { try { reverseCreatedAndVisible(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("fu1: removeFromEitherSide", () -> { try { removeFromEitherSide(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("fu1: symmetricRelation", () -> { try { symmetricRelation(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("fu1: symmetricSelfLoopIsOneEdge", () -> { try { symmetricSelfLoopIsOneEdge(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("fu1: asymmetricSelfLoop", () -> { try { asymmetricSelfLoop(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("fu1: propertyOverwriteSyncsBoth", () -> { try { propertyOverwriteSyncsBoth(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("fu1: conflictingDeclarationsRefused", () -> { try { conflictingDeclarationsRefused(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("fu1: registerAfterEdgesRefused", () -> { try { registerAfterEdgesRefused(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("fu1: failedConnectWritesNothing", () -> { try { failedConnectWritesNothing(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("fu1: relationWithoutReverseUnchanged", () -> { try { relationWithoutReverseUnchanged(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
    }

    static GraphStore family() {
        GraphStore g = new GraphStore();
        for (String id : List.of("p", "c", "a", "b")) g.upsert(new GraphStore.GraphObject(id, Map.of()));
        g.registerReverse("parent_of", "child_of");
        g.registerReverse("friend", "friend");
        return g;
    }

    static void reverseCreatedAndVisible() {
        GraphStore g = family();
        g.connect("p", "parent_of", "c", Map.of("since", 2001));
        eq(true, g.hasEdge("c", "child_of", "p"), "reverse exists");
        eq(1, g.outgoing("c").size(), "reverse listed in outgoing(c)");
        eq(2001, g.getEdge("c", "child_of", "p").orElseThrow().properties().get("since"), "same props");
        g.checkInvariant();
        passed++;
    }

    static void removeFromEitherSide() {
        GraphStore g = family();
        g.connect("p", "parent_of", "c", Map.of());
        eq(true, g.disconnect("c", "child_of", "p"), "removed via reverse");
        eq(false, g.hasEdge("p", "parent_of", "c"), "forward gone too");
        g.connect("p", "parent_of", "c", Map.of());
        eq(true, g.disconnect("p", "parent_of", "c"), "removed via forward");
        eq(false, g.hasEdge("c", "child_of", "p"), "reverse gone too");
        g.checkInvariant();
        passed++;
    }

    static void symmetricRelation() {
        GraphStore g = family();
        g.connect("a", "friend", "b", Map.of("close", true));
        eq(true, g.hasEdge("b", "friend", "a"), "symmetric reverse");
        eq(false, g.connect("b", "friend", "a", Map.of("close", false)), "already exists via reverse");
        eq(false, g.getEdge("a", "friend", "b").orElseThrow().properties().get("close"), "synced");
        g.disconnect("b", "friend", "a");
        eq(false, g.hasEdge("a", "friend", "b"), "both gone");
        g.checkInvariant();
        passed++;
    }

    static void symmetricSelfLoopIsOneEdge() {
        GraphStore g = family();
        g.connect("a", "friend", "a", Map.of());
        eq(1, g.outgoing("a").size(), "one edge");
        g.checkInvariant();
        eq(true, g.disconnect("a", "friend", "a"), "removed");
        eq(0, g.outgoing("a").size(), "empty");
        g.checkInvariant();
        passed++;
    }

    static void asymmetricSelfLoop() {
        GraphStore g = family();
        g.connect("a", "parent_of", "a", Map.of());
        eq(true, g.hasEdge("a", "child_of", "a"), "reverse self loop");
        eq(2, g.outgoing("a").size(), "two edges");
        g.disconnect("a", "child_of", "a");
        eq(0, g.outgoing("a").size(), "both removed");
        g.checkInvariant();
        passed++;
    }

    static void propertyOverwriteSyncsBoth() {
        GraphStore g = family();
        g.connect("p", "parent_of", "c", Map.of("v", 1));
        g.connect("c", "child_of", "p", Map.of("v", 2));
        eq(2, g.getEdge("p", "parent_of", "c").orElseThrow().properties().get("v"), "forward updated");
        g.checkInvariant();
        passed++;
    }

    static void conflictingDeclarationsRefused() {
        GraphStore g = family();
        g.registerReverse("parent_of", "child_of"); // same pair again: fine
        g.registerReverse("child_of", "parent_of"); // same pair, other order: fine
        expectIse(() -> g.registerReverse("parent_of", "kid_of"));
        expectIse(() -> g.registerReverse("friend", "enemy"));
        expectIse(() -> g.registerReverse("child_of", "child_of"));
        passed++;
    }

    static void registerAfterEdgesRefused() {
        GraphStore g = family();
        g.connect("a", "manages", "b", Map.of());
        expectIse(() -> g.registerReverse("manages", "managed_by"));
        expectIse(() -> g.registerReverse("reports_to", "manages"));
        g.disconnect("a", "manages", "b");
        g.registerReverse("manages", "managed_by"); // allowed once no edges remain
        g.connect("a", "manages", "b", Map.of());
        eq(true, g.hasEdge("b", "managed_by", "a"), "works after registration");
        passed++;
    }

    static void failedConnectWritesNothing() {
        GraphStore g = family();
        try {
            g.connect("p", "parent_of", "ghost", Map.of());
            throw new AssertionError("expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // ok
        }
        eq(0, g.outgoing("p").size(), "no forward");
        g.checkInvariant();
        passed++;
    }

    static void relationWithoutReverseUnchanged() {
        GraphStore g = family();
        g.connect("a", "follows", "b", Map.of());
        eq(false, g.hasEdge("b", "follows", "a"), "no implicit reverse");
        passed++;
    }

    static void expectIse(Runnable r) {
        try {
            r.run();
            throw new AssertionError("expected IllegalStateException");
        } catch (IllegalStateException expected) {
            // ok
        }
    }

    static void eq(Object expected, Object actual, String what) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError(what + ": expected " + expected + " but was " + actual);
        }
    }
}
