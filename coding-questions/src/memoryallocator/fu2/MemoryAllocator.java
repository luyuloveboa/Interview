package memoryallocator.fu2;

import java.util.*;

/**
 * [FU2 CHANGED] Best fit with malloc and free both O(log B), B = number of blocks. Three indexes kept in sync:
 *   freeByAddr: start -> size of every free block (TreeMap: finds the left / right neighbour for merging)
 *   freeBySize: (size, start) of every free block (TreeSet: ceiling((n, -inf)) = smallest block that fits,
 *               lowest address among equal sizes)
 *   used:       start -> size of every live allocation (HashMap: validates free(addr) in O(1))
 * Rule: every change to a free block goes through addFree / removeFree, which update both free indexes.
 */
public class MemoryAllocator {
    private final TreeMap<Integer, Integer> freeByAddr = new TreeMap<>();
    private final TreeSet<long[]> freeBySize = new TreeSet<>(
            (a, b) -> a[0] != b[0] ? Long.compare(a[0], b[0]) : Long.compare(a[1], b[1]));
    private final Map<Integer, Integer> used = new HashMap<>();

    public MemoryAllocator(int size) {
        if (size <= 0) throw new IllegalArgumentException("size must be positive");
        addFree(0, size);
    }

    public int malloc(int n) {
        if (n <= 0) return -1;
        long[] fit = freeBySize.ceiling(new long[]{n, Long.MIN_VALUE});
        if (fit == null) return -1;
        int start = (int) fit[1], size = (int) fit[0];
        removeFree(start, size);
        if (size > n) addFree(start + n, size - n);                  // the tail stays free
        used.put(start, n);
        return start;
    }

    public boolean free(int addr) {
        Integer size = used.remove(addr);
        if (size == null) return false;                               // never allocated, or already freed
        int start = addr, end = addr + size;
        Map.Entry<Integer, Integer> left = freeByAddr.lowerEntry(addr);
        if (left != null && left.getKey() + left.getValue() == start) {   // touches on the left
            removeFree(left.getKey(), left.getValue());
            start = left.getKey();
        }
        Integer rightSize = freeByAddr.get(end);                      // touches on the right
        if (rightSize != null) {
            removeFree(end, rightSize);
            end += rightSize;
        }
        addFree(start, end - start);
        return true;
    }

    private void addFree(int start, int size) {
        freeByAddr.put(start, size);
        freeBySize.add(new long[]{size, start});
    }

    private void removeFree(int start, int size) {
        freeByAddr.remove(start);
        freeBySize.remove(new long[]{size, start});
    }

    public List<List<Integer>> freeBlocks() {
        List<List<Integer>> out = new ArrayList<>();
        for (Map.Entry<Integer, Integer> e : freeByAddr.entrySet()) out.add(List.of(e.getKey(), e.getValue()));
        return out;
    }
}
