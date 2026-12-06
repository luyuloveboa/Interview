# Maximum Grid Jumping Path

Given an `N x M` integer `board` (values may be negative), start at `(0, p)` and move down until the last row. From
`(i, j)` you may go to `(i+1, j-1)`, `(i+1, j)`, `(i+1, j+1)` (staying inside the grid), or use a **special jump** to
`(i+2, j)`, at most `K` times in total; the skipped cell does not score. The score of a path is the sum of the visited
cells (the start included).

| Version | Requirement |
|---|---|
| base | `maxScore(board, p, K)`: the maximum score |
| FU1 | `maxPath(board, p, K)`: one optimal path as a list of `[row, col]` |
| FU2 | `countMaxPaths(board, p, K)`: the number of distinct optimal paths (`int`) |
| FU3 | `maxScoreWithBonus(board, p, K, X, Y)`: +X whenever two consecutive visited cells have equal values; +Y for every three consecutive visited cells that are strictly increasing (a jump makes its two endpoints consecutive) |

## base: maximum score

### Thought process
1. Brute force: DFS over all paths; up to 4 choices per step -> O(4^N). Too slow for 200 x 200.
2. Key observation: the best score from a cell to the bottom depends only on `(row, col, jumps left)`, not on how we
   got there -> optimal substructure, overlapping subproblems -> DP.
3. State `f[i][j][r]` = best score from `(i, j)` to the bottom row with **at most** `r` jumps left, including
   `board[i][j]`. Filled **bottom-up** (`i = N-1 .. 0`) in `Solution.table`:
   - last row: `f[N-1][j][r] = board[N-1][j]`;
   - otherwise `f[i][j][r] = board[i][j] + max( f[i+1][j-1][r], f[i+1][j][r], f[i+1][j+1][r]` (in bounds)`,`
     `f[i+2][j][r-1]` (if `r > 0` and `i+2 < N`) `)`.
   "Straight down" always exists, so `best` (initialized to `Integer.MIN_VALUE`) is always replaced.
   Answer: `f[0][p][k]`.
4. **Cap K**: a jump moves 2 rows, so at most `(N-1)/2` jumps can ever be used: `k = min(K, (N-1)/2)`. This keeps the
   table small even if `K = 200` (and halves it for `K >= N/2`).
5. Edge cases: one row -> just `board[0][p]` (even if negative and another cell is larger); one column; all negative
   (the least bad path); jumping is optional (skipping a positive row is never forced); `K` larger than useful.

### Example
Problem example 2, `p = 1`, `K = 1` (`k = min(1, 3/2) = 1`):

```
board            f[.][.][0] (no jumps)    f[.][.][1] (1 jump left)
  1    5    1     151  155  151            151  255  202
-100 -100 -100    150  150  150            150  150  150
  1   50    1       2  250  201              2  250  201
  1    1  200       1    1  200              1    1  200
```

- Row 3: the cell values.
- Row 2 (no room to jump): `f[2][1] = 50 + max(1, 1, 200) = 250`; `f[2][2] = 1 + max(1, 200) = 201`.
- Row 1: e.g. `f[1][1][r] = -100 + max(2, 250, 201) = 150`; with r = 1 the jump to row 3 (`1`) does not help.
- Row 0, r = 1: `f[0][1][1] = 5 + max(f[1][0..2][1] = 150, jump f[2][1][0] = 250) = 255`. Without the jump the best is
  155. Answer **255**: `5 -> (jump over the -100 row) -> 50 -> 200`.

(Example 1, `EX1` with `p = 1, K = 1`, gives 23 via `2 -> 6 -> 9 -> 6`; jumping does not help there.)

### Complexity
Let `N` = rows, `M` = columns, `k = min(K, (N-1)/2)`.
- Time: O(N * M * (k+1)), 4 transitions per state. For 200 x 200 with K capped at 99: about 4 * 10^6 states.
- Space: O(N * M * (k+1)) for `f` (the full table is kept because FU1 / FU2 reuse `table`).

## FU1: return one optimal path

### Thought process
1. Reuse the same table. Instead of storing parent pointers, **reconstruct greedily**: from `(0, p, k)`, the rest of
   the path must score `need = f[i][j][r] - board[i][j]`. Any move whose target state has `f == need` lies on an
   optimal path.
2. `maxPath`: loop while `i < N-1`: try `d = -1, 0, +1` for `f[i+1][j+d][r] == need`; if none matches, the jump must be
   the move that achieved the max, so go to `(i+2, j)` and `r--`. Append each cell.
3. Tie-break: left-down, then straight, then right-down, then jump (first match wins).
4. The path never uses more jumps than allowed because `r` only decreases on a jump and the jump branch of the
   recurrence requires `r > 0`.
5. Edge case: one row -> `[[0, p]]`.

### Example
Example 2 again (`p = 1, K = 1`), using the tables above:

| Cell `(i, j)`, r | `need` | Candidates | Move |
|---|---|---|---|
| (0, 1), 1 | 255 - 5 = 250 | `f[1][0..2][1]` = 150, 150, 150: none | jump -> (2, 1), r = 0 |
| (2, 1), 0 | 250 - 50 = 200 | `f[3][0][0] = 1`, `f[3][1][0] = 1`, `f[3][2][0] = 200` | d = +1 -> (3, 2) |

Result `[[0, 1], [2, 1], [3, 2]]`, score 5 + 50 + 200 = 255. Example 1 gives `[[0, 1], [1, 1], [2, 2], [3, 3]]`.

### Complexity
- Time: O(N * M * (k+1)) to build the table + O(N) for the walk (at most N steps, O(1) each).
- Space: O(N * M * (k+1)) for the table + O(N) for the path.

## FU2: count optimal paths

### Thought process
1. Counting all paths is easy; counting only **optimal** ones means following only the moves that achieve the max.
2. `cnt(i, j, r)` = number of optimal paths from state `(i, j, r)` = sum of `cnt(next)` over every move with
   `f[next] == need` (same test as FU1). Last row: `cnt = 1`.
3. No double counting: different first moves lead to different next cells, so they produce different coordinate
   sequences.
4. `cnt` is a full `[N][M][k+1]` table, the same shape as `f`. Row `i` only reads rows `i+1` and `i+2`, so 3 rolling
   rows would do, but `f` is already a full table, so rolling `cnt` would not lower the space bound; plain indices
   are easier to get right.
5. Return type `int`: the count is assumed to fit. An all-tied 200 x 200 grid would have about 3^199 paths, which
   doesn't fit: the sums use `Math.addExact`, so it throws `ArithmeticException` instead of wrapping (tested). Use
   `long` with a modulus or `BigInteger` if the interviewer requires exact large counts.

### Example
`3 x 3` zeros, `p = 1`, `K = 0` (every path is optimal):

| Row | cnt (col 0, 1, 2) | Why |
|---|---|---|
| 2 | 1, 1, 1 | bottom row |
| 1 | 2, 3, 2 | col 0 reaches cols 0-1; col 1 reaches 0-2; col 2 reaches 1-2 |
| 0 | -, **7**, - | from col 1: 2 + 3 + 2 |

Single column `{0},{0},{0}`, `K = 1` (`k = 1`): from `(0, 0, r=1)`: down to `(1, 0, 1)` gives 1 path, jump to
`(2, 0, 0)` gives 1 path -> **2**.

### Complexity
- Time: O(N * M * (k+1)) for `f` plus the same for `cnt`.
- Space: O(N * M * (k+1)) for `f` + the same for `cnt`.

## FU3: equal-neighbour and increasing-triple bonuses

### Thought process
1. The X bonus depends on the previous cell's value, the Y bonus on the previous **two**. Going bottom-up, the "next"
   cell's value is known when we choose a move, so we only need one extra bit about the past:
   `inc` = "the previous visited value < the current value".
2. State `g[i][j][r][inc]` (`int[N][M][k+1][2]`) = best adjusted score from `(i, j)` on. For current value `b` and a
   move to a cell with value `c` (the 4 moves are enumerated with `d = -1, 0, 1` and `d = 2` meaning the jump):
   - `bonus = (b == c ? X : 0) + (inc == 1 && b < c ? Y : 0)`;
   - candidate = `bonus + g[ni][nj][nr][b < c ? 1 : 0]`;
   - `g[i][j][r][inc] = b + max(candidate)`; bottom row: `g = b`.
3. Answer `g[0][p][k][0]`: the start has no previous cell, so `inc = 0`.
4. Rules covered by tests: overlapping Y windows each count (`1,2,3,4` -> 2 x Y); a jump makes its endpoints
   consecutive (X across a jump), and the skipped cell is not part of any window; Y needs strictly increasing
   (equal values give only X); a bonus can make a lower-sum path optimal; with `X = Y = 0` it equals base.
5. This method computes its own table; it does not reuse `f`.

### Example
Problem example: `{{1,2,3},{2,2,4},{3,5,6}}`, `p = 0`, `K = 0`, `X = 10`, `Y = 100`:

| State | Computation | g |
|---|---|---|
| row 2 | values | 3, 5, 6 |
| (1,0) b=2, inc=1 | moves to 3, 5 (both > 2): max(100+3, 100+5) | 2 + 105 = 107 |
| (1,1) b=2, inc=1 | moves to 3, 5, 6: max(103, 105, 106) | 2 + 106 = 108 |
| (0,0) b=1, inc=0 | moves to (1,0)=2, (1,1)=2; 1 < 2 so no bonus yet, next inc = 1 | 1 + max(107, 108) = **109** |

Optimal path `1 -> 2 -> 6`: sum 9 plus Y for `1 < 2 < 6`. Another check: `{{7},{-1},{7}}`, `K = 1`, `X = 50` ->
jump `7 -> 7` gives 7 + 7 + 50 = **64**.

### Complexity
- Time: O(N * M * (k+1) * 2 * 4) = O(N * M * (k+1)).
- Space: O(N * M * (k+1) * 2) for `g` (could be rolled to 3 rows, O(M * (k+1)), since only rows i+1, i+2 are read).

## Talking points
- **Cap K at (N-1)/2**: easy to forget; it shrinks the table and makes `K = 10^9` harmless.
- **Space**: base and FU3 only read rows `i+1` and `i+2`, so a 3-row rolling array gives O(M * (k+1)) space.
  FU1 keeps the full table to walk it forward (alternative: store parent pointers, same space).
- **Path reconstruction without parent pointers**: `f[next] == f[cur] - board[cur]`; FU2 sums counts over exactly the
  same set of moves.
- **Overflow in FU2**: `int` counts can't hold large tied grids; `Math.addExact` makes that throw instead of wrap. Say so
  and offer `long` / mod / `BigInteger`.
- **Extra state for history-dependent scoring** (FU3): add the minimum information the future needs (one bit here).
  Bottom-up works because the next value is known at decision time, so "previous < current" is all that is needed.
- Tests: the problem examples, edge grids (one row, one column, all negative, K too large), 200 x 200 timing, and 1500
  random small grids compared against brute-force enumeration of every path for all four versions.
