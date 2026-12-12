# Generate Function Profiling Events

**Company tags:** `Anthropic`

A sampling profiler periodically records one thread's call stack: `samples[i] = "<time>:<stack>"`, where
`stack` joins function names with `->` from outermost to innermost and may be empty (`"42:"`). Turn the
differences between consecutive samples into a list of events `"start|end:<time>:<function>"`, in the order
they are generated. Functions still on the stack after the last sample get no `end`.

| Version | Rule | Method |
|---|---|---|
| base | After the common prefix with the previous stack: frames of the previous stack `end` (inner → outer), frames of the current stack `start` (outer → inner) | `generateEvents(samples)` |
| FU1 | A call path = a prefix from the root. A path counts only after appearing in `n` consecutive samples; `start` uses the time of the first sample of that streak, `end` the time of the first sample where a valid path is gone | `generateEvents(samples, n)` |
| FU2 | Call paths are **suffixes** from the leaf upward: `A->B->C` and `X->B->C` share `B->C`. Same debounce rule as FU1, comparisons use the longest common suffix | `generateEvents(samples, n)` |

## base: diff consecutive stacks

### Thought process
1. Naive: treat each function name as "present / absent" and diff sets. Wrong: recursion (`a->b->a`) has two
   different `a` frames, and a frame whose parent changed is a new call even if its name is the same.
2. **Key observation:** a frame is the same call in both samples iff everything from the root down to it is
   identical, i.e. it lies in the **common prefix** of the two stacks. Everything after the common prefix
   ended (previous stack) or started (current stack).
3. Algorithm (`base/Solution.generateEvents`): parse `time` (before the first `:`) and the frames
   (`parseStack`). Compute `k` = common prefix length, comparing frame by frame. Emit
   `end:time:prev[i]` for `i = prev.length−1 … k` (inner → outer), then `start:time:cur[i]` for
   `i = k … cur.length−1` (outer → inner). Set `prev = cur`.
4. Edge cases:
   - Empty stack: `"".split("->")` returns `[""]`, not `[]`, so `parseStack` checks `isEmpty()` first.
   - Recursion needs no special handling: positions are compared, and each position is its own frame.
   - Within one sample all `end`s come before all `start`s (test "root replaced": `end:2:b, end:2:a, start:2:c, start:2:b`).
   - A root change restarts everything below it, even frames with the same names.

### Example
Test "ex1": `10:main->calc`, `20:main->calc->helper`, `30:main->calc->helper->helper`, `40:main->calc->helper`, `50:main`.

| time | prev | cur | k | ends | starts |
|---|---|---|---|---|---|
| 10 | [] | [main, calc] | 0 | – | main, calc |
| 20 | [main, calc] | [main, calc, helper] | 2 | – | helper |
| 30 | [main, calc, helper] | [main, calc, helper, helper] | 3 | – | helper (recursive) |
| 40 | [main, calc, helper, helper] | [main, calc, helper] | 3 | helper (index 3) | – |
| 50 | [main, calc, helper] | [main] | 1 | helper, calc | – |

Output: `start:10:main, start:10:calc, start:20:helper, start:30:helper, end:40:helper, end:50:helper, end:50:calc`.

### Complexity
Let S = number of samples, D = max stack depth, T = total number of frames over all samples, L = total input length.
- Time: O(L) — parsing plus the prefix comparison, which touches each frame O(1) times (string equality is
  O(name length)). Output size is O(T).
- Space: O(D) for the two current stacks, plus O(T) for the output list.

## FU1: prefix paths must appear in `n` consecutive samples

### Thought process
1. Brute force (the test's reference): key every path by a string `"depth|a->b->c"`, keep a `HashMap`
   path → (streak, start), and compute events by set difference between the old and new valid lists. Works,
   but costs O(D²) characters per sample to build the keys.
2. **Key observation 1:** the path of depth `i` in this sample is the same path as in the previous sample
   **iff `i < cp`** (cp = common prefix length). So per-path state can live in arrays indexed by depth:
   `streak[i] = i < cp ? prevStreak[i] + 1 : 1`, `start[i] = i < cp ? prevStart[i] : time`.
3. **Key observation 2:** a child path is present only if its parent is, so `streak` never increases with
   depth. Therefore the valid paths (`streak >= n`) are always a prefix of the stack, `cur[0 .. valid)`.
4. Now it is the base problem again, diffing the **valid stacks** instead of the raw ones. A path is valid both
   before and now iff it is the same path (`i < cp`) and was valid before (`i < prevValid`):
   `k = min(cp, prevValid)`. Emit `end:time:prev[i]` for `i = prevValid−1 … k`, then
   `start:start[i]:cur[i]` for `i = k … valid−1` — the start time is the **first sample of the streak**, even
   though the event is generated in the sample where the path becomes valid.
5. `n = 1` reduces exactly to base (a test checks this).
6. Subtlety: with `n ≥ 2` an `end` and a `start` never happen in the same sample. A start needs `valid > k`,
   and since `streak[i] = 1 < n` for `i ≥ cp`, `valid ≤ cp`; so `k < cp`, meaning `k = prevValid`, and then
   there are no ends. The "ends before starts" rule therefore only matters for `n = 1`.

### Example
Test "ex1", `n = 2`: `1:main`, `2:main->A`, `3:main->A`, `4:main->B`, `5:main->B->C`, `6:main->B`.

| time | cur | cp | streak | start | valid | prevValid | k | events |
|---|---|---|---|---|---|---|---|---|
| 1 | [main] | 0 | [1] | [1] | 0 | 0 | 0 | – |
| 2 | [main, A] | 1 | [2, 1] | [1, 2] | 1 | 0 | 0 | `start:1:main` |
| 3 | [main, A] | 2 | [3, 2] | [1, 2] | 2 | 1 | 1 | `start:2:A` |
| 4 | [main, B] | 1 | [4, 1] | [1, 4] | 1 | 2 | 1 | `end:4:A` |
| 5 | [main, B, C] | 2 | [5, 2, 1] | [1, 4, 5] | 2 | 1 | 1 | `start:4:B` |
| 6 | [main, B] | 2 | [6, 3] | [1, 4] | 2 | 2 | 2 | – (C never reached 2) |

Output: `start:1:main, start:2:A, end:4:A, start:4:B`.

### Complexity
Same symbols as base.
- Time: O(L) overall — per sample O(D) work for the prefix and the two arrays (each frame O(1)), no string keys.
- Space: O(D) for `streak` / `start` / `prevStreak` / `prevStart`, plus O(T) output.

## FU2: suffix paths (from the leaf upward)

### Thought process
1. Now a path is a suffix: `taskA->process->save` and `taskB->process->save` share the paths `save` and
   `process->save`; only the longest suffix differs.
2. It is the mirror image of FU1: replace the common prefix by the **common suffix** `cs` (compare
   `prev[pl−1−cs]` with `cur[cl−1−cs]`), and index the arrays by `j` = suffix length − 1. Suffix `j`'s
   outermost frame is `stack[len−1−j]`, and that frame is the function the event names.
3. The same monotonicity holds (a longer suffix is present only if the shorter is), so the valid suffixes are
   lengths `1 .. valid`. `k = min(cs, prevValid)`.
4. Emit order: `end`s for `j = k … prevValid−1` (shortest suffix first = innermost frame first), then
   `start`s for `j = valid−1 … k` (longest suffix first = outermost frame first). This keeps the same
   "ends inner → outer, starts outer → inner" convention as base.
5. Consequences of suffix identity:
   - Changing the leaf makes **every** suffix a new path (everything ends, even frames still on the stack).
   - Changing the root only affects the longest suffix (FU2 ex1: `taskA → taskB`).
   - Pushing a new leaf (`m` → `m->a`) also turns the old frame `m` into a new path `m->a` — test
     "leaf pushed": `end:3:m` then `start:3:m`.

### Example
Test "ex1", `n = 2`: `10:taskA->process->save`, `20:taskB->process->save`, `30:taskB->process->save`, `40:taskB->flush`.
Arrays are indexed by j: j0 = suffix ending at the leaf, j2 = whole stack.

| time | cur | cs | streak (j0, j1, j2) | start | valid | prevValid | k | events |
|---|---|---|---|---|---|---|---|---|
| 10 | [taskA, process, save] | 0 | [1, 1, 1] | [10, 10, 10] | 0 | 0 | 0 | – |
| 20 | [taskB, process, save] | 2 | [2, 2, 1] | [10, 10, 20] | 2 | 0 | 0 | `start:10:process`, `start:10:save` |
| 30 | [taskB, process, save] | 3 | [3, 3, 2] | [10, 10, 20] | 3 | 2 | 2 | `start:20:taskB` |
| 40 | [taskB, flush] | 0 | [1, 1] | [40, 40] | 0 | 3 | 0 | `end:40:save`, `end:40:process`, `end:40:taskB` |

At time 40 `taskB` is still on the stack, but its suffix `taskB->process->save` is gone, so it ends.

### Complexity
Same as FU1: O(L) time overall (O(D) per sample), O(D) extra space plus O(T) for the output.

## Ambiguities in the statement
- FU1 says a path "appears anywhere in the stack". For a root-anchored prefix path this means "the current
  stack starts with it"; in FU2, a suffix appears iff the current stack ends with it.
- The order of `end` and `start` at the same timestamp isn't stated explicitly; FU1 example 1 lists
  `end:4:A` before `start:4:B`, so ends come first (in the code they are generated in different samples
  there — see the FU1 subtlety; within one sample ends are emitted first).
- FU2 example 3: at time 30 the stack is `main->process->flush`. `main` and `process` are still on the stack,
  but their suffixes (`main->process->flush`, `process->flush`) are new paths, so they also `end`, and their
  count restarts at 40. This is a direct consequence of suffix identity, not a typo.

## Talking points
- Identity of a frame = its whole path from the root (or, in FU2, to the leaf). Comparing positions in the
  common prefix / suffix replaces any string-keyed map and handles recursion for free.
- The monotone-streak argument is what lets the debounced version reuse the base diff on a "valid prefix".
- Events are emitted in generation order: a debounced `start` is generated `n − 1` samples after the time it
  carries. The tests (and the brute-force reference) expect exactly this order, so don't sort the output.
- Open frames at the end of input get no `end`; if asked, flush them after the last sample (inner → outer).
- Brute force with string keys and set differences (used as the test reference) is O(D²) per sample; the
  array version is O(D).
- Parsing pitfalls: empty stack (`"".split` gives `[""]`), and only the first `:` separates the time.
