# Connect Groups (uniform random concrete edge set)

You are given `K` disjoint groups of node IDs. Return `K-1` cross-group edges that join all the groups into a tree, with every valid **concrete** edge set equally likely. Here a "concrete" edge set is defined by the actual node pairs, not just by which groups they join.

## Solution: Prüfer code with weighted entries
- **Counting:** treat group `i` as a vertex with weight `s_i`, its size. A group tree `T` has `∏ s_i^deg_i` concrete versions, because each tree edge picks one node on each side.
- **Generalized Cayley formula:** summing over all trees gives `∑_T ∏ s_i^deg_i = ∏ s_i · N^(K-2)`, where `N` is the total number of nodes.
- **Why Prüfer codes help:** in a Prüfer code, vertex `i` appears `deg_i − 1` times. So the weight of a tree factors into one `s` term per code entry, apart from the constant `∏ s_i`.
- **The algorithm:**
  1. Draw each of the `K-2` code entries independently with `P(i) = s_i / N`. That is the same as taking the group of a uniformly random node.
  2. Decode the code into a group tree (smallest leaf first, using a heap).
  3. For each group-tree edge, pick each endpoint uniformly within its group.
- **Why it's uniform:**
  - `P(T) = ∏ s_i^(deg_i−1) / N^(K-2)`.
  - `P(endpoints | T) = 1 / ∏ s_i^deg_i`.
  - Their product is `1 / (∏ s_i · N^(K-2))`, the same for every outcome.
- **Complexity:** O(N + K log K).

## Pitfalls
- Picking a uniform random group tree and then random endpoints is **not** uniform. A star centred on a big group has more concrete versions, so it must be picked more often.
- Edge cases: with `K = 1`, return `[]`. With `K = 2`, the code is empty and the single edge comes from the two remaining leaves.

## Tests
- Each uniformity test enumerates every valid edge set by brute force, then checks two things:
  - the sampler hits exactly that set;
  - every outcome's count is within 5σ of the mean.
- Cases include 8, 36, 4, 16, 768 and 1029 outcomes, and every count matches `∏ s_i · N^(K-2)`.
