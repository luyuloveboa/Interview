package versioncheck.base;

import java.util.*;
import versioncheck.VersionChecker;

public class Solution {
    private final VersionChecker checker;

    public Solution(VersionChecker checker) { this.checker = checker; }

    /**
     * Support is monotonic along the list, and the last version is supported (one is guaranteed), so binary-search
     * for the first supported one. mid < hi always, so the last version is never queried.
     */
    public String findEarliestSupported(List<String> versions) {
        int lo = 0, hi = versions.size() - 1;
        while (lo < hi) {
            int mid = lo + (hi - lo) / 2;
            if (checker.isSupported(versions.get(mid)))
                hi = mid;
            else
                lo = mid + 1;
        }

        return versions.get(lo);
    }
}
