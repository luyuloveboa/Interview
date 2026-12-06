# Design Worker Management System (OfficeManager)

Track workers entering and leaving the office and compute time worked and salary. `registerWorker(id, timestamp)` is
called with increasing timestamps and **toggles**: if the worker is outside it is an entry, if inside it is an exit.
Only finished sessions (entry + exit) count towards time and pay. Unknown workers give `"invalid_request"` / `-1`.

| Version | Requirement |
|---|---|
| base | `addWorker`, `registerWorker`, `get` (total time worked) |
| FU1 | `topNWorkers(n, position)`: time descending, then id ascending, formatted `"id1(t1), id2(t2)"` |
| FU2 | `promote`: new position and pay take effect at the **first entry** on/after `startTimestamp`; `calcSalary(start, end)` |
| FU3 | `setDoublePaid(start, end)`: work in these periods is paid double; overlapping periods are still only double |

## base: toggle sessions and total time

### Thought process
1. Each worker needs only "am I inside, and since when" plus the accumulated finished time.
2. `Worker` has `position`, `compensation`, `Integer enteredAt` (null = outside) and `long totalTime`.
   `Map<String, Worker> workers` keyed by id (case-sensitive).
3. `addWorker`: false if the id exists. `registerWorker`: unknown -> `"invalid_request"`; if `enteredAt == null`
   set it to `timestamp`; otherwise add `timestamp - enteredAt` to `totalTime` and clear `enteredAt`. Return `"registered"`.
4. `get`: `-1` for an unknown worker, else `totalTime` (an open session does not count yet).

### Example
Test "ex" (Ashley):

| Call | enteredAt | totalTime |
|---|---|---|
| register 10 | 10 | 0 |
| register 25 | null | 15 -> `get` = 15 |
| register 40 | 40 | 15 |
| register 67 | null | 42 |
| register 100 | 100 | 42 -> `get` = 42 (still inside) |

`get("Walter")` = -1; `registerWorker("Walter", 120)` = `"invalid_request"`.

### Complexity
- Time: every operation O(1) expected.
- Space: O(W) for W workers.

## FU1: top N workers of a position

### Thought process
1. Filter workers whose `position.equals(position)` (exact, case-sensitive), sort by
   `comparingLong(-rankTime(w)).thenComparing(id)`, take the first `min(max(n,0), size)` and join `"id(time)"` with `", "`.
2. The ranking time goes through a private `rankTime(w)` (here `w.totalTime`) so FU2 can change only that method.
3. "Return an empty string when no worker of that position has time records" is ambiguous; the FU2 example prints
   `John(0)`, so zero-time workers are listed and `""` is returned only when nobody has that position (or `n <= 0`).
4. The problem's first FU1 output has two spaces after each comma, all other outputs one; the code always uses `", "`.

### Example
Test "ex": John 100–150, Jason 200–250 then enters at 275, Ashley nothing.
- `topNWorkers(5, "Junior Developer")`: Jason 50, John 50, Ashley 0 -> tie at 50 broken by id -> `Jason(50), John(50), Ashley(0)`.
- `topNWorkers(1, ...)` -> `Jason(50)`.
- Ashley 400–500 (100), Jason exits at 575 (+300 = 350) -> `Jason(350), Ashley(100), John(50)`.
- `topNWorkers(5, "Middle Developer")` -> `""`.

### Complexity
Let W = number of workers, p = workers with that position.
- Time: `topNWorkers` O(W + p log p) (comparisons on ids are O(id length)).
- Space: O(p) for the id list and output.

## FU2: delayed promotion and salary over a window

### Thought process
1. A promotion is not immediate: store it as **pending** (`pendingPosition`, `pendingCompensation`, `pendingStart`).
   `promote` returns `"invalid_request"` for an unknown worker or if a promotion is already pending; `newCompensation`
   arrives as a string and is parsed with `Integer.parseInt`.
2. In `registerWorker`, on an **entry** with `timestamp >= pendingStart`: switch position and compensation, reset
   `positionTime = 0`, clear the pending fields. An entry before `pendingStart` (even if the session runs past it) is
   paid entirely at the old rate.
3. Two time counters: `totalTime` (all positions, used by `get`) and `positionTime` (current position only).
   `rankTime()` now returns `positionTime` — the **only changed old line** — so `topNWorkers` ranks by time in the
   current position, while `get` still returns the grand total.
4. Salary: every finished session is stored as `long[]{start, end, compensationAtThatTime}` in `w.sessions`.
   `calcSalary(id, s, e)` sums `(min(end, e) - max(start, s)) * rate` over sessions where that length is positive.
   Unknown worker -> -1.

### Example
Test "ex" (John, Middle Developer, 200):

| Call | Effect | sessions | totalTime / positionTime |
|---|---|---|---|
| register 100, 125 | session | [100,125,200] | 25 / 25 |
| `promote(Senior, "500", 200)` | pending, start 200 | | |
| register 150 | entry, 150 < 200: not applied | | |
| `promote(Senior, "350", 250)` | `invalid_request` (already pending) | | |
| register 300 | exit | + [150,300,200] | 175 / 175 |
| register 325 | entry, 325 >= 200: now Senior/500, positionTime = 0 | | 175 / 0 |
| `calcSalary(0, 500)` | 25·200 + 150·200 | | **35000** |
| `topNWorkers(3, Senior)` | | | `John(0)` |
| register 400 | exit | + [325,400,500] | 250 / 75 |
| `get` / `topNWorkers(10, Senior)` | | | 250 / `John(75)` |
| `calcSalary(110, 350)` | 15·200 + 150·200 + 25·500 | | **45500** |
| `calcSalary(900, 1400)` | no overlap | | 0 |

### Complexity
Let S = number of finished sessions of the worker.
- Time: `promote` O(1); `registerWorker` O(1) amortized; `calcSalary` O(S); `topNWorkers` unchanged.
- Space: O(total sessions) across all workers.

## FU3: double-paid periods

### Thought process
1. `setDoublePaid(s, e)` just appends `{s, e}` to a global `List<int[]> doublePaid` (periods may overlap or repeat).
2. Overlapping periods must not pay triple, so at query time `merged()` sorts by start and unions them into
   non-overlapping intervals (touching ones merge too, harmless since lengths add up the same). It copies the intervals,
   so the stored list is never mutated.
3. In `calcSalary`, for each session clipped to the window `[from, to]`: pay `(to - from) * rate` as before, then for
   each merged bonus interval add `max(0, min(to, b.end) - max(from, b.start)) * rate` — the overlapped part is paid once more.
4. The rate is the session's own rate, so a promoted worker's double pay uses the new rate.
5. The problem's FU3 example input lines are garbled (they repeat the FU2 output); the test rebuilds the sequence from its explanation.

### Example
Test "ex": John at 100/unit, sessions [100,200], [500,600], [900,1000]; double periods [50,170], [530,650], [580,900].

`merged` -> `[50,170]`, `[530,900]`.

| Session | Base pay (window 0..1500) | Bonus overlap | Bonus pay |
|---|---|---|---|
| [100,200] | 100·100 = 10000 | [100,170] = 70 | 7000 |
| [500,600] | 10000 | [530,600] = 70 | 7000 |
| [900,1000] | 10000 | [900,900] = 0 | 0 |

`calcSalary(0, 1500)` = 30000 + 14000 = **44000**. `calcSalary(0, 250)`: only the first session -> 10000 + 7000 = **17000**.

Edge test: periods [10,20] twice, [15,30], [12,14] merge to [10,30] -> `calcSalary(0,100)` = 1000 + 20·10 = 1200.

### Complexity
Let S = sessions of the worker, D = number of `setDoublePaid` calls, D' <= D = merged intervals.
- Time: `setDoublePaid` O(1); `calcSalary` O(D log D) to merge + O(S · D') to intersect.
- Space: O(D) stored periods; O(D) temporary for the merged copy.

## Talking points
- `calcSalary` re-merges on every call. Better: keep the double-paid periods merged in a `TreeMap<start, end>` on insert;
  sessions are appended in time order, so a two-pointer sweep over sessions and merged periods gives O(S + D') per query,
  and binary search can skip sessions outside the window.
- Pay (and total time) is accumulated in `long` but returned as `int` (the required signature) via `Math.toIntExact`,
  so a total past `int` throws `ArithmeticException` instead of silently wrapping.
- Storing the compensation **in each session** is what makes promotions retroactively correct for `calcSalary`.
- Pending promotion semantics: applied on the first *entry* at/after the start, not at the start time itself; a second
  `promote` is rejected while one is pending but allowed once it has been applied.
- Ambiguities chosen: zero-time workers are listed in `topNWorkers`; `get` counts all positions, ranking only the current one;
  an open session counts for neither time nor pay.
