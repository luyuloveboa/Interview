package versioncheck.base;

import java.util.*;
import java.util.function.IntPredicate;
import versioncheck.VersionChecker;

public class Solution {
    private final VersionChecker checker;

    public Solution(VersionChecker checker) { this.checker = checker; }

    /** Support is monotonic along the list, and the last version is supported (one is guaranteed). */
    public String findEarliestSupported(List<String> versions) {
        return versions.get(firstTrue(0, versions.size() - 1, i -> checker.isSupported(versions.get(i))));
    }

    /** Smallest i in [lo, hi] with ok(i), given ok is monotonic and ok(hi) is true: ok(hi) is never called. */
    static int firstTrue(int lo, int hi, IntPredicate ok) {
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (ok.test(mid)) hi = mid; else lo = mid + 1;
        }
        return lo;
    }
}
