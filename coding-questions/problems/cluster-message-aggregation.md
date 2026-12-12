# Design Cluster Message Aggregation

**Company tags:** `OpenAI`

A distributed system is a rooted n-ary tree of machines (`1 <= n <= 10^4`, unique int IDs). Each `Node` knows its
`id`, `parentId` (`-1` for the root) and ordered `childIds`, and talks only to its parent and children through
`cluster.sendAsyncMessage(targetId, message, fromId)`. Implement `Node.receiveMessage(fromId, message)` so that a
client message to the root (`fromId = -1`) triggers:

| Message | When finished, the root (only the root) prints |
|---|---|
| `"count"` | the total number of nodes, e.g. `7` |
| `"topology"` | the tree as a string: a leaf is `"4"`, an internal node is `"ID(child1,child2,...)"`, children in `childIds` order, e.g. `1(2(4),3(5,6(7)))` |

Code: `src/clusteraggregation/base/Cluster.java` (the given harness, with `Node.receiveMessage` filled in; the
template's Test 1 comment said `Expected: 8`, but that tree has 7 nodes).

## base: count and topology by convergecast

### Thought process
1. Naive idea: the root asks every node directly. Not allowed: nodes only talk to their parent and children, and
   the root doesn't know the nodes below its children.
2. Key idea: **broadcast down, aggregate up** (a "convergecast"). A request flows from the root to the leaves; each
   node waits until **all** its children have answered, combines their answers with its own, and answers its parent.
   The root prints instead of answering. Both operations are the same pattern with a different combine step:
   - count: `1 + sum(children's counts)`;
   - topology: `id` for a leaf, else `id + "(" + join(children's strings, ",") + ")"`.
3. Protocol (string messages; IDs are ints, so the first `:` separates the type from the payload):

   | Message | Direction | Meaning |
   |---|---|---|
   | `count` | parent -> child | count your subtree |
   | `count:N` | child -> parent | my subtree has N nodes |
   | `topology` | parent -> child | describe your subtree |
   | `topology:S` | child -> parent | my subtree is S |

4. Per-node state, one set per operation, so a `count` and a `topology` can be in flight at the same time:
   - count: `countPending` (children not yet answered) and `countTotal` (starts at 1 for the node itself);
   - topology: `Map<childId, String> topologyParts`.
5. `receiveMessage`:
   - `count`: reset `countTotal = 1`, `countPending = childIds.size()`, send `count` to every child; a leaf finishes
     at once.
   - `count:N`: `countTotal += N`; when `--countPending == 0`, finish.
   - `topology`: clear the map, send `topology` to every child; a leaf finishes at once.
   - `topology:S`: `topologyParts.put(fromId, S)`; when the map holds every child, finish.
   - finish: root (`parentId == -1`) prints; anyone else sends `count:<total>` / `topology:<string>` to the parent.
6. Three subtle points:
   - **Replies arrive in any order** in a real async system, so the topology parts are keyed by child ID and the
     string is built by walking `childIds` (the required order), not in arrival order.
   - **Stack depth with the given harness.** The provided `sendAsyncMessage` is not really async: it calls
     `receiveMessage` right away. Sending straight from inside `receiveMessage` therefore nests one Java call per hop
     (down, then back up), and a chain of 10^4 nodes throws `StackOverflowError` (it already fails at ~3000).
     Fix inside `Node`: every send goes through `send()`, which puts the message in a shared **outbox** queue; only
     the outermost `send()` delivers, in a `while (!outbox.isEmpty())` loop, so a send made while handling a message
     is queued instead of nested. Stack depth stays constant. (The outbox is `static`: fine for the single-threaded
     harness; with a real async network it isn't needed at all.)
   - **Set the state before sending.** The root's first `send()` runs the delivery loop, so replies can still reach
     the root *inside* its send loop. That is why the counters are set before the loop, and why a leaf is detected
     with `childIds.isEmpty()` after the loop: checking `countPending == 0` there would finish a second time (the
     last reply already finished it).
7. Each request resets the node's state, so sending `count` twice prints the right answer twice.

### Example
Tree from Test 1 (`1 -> 2, 3`; `2 -> 4`; `3 -> 5, 6`; `6 -> 7`), `count`. The client's call reaches node 1 directly;
after that, messages are delivered one at a time from the outbox (first in, first out):

| Step | Node | Receives | Action | Outbox after |
|---|---|---|---|---|
| 1 | 1 | `count` from -1 | total=1, pending=2; send to 2 (starts the delivery loop) | `2:count` |
| 2 | 2 | `count` from 1 | total=1, pending=1; send to 4 | `4:count` |
| 3 | 4 | `count` from 2 | leaf: reply 1 | `2:count:1` |
| 4 | 2 | `count:1` from 4 | total=2, pending=0 -> reply 2 | `1:count:2` |
| 5 | 1 | `count:2` from 2 | total=3, pending=1 | empty: loop ends, node 1's for-loop continues |
| 6 | 1 | | send to 3 (starts the loop again) | `3:count` |
| 7 | 3 | `count` from 1 | total=1, pending=2; send to 5 and 6 | `5:count`, `6:count` |
| 8 | 5 | `count` from 3 | leaf: reply 1 | `6:count`, `3:count:1` |
| 9 | 6 | `count` from 3 | total=1, pending=1; send to 7 | `3:count:1`, `7:count` |
| 10 | 3 | `count:1` from 5 | total=2, pending=1 | `7:count` |
| 11 | 7 | `count` from 6 | leaf: reply 1 | `6:count:1` |
| 12 | 6 | `count:1` from 7 | total=2, pending=0 -> reply 2 | `3:count:2` |
| 13 | 3 | `count:2` from 6 | total=4, pending=0 -> reply 4 | `1:count:4` |
| 14 | 1 | `count:4` from 3 | total=7, pending=0 -> prints `7` | empty |

`topology` follows the same path: 4 -> `"4"`, 2 -> `"2(4)"`, 5 -> `"5"`, 7 -> `"7"`, 6 -> `"6(7)"`,
3 -> `"3(5,6(7))"`, root prints `1(2(4),3(5,6(7)))`.

### Complexity
Let `n` = nodes, `h` = tree height.
- Messages: exactly `2(n - 1)` per operation (one request and one reply per edge).
- Latency: `2h` message hops (down and back up); siblings work in parallel.
- Count: O(1) work and O(1) state per node; payload O(1) per message.
- Topology: node `v` builds a string of length O(size of v's subtree). Total characters sent is
  O(sum of subtree sizes) = O(n * h): O(n log n) for a balanced tree, O(n^2) for a chain (inherent: every ancestor
  must forward its whole subtree's text). State: O(subtree size) per node while it waits.

## Talking points
- **Convergecast** (broadcast down, aggregate up) is the standard pattern for any decomposable aggregate: sum, max,
  min, height, collecting the topology. Only the combine step changes.
- **Out-of-order replies:** never rely on arrival order. The tests swap in a queued harness that delivers messages
  in random order, including a `count` and a `topology` in flight together, and check 300 random trees.
- **Recursion depth:** a "send" that synchronously calls the receiver turns a message chain into a call chain. The
  outbox (a trampoline: queue the work, run it from one flat loop) removes the nesting; the tests run a 10^4-deep
  chain and a 10^4-node random tree on the given harness. In a real async system each message is handled on its own,
  so the problem does not exist there.
- **Concurrent requests of the same type** (two `count`s at once) would share one set of counters. Fix: put a
  request ID in every message (`count#17`, `count#17:N`) and keep state per request ID in a map.
- **Failures:** if a node crashes, its parent waits forever. Add a timeout per request and retry, or report a
  partial result (the count of the children that answered plus "incomplete").
- **Payload size:** the topology string grows towards the root (the root receives the whole tree). For huge
  clusters, send structured data or stream it; for count, the payload stays a single number.
