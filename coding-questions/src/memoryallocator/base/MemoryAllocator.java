package memoryallocator.base;

import java.util.*;

/**
 * Manages addresses [0, size) of one contiguous block of memory.
 *   malloc(n): first fit = the free block with the LOWEST address that holds n units; returns its start, or -1.
 *   free(addr): addr must be the start of a live allocation (else false: double free / bad pointer);
 *               the freed block merges with free neighbours on both sides, so free space never fragments
 *               into adjacent pieces.
 * Simple version: one list of blocks in address order, O(number of blocks) per call.
 */
public class MemoryAllocator {
    static final class Block {
        int start, size;
        boolean free;
        Block(int start, int size, boolean free) { this.start = start; this.size = size; this.free = free; }
    }

    private final List<Block> blocks = new ArrayList<>();            // covers [0, size) exactly, in address order

    public MemoryAllocator(int size) {
        if (size <= 0) throw new IllegalArgumentException("size must be positive");
        blocks.add(new Block(0, size, true));
    }

    public int malloc(int n) {
        if (n <= 0) return -1;
        for (int i = 0; i < blocks.size(); i++) {
            Block b = blocks.get(i);
            if (b.free && b.size >= n) {
                if (b.size > n) blocks.add(i + 1, new Block(b.start + n, b.size - n, true));   // split off the tail
                b.size = n;
                b.free = false;
                return b.start;
            }
        }
        return -1;
    }

    public boolean free(int addr) {
        int i = indexOf(addr);
        if (i < 0 || blocks.get(i).free) return false;
        Block b = blocks.get(i);
        b.free = true;
        if (i + 1 < blocks.size() && blocks.get(i + 1).free) {        // merge with the right neighbour
            b.size += blocks.get(i + 1).size;
            blocks.remove(i + 1);
        }
        if (i > 0 && blocks.get(i - 1).free) {                        // merge with the left neighbour
            blocks.get(i - 1).size += b.size;
            blocks.remove(i);
        }
        return true;
    }

    /** Binary search by start address (blocks are sorted and contiguous). -1 if addr is not a block start. */
    private int indexOf(int addr) {
        int lo = 0, hi = blocks.size() - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1, s = blocks.get(mid).start;
            if (s == addr) return mid;
            if (s < addr) lo = mid + 1; else hi = mid - 1;
        }
        return -1;
    }

    /** Free blocks as [start, size] pairs in address order (for tests and debugging). */
    public List<List<Integer>> freeBlocks() {
        List<List<Integer>> out = new ArrayList<>();
        for (Block b : blocks) if (b.free) out.add(List.of(b.start, b.size));
        return out;
    }
}
