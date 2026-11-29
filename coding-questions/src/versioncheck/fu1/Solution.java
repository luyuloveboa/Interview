package versioncheck.fu1;

import java.util.*;
import java.util.function.IntPredicate;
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
        List<int[]> majors = groups(versions, 0, versions.size(), 1);
        int[] major = majors.get(firstTrue(0, majors.size() - 1, g -> checker.isSupported(versions.get(majors.get(g)[1] - 1))));
        List<int[]> minors = groups(versions, major[0], major[1], 2);
        int[] minor = minors.get(firstTrue(0, minors.size() - 1, g -> checker.isSupported(versions.get(minors.get(g)[1] - 1))));
        return versions.get(firstTrue(minor[0], minor[1] - 1, i -> checker.isSupported(versions.get(i))));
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

    /** Smallest i in [lo, hi] with ok(i), given ok is monotonic and ok(hi) is true: ok(hi) is never called. */
    static int firstTrue(int lo, int hi, IntPredicate ok) {
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (ok.test(mid)) hi = mid; else lo = mid + 1;
        }
        return lo;
    }
}
