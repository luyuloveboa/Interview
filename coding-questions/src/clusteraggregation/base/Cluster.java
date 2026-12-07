package clusteraggregation.base;

import java.util.*;

/**
 * Protocol (all messages go through cluster.sendAsyncMessage, via send() below):
 *   "count"        parent -> child   request: count your subtree
 *   "count:N"      child  -> parent  reply: my subtree has N nodes
 *   "topology"     parent -> child   request: describe your subtree
 *   "topology:S"   child  -> parent  reply: my subtree is S, e.g. "6(7)"
 * Every node forwards a request to its children and replies to its parent once all children have replied;
 * the root (parentId == -1) prints instead of replying.
 */
class Node {
    private final int id;
    private final int parentId;
    private final List<Integer> childIds;
    private final Cluster cluster;

    private int countPending;                                        // children whose count reply hasn't arrived
    private int countTotal;                                          // 1 (me) + child replies so far
    private final Map<Integer, String> topologyParts = new HashMap<>();   // child id -> its subtree string

    // The given sendAsyncMessage delivers synchronously (it calls receiveMessage right away), so sending from inside
    // receiveMessage nests one call per hop: a 10^4-deep chain overflows the stack. Instead, queue every send here;
    // only the outermost send delivers, in a loop, so the stack depth stays constant. (Single-threaded harness.)
    private static final Deque<Runnable> outbox = new ArrayDeque<>();
    private static boolean delivering = false;

    public Node(int id, int parentId, List<Integer> childIds, Cluster cluster) {
        this.id = id;
        this.parentId = parentId;
        this.childIds = childIds != null ? new ArrayList<>(childIds) : new ArrayList<>();
        this.cluster = cluster;
    }

    // This method is automatically invoked when a message arrives.
    public void receiveMessage(int fromId, String message) {
        if (message.equals("count")) {                               // from the parent (or the client, at the root)
            // Set the state BEFORE sending: delivery may be immediate, so replies can arrive inside the loop.
            countTotal = 1;
            countPending = childIds.size();
            for (int c : childIds) send(c, "count");
            if (childIds.isEmpty()) finishCount();                   // not "countPending == 0": that would finish twice
        } else if (message.startsWith("count:")) {                   // a child's subtree size
            countTotal += Integer.parseInt(message.substring("count:".length()));
            if (--countPending == 0) finishCount();
        } else if (message.equals("topology")) {
            topologyParts.clear();
            for (int c : childIds) send(c, "topology");
            if (childIds.isEmpty()) finishTopology();
        } else if (message.startsWith("topology:")) {                // a child's subtree string
            topologyParts.put(fromId, message.substring("topology:".length()));
            if (topologyParts.size() == childIds.size()) finishTopology();
        }
    }

    private void finishCount() {
        if (parentId == -1) System.out.println(countTotal);
        else send(parentId, "count:" + countTotal);
    }

    /** Replies can arrive in any order, so build the string in childIds order from the map. */
    private void finishTopology() {
        StringBuilder sb = new StringBuilder().append(id);
        if (!childIds.isEmpty()) {
            sb.append('(');
            for (int i = 0; i < childIds.size(); i++) sb.append(i > 0 ? "," : "").append(topologyParts.get(childIds.get(i)));
            sb.append(')');
        }
        if (parentId == -1) System.out.println(sb);
        else send(parentId, "topology:" + sb);
    }

    /** Queue the message; if no delivery loop is running yet, run one until the queue is empty. */
    private void send(int targetId, String message) {
        outbox.add(() -> cluster.sendAsyncMessage(targetId, message, id));
        if (delivering) return;                                      // the outer loop will deliver it
        delivering = true;
        try {
            while (!outbox.isEmpty()) outbox.poll().run();
        } finally {
            delivering = false;
        }
    }
}

public class Cluster {
    private final Map<Integer, Node> nodes = new HashMap<>();
    private final int rootId;

    public Cluster(int rootId) {
        this.rootId = rootId;
    }

    public void addNode(int id, int parentId, List<Integer> childIds) {
        nodes.put(id, new Node(id, parentId, childIds, this));
    }

    /**
     * Provided API to simulate the process of sending a message to a target node
     * asynchronously.
     */
    public void sendAsyncMessage(int targetId, String message, int fromId) {
        Node targetNode = nodes.get(targetId);
        if (targetNode != null) {
            targetNode.receiveMessage(fromId, message);
        }
    }

    public static void main(String[] args) {
        test1();
        test2();
        test3();
        test4();
    }

    private static void test1() {
        System.out.println("================= Test 1 ===================");
        // Cluster topology:
        //
        //        1
        //      /   \
        //     2     3
        //    /     / \
        //   4     5   6
        //               \
        //                7
        Cluster cluster = new Cluster(1);
        cluster.addNode(1, -1, Arrays.asList(2, 3));
        cluster.addNode(2, 1, Collections.singletonList(4));
        cluster.addNode(3, 1, Arrays.asList(5, 6));
        cluster.addNode(4, 2, Collections.emptyList());
        cluster.addNode(5, 3, Collections.emptyList());
        cluster.addNode(6, 3, Collections.singletonList(7));
        cluster.addNode(7, 6, Collections.emptyList());

        System.out.println("--- Triggering Node Count ---");
        cluster.sendAsyncMessage(cluster.rootId, "count", -1);
        // Expected: 7

        System.out.println("\n--- Triggering Topology Reconstruction ---");
        cluster.sendAsyncMessage(cluster.rootId, "topology", -1);
        // Expected: "1(2(4),3(5,6(7)))"
    }

    private static void test2() {
        System.out.println("\n================= Test 2 ===================");
        // Cluster topology:
        //               1
        //          /    |    \
        //        2      3      4
        //      /  \     |   /  |  \
        //     5    6    7  8   9  10
        //    /          |      |
        //   11          12     13
        //                     /  \
        //                   14    15
        Cluster cluster = new Cluster(1);
        cluster.addNode(1, -1, Arrays.asList(2, 3, 4));
        cluster.addNode(2, 1, Arrays.asList(5, 6));
        cluster.addNode(3, 1, Collections.singletonList(7));
        cluster.addNode(4, 1, Arrays.asList(8, 9, 10));
        cluster.addNode(5, 2, Collections.singletonList(11));
        cluster.addNode(6, 2, Collections.emptyList());
        cluster.addNode(7, 3, Collections.singletonList(12));
        cluster.addNode(8, 4, Collections.emptyList());
        cluster.addNode(9, 4, Collections.singletonList(13));
        cluster.addNode(10, 4, Collections.emptyList());
        cluster.addNode(11, 5, Collections.emptyList());
        cluster.addNode(12, 7, Collections.emptyList());
        cluster.addNode(13, 9, Arrays.asList(14, 15));
        cluster.addNode(14, 13, Collections.emptyList());
        cluster.addNode(15, 13, Collections.emptyList());

        System.out.println("--- Triggering Node Count ---");
        cluster.sendAsyncMessage(cluster.rootId, "count", -1);
        // Expected: 15

        System.out.println("\n--- Triggering Topology Reconstruction ---");
        cluster.sendAsyncMessage(cluster.rootId, "topology", -1);
        // Expected: "1(2(5(11),6),3(7(12)),4(8,9(13(14,15)),10))"
    }

    private static void test3() {
        System.out.println("\n================= Test 3 ===================");
        // Cluster topology: Single node (100)
        Cluster cluster = new Cluster(100);
        cluster.addNode(100, -1, Collections.emptyList());

        System.out.println("--- Triggering Node Count ---");
        cluster.sendAsyncMessage(cluster.rootId, "count", -1);
        // Expected: 1

        System.out.println("\n--- Triggering Topology Reconstruction ---");
        cluster.sendAsyncMessage(cluster.rootId, "topology", -1);
        // Expected: "100"
    }

    private static void test4() {
        System.out.println("\n================= Test 4 ===================");
        // Cluster topology:
        // 10 -> 20 -> 30 -> 40 -> 50
        Cluster cluster = new Cluster(10);
        cluster.addNode(10, -1, Collections.singletonList(20));
        cluster.addNode(20, 10, Collections.singletonList(30));
        cluster.addNode(30, 20, Collections.singletonList(40));
        cluster.addNode(40, 30, Collections.singletonList(50));
        cluster.addNode(50, 40, Collections.emptyList());

        System.out.println("--- Triggering Node Count ---");
        cluster.sendAsyncMessage(cluster.rootId, "count", -1);
        // Expected: 5

        System.out.println("\n--- Triggering Topology Reconstruction ---");
        cluster.sendAsyncMessage(cluster.rootId, "topology", -1);
        // Expected: "10(20(30(40(50))))"
    }
}
