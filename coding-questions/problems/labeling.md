# Data Labeling Task Scheduler

**Company tags:** `OpenAI`

There are `totalTask` tasks (`t1..tT`), `totalModel` models (`m1..mM`) and `totalHuman` annotators (`h1..hH`).
Return a list of assignments `[task, model, human]` such that every annotator gets **at least `k`** assignments and
no annotator labels the same task twice. Constraints guarantee `0 <= k <= totalTask`.

| Version | Requirement |
|---|---|
| base | Any valid schedule |
| FU1 | **Every prefix** of the list is balanced: for each task, its per-model usage counts differ by at most 1; for each human, their per-model usage counts differ by at most 1 |

## base: any schedule where each human labels k distinct tasks

### Thought process
1. Naive idea: treat it as a matching / flow problem (humans on one side, tasks on the other, capacity k per human,
   each (human, task) edge used at most once). That works but is overkill.
2. Key observation: the only real constraint is "k distinct tasks per human", and `k <= totalTask`. So simply give
   **every** human the **same** first k tasks. Models are unconstrained in base, so always use `m1`.
3. Algorithm (`Scheduler.schedule`): two nested loops, outer over tasks `j = 0..k-1`, inner over humans
   `h = 0..H-1`, appending `List.of("t"+(j+1), "m1", "h"+(h+1))` to an `ArrayList`. Task by task: task `t(j+1)` is
   labeled by every human.
4. Correctness: human `h` appears once per `j`, i.e. exactly `k` times, each with a different task. No human-task pair
   repeats.
5. Edge cases:
   - `k = 0`: the loops do nothing; the empty list is a valid schedule (every human has `>= 0` assignments). So there
     is **never** a "no solution" case and the code never needs to return one.
   - `k = totalTask`: every human labels every task.
   - More humans than tasks, one model, etc. all work because only `k <= T` matters.
   - The schedule is minimal: exactly `k * H` assignments (a test checks `(5,2,4,3)` has size 12).

### Example
`totalTask = 3, totalModel = 1, totalHuman = 2, k = 2` (example 1):

| j | h | appended |
|---|---|---|
| 0 | 0 | `[t1, m1, h1]` |
| 0 | 1 | `[t1, m1, h2]` |
| 1 | 0 | `[t2, m1, h1]` |
| 1 | 1 | `[t2, m1, h2]` |

`h1` has {t1, t2}, `h2` has {t1, t2}: 2 assignments each, all on distinct tasks. Task `t3` is never used, which is fine.

### Complexity
Let `H = totalHuman`, `k` = required assignments per human.
- Time: `O(k * H)`, one constant-time append per assignment (optimal: that is the output size).
- Space: `O(k * H)` for the returned list; `O(1)` extra besides the output.

## FU1: every prefix must be model-balanced per task and per human

### Thought process
1. Naive idea: greedily pick, for each assignment, the model with the fewest uses for that task *and* that human.
   The two "least used" sets may not intersect, and repairing that needs backtracking.
2. Key observation: if an entity's sequence of models **cycles** (`a, a+1, a+2, ... mod M`), then any prefix of
   length `L` contains every model either `floor(L/M)` or `ceil(L/M)` times, so prefix counts differ by at most 1.
   The problem becomes: find an order in which **both** each task's sequence and each human's sequence cycle.
3. Keep the base order (task by task, humans in order) and set model = `(h + j) mod M` (0-based `h`, `j`); the only
   changed line is `"m" + ((h + j) % totalModel + 1)` (`[FU1 CHANGED]`).
   - Task `j` is used by humans `0, 1, 2, ...` in that order, with models `j, j+1, j+2, ...` mod M -> cycles.
   - Human `h` sees tasks `0, 1, 2, ...` in that order, with models `h, h+1, h+2, ...` mod M -> cycles.
   Interleaving does not matter: a prefix of the whole list restricted to one task (or one human) is a prefix of that
   entity's own sequence.
4. Problem examples 1 and 3 are exactly this order (tests compare them verbatim).
5. Edge cases: `M = 1` degenerates to base (always `m1`); `M > H` or `M > T` is fine (counts are 0/1 and differ by
   at most 1); `k = 0` -> empty list.

### Example
`totalTask = 3, totalModel = 2, totalHuman = 4, k = 2` (example 1). Model index = `(h + j) % 2 + 1`:

| j \ h | h1 (h=0) | h2 (h=1) | h3 (h=2) | h4 (h=3) |
|---|---|---|---|---|
| t1 (j=0) | m1 | m2 | m1 | m2 |
| t2 (j=1) | m2 | m1 | m2 | m1 |

Output order (row by row): `[t1,m1,h1] [t1,m2,h2] [t1,m1,h3] [t1,m2,h4] [t2,m2,h1] [t2,m1,h2] [t2,m2,h3] [t2,m1,h4]`.

Prefix check, e.g. after 6 assignments: task t1 counts (m1, m2) = (2, 2); task t2 = (1, 1); h1 = (1, 1); h2 = (1, 1);
h3 = (1, 0); h4 = (0, 1). Every spread is at most 1. The same holds after every other prefix.

### Complexity
- Time: `O(k * H)`, unchanged (one modulo per assignment).
- Space: `O(k * H)` output, `O(1)` extra.

## Talking points
- There is no "impossible" case: the constraints guarantee `k <= totalTask`, and `k = 0` gives the empty list.
- The core insight for FU1: make every entity's model sequence a **cyclic shift**; prefix balance then follows for
  free. Using `(h + j) mod M` is a Latin-square-like assignment, the same trick as round-robin scheduling.
- Tests: the FU1 validator checks **every prefix** for every `(T, M, H, k)` with all values up to 10 (and base up to
  12), plus a negative test proving the validator catches an unbalanced schedule.
- If asked to spread load across tasks too (not just use the first k), rotate the task start per human:
  human `h` takes tasks `(h + j) mod T`. Then the model formula must be rechecked for the task side.
- The output size `k * H` is a lower bound, so the solution is optimal.
