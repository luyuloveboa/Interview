# Rectangle Board

**Company tags:** `OpenAI`

A `width x height` board. `addRectangle(x1, y1, x2, y2)` places a rectangle (both corners inclusive) and returns
its id; ids start at 1, increase by one and are **never reused**. Rectangles may overlap; a later rectangle lies
on top. `getAt(x, y)` returns the id of the topmost rectangle covering the cell, or −1.

| Version | Adds |
|---|---|
| base | `addRectangle`, `removeRectangle(id)` (false if not active), `getAt(x, y)` |
| FU1 | `undo()`: undo the most recent **successful** add / remove; failed removes and `getAt` are not recorded; false if nothing to undo |
| FU2 | `removeAt(x, y)`: remove the topmost rectangle at the cell (returns its id or −1); undoable as one op |
| FU3 | `batchRemove(x, y)`: remove every rectangle covering the cell (returns how many); the whole call is **one** undoable op |

## base: add / remove / getAt

### Thought process
1. A grid of "who is on top" per cell is tempting, but removing the top rectangle would require knowing what is
   underneath — you would need a stack per cell (O(area) per add).
2. **Key observation**: the stacking order is exactly the id order (later = larger id = on top). So we never need to
   store layers; the topmost rectangle at a cell is simply the **largest active id** that covers it.
3. Design (`RectangleBoard`):
   - `List<int[]> rects`: `rects.get(id - 1) = {x1, y1, x2, y2}`, kept forever (ids are never reused).
   - `TreeSet<Integer> active`: ids currently on the board.
   - `addRectangle`: append to `rects`, `id = rects.size()`, `active.add(id)`.
   - `removeRectangle(id)`: `return active.remove(id)` — false for unknown, already-removed or id 0.
   - `getAt(x, y)`: iterate `active.descendingSet()` (top to bottom) and return the first id whose rectangle
     `covers` the cell (`x1 <= x <= x2 && y1 <= y <= y2`), else −1.
4. Because geometry is kept forever, a rectangle that comes back (FU1 undo) automatically returns to its old layer.
   `width`/`height` are not needed by the code.

### Example
Test `ex` on a 4x3 board:

| call | `active` | result |
|---|---|---|
| `addRectangle(1,0,2,1)` | {1} | 1 |
| `addRectangle(2,1,3,2)` | {1, 2} | 2 |
| `getAt(2,1)` | {1, 2} | descending: 2 covers → **2** |
| `removeRectangle(2)` | {1} | true |
| `getAt(2,1)` | {1} | 1 covers → **1** |
| `getAt(3,2)` | {1} | 1 does not cover → −1 |
| `removeRectangle(2)` | {1} | false (already removed) |
| `addRectangle(0,0,0,0)` | {1, 3} | **3** (ids never reused) |

```
board after the two adds (y = row, x = column)
y\x  0 1 2 3
 0   . 1 1 .
 1   . 1 2 2     (2,1) is covered by 1 and 2; 2 is on top
 2   . . 2 2
```

### Complexity
- `addRectangle`: O(log A). `removeRectangle`: O(log A).
- `getAt`: O(A) worst case (walks active ids top-down; O(1) coverage test each).
- Space: O(N).
- N = rectangles ever added, A = currently active rectangles.

## FU1: undo

### Thought process
1. Snapshotting the whole `active` set before every op works but costs O(A) per op (the tests use that as the
   reference implementation).
2. **Store deltas**: `Deque<List<Integer>> history`; each successful op pushes the list of ids it changed.
   `addRectangle` pushes `List.of(id)`; `removeRectangle` pushes `List.of(id)` **only if** `active.remove` succeeded
   (a failed remove is not an op).
3. `undo()`: if `history` is empty return false; otherwise pop the latest list and **flip** each id
   in one line: `if (!active.remove(id)) active.add(id);` (removed → that undoes an add; not there → add it back,
   undoing a remove).
4. **Why flipping is safe**: history is a stack, so when an op is undone, every later op has already been undone;
   each of its ids is therefore in exactly the state the op left it in, and flipping restores the previous state.
5. Overlap order needs no extra work: it is just the id order, so a restored rectangle goes back to its layer.
   Undoing an add does not roll back the id counter (`rects` keeps the entry), so ids keep increasing.
6. **Pitfall**: use `push`/`pop`. `ArrayDeque.add` appends to the tail while `pop` takes from the head, which turns
   the stack into a queue (test `undo is LIFO`).

### Example
Test `l` (restored rectangle keeps its layer), 3x3 board:

| call | `active` | `history` (top first) | result |
|---|---|---|---|
| `addRectangle(0,0,2,2)` | {1} | [1] | 1 |
| `addRectangle(0,0,2,2)` | {1, 2} | [2], [1] | 2 |
| `removeRectangle(1)` | {2} | [1], [2], [1] | true |
| `undo()` (pop [1]: 1 not active → add) | {1, 2} | [2], [1] | true |
| `getAt(1,1)` | {1, 2} | | **2** (1 came back *under* 2) |
| `removeRectangle(2)` | {1} | [2], [2], [1] | true |
| `getAt(1,1)` | {1} | | 1 |

### Complexity
- `addRectangle` / `removeRectangle`: O(log A) (+ O(1) push).
- `undo`: O(L log A), L = ids in the popped entry (1 here).
- `getAt`: O(A).
- Space: O(N + H), H = total ids stored in `history` (one per successful op).

## FU2: removeAt(x, y)

### Thought process
`removeAt` = `getAt(x, y)` followed by `removeRectangle(id)` when `id != -1`. Since `removeRectangle` already
pushes the history entry, `removeAt` is automatically one undoable op and a failed `removeAt` (−1) records
nothing. No other code changes.

### Example
Test `s`, 3x3 board: add #1 = (0,0,2,2), add #2 = (1,1,2,2).

| call | `active` | `history` (top first) | result |
|---|---|---|---|
| `removeAt(1,1)` | {1} | [2], [2], [1] | 2 (topmost) |
| `removeAt(1,1)` | {} | [1], [2], [2], [1] | 1 |
| `removeAt(1,1)` | {} | unchanged | −1 (not recorded) |
| `undo()` | {1} | [2], [2], [1] | true |
| `getAt(1,1)` | {1} | | 1 |
| `undo()` | {1, 2} | [2], [1] | true |
| `getAt(1,1)` | {1, 2} | | 2 |

### Complexity
- `removeAt`: O(A + log A) = O(A). Other operations unchanged.
- Space: unchanged, O(N + H).

## FU3: batchRemove(x, y)

### Thought process
1. Collect every active id covering the cell (`for id : active if covers(id, x, y)`), remove them all with
   `active.removeAll(ids)`, and push **one** history entry: the whole `ids` list. Return `ids.size()`; if nothing
   covers the cell, return 0 and record nothing.
2. `undo()` already flips a whole list of ids, so it needs no change — this is why history stores a list per op.
3. **Pitfall**: do not loop `removeRectangle(id)`: that would push one entry per id and a single `undo` would only
   restore one of them.

### Example
Test `c`, 4x4 board: #1 = (0,0,1,1), #2 = (2,2,3,3), #3 = (0,0,3,3).

| call | `active` | `history` (top first) | result |
|---|---|---|---|
| `batchRemove(0,0)` | covering ids [1, 3] → {2} | [1,3], [3], [2], [1] | 2 |
| `getAt(3,3)` | {2} | | 2 (survives, does not cover (0,0)) |
| `getAt(1,1)` | {2} | | −1 |
| `batchRemove(1,0)` | nothing covers | unchanged | 0 (not recorded) |
| `undo()` | flip 1 and 3 → {1, 2, 3} | [3], [2], [1] | true |
| `getAt(0,0)`, `getAt(3,3)` | | | 3, 3 (top layer back) |
| `undo()` | undo add #3 → {1, 2} | [2], [1] | true |
| `getAt(0,0)` | | | 1 |

### Complexity
- `batchRemove`: O(A + L log A), L = ids removed. (Edge: `AbstractSet.removeAll` iterates `active` and calls
  `ArrayList.contains` when `ids.size() >= active.size()`, i.e. when every active rectangle covers the cell — that
  call is O(A²); removing each id in a loop would keep it O(L log A).)
- `undo` of a batch: O(L log A). Others unchanged.
- Space: O(N + H), H = total ids across history entries.

## Talking points
- The whole design rests on "z-order = id order": keep geometry forever and only toggle membership. That makes
  remove, undo and restore trivial and correct by construction.
- History stores **deltas** (ids changed), not snapshots: O(L) per op instead of O(A).
- Undo-by-flip is correct only because history is a strict stack; mention that redo would need a second stack
  cleared on every new op.
- Only successful ops go into history (failed `removeRectangle`, `removeAt` returning −1, `batchRemove` returning 0).
- `getAt` is O(A). To optimise: a per-cell stack/TreeSet of ids (O(area) per add, O(log) per query), or a 2D
  interval structure (quadtree / segment tree over x with sets per node) if the board is large and queries dominate.
- Tests run 2000 random op sequences against a snapshot-based reference (copy the active set before every change).
