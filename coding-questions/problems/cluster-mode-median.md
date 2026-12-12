# Find Cluster Mode and Median

**Company tags:** `Anthropic`

A large integer dataset (values in [−10⁹, 10⁹]) is split evenly across `k` workers; each worker sees only its own
shard. Workers communicate only through `sendAsyncMessage(target, payload)` / `receive()` (string payloads). No
worker may collect all the raw data, network traffic should be minimal, and worker 0 outputs the answer.

| Version | Requirement | Method |
|---|---|---|
| base | Global mode; ties → smaller value | `int Cluster.findMode()` |
| FU1 | Global median; even count → average of the two middle values | `double Cluster.findMedian()` |

The code keeps the interview harness as given (`Cluster` constructor, mailboxes, `sendAsyncMessage`, `receive`):
- `receive()` is **non-blocking**: an empty mailbox returns `""`.
- All workers run on **one thread**, called by `Cluster` in turn.

So the solution is written in **phases**: `Cluster` runs phase 1 on every worker (sends only), then phase 2 on every
worker (each receives exactly the messages that phase produced), and so on. A blocking-wait or multi-threaded
design would hang in this environment. Only `Cluster.messagesSent()` was added (for the network-usage tests).

## base: global mode

### Thought process
1. **Naive**: every worker sends its raw data (or its full local histogram) to worker 0. That violates "no worker
   holds all data" and puts O(n) traffic and work on one node.
2. **Wrong shortcut**: each worker sends only its *local* mode. The global mode can be second everywhere and first
   nowhere (test `winner is spread over every worker`), so local winners are not enough — counts must be combined.
3. **Key idea — shuffle by value** (like MapReduce): each value has exactly one owner, `floorMod(v, k)`
   (`floorMod` keeps negatives in [0, k)). The owner receives every worker's count for its values, so it knows their
   **exact global counts** and can pick its best candidate; worker 0 picks the best of k candidates.
4. Phases (`Worker` methods, driven by `Cluster.findMode`):
   1. `scatterFreq`: build `localFreq` (`HashMap<Integer,Integer>`), then send each owner `i` **exactly one** batched
      message `"F v:c v:c ..."` — just `"F"` if there is nothing for it. Since every owner gets exactly k messages,
      it knows when it has everything; no DONE message is needed.
   2. `aggregateFreq`: read k messages via `next()`, sum into `ownedFreq` (`HashMap<Integer,Long>`), return
      `{value, count}` of the best owned value, or `null` if it owns none.
   3. `reportLocal`: every worker (worker 0 too) sends `"B v c"` (or `"B"` for null) to worker 0.
   4. `gatherGlobal` (worker 0): read k reports and return the best value.
5. `better(a, b)`: higher count wins; on equal count the smaller value wins. Counts are `long`.
6. `next()` throws if `receive()` returns `""`: in this design an empty mailbox means the phase order is wrong;
   without the check the loop would spin silently and look like a timeout. Workers only talk via their own
   `sendAsyncMessage` / `receive`, never by calling `cluster.*` directly.

### Example
`data = [1,2,2,3,3,3,4,4,4,4]`, `k = 3` (test `ex`, answer 4). Shards (10 = 3·3 + 1, the first shard gets the extra):
w0 = [1,2,2,3], w1 = [3,3,4], w2 = [4,4,4]. Owners: 1→1, 2→2, 3→0, 4→1.

Phase 1 messages:

| from \ to | owner 0 | owner 1 | owner 2 |
|---|---|---|---|
| w0 | `F 3:1` | `F 1:1` | `F 2:2` |
| w1 | `F 3:2` | `F 4:1` | `F` |
| w2 | `F` | `F 4:3` | `F` |

Phase 2: owner 0 → {3:3} → best (3,3); owner 1 → {1:1, 4:4} → (4,4); owner 2 → {2:2} → (2,2).
Phase 3: worker 0 receives `B 3 3`, `B 4 4`, `B 2 2`. Phase 4: highest count → **4**.
Messages: 3·3 + 3 = 12 = k² + k (the test checks exactly this for k = 10).

### Complexity
- Messages: k² + k. Payload: O(Σ Dᵢ) `v:c` pairs, Dᵢ = distinct values on worker i — raw data never moves; the
  more duplicates, the bigger the saving (with all-distinct data it approaches the raw size).
- Time: worker i does O(nᵢ + Dᵢ + k) to count and send, O(k + received pairs) to aggregate; worker 0 O(k) to gather.
  Run sequentially in one thread: O(n + Σ Dᵢ + k²) overall. nᵢ = shard size, n = total values.
- Space: per worker O(Dᵢ) for `localFreq` plus O(pairs it owns) for `ownedFreq`; the harness mailboxes keep all
  messages, O(k² + Σ Dᵢ).

## FU1: global median

### Thought process
1. Shuffling by value does not help for a median (order statistics need ranks, not counts). Sorting globally or
   sending data to worker 0 violates the constraints.
2. **Key idea — binary search on the value**, not on positions: the r-th smallest value (0-indexed) is the smallest
   `x` with `count(<= x) >= r + 1`, and `count(<= x)` is a sum of local counts that each worker can answer by
   scanning its shard, O(nᵢ). Values are in [−10⁹, 10⁹], so about 31 rounds; traffic is independent of n.
3. Phases (`Cluster.findMedian`):
   1. `reportSize`: each worker sends `"N size"` to worker 0.
   2. `startSearch` (worker 0): `n = Σ sizes`, `rank1 = (n−1)/2`, `rank2 = n/2` (equal when n is odd), and two
      ranges `[lo1, hi1] = [lo2, hi2] = [−10⁹, 10⁹]`. The search state lives in worker 0; `Cluster` only schedules.
   3. While `searching()` (either range not converged), one round:
      - `broadcastQuery` (worker 0): send `"Q m1 m2"` to all, `m = floorDiv(lo + hi, 2)` (floor, correct for negatives).
      - `answerQuery` (all): reply `"C countLE(m1) countLE(m2)"`; `countLE(x)` is a plain scan,
        `localData.stream().filter(v -> v <= x).count()`.
      - `collectCounts` (worker 0): sum the k replies; `c >= rank + 1 → hi = m` else `lo = m + 1`, for both searches.
   4. `median() = (lo1 + lo2) / 2.0` — `lo` are `long`, so `10⁹ + 10⁹` does not overflow.
4. Both middle ranks are searched **in the same round** (one message carries both guesses), so even n costs no extra rounds.
   A converged range keeps querying `m = lo`, which leaves it unchanged.

### Example
`data = [4,1,3,2]`, `k = 3` (test `even count`, answer 2.5). Shards: w0 = [4,1], w1 = [3], w2 = [2].
`n = 4`, `rank1 = 1`, `rank2 = 2` → we want the 2nd and 3rd smallest values. Selected rounds (actual run):

| round | m1 | c1 = Σ count(≤ m1) | [lo1, hi1] after | m2 | c2 | [lo2, hi2] after |
|---|---|---|---|---|---|---|
| 1 | 0 | 0 < 2 | [1, 10⁹] | 0 | 0 < 3 | [1, 10⁹] |
| 2 | 500000000 | 4 ≥ 2 | [1, 5·10⁸] | 500000000 | 4 ≥ 3 | [1, 5·10⁸] |
| … | halving, every count is 4 | | | | | |
| 29 | 4 | 4 ≥ 2 | [1, 4] | 4 | 4 ≥ 3 | [1, 4] |
| 30 | 2 | 2 ≥ 2 | [1, 2] | 2 | 2 < 3 | [3, 4] |
| 31 | 1 | 1 < 2 | [2, 2] | 3 | 3 ≥ 3 | [3, 3] |

Both converged: `lo1 = 2`, `lo2 = 3` → `(2 + 3) / 2.0 = 2.5`.
Messages: 3 (`N`) + 31·3 (`Q`) + 31·3 (`C`) = 189.

### Complexity
- Rounds: R = ⌈log₂(2·10⁹ + 1)⌉ = 31. Messages: k + 2kR (≈ 63k), each O(1) size — independent of n
  (the test checks ≤ 2·k·33).
- Time: worker i does O(nᵢ) per round (two scans); worker 0 does O(k) per round. Overall O(R · Σ nᵢ + R·k) =
  O(31 · n). Sorting each shard once (O(nᵢ log nᵢ)) and binary-searching makes each round O(log nᵢ): worth it
  for big shards, at the cost of a sorted copy and a hand-written upper-bound search.
- Space: O(1) extra per worker (no copy of the shard); O(1) search state on worker 0; mailboxes hold O(kR) messages.

## Talking points
- Mode: value-partitioned shuffle gives exact counts with no raw data movement; one batched message per
  (sender, owner) pair means the receiver knows exactly how many to wait for (no DONE / termination protocol).
- To cut the k² messages: tree / hierarchical aggregation. If an approximate answer is allowed: Misra–Gries or
  Count-Min Sketch for heavy hitters, with an exact verification round for the candidates.
- Median: binary search on the value domain → O(k log range) tiny messages, independent of n. Alternatives:
  distributed quickselect (pick a pivot, count less/equal, recurse — expected O(log n) rounds but needs pivot
  sampling), or merging per-worker quantile sketches for an approximate median.
- `floorMod` / `floorDiv` instead of `%` and `/`: values can be negative.
- Use `long` for counts and for `lo1 + lo2`.
- Phase discipline: `receive()` returning `""` means a phase ran too early → fail fast in `next()`.
- Empty dataset: worker 0 throws `NoSuchElementException` ("empty dataset: no mode" in `gatherGlobal`, "no median" in
  `startSearch` when n = 0) instead of dereferencing `null`. Still worth asking the interviewer whether n ≥ 1.
- Tests: hand cases (ties, negatives, extremes, more workers than values), 200k values on 200 workers, message
  counts, and 300 random datasets against a direct computation.
