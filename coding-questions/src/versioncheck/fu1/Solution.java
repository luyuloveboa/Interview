package versioncheck.fu1;

import java.util.*;
import versioncheck.VersionChecker;

public class Solution {
    private final VersionChecker checker;

    public Solution(VersionChecker checker) { this.checker = checker; }

    /**
     * [FU1 CHANGED] Only "this group has a supported version" is monotonic, at each level. Within a minor group
     * the patches are monotonic, so a minor group has support iff its LAST version does; the same goes up a
     * level for major groups. So: binary-search the major groups by their last version, then the minor groups
     * of that major the same way, then the versions of that minor. The last group at every level is known to
     * have support (one version is supported, and support carries forward), so it is never queried.
     */
    public String findEarliestSupported(List<String> versions) {
        int from = 0, to = versions.size();
        for (int parts = 1; parts <= 2; parts++) {                   // narrow to one major group, then one minor group
            List<int[]> gs = groups(versions, from, to, parts);
            int lo = 0, hi = gs.size() - 1;
            while (lo < hi) {
                int mid = lo + (hi - lo) / 2;
                if (checker.isSupported(versions.get(gs.get(mid)[1] - 1)))   // group has support iff its last version does
                    hi = mid;
                else
                    lo = mid + 1;
            }
            from = gs.get(lo)[0];
            to = gs.get(lo)[1];
        }

        int lo = from, hi = to - 1;                                  // patches inside the chosen minor group
        while (lo < hi) {
            int mid = lo + (hi - lo) / 2;
            if (checker.isSupported(versions.get(mid)))
                hi = mid;
            else
                lo = mid + 1;
        }

        return versions.get(lo);
    }

    /** [FU1 NEW] Split [from, to) into runs of versions sharing their first `parts` numbers: {start, end}. */
    public static List<int[]> groups(List<String> versions, int from, int to, int parts) {
        List<int[]> res = new ArrayList<>();
        for (int i = from; i < to; i++) {
            if (i == from || !prefix(versions.get(i), parts).equals(prefix(versions.get(i - 1), parts))) res.add(new int[]{i, i + 1});
            else res.get(res.size() - 1)[1] = i + 1;
        }
        return res;
    }

    /** [FU1 NEW] "103.3.2" with parts 1 -> "103", with parts 2 -> "103.3". */
    static String prefix(String v, int parts) {
        int idx = -1;
        for (int k = 0; k < parts; k++) idx = v.indexOf('.', idx + 1);
        return v.substring(0, idx);
    }
}
