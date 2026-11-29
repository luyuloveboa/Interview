# Rectangle Board (count / remove / undo)

A `width × height` grid of integer cells. Rectangles are inclusive `[x1..x2] × [y1..y2]`, and their corners are normalized.

| Part | Adds | Package |
|---|---|---|
| 1 | `addRectangle(id, …)` and `countAt(x, y)` by scanning | `rectcount/base` |
| 2 | Re-adding an id replaces it; `removeRectangle(id)` | `rectcount/fu1` |
| 3 | `countAt` in O(1): a per-cell count grid, updated in O(area) | `rectcount/fu2` |
| 4 | `undo()`: a replace restores the old rectangle; failed ops add no history | `rectcount/fu3` |
| 5 | `removeAllAt(x, y)`: returns how many were removed and is a single undo step; also a string-ops entry point | `rectcount/fu4` |

## Design: one choke point
Every change goes through `set(id, rectOrNull)`.
- **Part 3** adds grid painting inside `set` (subtract the old rectangle, add the new one).
- **Part 4** makes `set` record `{id, before, after}` into the current operation. `begin()` and `commit()` wrap each public modification. Only a non-empty operation becomes a history entry. `undo` replays the operation's changes in reverse through `apply`, which updates the state without recording anything.
- **Part 5** is then three lines: collect the covering ids, then `begin`, `set(id, null)` for each, and `commit`.

**Complexity:** `countAt` O(1); add/remove/undo O(area); `removeAllAt` O(rectangles + covered area).
