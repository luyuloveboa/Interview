# Friend Recommendation

**Company tags:** `Fireworks AI`

> The statement is reconstructed from candidate reports. Confirm first: whether candidates must share at
> least one mutual friend (yes here), whether blocking hides users in both directions (yes here), and how
> weights combine (here score = sum over mutual friends m of w(u, m) * w(m, c)).

An undirected friendship graph of integer user ids. `recommend(user, k)` returns up to k users who are not
the user and not already friends, ranked by number of mutual friends (most first), ties by smaller id.

| Version | Requirement |
|---|---|
| base | `addFriendship(a, b)`, `recommend(user, k)` by mutual-friend count |
| FU1 | Interaction weights on friendships; exclude blocked users (either direction) and users already sent a request; top-k with a heap |
| FU2 | `removeFriendship`, a per-user cache kept correct under updates, and a thread-safe wrapper |

## base

### Thought process
1. Adjacency `Map<Integer, Set<Integer>>`; add both directions. Reject self-edges; a duplicate add is a no-op
   because the sets absorb it.
2. Two-hop walk: for each friend f of u, for each friend c of f, if c is not u and not a friend, `mutual[c]++`.
   Only friends-of-friends show up, so 0-mutual users are never candidates.
3. Sort candidates by (count desc, id asc) and take k. Guard k <= 0 and an unknown user (empty list).

### Complexity
O(sum of deg(f) over u's friends) = O(d^2) for degree d, plus O(C log C) to sort C candidates.

## FU1: weights, exclusions, heap

### Thought process
1. Adjacency becomes `Map<Integer, Map<Integer, Integer>>` (neighbour -> weight). Score of c is
   `sum over mutual m of w(u, m) * w(m, c)`; with all weights 1 it is the mutual count, so base answers
   do not change. Re-adding an edge sets its weight. Scores are `long` (products of ints).
2. One `excluded(u, c)` predicate: self, friend, u blocked c, c blocked u, u already sent c a request.
   Checking it during the two-hop walk keeps the candidate map small.
3. Top-k: a min-heap of size k whose head is the worst kept (lowest score, then larger id). Push each
   candidate, pop when size > k, then sort the k survivors best first. O(C log k) instead of O(C log C).
4. Ask the interviewer: is a pending request from c to u also excluded? Here only u's own sent requests.

### Complexity
Two-hop walk O(d^2); top-k O(C log k); memory O(C).

## FU2: incremental updates, cache, thread safety

### Thought process
1. Cache per queried user the raw two-hop scores `raw(u)[c]` (all c != u, friends included). Exclusions
   are applied at query time, so `block` and `sendRequest` never touch the cache, and a friend who is
   removed shows up again with the right score.
2. Don't invalidate, patch. A new edge a-b with weight w only adds two-hop paths that use it:
   `x-a-b` for x in N(a) (raw(x)[b] += w(x,a)*w), `x-b-a` for x in N(b), `a-b-c` for c in N(b)
   (raw(a)[c] += w*w(b,c)), `b-a-c` for c in N(a). N is taken without the new edge, so the code patches
   before linking on add and after unlinking on remove, with the same four loops and a sign. A weight
   change is remove + add. Entries that reach 0 are deleted (weights are positive, so 0 means no path).
3. Only cached users are patched, so an update is O(deg(a) + deg(b)) map lookups. Simpler alternative:
   invalidate a, b and all their neighbours; correct but every hot user's next query recomputes.
4. Thread safety: one `ReentrantReadWriteLock`. Writes take the write lock (an update patches many users'
   entries, so per-user locks would need lock ordering and readers could see half a patch). `recommend`
   on a cached user only reads, so it runs under the read lock in parallel; a miss fills the cache under
   the write lock (re-check after the upgrade; another thread may have filled it).
5. The test checks the cache against a fresh computation after every random update, and after a
   concurrent run. Mention: bound the cache with LRU in production; for a huge graph, precompute offline.

### Complexity
Update O(deg(a) + deg(b)); cached query O(C log k); miss O(d^2 + C log k); memory O(sum of C over cached users).

## Running it as an AI-assisted round

- Split before prompting: (1) graph store + two-hop scoring, (2) ranking/top-k, (3) exclusions, (4) the
  cache and its update rule, (5) locking. Write the tie rule and the score formula down yourself first.
- Prompt 1: "Java 17, class FriendRec with Map<Integer, Map<Integer,Integer>> adjacency. Write recommend(user, k):
  score = sum over mutual friends m of w(u,m)*w(m,c); exclude self, friends, blocked either way, sent requests;
  top-k with a size-k min-heap, ties by smaller id. Plus a brute-force version over an adjacency matrix for tests."
- Prompt 2: "Add a per-user cache of raw two-hop scores. On addFriendship/removeFriendship patch only the four
  path families through the changed edge; do not invalidate. Write a randomized test comparing cached vs fresh."
- Check: heap comparator direction (min-heap of the best k, not max-heap), self appearing as a candidate,
  patch order (before link on add / after unlink on remove), zero entries removed, k <= 0, unknown users.
- Decide and say out loud: exclusions at query time (keeps the cache valid under blocks), patch vs
  invalidate, one RW lock vs finer locks, and the fact that cache hits must be read-only for the read lock.
