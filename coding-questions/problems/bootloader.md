# Repair Bootloader Program

**Company tags:** `Anthropic`

A program is a list of `n` instructions `"<op> <value>"` (value has a sign, e.g. `+3`, `-2`). `plus v` adds `v` to
an accumulator and goes to the next instruction; `next v` does nothing and goes to the next instruction (its value is
ignored); `jump v` goes to `current index + v`. Execution starts at `pc = 0` and terminates normally when `pc == n`.

| Version | Requirement | Method |
|---|---|---|
| base | Index of the first instruction that is about to run a second time; −1 if the program terminates | `firstRepeatedInstruction(instructions)` |
| FU1 | At most one `jump`/`next` is corrupted; swapping it (jump ↔ next) makes the program terminate. Return the accumulator at termination; if the program already terminates, return its accumulator unchanged | `repairedAccumulator(instructions)` |

## base: first repeated instruction

### Thought process
1. The program is deterministic: every instruction has exactly one successor `next(i)` (`i + val[i]` for `jump`,
   `i + 1` otherwise). So execution is a path in a functional graph; it either reaches `n` or enters a cycle, and
   the first index visited twice is where the cycle closes.
2. Algorithm (`Solution`):
   - `parse` splits each line into `op[i]` and `val[i]`; `Integer.parseInt` accepts `"+3"` and `"-2"` directly.
   - Walk `pc = 0, next(pc), ...` until `pc == n`, marking `boolean[] seen`; if `seen[pc]` is already true, return `pc`.
   - Reaching `pc == n` → −1.
3. Edge cases: `jump +0` repeats itself immediately; `next +5` ignores its value; the constraints guarantee the
   original run never leaves `[0, n]`.

### Example
`["plus +5", "jump +2", "plus +100", "next +0", "plus -3", "jump -3", "plus +10"]` (test `ex2`, answer 3):

| step | `pc` | instruction | `seen` before | next `pc` |
|---|---|---|---|---|
| 1 | 0 | plus +5 | {} | 1 |
| 2 | 1 | jump +2 | {0} | 3 |
| 3 | 3 | next +0 | {0,1} | 4 |
| 4 | 4 | plus -3 | {0,1,3} | 5 |
| 5 | 5 | jump -3 | {0,1,3,4} | 2 |
| 6 | 2 | plus +100 | {0,1,3,4,5} | 3 |
| 7 | 3 | — | contains 3 | **return 3** |

### Complexity
- Time: O(n) — parse once; each instruction is visited at most once before a repeat or termination.
- Space: O(n) for `op`, `val`, `seen`. n = number of instructions.

## FU1: repair one jump/next

### Thought process
1. **Brute force**: for each `jump`/`next`, flip it and simulate (with cycle detection). O(n) candidates × O(n) per
   simulation = O(n²) — too slow for n = 10⁵ (test `1e5 instructions (must be O(n))`).
2. **If it already terminates**, return its accumulator without flipping anything (checked first with
   `firstRepeatedInstruction(...) == -1` → `run(-1)`). Order matters: some flip might also terminate with a different
   accumulator, but the problem asks for the original program's value.
3. **Key observation 1 — `canEnd`**: let `canEnd[i]` = "starting at `i` with no flip, execution reaches `n`". Reverse
   every edge `i → next(i)` (`from.get(t)` = instructions that go to `t`, only for `0 <= t <= n`) and BFS from `n`:
   everything reached can end. One pass, O(n).
4. **Key observation 2 — only flips on the original path matter**: a flip at an instruction the original run never
   reaches changes nothing. So walk the original path (`seen[]` stops at the first repeat). At each `jump`/`next` at
   `pc`, compute the flipped target (`jump` → `pc + 1`; `next v` → `pc + v`). If it is in `[0, n]` and
   `canEnd[flipped]`, this is the fix: return `run(pc)`.
5. **Why `canEnd` (computed without the flip) is valid after flipping `pc`**: if the unflipped path from `flipped`
   passed through `pc` again, then `pc` itself could reach `n` unflipped, so the original program (which reaches
   `pc`) would terminate — contradiction. Hence the path from `flipped` never touches `pc`, and the flip does not
   affect it. Everything before `pc` is the same as the original run.
6. `run(flip)` simulates with instruction `flip` swapped (`-1` = no swap) and returns the accumulator. If no flip
   works, the code throws `IllegalStateException` (impossible under the problem's guarantee).
7. **Pitfall**: `next x` turned into `jump x` can target `< 0` or `> n` — bounds-check before reading `canEnd`.

### Example
`["plus +1", "next +0", "plus +3", "jump -2", "plus +5"]` (test `ex1`, answer 9). n = 5.

Original path: 0 → 1 → 2 → 3 → 1 → loops, so a fix is needed.

| `i` | instruction | `next(i)` |
|---|---|---|
| 0 | plus +1 | 1 |
| 1 | next +0 | 2 |
| 2 | plus +3 | 3 |
| 3 | jump -2 | 1 |
| 4 | plus +5 | 5 |

Reverse edges: `from[1] = [0, 3]`, `from[2] = [1]`, `from[3] = [2]`, `from[5] = [4]`. BFS from 5 → `canEnd = {5, 4}`.

Walk the original path:

| `pc` | op | flipped target | `canEnd[flipped]` | action |
|---|---|---|---|---|
| 0 | plus | — | — | skip |
| 1 | next +0 | 1 + 0 = 1 | false | continue |
| 2 | plus | — | — | skip |
| 3 | jump -2 | 3 + 1 = 4 | **true** | `run(3)` |

`run(3)`: 0 (acc 1) → 1 → 2 (acc 4) → 3 treated as `next` → 4 (acc 9) → 5 = n. Answer **9**.

Second case (test `fix by turning next into jump`): `["next +3", "jump -1", "jump +0", "plus +1"]`. Original 0 → 1 → 0
loops; `canEnd = {4, 3}`; at `pc = 0` the flipped target is 0 + 3 = 3, `canEnd[3]` is true → `run(0)`: jump to 3,
acc = 1, then 4 = n. Answer 1.

### Complexity
- Time: O(n) — parse + base check O(n); building `from` O(n); BFS visits each node once; the path walk is O(n);
  `run` is O(n) because a terminating deterministic run visits each instruction at most once.
- Space: O(n) — `from` (n edges in n+1 lists), `canEnd`, `seen`, the BFS queue. n = number of instructions.

## Talking points
- Model the program as a functional graph (out-degree 1). "Can reach the end" is a reverse-graph BFS from `n`
  — a standard trick for "which starts can reach a target" in O(V + E).
- Correctness of reusing the unflipped `canEnd` after a flip (the path from the flipped target cannot revisit `pc`)
  is the argument the interviewer wants to hear.
- Check "already terminates" first so the original accumulator is returned.
- Bounds on the flipped target (`0 <= flipped <= n`); `n` itself is a valid target (normal termination).
- If asked "why not just try every flip?": O(n²) in the worst case (each simulation can walk the whole program);
  `canEnd` makes each candidate an O(1) check.
- `Integer.parseInt` handles the explicit `+` sign; no manual sign parsing needed.
- Tests compare both methods against a simulate-every-flip brute force on 3000 random valid programs.
