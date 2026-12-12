# Plant Disease Spread

**Company tags:** `OpenAI` `Anthropic` `Google`

An `m x n` grid: `0` = healthy, `1` = infected. Every day all cells update **simultaneously**: a healthy
cell becomes infected if at least `threshold` of its **8 neighbours** are infected (as of the previous day).
Return how many days pass until the grid stops changing; follow-ups add immunity, recovery, death and firebreaks.

| Version | Requirement | Method |
|---|---|---|
| base | Days until a day with no new infection | `daysToStabilize(grid, threshold)` |
| FU1 | New value `2` = immune: never infected, never counts as an infected neighbour | same |
| FU2 | An infected cell recovers (becomes immune, stops spreading) `recoveryDays` days after infection; return days until fully stable | `daysToStabilize(grid, threshold, recoveryDays)` |
| FU3 | A cell is *fatal* if, at the moment it is infected, it has `>= deathThreshold` infected neighbours; fatal cells die (instead of becoming immune) when their infection ends. Return `[daysUntilEnd, deadCount]` | `epidemicWithDeath(grid, threshold, recoveryDays, deathThreshold)` |
| FU4 | Before the epidemic you may burn one whole row, one whole column, or nothing; return the minimum deaths | `minDeathsWithFirebreak(...)` |

## base: days until no new infection

### Thought process
1. **Naive simulation**: each day scan every cell and count its 8 neighbours, write into a new grid. One day
   costs O(m·n) and there can be O(m·n) days (a 1-wide snake spreads one cell per day), so O((m·n)²).
2. **Key observation**: a cell's infected-neighbour count only changes when a neighbour *just* got infected.
   So maintain `cnt[r][c]` = number of infected neighbours incrementally, and each day only let the cells
   infected the day before push +1 into their neighbours. Each cell gets infected at most once, so the total
   work is 8 updates per cell = O(m·n). It is a multi-source BFS where a node is "reached" once enough
   in-edges have fired.
3. **Algorithm** (`Solution.daysToStabilize`):
   - `g` = copy of the grid (never mutate the input), `cnt = new int[m][n]`.
   - `today` = list of all initial `1`s (the seeds).
   - Loop `day = 0, 1, ...`: for each `p` in `today` call `spread(p, next)`, which for every in-bounds
     neighbour does `++cnt[x][y]` and, if it becomes **exactly** `threshold` and `g[x][y] == 0`, adds it to `next`.
   - If `next` is empty, return `day`. Otherwise mark every `next` cell `g = 1` (after the whole day has been
     processed, which is what makes the update simultaneous) and set `today = next`.
4. **Why `== threshold`, not `>=`**: within one day counts only go up, so a cell crosses the threshold exactly
   once; testing equality adds it to `next` exactly once (no duplicates, no `visited` set needed).
5. **Edge cases**: no seeds → `today` empty → return 0. `threshold > 8` can never be met → 0.
   Neighbours outside the grid are skipped. The 8 directions are in the `DR` / `DC` arrays.

### Example
`grid = [[1,1,0],[0,0,0],[0,0,0]]`, `threshold = 2` (test `ex3`, answer 3). Cells are `(row,col)`.

| `day` | wave spreading (`today`) | counts that reach 2 among healthy cells | `next` |
|---|---|---|---|
| 0 | (0,0), (0,1) | (1,0)=2, (1,1)=2; (0,2)=1, (1,2)=1 | (1,0), (1,1) |
| 1 | (1,0), (1,1) | (0,2)=2, (1,2)=2, (2,0)=2, (2,1)=2; (2,2)=1 | (0,2), (1,2), (2,0), (2,1) |
| 2 | (0,2), (1,2), (2,0), (2,1) | (2,2) gets +1 from (1,2) and (2,1) → 3, hit 2 on the way | (2,2) |
| 3 | (2,2) | no healthy cell left | empty → **return 3** |

```
day 0     day 1     day 2     day 3
1 1 0     1 1 0     1 1 1     1 1 1
0 0 0     1 1 0     1 1 1     1 1 1
0 0 0     0 0 0     1 1 0     1 1 1
```

### Complexity
- Time: O(m·n) — copying/scanning the grid is O(m·n); every cell is in some `today` list at most once and
  does 8 neighbour updates.
- Space: O(m·n) for `g`, `cnt` and the `today`/`next` lists.

## FU1: immune cells (`2`)

### Thought process
No code change is needed (`fu1/Solution.java` is identical apart from comments):
- an immune cell is never a seed (only `1`s are collected), so it never adds to anybody's count;
- `spread` only infects cells with `g[x][y] == 0`, so an immune cell's `cnt` may grow but it is never added
  to `next`.

Immune cells just behave like holes: the infection routes around them via the 8-neighbourhood (diagonals).

### Example
`grid = [[1,0,0],[0,2,0],[0,0,0]]`, `threshold = 1` (test `ex1`, answer 3):

| `day` | `today` | `next` |
|---|---|---|
| 0 | (0,0) | (0,1), (1,0) — (1,1) is immune, skipped |
| 1 | (0,1), (1,0) | (0,2), (1,2) from (0,1); (2,0), (2,1) from (1,0) |
| 2 | (0,2), (1,2), (2,0), (2,1) | (2,2) |
| 3 | (2,2) | empty → **return 3** |

### Complexity
- Time: O(m·n), unchanged.
- Space: O(m·n), unchanged.

## FU2: recovery after `recoveryDays` (R)

### Thought process
1. A cell infected on day `d` is infected on days `d .. d+R-1` and recovered (immune, no longer contagious)
   from day `d+R`. Recovered cells must **stop counting** for their neighbours, so we need the reverse of
   `spread`: `spread(p, -1, next)`.
2. To know who recovers when, keep every wave: `List<List<int[]>> waves`, `waves.get(d)` = cells infected on
   day `d` (`waves.get(0)` = seeds).
3. Loop iteration `day` (decides who is infected on `day+1`):
   - `spread(p, +1, next)` for every `p` in `waves.get(day)`; only `delta > 0` can push a cell to threshold.
   - `ended = day + 1 - R`; if `ended >= 0`, `spread(p, -1, next)` for that wave — they are not infected on `day+1`.
     This is done **after** collecting `next`, so a wave still counts on its last infected day.
   - If `next` is empty → `return seeds.isEmpty() ? 0 : day + R`.
   - Else mark `g = 1` for `next` and `waves.add(next)`.
4. **Why we can stop at the first empty day**: once a day brings no new infection, no new cell ever becomes
   contagious again, so counts can only go down → no future infection is possible. The only remaining changes
   are recoveries; the last wave (infected on `day`) recovers on `day + R`, which is the last change.
5. **Pitfall — reinfection**: "healthy" must be judged on our own `g`, not on the original `grid`. A recovered
   cell keeps `g == 1` (we never write `2`), so it can never be reinfected. Checking the original grid would let
   recovered cells be infected again, `waves` would grow forever and the program runs out of memory
   (test `no reinfection`: `"0,0,1"`, t=1, R=1 → 3).
6. Edge: no seeds → 0 (the special case, since `day + R` would be R).

### Example
`grid = [[1,0,0],[0,0,0],[0,0,0]]`, `threshold = 1`, `R = 2` (test `ex1`, answer 4):

| `day` | +1 from wave | `next` (infected on day+1) | `ended` = day+1-2, −1 from | `waves` after |
|---|---|---|---|---|
| 0 | `waves[0]` = (0,0) | (0,1), (1,0), (1,1) | −1 → none | w0, w1 |
| 1 | `waves[1]` | (0,2), (1,2), (2,0), (2,1), (2,2) | 0 → (0,0) recovers on day 2 | w0, w1, w2 |
| 2 | `waves[2]` | none (all cells have `g = 1`) | 1 → w1 recovers on day 3 | — |

`next` empty at `day = 2` → return `2 + 2 = 4` (the wave infected on day 2 recovers on day 4).

### Complexity
- Time: O(m·n) — each cell does at most one +1 spread and one −1 spread (8 updates each); the number of loop
  iterations equals the number of waves ≤ m·n + 1.
- Space: O(m·n) — `g`, `cnt`, and `waves` keeps every infected cell once (old waves could be dropped after
  their −1, but that does not change the bound).

## FU3: death

### Thought process
1. Dead and immune behave identically afterwards (not infected, not contagious, never reinfected), so the
   simulation is exactly FU2; we only need to **count** fatal cells at the moment they are infected.
2. Which count is "the number of infected neighbours at infection time"? It is the state of the previous day.
   In iteration `day`, right after the +1 pass of `waves.get(day)` and **before** the −1 pass of the ended
   wave, `cnt` = number of neighbours infected at the end of day `day` — exactly the state that infects `next`
   on `day+1`. So: `for p in next: if cnt[p] >= deathThreshold: dead++`, placed between the +1 and −1 passes.
   (`next` cells are healthy, so their own `cnt` is not polluted by same-day infections.)
3. **Seeds can be fatal too**: on `day == 0`, after the seeds' +1 pass, `cnt[seed]` = number of adjacent seeds.
   The statement does not say this, but FU4 example 3 only gives 5 with it (2 without).
4. Returns `new int[]{seeds.isEmpty() ? 0 : day + R, dead}`.

### Example
4x4 grid with one seed at (0,0), `threshold = 1`, `R = 3`, `deathThreshold = 3` (test `ex3`, answer `[6, 2]`):

| `day` | wave spreading | `next` with `cnt` at infection | fatal (`cnt >= 3`) | −1 from wave |
|---|---|---|---|---|
| 0 | seed (0,0) (its own cnt = 0, not fatal) | (0,1)=1, (1,0)=1, (1,1)=1 | 0 | — |
| 1 | (0,1), (1,0), (1,1) | (0,2)=2, (1,2)=2, (2,0)=2, (2,1)=2, (2,2)=1 | 0 | — |
| 2 | (0,2), (1,2), (2,0), (2,1), (2,2) | (1,3)=3, (3,1)=3, (0,3)=2, (2,3)=2, (3,0)=2, (3,2)=2, (3,3)=1 | **2** | wave 0 |
| 3 | last 7 cells | none | — | wave 1 |

`next` empty at `day = 3` → `[3 + 3, 2] = [6, 2]`. (Test `seeds recovering that same day still count as infected
neighbors`: `"0,0,0|0,1,1"`, t=2, R=1, dt=2 → `[2, 2]` checks that the fatal test runs before the −1 pass.)

### Complexity
- Time: O(m·n) — same as FU2 plus one O(1) check per infected cell.
- Space: O(m·n), same as FU2.

## FU4: firebreak

### Thought process
1. A burned cell behaves exactly like an immune cell: never infected, never contagious, never dies. So burning
   = setting the row/column to `2` and rerunning FU3.
2. There are only `m + n + 1` choices, so enumerate them all. In `minDeathsWithFirebreak`, `k = -1` means burn
   nothing, `0 <= k < m` burns row `k`, `m <= k < m+n` burns column `k - m`. Each choice copies the grid into
   `b`, sets the cells to `2`, calls `epidemicWithDeath(b, ...)[1]` and keeps the minimum.
3. Burning a seed's row/column also removes that seed (it becomes `2`), which is why burning can save everyone.

### Example
`grid = [[1,0,0],[0,0,0],[0,0,1]]`, `threshold = 1`, `R = 1`, `deathThreshold = 1` (test `ex1`, answer 4).
Every infected non-seed cell has ≥ 1 infected neighbour, so every non-seed that gets infected dies.

| `k` | burn | deaths (`epidemicWithDeath(b)[1]`) |
|---|---|---|
| −1 | nothing | 7 |
| 0 | row 0 | 5 |
| 1 | row 1 | **4** |
| 2 | row 2 | 5 |
| 3 | col 0 | 5 |
| 4 | col 1 | **4** |
| 5 | col 2 | 5 |

Burning row 1 leaves two separate strips: (0,0) infects (0,1), which infects (0,2); (2,2) infects (2,1), which
infects (2,0) → 4 deaths. Minimum = **4**.

### Complexity
- Time: O((m+n)·m·n) — `m+n+1` runs of FU3, each O(m·n) (including the grid copy).
- Space: O(m·n) — one copy `b` plus FU3's state at a time.

## Talking points
- The core trick (incremental `cnt` + process only the newest wave) turns an O((m·n)²) day-by-day
  simulation into O(m·n). Say it explicitly: "each cell is infected once and touches 8 neighbours".
- Simultaneous update: never write `g = 1` while still iterating the current wave; collect `next` first.
- `== threshold` avoids duplicates in `next` because counts only increase within the +1 pass. Threshold `0`
  would not work with this trick (a cell with no infected neighbour never gets an increment) — clarify
  `threshold >= 1`.
- FU2 termination proof: first day with no new infection ⇒ counts only decrease ⇒ done; answer is `day + R`.
- FU2/FU3 pitfall: read "healthy" from the maintained `g`, not the input, or recovered cells get reinfected
  and `waves` grows without bound (MLE).
- FU3: the fatal check must sit after the +1 pass and before the −1 pass ("yesterday's state").
- FU4 could be optimised (e.g. only try lines that intersect the infected region), but the brute force over
  `m+n+1` options is already polynomial and simple; mention it rather than implement it.
- Ambiguities in the statement: seeds can be fatal (FU4 example 3 needs it: 5 instead of 2). The explanations
  of two examples disagree with the 8-neighbour rule but their outputs are right: in FU1 example 1, (2,1) is
  infected on day 2; in FU4 example 1, (0,2) is infected on day 2.
- Tests also compare every version against a slow day-by-day brute force on 3000 random grids.
