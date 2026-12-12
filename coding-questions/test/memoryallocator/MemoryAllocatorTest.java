package memoryallocator;

import java.util.*;
import testutil.Check;

public class MemoryAllocatorTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        base();
        fu1();
        fu2();
        randomVsReference();
    }

    interface Alloc { int malloc(int n); boolean free(int a); List<List<Integer>> freeBlocks(); }

    static Alloc base(int size) {
        var m = new memoryallocator.base.MemoryAllocator(size);
        return new Alloc() { public int malloc(int n) { return m.malloc(n); } public boolean free(int a) { return m.free(a); } public List<List<Integer>> freeBlocks() { return m.freeBlocks(); } };
    }

    static Alloc fu1(int size, memoryallocator.fu1.MemoryAllocator.Strategy s) {
        var m = new memoryallocator.fu1.MemoryAllocator(size, s);
        return new Alloc() { public int malloc(int n) { return m.malloc(n); } public boolean free(int a) { return m.free(a); } public List<List<Integer>> freeBlocks() { return m.freeBlocks(); } };
    }

    static Alloc fu2(int size) {
        var m = new memoryallocator.fu2.MemoryAllocator(size);
        return new Alloc() { public int malloc(int n) { return m.malloc(n); } public boolean free(int a) { return m.free(a); } public List<List<Integer>> freeBlocks() { return m.freeBlocks(); } };
    }

    static List<Integer> L(Integer... v) { return List.of(v); }

    static void firstFitCases(String tag, Alloc m) {
        Check.eq(tag + "malloc 3", m.malloc(3), 0);
        Check.eq(tag + "malloc 4", m.malloc(4), 3);
        Check.eq(tag + "malloc 2", m.malloc(2), 7);
        Check.eq(tag + "malloc too big", m.malloc(2), -1);              // only 1 unit left (9)
        Check.eq(tag + "malloc 0", m.malloc(0), -1);
        Check.eq(tag + "malloc negative", m.malloc(-5), -1);
        Check.eq(tag + "free middle", m.free(3), true);
        Check.eq(tag + "double free", m.free(3), false);
        Check.eq(tag + "free not a start", m.free(4), false);
        Check.eq(tag + "free out of range", m.free(99), false);
        Check.eq(tag + "free blocks", m.freeBlocks(), List.of(L(3, 4), L(9, 1)));
        Check.eq(tag + "reuse hole", m.malloc(2), 3);
        Check.eq(tag + "free blocks after split", m.freeBlocks(), List.of(L(5, 2), L(9, 1)));
        Check.eq(tag + "free left of hole", m.free(0), true);
        Check.eq(tag + "free right of hole", m.free(7), true);            // merges 7..9 with 9..10
        Check.eq(tag + "free blocks", m.freeBlocks(), List.of(L(0, 3), L(5, 5)));
        Check.eq(tag + "free last: everything merges", m.free(3), true);
        Check.eq(tag + "one block again", m.freeBlocks(), List.of(L(0, 10)));
        Check.eq(tag + "whole memory", m.malloc(10), 0);
        Check.eq(tag + "full", m.malloc(1), -1);
        Check.eq(tag + "free all", m.free(0), true);
        Check.eq(tag + "empty again", m.freeBlocks(), List.of(L(0, 10)));
    }

    static void base() {
        Check.section("Memory allocator: base (first fit, merge on free)");
        firstFitCases("", base(10));
        Alloc m = base(10);
        m.malloc(2); m.malloc(2); m.malloc(2); m.malloc(2);            // 0, 2, 4, 6
        m.free(2); m.free(6);
        Check.eq("first fit takes lowest hole", m.malloc(1), 2);
        Check.eq("4 skips the 1-unit hole", m.malloc(4), 6);            // holes were [3,1] and [6,4]
        Check.eq("free 0", m.free(0), true);
        Check.eq("fragmentation: 3 free units, split", m.freeBlocks(), List.of(L(0, 2), L(3, 1)));
        Check.eq("so malloc 3 fails", m.malloc(3), -1);
    }

    static void fu1() {
        Check.section("Memory allocator: FU1 (first fit vs best fit)");
        firstFitCases("first fit: ", fu1(10, memoryallocator.fu1.MemoryAllocator.Strategy.FIRST_FIT));
        Alloc b = fu1(20, memoryallocator.fu1.MemoryAllocator.Strategy.BEST_FIT);
        bestFitCases("best fit (list): ", b);
    }

    static void bestFitCases(String tag, Alloc b) {
        // Layout: [0,5) used, [5,10) used, [10,12) used, [12,15) used, [15,20) free
        Check.eq(tag + "a", b.malloc(5), 0);
        Check.eq(tag + "b", b.malloc(5), 5);
        Check.eq(tag + "c", b.malloc(2), 10);
        Check.eq(tag + "d", b.malloc(3), 12);
        Check.eq(tag + "free a (hole of 5 at 0)", b.free(0), true);
        Check.eq(tag + "free c (hole of 2 at 10)", b.free(10), true);
        Check.eq(tag + "holes", b.freeBlocks(), List.of(L(0, 5), L(10, 2), L(15, 5)));
        Check.eq(tag + "2 goes to the exact hole, not the first", b.malloc(2), 10);
        Check.eq(tag + "4: tie between two 5-holes -> lower address", b.malloc(4), 0);
        Check.eq(tag + "1: smallest hole is the 1 left at 4", b.malloc(1), 4);
        Check.eq(tag + "6: nothing fits", b.malloc(6), -1);
        Check.eq(tag + "5 fits at 15", b.malloc(5), 15);
        Check.eq(tag + "full", b.freeBlocks(), List.of());
        Check.eq(tag + "free b, d", b.free(5) && b.free(12), true);
        Check.eq(tag + "not merged across used 10..12", b.freeBlocks(), List.of(L(5, 5), L(12, 3)));
        Check.eq(tag + "free 10 merges three", b.free(10), true);
        Check.eq(tag + "merged", b.freeBlocks(), List.of(L(5, 10)));
        Check.eq(tag + "double free", b.free(10), false);
    }

    static void fu2() {
        Check.section("Memory allocator: FU2 (best fit in O(log n))");
        bestFitCases("best fit (trees): ", fu2(20));
        Alloc m = fu2(1);
        Check.eq("size 1", m.malloc(1), 0);
        Check.eq("size 1 full", m.malloc(1), -1);
        Check.eq("size 1 free", m.free(0), true);
        Alloc big = fu2(1_000_000_000);
        Check.eq("large memory", big.malloc(999_999_999), 0);
        Check.eq("large memory tail", big.malloc(2), -1);
        Check.eq("large memory last unit", big.malloc(1), 999_999_999);
    }

    /** Reference: one boolean per unit. First fit = lowest run of n free units; best fit = smallest maximal free run. */
    static final class Bitmap {
        final boolean[] used;
        final Map<Integer, Integer> live = new HashMap<>();
        Bitmap(int size) { used = new boolean[size]; }
        List<int[]> runs() {
            List<int[]> r = new ArrayList<>();
            for (int i = 0; i < used.length; ) {
                if (used[i]) { i++; continue; }
                int j = i;
                while (j < used.length && !used[j]) j++;
                r.add(new int[]{i, j - i});
                i = j;
            }
            return r;
        }
        int malloc(int n, boolean best) {
            if (n <= 0) return -1;
            int at = -1, bestSize = Integer.MAX_VALUE;
            for (int[] run : runs()) {
                if (run[1] < n) continue;
                if (!best) { at = run[0]; break; }
                if (run[1] < bestSize) { bestSize = run[1]; at = run[0]; }
            }
            if (at < 0) return -1;
            for (int k = at; k < at + n; k++) used[k] = true;
            live.put(at, n);
            return at;
        }
        boolean free(int a) {
            Integer n = live.remove(a);
            if (n == null) return false;
            for (int k = a; k < a + n; k++) used[k] = false;
            return true;
        }
        List<List<Integer>> freeBlocks() {
            List<List<Integer>> out = new ArrayList<>();
            for (int[] r : runs()) out.add(List.of(r[0], r[1]));
            return out;
        }
    }

    static void randomVsReference() {
        Check.section("Memory allocator: random vs bitmap reference");
        Random rnd = new Random(42);
        int[] mismatches = new int[4];
        for (int iter = 0; iter < 300; iter++) {
            int size = 1 + rnd.nextInt(60);
            Bitmap refFirst = new Bitmap(size), refBest = new Bitmap(size);
            Alloc[] impl = {base(size), fu1(size, memoryallocator.fu1.MemoryAllocator.Strategy.FIRST_FIT),
                    fu1(size, memoryallocator.fu1.MemoryAllocator.Strategy.BEST_FIT), fu2(size)};
            boolean[] best = {false, false, true, true};
            for (int step = 0; step < 60; step++) {
                boolean doMalloc = rnd.nextInt(3) > 0;
                int arg = doMalloc ? rnd.nextInt(size / 2 + 2) - 1 : rnd.nextInt(size + 1);
                Object want0 = doMalloc ? (Object) refFirst.malloc(arg, false) : (Object) refFirst.free(arg);
                Object want1 = doMalloc ? (Object) refBest.malloc(arg, true) : (Object) refBest.free(arg);
                for (int k = 0; k < 4; k++) {
                    Object got = doMalloc ? (Object) impl[k].malloc(arg) : (Object) impl[k].free(arg);
                    Object want = best[k] ? want1 : want0;
                    Bitmap ref = best[k] ? refBest : refFirst;
                    if (!got.equals(want) || !impl[k].freeBlocks().equals(ref.freeBlocks())) mismatches[k]++;
                }
            }
        }
        Check.eq("base first fit", mismatches[0], 0);
        Check.eq("FU1 first fit", mismatches[1], 0);
        Check.eq("FU1 best fit", mismatches[2], 0);
        Check.eq("FU2 best fit", mismatches[3], 0);
    }
}
