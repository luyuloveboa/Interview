# GPU Credit System

**Company tags:** `OpenAI` `Perplexity`

Implement `grantCredit(id, amount, startTime, expirationTime)`, `subtract(amount, timestamp)` and
`getBalance(timestamp)`. A grant is valid on `[startTime, expirationTime)` (start inclusive, expiration
exclusive); grants may overlap in time. Events arrive **out of order**, so `getBalance(t)` must reflect every
event known so far, including ones that arrived after an earlier query. An invalid balance is reported as `-1`.

| Version | Meaning of `subtract(amount, t)` | When `getBalance(t)` returns −1 |
|---|---|---|
| base | Only reduces the balance at the exact moment `t`; later times are unaffected | balance at `t` < 0 |
| FU1 | Really consumes credit, from the active grant that **expires soonest** first | any subtract at time ≤ `t` cannot be fully covered |

## base: subtract only affects its own timestamp

### Thought process
1. Because events arrive out of order, keeping a running balance is wrong: a late `subtract(…, 15)` or a late
   grant would have to be retro-applied. Instead, **writes only record**, **reads recompute** from all known events.
2. Storage (`CreditSystem`):
   - `List<int[]> grants`, each `{amount, startTime, expirationTime}` (the `id` is not needed).
   - `TreeMap<Integer, Integer> subs`: timestamp → total amount subtracted at that timestamp
     (`subs.merge(t, amount, Integer::sum)`, so several subtracts at the same time add up).
3. `getBalance(t)`: sum `amount` over grants with `active(g, t)` (`start <= t < expiration`), minus
   `subs.getOrDefault(t, 0)`. If the result is negative, return `-1`.
4. Edge cases: no grants → 0; a subtract with no grants → −1 at that time only; a grant that arrives after the
   subtracts still counts (recomputation); `expirationTime` is exclusive.

### Example
Test `ex`: `grantCredit("a", 3, 10, 60)`, `grantCredit("b", 2, 20, 40)`, `subtract(1, 30)`, `subtract(3, 50)`.

| `t` | active grants | sum | `subs.get(t)` | `getBalance(t)` |
|---|---|---|---|---|
| 10 | a | 3 | 0 | 3 |
| 20 | a, b | 5 | 0 | 5 |
| 30 | a, b | 5 | 1 | 4 |
| 35 | a, b | 5 | 0 | **5** (the usage at 30 does not persist) |
| 40 | a (b expired, exclusive) | 3 | 0 | 3 |
| 50 | a | 3 | 3 | 0 |
| 60 | none | 0 | 0 | 0 |

Then a late `subtract(10, 15)` arrives: `getBalance(15) = 3 - 10 < 0 → -1`, while `getBalance(14) = 3` and
`getBalance(50) = 0` are unaffected.

### Complexity
- `grantCredit`: O(1) amortized. `subtract`: O(log S).
- `getBalance`: O(G + log S).
- Space: O(G + S).
- G = number of grants, S = number of distinct subtract timestamps.

## FU1: subtract consumes the soonest-expiring grant

### Thought process
1. Now a usage persists: after `subtract(1, 30)` the credit is gone for every later time too, and the choice of
   *which* grant pays matters (a grant that expires soon with leftover credit just wastes it).
2. **Greedy**: at time `t`, pay from the active grant with the earliest `expirationTime`. Exchange argument: all
   active grants can pay now; the one expiring soonest is useful for the fewest future times, so using it first is
   never worse.
3. Still **recompute on read**, because a late event (a grant or a usage) can change everything after it:
   - `grantCredit` keeps `grants` sorted by expiration: `grants.sort((a, b) -> a[2] - b[2])` after each add.
   - `getBalance(t)`:
     1. `left[i]` = original amount of grant `i` (a scratch copy; stored grants are never mutated).
     2. Replay `subs.headMap(t, true)` (all usage timestamps ≤ t) in increasing time order. For each `(time, need)`,
        scan grants in expiration order, skip ones not `active` at `time`, take `min(need, left[i])`.
     3. If `need > 0` after the scan → **return −1**: some usage at or before `t` cannot be covered, so `t` and
        every later time are invalid.
     4. Otherwise return the sum of `left[i]` over grants active at `t` (remaining credit, not the original amount).
4. Edge cases: usage before any grant → −1 for t ≥ that time, still fine before it; a grant that has not started
   or already expired cannot pay; a later grant that is active at the usage time fixes an earlier −1.

### Example
Same events as base.

| step | event / query | replayed usage | `left` (b, a) — sorted by expiration | result |
|---|---|---|---|---|
| 1 | `getBalance(20)` | none | b=2, a=3 | 5 |
| 2 | `getBalance(30)` | 1@30 → b pays 1 | b=1, a=3 | 4 |
| 3 | `getBalance(35)` | 1@30 → b pays 1 | b=1, a=3 | **4** (usage persists) |
| 4 | `getBalance(40)` | 1@30 | b=1 (expired, its 1 left is lost), a=3 | 3 |
| 5 | `getBalance(50)` | 1@30 → b; 3@50 → a (b no longer active) | b=1, a=0 | 0 |
| 6 | late `subtract(10, 15)`, `getBalance(14)` | none ≤ 14 | b=2, a=3 | 3 |
| 7 | `getBalance(15)` | 10@15: only a active, pays 3, need 7 left | — | **−1** |
| 8 | `getBalance(50)` | fails at 15 again | — | −1 |

Soonest-expiring first (test `d`): grants `g1` (2, [0,100)) and `g2` (2, [0,50)), `subtract(3, 10)` takes 2 from
`g2` then 1 from `g1` → balance at 10 is 1, and at 50 still 1 (`g2` was already empty, nothing lost).

### Complexity
- `grantCredit`: O(G log G) — the whole list is re-sorted on each insert (a binary-search insert would be O(G)).
- `subtract`: O(log S).
- `getBalance`: O(G + log S + S·G) = O(S·G) — every usage ≤ t may scan all grants. All times are in [0, 1000],
  so this is more than fast enough.
- Space: O(G + S) stored, plus O(G) for `left` per query.
- G = number of grants, S = number of distinct subtract timestamps.

## Talking points
- "Record on write, compute on read" is the simplest correct answer for out-of-order events; mention the
  alternative of caching results and invalidating everything after the earliest changed timestamp.
- Interval semantics: start inclusive, expiration exclusive — call it out and test both ends.
- FU1 greedy (soonest expiry first) needs a short exchange argument; without it an interviewer will ask "why not
  the biggest grant?".
- FU1 −1 is "sticky": once a usage at time u cannot be covered, every `t >= u` returns −1, while `t < u` is fine.
- Optimising FU1: replay with a min-heap of active grants keyed by expiration while sweeping grant start/end
  events and usages in time order → O((G + S) log G) per query; or memoise the replay up to the latest query
  time and invalidate on a late event.
- `merge(t, amount, Integer::sum)` matters: multiple subtracts at the same timestamp must add up.
- Tests compare both versions against a unit-by-unit reference simulation on 1500 random event streams.
