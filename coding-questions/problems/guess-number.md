# Guess Number with Delay

**Company tags:** `OpenAI`

Find a secret number in `[1, upperBound]` using `GuessServer.check(guess)`, but each call returns the feedback for the
**previous** guess (`"TOO_LOW"`, `"TOO_HIGH"`, `"CORRECT"`; the very first call returns `"PENDING"`). Every guess must be
in range and must not repeat (the server throws otherwise). You may return as soon as the secret is uniquely
determined. Minimize the number of calls (worst case).

| Version | Requirement |
|---|---|
| base | `findNumber(upperBound, server)` for one game |
| FU1 | `findNumbers(upperBounds, BatchGuessServer)`: many games in parallel; each `checkBatch(guesses)` sends one guess per unfinished game, finished games send `-1` from then on; minimize the number of batches |

## base: one game, feedback delayed by one call

### Thought process
1. **Plain binary search doesn't fit:** when you send guess q, you have not yet seen the answer for the pending guess
   p. If you just send the midpoint again, you may repeat p (illegal) or waste the call.
2. **Key observation:** q is sent before p's answer arrives, so q can be useful on only **one side** of p. If the answer
   says the secret is on the other side, q was wasted.
3. **Recurrence.** Let `A(k)` = the largest interval solvable with k more calls while a useful guess p is pending.
   Put the new guess on one side of p: that side can be at most `A(k-1)` (it now has a useful pending guess); the other
   side gets no help from this call, so it can be at most `A(k-2)`; plus p itself:
   `A(k) = A(k-1) + A(k-2) + 1`, `A(-1) = A(0) = 1` → 1, 1, 3, 5, 9, 15, 25, 41, ... (Fibonacci-like, growth ≈ φ).
   Initially nothing is pending, so n values need the smallest K with `A(K-1) ≥ n` calls. For n = 10⁹, K = 43 —
   more than plain binary search's 30; that is the price of the delay.
4. **Algorithm** (`Solution.Game`, fields `lo`, `hi`, `pending`, `answer`):
   - `split(a, b)`: for an interval of `size = b - a + 1`, walk the recurrence with two variables,
     `below = A(k-2)` and `above = A(k-1)`, both starting at 1, until `A(k) = below + above + 1 ≥ size`; return
     `a + min(below, size - 1)`, i.e. at most `A(k-2)` values below the guess and at most `A(k-1)` above. No table.
   - `nextGuess()`: if `pending` is still inside `[lo, hi]` (still useful), guess in its **bigger side**:
     `split(pending + 1, hi)` or `split(lo, pending - 1)`. Otherwise (nothing pending, or pending already excluded)
     `split(lo, hi)`.
   - `feedback(fb, guess)`: apply fb to the old pending (`CORRECT` → answer; `TOO_LOW` → `lo = pending + 1`;
     `TOO_HIGH` → `hi = pending - 1`), then `pending = guess`; if `lo == hi` the answer is known.
   - `findNumber` loops `nextGuess` → `server.check` → `feedback` until `solved()`.
5. **Legality:** every guess is inside the current `[lo, hi]` and is never the pending value, and all earlier guesses
   were either excluded from `[lo, hi]` or are the pending one — so no repeats and no out-of-range guesses.
6. **Edge cases:** `upperBound = 1` → answer set in the constructor, zero calls. `lo`/`hi` are `long` so
   `pending + 1` near `Integer.MAX_VALUE` can't overflow.

### Example
`upperBound = 10`, secret = 10 (a worst-case path; optimum for n = 10 is 5 calls since `A(3) = 9 < 10 ≤ A(4) = 15`).
A = 1, 1, 3, 5, 9, 15, ...; `split` stops at the first (below, above) with below + above + 1 ≥ size.

| Call | `[lo,hi]`, pending before | Choice | Guess | Server reply (about old pending) | After |
|---|---|---|---|---|---|
| 1 | [1,10], none | `split(1,10)`: size 10 → (1,1) (1,3) (3,5) (5,9): 15 ≥ 10, offset 5 | 6 | PENDING | [1,10], pending 6 |
| 2 | [1,10], 6 | below side (5) > above (4) → `split(1,5)`: (1,1) (1,3): 5 ≥ 5, offset 1 | 2 | 6 is TOO_LOW | [7,10], pending 2 |
| 3 | [7,10], 2 (excluded) | `split(7,10)`: size 4 → (1,1) (1,3), offset 1 | 8 | 2 is TOO_LOW | [7,10], pending 8 (guess 2 was wasted) |
| 4 | [7,10], 8 | above side (2) ≥ below (1) → `split(9,10)`: (1,1), offset `min(1, 1)` | 10 | 8 is TOO_LOW | [9,10], pending 10 |
| 5 | [9,10], 10 | below side bigger → `split(9,9)` | 9 | 10 is CORRECT | answer **10** |

Same n with secret 6: call 1 sends 6, call 2's reply is `CORRECT` → answer 6 in 2 calls. (Example 1 in the prompt,
5, 8, 6, 7, is just *a* legal sequence, not a worst-case-optimal one.)

### Complexity
n = `upperBound`, K = number of calls = smallest K with A(K-1) ≥ n = O(log_φ n) ≈ 1.44·log₂ n (43 for n = 10⁹).
- Time: O(K²) — K calls, each `split` walks the recurrence up to the interval size (at most K steps); with
  K = 43 for n = 10⁹ that is effectively O(log n) with tiny constants.
- Space: O(1): a few longs per game, no table.

## FU1: many games in parallel, batched calls

### Thought process
1. Games are independent: the feedback for game i only depends on game i's guesses. So run one `Game` per index in
   lockstep — every batch advances every unfinished game by exactly one step.
2. `findNumbers`: while some game is unsolved, build `guesses[i] = solved ? -1 : games[i].nextGuess()`, call
   `checkBatch`, and feed `fb[i]` only to games that actually guessed (`guesses[i] != -1`).
3. **Optimality:** the number of batches = max over games of that game's single-game call count, and no strategy can
   do better because each game can advance by at most one guess per batch.
4. Edge cases: all `upperBounds` = 1 → zero batches; a game already known (`upperBound = 1`) sends `-1` from the very
   first batch; the same guess value in different games is fine (repeats are per game).

### Example
`upperBounds = [4, 3]`, secrets `[3, 1]` (test `ex1`):

| Batch | Game 0 `[lo,hi]` / pending | Game 1 `[lo,hi]` / pending | `guesses` | Replies | Effect |
|---|---|---|---|---|---|
| 1 | [1,4] / – | [1,3] / – | `[2, 2]` | `[PENDING, PENDING]` | both pending 2 |
| 2 | [1,4] / 2 → `split(3,4)` | [1,3] / 2 → `split(3,3)` | `[4, 3]` | `[TOO_LOW, TOO_HIGH]` | G0 → [3,4]; G1 → [1,1] **solved = 1** |
| 3 | [3,4] / 4 → `split(3,3)` | solved | `[3, -1]` | `[TOO_HIGH, ...]` | G0 → [3,3] **solved = 3** |

Result `[3, 1]` in 3 batches = max(3 calls for game 0, 2 calls for game 1).

### Complexity
G = number of games, K_i = calls game i needs alone, B = max K_i.
- Time: O(B · G + Σ K_i²) — each batch scans all G games (`anyMatch`, building `guesses`, applying feedback).
- Space: O(G) for the `Game` array and per-batch arrays.

## Talking points
- **Why not plain binary search:** with delayed feedback, the guess you send now is blind to the pending answer, so
  it can help only one side. The optimal split is Fibonacci-like, not 50/50.
- **Verified optimal:** the test runs an exhaustive minimax over *all* strategies and checks the worst case equals the
  optimum for every n in 1..40, that the recurrence bound equals that optimum, that every secret for n = 1000 is found
  within the bound, and 2000+ random secrets for n = 10⁹ within 43 calls.
- **Simpler alternatives to present in an interview** (worst-case calls measured):

  | Strategy | Rule | n = 1000 | n = 10⁹ |
  |---|---|---|---|
  | Plain midpoint | guess `mid(lo, hi)`; if it equals the pending guess, send the midpoint of the pending guess's bigger side instead | 18 | ~55–58 |
  | Golden-ratio point | `split(a, b) = a + (long)((b - a) * 0.382)`, still guessing on the pending guess's bigger side | 15 | 43 (sampled) |
  | Exact recurrence (repo) | `split` via `A(k) = A(k-1) + A(k-2) + 1` | 14 | 43 |

  **Why 0.382:** the new guess is wasted if the secret turns out to be on the other side of the pending guess, so put
  the smaller part (~38%) on the side that may be wasted. For the sizes to shrink by the same ratio r each step:
  r = 1 − r² → r = 1/φ ≈ 0.618, i.e. split at 1 − 0.618 = 0.382.
  **Suggested order:** start with the midpoint version (easy, correct, legal), then improve to 0.382 with the argument
  above, then mention the exact recurrence `A(k) = A(k-1) + A(k-2) + 1` as the provably optimal version.
- Pitfalls: repeating the pending guess (server throws), forgetting that the last guess's own answer is never needed
  once `lo == hi`, and `int` overflow in `pending + 1` near the top of the range.
- FU1 cannot beat "max over games" batches, so per-game optimal play is globally optimal.
