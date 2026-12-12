# Fault-Tolerant Work Queue

**Company tags:** `OpenAI`

`WorkQueue(taskIds, leaseDuration, maxAttempts)`: tasks start in a ready queue in `taskIds` order. `reserve(now)` takes
the head and grants a lease `[now, now + leaseDuration)` with a fresh token — the lease is already invalid at the
expiry instant. Within the lease `complete` succeeds; `fail` or expiry means **retry** (back of the ready queue if
attempts remain) or **dead-letter** (DLQ). There is no background thread: every method that takes `now` first processes
all leases expiring at or before `now`, in (expiry time, token) order.

| Version | Requirement |
|---|---|
| base | `reserve`, `complete`, `fail`, `getDeadLetterTaskIds` |
| FU1 | Dependencies (DAG): a task becomes ready only after all its direct prerequisites completed successfully; tasks released by one completion enter the ready queue in `taskIds` order |

## base: leases, retries, dead letters

### Thought process
1. State per task (`Task`): `state` (`READY`, `RESERVED`, `DONE`, `DEAD`), `attempts` (reservations used),
   current `token` (0 = none). The expiry time lives only in the lease queue, not on the task. Tokens come from a global counter `lastToken`, so they are unique and increasing.
2. Expiry without timers: call a private `expire(now)` at the start of every public method.
3. **Key observation — no heap needed.** Every lease expires at `now + leaseDuration` with the same duration, and `now`
   never decreases, so leases expire in the order they were granted. Grant order is also token order, so a FIFO
   `Deque<long[]> leases` of `{expiresAt, token, taskId}` is already sorted by (expiry, token).
4. **Lazy deletion.** Completed/failed leases are not removed from `leases`. When `expire` pops an entry it acts only if
   the task is still `RESERVED` with **that** token; otherwise the entry is stale and skipped.
5. `reserve`: `expire(now)`, pop the ready head (empty -> `int[0]`), mark `RESERVED`, `attempts++`, new token,
   push the lease `{now + leaseDuration (as long), token, taskId}`, return `{taskId, token}`.
6. `complete` / `fail`: `expire(now)` then `holds(t, token)` = task exists, `RESERVED`, token matches. No time check:
   a lease that ran out by `now` was already handled by `expire`, which cleared the token, so the old token is stale
   -> false, task untouched (this relies on `now` never decreasing).
   `complete` sets `DONE`; `fail` calls `retryOrDeadLetter`.
7. `retryOrDeadLetter(t)` is shared by explicit failure and expiry: clear the token; if `attempts < maxAttempts` go back
   to the tail of `ready`, else `DEAD` and append to `deadLetters`.

### Example
Test "ex": `taskIds = [10, 20]`, `leaseDuration = 3`, `maxAttempts = 2`.

| Call | expire step | Result | ready | leases (exp,tok,id) | DLQ |
|---|---|---|---|---|---|
| `reserve(0)` | — | [10, 1] | [20] | (3,1,10) | |
| `reserve(0)` | — | [20, 2] | [] | (3,1,10),(3,2,20) | |
| `complete(20, 2, 1)` | — | true (20 DONE) | [] | unchanged (lazy) | |
| `reserve(3)` | (3,1,10): live -> attempts 1 < 2 -> retry; (3,2,20): stale, skip | [10, 3] | [] | (6,3,10) | |
| `complete(10, 1, 3)` | — | false (token 1 is stale) | | | |
| `fail(10, 3, 4)` | — | true; attempts 2 = max -> DEAD | | (6,3,10) stale | [10] |
| `getDeadLetterTaskIds(4)` | | [10] | | | |
| `reserve(4)` | | [] | | | |

Tie by token (test "lease ties by token", lease 2, max 1): tokens 1, 2 at t=0 and 3 at t=1 expire at 2, 2, 3
-> `getDeadLetterTaskIds(3)` = `[5, 6, 7]`. In the "edge" test, tasks 2 and 3 both expire at 7 and re-enter the ready queue
as 2 then 3 because token 2 < token 3.

### Complexity
Let n = number of tasks, R = total reservations made, D = dead letters.
- Time: `reserve`, `complete`, `fail` O(1) amortized (each lease entry is pushed once and popped once over the whole run);
  `getDeadLetterTaskIds` O(D) to copy, plus amortized expiry.
- Space: O(n) for tasks and the ready queue, plus O(number of not-yet-expired lease entries) <= O(R), including stale ones.

## FU1: dependencies

### Thought process
1. Classic Kahn-style topological release. Each `Task` gains `order` (index in `taskIds`), `waitingFor` (number of
   prerequisites not yet completed = in-degree) and `List<Task> dependents`. New state `BLOCKED`.
2. Constructor (now `WorkQueue(taskIds, dependencies, leaseDuration, maxAttempts)`): build all tasks, then for each
   edge `{prerequisite, dependent}` add to `dependents` and increment `waitingFor`. In `taskIds` order, tasks with
   `waitingFor == 0` go to `ready`, others are `BLOCKED`.
3. On a successful `complete`: decrement `waitingFor` of every dependent; collect those that hit 0, sort them by `order`
   and append them to `ready` as `READY`. That gives "several released at once -> `taskIds` order".
4. Failure, expiry and dead-lettering are **not** completion: nothing is decremented, so dependents of a dead task stay
   `BLOCKED` forever (they are not dead-lettered). No extra code needed — only `complete` changed.
5. A blocked task was never reserved, so `complete` on it fails `holds` (state is not `RESERVED`).
6. A stale token after an expiry cannot release dependents, because `holds` rejects it first.

### Example
Test "ex": `taskIds = [1,2,3,4]`, edges 1->2, 1->3, 2->4, 3->4, lease 5, max 2. Initially `waitingFor` = {1:0, 2:1, 3:1, 4:2}, ready = [1].

| Call | Effect | waitingFor | ready |
|---|---|---|---|
| `reserve(0)` | [1, 1] | | [] |
| `complete(1, 1, 1)` | true; 2 and 3 hit 0, sorted by order | 2:0, 3:0, 4:2 | [2, 3] |
| `reserve(1)`, `reserve(1)` | [2, 2], [3, 3] | | [] |
| `complete(2, 2, 2)` | true; 4: 2 -> 1 | 4:1 | [] |
| `reserve(2)` | [] (4 still blocked) | | |
| `complete(3, 3, 2)` | true; 4 -> 0 | 4:0 | [4] |
| `reserve(2)` | [4, 4] | | [] |

Test "edge": `taskIds = [9,8,7,6,5]`, edges 5->8, 5->9, 7->6, max 1. Ready starts as [7, 5]. Completing 5 releases 8 and 9,
which enter as **9, 8** (their `taskIds` order), not the edge order. Failing 7 dead-letters it; 6 stays blocked and
never appears in the DLQ.

### Complexity
Let n = number of tasks, E = number of dependency edges, r = tasks released by one completion.
- Time: constructor O(n + E); `complete` O(out-degree + r log r); over the whole run O(n + E + n log n) worst case for the
  sorts (O(n + E) if the released tasks are few). Other operations unchanged.
- Space: O(n + E) for the dependents lists and counters.

## Talking points
- Why FIFO instead of a min-heap for leases: constant lease duration + non-decreasing `now` => grant order = expiry order.
  If lease durations varied per task (or `extendLease` existed), switch to a `PriorityQueue` ordered by (expiresAt, token) — O(log R) per op — still with lazy deletion.
- Lazy deletion avoids O(R) removal from the middle of the queue; the token check (`t.token == l[1]`) is what makes it safe.
- The expiry boundary: a lease is invalid **at** its expiry time, because `expire(now)` runs first and pops leases with
  expiry `<= now`, so a `complete` exactly at the expiry time returns false and the task has already been retried.
- Fencing tokens: a slow worker holding an old token cannot complete a task that was re-leased — this is the standard
  idea from distributed locks.
- FU1 assumes a DAG; with a cycle those tasks just stay blocked forever. Validating the input with Kahn's algorithm at
  construction would detect it in O(n + E).
- A dead prerequisite leaves dependents blocked; an alternative policy is to cascade them into the DLQ — worth asking.
