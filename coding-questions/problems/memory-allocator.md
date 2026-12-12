# Memory Allocator

**Company tags:** `OpenAI`

> The statement is reconstructed from candidate reports; the exact method names and the return value for a
> failed `malloc` may differ. Confirm them first.

Manage addresses `[0, size)` of one contiguous block of memory.
- `malloc(n)`: reserve `n` contiguous units and return the start address, or `-1` if no free block is large
  enough (or `n <= 0`).
- `free(addr)`: `addr` must be the start of a live allocation; return `false` for a double free or a pointer
  that was never returned by `malloc`. Freed space merges with free neighbours (coalescing).

| Version | Requirement |
|---|---|
| base | First fit (lowest address that fits), coalescing on free |
| FU1 | Choose first fit or best fit (smallest block that fits, ties by lowest address) |
| FU2 | Best fit with `malloc` and `free` both O(log B), B = number of blocks |

## base: first fit with a block list

### Thought process
1. Keep a list of blocks `{start, size, free}` that covers `[0, size)` exactly, in address order.
2. `malloc`: scan for the first free block with `size >= n`; split it (`n` used, the rest a new free block right
   after it).
3. `free`: binary search the block whose start is `addr` (the list is sorted); reject if absent or already free.
   Mark it free, merge with the right neighbour if free, then with the left neighbour if free. Because every
   free is merged immediately, two free blocks are never adjacent: this invariant keeps the list short and
   makes the free-block list unique (the tests compare it with a reference).

### Example (size 10)
`malloc(3)=0`, `malloc(4)=3`, `malloc(2)=7`, `malloc(2)=-1` (1 unit left). `free(3)` -> free blocks
`[3,4] [9,1]`; `free(3)` again -> false. `malloc(2)=3` -> `[5,2] [9,1]`. `free(0)`, `free(7)` ->
`[0,3] [5,5]`; `free(3)` merges everything -> `[0,10]`.

### Complexity
O(B) per `malloc` (scan) and O(B) per `free` (list insert / remove shifts), B = number of blocks.

## FU1: best fit

### Thought process
Same list, different choice: first fit stops at the first block that fits; best fit keeps the smallest one
(strict `<`, so equal sizes keep the lower address). Trade-off: first fit is cheaper and tends to leave small
holes at the front; best fit keeps large blocks whole for large requests but leaves tiny unusable holes.

## FU2: O(log B)

### Thought process
1. Three indexes, kept in sync only through `addFree` / `removeFree`:
   - `freeByAddr: TreeMap<start, size>` (neighbour lookup for merging),
   - `freeBySize: TreeSet<(size, start)>` (`ceiling((n, -inf))` = smallest block that fits, lowest address
     among equal sizes),
   - `used: HashMap<start, size>` (validates `free(addr)` in O(1)).
2. `malloc`: `ceiling`, remove that block, add back the tail if any, record it in `used`.
3. `free`: remove from `used`; the left neighbour is `freeByAddr.lowerEntry(addr)` if it ends exactly at `addr`;
   the right neighbour is `freeByAddr.get(addr + size)`. Remove both, add one merged block.
4. First fit in O(log B) needs more: a balanced tree keyed by address where each node also stores the largest
   free size in its subtree, so the search can go to the leftmost subtree that has a block of size >= n.
   Mention it; it is rarely asked to code.

### Complexity
`malloc` and `free` O(log B); memory O(B).

## Things to bring up
- Alignment: round `n` (and block starts) up to a multiple of 8 / 16.
- Real allocators keep the size in a header right before the returned pointer, so `free` needs no map.
- Fragmentation: external (free space split into pieces too small) vs internal (rounding up). Size classes
  (slab / buddy allocators) trade internal fragmentation for O(1) allocation.
- Thread safety: one lock is simplest; per-thread caches (tcmalloc, jemalloc) avoid contention.
