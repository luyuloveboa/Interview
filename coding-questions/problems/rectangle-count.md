# Rectangle Board (count / remove / undo)

**Company tags:** `OpenAI`

A `width × height` grid of integer cells. Rectangles have a string id and cover the inclusive cells
`[x1..x2] × [y1..y2]`; corners may be given in any order and are normalized (`min`/`max`). Answer "how many rectangles
cover cell (x, y)?", then support replace/remove, a fast count, undo, and bulk removal.

| Version | Requirement | Package |
|---|---|---|
| base (Part 1) | `addRectangle(id, x1, y1, x2, y2)`, `countAt(x, y)` | `rectcount/base` |
| FU1 (Part 2) | Re-adding an id replaces it; `removeRectangle(id)` → false if unknown | `rectcount/fu1` |
| FU2 (Part 3) | `countAt` in O(1) | `rectcount/fu2` |
| FU3 (Part 4) | `undo()`: reverts the last successful modification; a replace restores the old rectangle; failed ops add no history | `rectcount/fu3` |
| FU4 (Part 5) | `removeAllAt(x, y)` returns how many were removed and is **one** undo step; plus a string-ops entry point `processRectangleOperations` | `rectcount/fu4` |

Running example (`ex1`, 5 × 4 board): `a = (0,0)-(2,1)`, `b = (1,1)-(4,3)`.

## base: add + count by scanning

### Thought process
1. Store rectangles as `Map<String, int[]> rects`, id → `{x1, y1, x2, y2}` with corners normalized in
   `addRectangle`.
2. `countAt(x, y)` scans all rectangles and counts those where `covers(r, x, y)`
   (`r[0] <= x <= r[2] && r[1] <= y <= r[3]`). With few queries this is the simplest correct answer; the board size is
   not even needed (the constructor ignores it).
3. Edge cases: corners in any order (`(2,2,0,0)` = `(0,0,2,2)`); identical rectangles both count; a single cell
   rectangle `(1,1,1,1)` is valid.

### Example
`countAt(1,1)`: a covers (0≤1≤2, 0≤1≤1) yes; b covers (1≤1≤4, 1≤1≤3) yes → **2**. `countAt(2,0)`: a yes, b no
(y=0 < 1) → **1**. `countAt(4,3)` → **1** (b). `countAt(0,3)` → **0**.

### Complexity
- Time: `addRectangle` O(1) average; `countAt` O(k), k = number of rectangles.
- Space: O(k).

## FU1: replace + remove, through one choke point

### Thought process
1. `Map.put` already replaces an existing id, so replace is free. `removeRectangle` returns false when the id is
   unknown (ids are case-sensitive), otherwise removes it.
2. **Design for what's coming:** every change goes through one private method, `set(id, rectOrNull)` (null =
   remove). Later parts only edit `set` instead of every public method.

### Example
`ex1`, then `removeRectangle("a")` → true; `countAt(1,1)` → **1**. On another board: add `a=(0,0,1,1)`, add
`a=(2,2,3,3)` (replace) → `countAt(0,0)=0`, `countAt(2,2)=1`; `removeRectangle("a")` twice → true, false; the id is
free to be added again.

### Complexity
- Time: add/remove O(1) average; `countAt` O(k).
- Space: O(k).

## FU2: countAt in O(1)

### Thought process
1. Many `countAt` queries make the O(k) scan the bottleneck. Precompute the answer per cell:
   `int[][] count = new int[width][height]`, `count[x][y]` = number of rectangles covering the cell.
2. Only `set` changes: `paint(old, -1)` if the id had a rectangle, update the map, `paint(new, +1)` if adding.
   `paint` loops over every cell of the rectangle: O(area).
3. `countAt` is just `count[x][y]`.
4. Edge case: a replace that shrinks a rectangle first subtracts the whole old area, then adds the new one.
   Coordinates outside the board would throw `ArrayIndexOutOfBoundsException` (the problem guarantees they're in range).

### Example
After `a` and `b` (rows printed top-down, y = 3 … 0; columns x = 0 … 4):

```
y=3:  0 1 1 1 1
y=2:  0 1 1 1 1
y=1:  1 2 2 1 1      <- a and b overlap at x=1..2
y=0:  1 1 1 0 0
```
`countAt(1,1) = 2`, `countAt(2,0) = 1`, `countAt(4,3) = 1`, `countAt(0,3) = 0`. `removeRectangle("a")` paints
`a` with −1 → row y=1 becomes `0 1 1 1 1`, so `countAt(1,1) = 1`.

### Complexity
- Time: `countAt` O(1); add/replace/remove O(area of old + new rectangle) (map ops O(1) average).
- Space: O(W · H + k), W × H = board size.

## FU3: undo

### Thought process
1. **Naive:** snapshot the whole map (and grid) before each operation: O(k + W·H) per operation. Too heavy.
2. **Observation:** every change already flows through `set`, so record a diff there instead: `{id, before}`
   (`before = rects.get(id)`, null = absent). Undoing = setting the id back to `before`.
3. **Design:**
   - `Deque<List<Object[]>> history` (a stack); each entry is one public operation's list of changes.
   - `set(id, rect)` reads `before = rects.get(id)`, calls `apply(id, rect)` and **returns** the undo record
     `{id, before}`. `apply` is the old `set` body (paint −old, update map, paint +new) and records nothing.
   - Each public modifier pushes what its `set` call returned: `history.push(singletonList(set(...)))`. No
     "current recording" field and no begin/commit pair. (`List.of(array)` would spread the array into its elements,
     hence `Collections.singletonList`.)
   - `undo()`: return false if `history` is empty; pop the entry and replay its changes **in reverse order** with
     `apply(id, before)`. Using `apply` (not `set`) means undo is not itself recorded, so undo is not undoable.
4. **Edge cases:** a failed `removeRectangle` returns before calling `set` (no history). A replace records
   `{a, old}` so undo restores the old rectangle.

### Example
Test `ex2`, 5 × 5 board:

| Op | Change recorded | history (top first) | count(0,0) | count(2,2) |
|---|---|---|---|---|
| add a (0,0)-(1,1) | {a, null, A1} | [[a: null→A1]] | 1 | 0 |
| add a (2,2)-(3,3) | {a, A1, A2} | [[a: A1→A2], [a: null→A1]] | 0 | 1 |
| undo → apply(a, A1) | – | [[a: null→A1]] | 1 | 0 |
| undo → apply(a, null) | – | [] | 0 | 0 |
| undo | – | [] → returns false | 0 | 0 |

### Complexity
- Time: `countAt` O(1); add/remove O(area); `undo` O(total area of the changes it reverts) (one replace = old + new
  area).
- Space: O(W · H + k + h), h = number of recorded changes in `history` (each holds references to existing `int[4]`
  arrays, O(1) each). History is unbounded.

## FU4: removeAllAt as one undo step

### Thought process
1. Because `set` returns its undo record, a multi-change operation just collects several: find the ids covering
   (x, y) by scanning `rects` (the grid has counts, not ids), add `set(id, null)` for each to one `changes` list,
   push the list, return `ids.size()`.
2. Undo replays the changes in reverse, restoring every removed rectangle in one step.
3. If nothing covers the cell, `changes` is empty and is not pushed, so the next `undo` reverts the
   previous real operation.
4. `processRectangleOperations(width, height, operations)`: split each string on whitespace and dispatch
   `ADD id x1 y1 x2 y2`, `REMOVE id`, `REMOVE_ALL_AT x y`, `UNDO`, `COUNT_AT x y`; return the `COUNT_AT` answers as
   an `int[]`. An unknown op throws `IllegalArgumentException`.

### Example
Test `ex3`, 5 × 5: `a = (0,0)-(2,2)`, `c = (1,1)-(3,3)`, `d = (4,4)-(4,4)`.

| Op | Result | history top | count(1,1) | count(4,4) | count(0,0) |
|---|---|---|---|---|---|
| 3 adds | – | [d: null→D] | 2 | 1 | 1 |
| removeAllAt(1,1): ids = {a, c} | 2 | [a: A→null, c: C→null] | 0 | 1 | 0 |
| undo: apply(id, before) for both, in reverse removal order | true | [d: null→D] | 2 | 1 | 1 |

As a string program: `ADD a 0 0 2 2, ADD c 1 1 3 3, ADD d 4 4 4 4, COUNT_AT 1 1, REMOVE_ALL_AT 1 1, COUNT_AT 1 1,
COUNT_AT 4 4, UNDO, COUNT_AT 1 1, REMOVE a, COUNT_AT 0 0, UNDO, COUNT_AT 0 0` → `[2, 0, 1, 2, 0, 1]`.

### Complexity
- Time: `removeAllAt` O(k + total area of the removed rectangles); undoing it costs the same area. Other operations
  as in FU3. `processRectangleOperations`: sum of the per-op costs plus O(total input length) parsing.
- Space: O(W · H + k + h) as in FU3; `removeAllAt` adds O(r) temporary ids and r history changes, r = rectangles
  removed.

## Talking points
- **One choke point (`set`)** is the design: Part 3 adds painting inside it, Part 4 makes it return the undo record,
  Part 5 is three lines. Say this up front; it's what makes the follow-ups cheap.
- **Diffs vs snapshots for undo:** record `{id, before}` per change, revert in reverse order. Keep `apply`
  (mutates, returns nothing) separate from `set` (mutates + returns the undo record) so undo doesn't record itself.
- **Command pattern:** each history entry is a composite command; also storing `after` would make redo easy (a second stack, cleared
  on any new modification).
- **Count trade-off:** FU2 trades O(area) updates and O(W·H) memory for O(1) queries. With huge boards but few
  rectangles, keep the O(k) scan; with many updates and queries use a 2D Fenwick tree with range-update/point-query
  (O(log W · log H) for both), or a 2D difference array if all updates come before all queries.
- `removeAllAt` still scans all k rectangles because the grid stores counts, not ids; storing id sets per cell would
  make memory O(total area).
- Unbounded history: cap it (drop the oldest) if memory matters.
