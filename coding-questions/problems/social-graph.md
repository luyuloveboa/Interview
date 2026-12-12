# Snapshot Social Graph

**Company tags:** `OpenAI`

`follow(a, b)` / `unfollow(a, b)` change the current (working) follow graph; `createSnapshot()` freezes it and returns
a snapshot id (0, 1, 2, ...); queries then ask about the graph as it was in any earlier snapshot. The prompt stresses
that "thousands of snapshots" must be handled efficiently, so a snapshot must not copy the graph.

| Version | Requirement |
|---|---|
| base | `isFollowing(follower, followee, snapId)` |
| FU1 | `getFollowers(user, snapId)`, `getFollowees(user, snapId)` (any order) |
| FU2 | `recommendUsers(user, snapId, k)`: friends of friends, scored by "how many of the people I follow follow them" |

## base: `isFollowing` at a snapshot

### Thought process
1. **Naive:** copy the whole edge set on every `createSnapshot()` (this is exactly the test's `Ref` class).
   With E edges and S snapshots that is O(S·E) time and memory — thousands of snapshots of a big graph is too much.
2. **Key observation (same as LeetCode 1146 Snapshot Array):** most edges do not change between two snapshots.
   Store, per edge, only the *changes*, each tagged with the version it happened in. The state at snapshot s is the
   last change with version ≤ s.
3. **Design** (`SocialNetwork`):
   - `out: Map<follower, Map<followee, TreeMap<version, Boolean>>>` — one history per directed edge.
   - `snapshots` = number of snapshots taken = the **current working version** (the id the next snapshot will get).
   - `follow` / `unfollow` → `set(...)` does `history.put(snapshots, true/false)`. Several changes before the next
     snapshot write the same key, so the last one wins.
   - `createSnapshot()` is just `return snapshots++` — O(1), nothing copied.
   - `isFollowing(a, b, s)` → `at(history, s)` = `history.floorEntry(s)`; `null` (edge didn't exist yet) → false.
4. **Edge cases:**
   - `snapId < 0` or `snapId >= snapshots` (snapshot not created yet) → false. Without this check, a query for the
     not-yet-taken snapshot would leak the working state.
   - `unfollow` of an edge that never existed just stores `false` — harmless.
   - Direction matters: `out[1][2]` and `out[2][1]` are separate histories.

### Example
The test's `edge` sequence for edge 1 → 2:

| Step | Call | `snapshots` after | `out[1][2]` after | Result |
|---|---|---|---|---|
| 1 | `createSnapshot()` | 1 | – | 0 |
| 2 | `follow(1,2)` | 1 | `{1:T}` | |
| 3 | `isFollowing(1,2,0)` | | | `floorEntry(0)` = null → **false** (follow came after snapshot 0) |
| 4 | `isFollowing(1,2,1)` | | | 1 ≥ `snapshots` → **false** (snapshot 1 doesn't exist yet) |
| 5 | `createSnapshot()` | 2 | | 1 |
| 6 | `isFollowing(1,2,1)` | | | `floorEntry(1)` = `1:T` → **true** |
| 7 | `unfollow`, `follow`, `unfollow` (1,2) | 2 | `{1:T, 2:F}` (key 2 overwritten 3 times, last = F) | |
| 8 | `createSnapshot()` ×2 | 4 | | 2, 3 |
| 9 | `isFollowing(1,2,3)` | | | `floorEntry(3)` = `2:F` → **false** |
| 10 | `isFollowing(1,2,1)` | | | `floorEntry(1)` = `1:T` → **true** (old snapshot untouched) |

Note snapshot 3 stored nothing: an unchanged edge costs zero memory per snapshot.

### Complexity
Let h = number of stored changes on one edge (at most one per version), U = total follow/unfollow calls.
- Time: `follow` / `unfollow` O(log h) (HashMap lookups O(1) + `TreeMap.put`); `createSnapshot` O(1);
  `isFollowing` O(log h).
- Space: O(U) — one TreeMap entry per (edge, version) that had a change; independent of the number of snapshots.

## FU1: `getFollowers` / `getFollowees` at a snapshot

### Thought process
1. `getFollowees(u, s)` can reuse `out[u]`: walk every followee that **ever** had an edge from u and keep those whose
   `at(history, s)` is true (`connected(...)`).
2. `getFollowers(u, s)` needs the reverse direction. Scanning all of `out` would be O(all edges). Instead add a second
   index `in: Map<followee, Map<follower, TreeMap>>`. In `set(...)` the **same `TreeMap` object** is put into both
   `out[a][b]` and `in[b][a]` — shared, not copied — so one `put` updates both views.
3. `connected(edges, snapId)` returns an empty list for unknown users or non-existent snapshots.
4. An edge followed/unfollowed many times is still one entry in the adjacency map (its history is in the TreeMap),
   so the scan is over distinct ever-existing neighbours, not over changes.

### Example
Test `edge`: `follow(1,2)`, `follow(1,3)`, `follow(4,1)`, snapshot 0, `unfollow(1,2)`, `follow(5,1)`, snapshot 1.

| Index | Contents |
|---|---|
| `out[1]` | `2 → {0:T, 1:F}`, `3 → {0:T}` |
| `in[1]` | `4 → {0:T}`, `5 → {1:T}` |
| `in[2]` | `1 → {0:T, 1:F}` (same object as `out[1][2]`) |

- `getFollowees(1, 0)`: 2 (`floor(0)`=T), 3 (T) → `[2, 3]`; `getFollowees(1, 1)`: 2 is `1:F` → `[3]`.
- `getFollowers(1, 0)`: 4 (T), 5 (`floor(0)` = null) → `[4]`; `getFollowers(1, 1)` → `[4, 5]`.
- `getFollowers(2, 1)` → `[]` (had a follower at snapshot 0 only); `getFollowees(1, 2)` → `[]` (snapshot 2 not taken).

### Complexity
d = number of distinct users that ever had an edge with u in the queried direction; h as above.
- Time: `getFollowers` / `getFollowees` O(d · log h); `follow` / `unfollow` still O(log h) (one extra HashMap put);
  `isFollowing`, `createSnapshot` unchanged.
- Space: O(U) histories + O(E_ever) extra map entries for `in`, where E_ever = distinct edges ever touched.

## FU2: `recommendUsers(user, snapId, k)`

### Thought process
1. F = `getFollowees(user, snapId)` as a `HashSet` (for O(1) "already followed?").
2. For each f in F, for each `candidate` in `getFollowees(f, snapId)`: skip `candidate == user` and candidates
   already in F; otherwise `score.merge(candidate, 1, Integer::sum)`. Score = number of my followees who follow them.
3. Sort the candidates by score descending, then id ascending (deterministic tie-break), and return the first
   `min(k, size)`.
4. Non-existent snapshot / user who follows nobody → empty list (comes for free from `connected`).

### Example
Test `edge` at snapshot 0: 1→2, 1→3, 2→1, 2→3, 2→9, 3→9, 2→5, 3→6, 4→7.

| f ∈ F = {2, 3} | f's followees | Effect on `score` |
|---|---|---|
| 2 | 1, 3, 9, 5 | 1 = user (skip), 3 ∈ F (skip), 9 → 1, 5 → 1 |
| 3 | 9, 6 | 9 → 2, 6 → 1 |

Sorted: 9 (2), 5 (1), 6 (1) → `recommendUsers(1,0,10)` = `[9, 5, 6]`, with k = 2 → `[9, 5]`.
After `unfollow(1,3)`, `follow(1,9)`, snapshot 1: F = {2, 9}; 2's followees give 3 → 1, 5 → 1 (1 and 9 skipped);
9 follows nobody → `[3, 5]`. Snapshot 0 still gives `[9, 5, 6]`.

### Complexity
d_u = ever-neighbours of user, d_f = ever-followees of f, C = number of distinct candidates, h as above.
- Time: O((d_u + Σ_{f∈F} d_f) · log h + C log C). The other operations are unchanged.
- Space: O(|F| + C) for the query; storage unchanged from FU1.

## Talking points
- `createSnapshot` O(1) + `floorEntry` query is the textbook "versioned value" trick (LC 1146); write changes under the
  *next* snapshot id so no work happens at snapshot time.
- Adjacency scans cover edges that **ever** existed; an edge toggled many times is still one entry. If the graph has
  many dead edges and adjacency queries are hot, you could version each user's adjacency set itself (or keep a
  current-neighbours set plus periodic compaction), but for ~10⁵ calls that's unnecessary.
- Sharing the TreeMap between `out` and `in` keeps both directions consistent with one write and no extra history.
- For top-k with huge C, a size-k min-heap gives O(C log k) instead of a full sort.
- Clarify: may a user follow themselves? Is a query on a future snapshot an error or false? (code: false / empty).
