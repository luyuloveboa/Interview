package memoryallocator.fu1;

import java.util.*;

/**
 * [FU1 NEW] Same as base, plus a choice of placement strategy:
 *   FIRST_FIT: the lowest-address free block that fits (fast to find, leaves small holes at the front)
 *   BEST_FIT:  the smallest free block that fits, ties by lowest address (keeps big blocks whole for big requests)
 * Still O(number of blocks) per call.
 */
public class MemoryAllocator {
    public enum Strategy { FIRST_FIT, BEST_FIT }                      // [FU1 NEW]

    static final class Block {
        int start, size;
        boolean free;
        Block(int start, int size, boolean free) { this.start = start; this.size = size; this.free = free; }
    }

    private final List<Block> blocks = new ArrayList<>();
    private final Strategy strategy;                                   // [FU1 NEW]

    public MemoryAllocator(int size, Strategy strategy) {              // [FU1 CHANGED]
        if (size <= 0) throw new IllegalArgumentException("size must be positive");
        this.strategy = strategy;
        blocks.add(new Block(0, size, true));
    }

    public int malloc(int n) {
        if (n <= 0) return -1;
        int chosen = -1;                                               // [FU1 CHANGED] pick first, then split
        for (int i = 0; i < blocks.size(); i++) {
            Block b = blocks.get(i);
            if (!b.free || b.size < n) continue;
            if (strategy == Strategy.FIRST_FIT) { chosen = i; break; }
            if (chosen < 0 || b.size < blocks.get(chosen).size) chosen = i;   // strict <: ties keep the lower address
        }
        if (chosen < 0) return -1;
        Block b = blocks.get(chosen);
        if (b.size > n) blocks.add(chosen + 1, new Block(b.start + n, b.size - n, true));
        b.size = n;
        b.free = false;
        return b.start;
    }

    public boolean free(int addr) {
        int i = indexOf(addr);
        if (i < 0 || blocks.get(i).free) return false;
        Block b = blocks.get(i);
        b.free = true;
        if (i + 1 < blocks.size() && blocks.get(i + 1).free) {
            b.size += blocks.get(i + 1).size;
            blocks.remove(i + 1);
        }
        if (i > 0 && blocks.get(i - 1).free) {
            blocks.get(i - 1).size += b.size;
            blocks.remove(i);
        }
        return true;
    }

    private int indexOf(int addr) {
        int lo = 0, hi = blocks.size() - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1, s = blocks.get(mid).start;
            if (s == addr) return mid;
            if (s < addr) lo = mid + 1; else hi = mid - 1;
        }
        return -1;
    }

    public List<List<Integer>> freeBlocks() {
        List<List<Integer>> out = new ArrayList<>();
        for (Block b : blocks) if (b.free) out.add(List.of(b.start, b.size));
        return out;
    }
}
