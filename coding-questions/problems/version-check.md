# Dependency Version Check

**Company tags:** `OpenAI`

You get a list of version strings `"MAJOR.MINOR.PATCH"` sorted in ascending (release) order and a provided API
`VersionChecker.isSupported(version)`. Return the **earliest** version that supports a feature while calling
`isSupported` as few times as possible. At least one version is guaranteed to be supported.

| Version | Monotonicity of "supported" |
|---|---|
| base | Global: once a version is supported, every later version is supported too. |
| FU1 | Hierarchical: if some MAJOR group has a supported version, every later MAJOR group has one too; the same holds for MINOR groups inside a MAJOR, and PATCH versions inside a MINOR group are monotonic. The list as a whole need **not** be monotonic. |

## base: global monotonicity

### Thought process
1. **Naive:** scan from the front and return the first supported version: up to n calls. The cost we minimize is
   the number of `isSupported` calls, so this is the thing to beat.
2. **Observation:** the predicate `i -> isSupported(versions[i])` is `false…false true…true` along the list, so
   the answer is the first `true`: a textbook binary search.
3. **Second observation:** at least one version is supported and support never stops, so the **last version is
   always supported**. We never have to ask about it: search `[0, n-1]` with the invariant "`versions[hi]` is supported".
4. **Algorithm:** `Solution.findEarliestSupported` binary-searches with `lo = 0, hi = n - 1`.
   It loops while `lo < hi`: `mid = lo + (hi - lo) / 2`; if `isSupported(versions.get(mid))` then `hi = mid`, else
   `lo = mid + 1`; return `versions.get(lo)`. Because `mid < hi` always, `versions[hi]` is never asked (the tests check this by throwing if the last
   version is queried).
5. **Edge cases:** a single version means `lo == hi` immediately, so 0 calls. Version strings are never parsed in base,
   so numbers of any size are fine.

### Example
`["101.1.2", "101.1.3", "101.2.1", "102.0.1", "103.3.2", "103.3.3"]`, supported from `103.3.2` (index 4).

| lo | hi | mid | asks | answer | update |
|---|---|---|---|---|---|
| 0 | 5 | 2 | `101.2.1` | false | lo = 3 |
| 3 | 5 | 4 | `103.3.2` | true | hi = 4 |
| 3 | 4 | 3 | `102.0.1` | false | lo = 4 |
| 4 | 4 | – | – | – | stop |

Result: `103.3.2` in **3 calls** (= ⌈log₂ 6⌉). Index 5 (`103.3.3`) was never asked.

### Complexity
- Time: O(log n) iterations and at most ⌈log₂ n⌉ `isSupported` calls, n = number of versions.
- Space: O(1) extra.

## FU1: hierarchical monotonicity

### Thought process
1. **Why base breaks:** only "this *group* has a supported version" is monotonic, not individual versions. Example:
   `[1.0.0, 1.0.1, 1.1.0, 1.1.1, 1.1.2]` with `{1.0.1, 1.1.2}` supported is a valid FU1 input (minor 1.0 has support,
   so minor 1.1 must too, and it does). Base asks `1.1.0` (false) and `1.1.1` (false), and returns `1.1.2`: **wrong**,
   the answer is `1.0.1`.
2. **Key observation:** inside a MINOR group the patches are monotonic, so "the MINOR group has a supported version"
   ⇔ "its **last** version is supported". One level up: "a MAJOR group has support" ⇔ its last MINOR group has support
   ⇔ the last version of the MAJOR group is supported. So a single call on a group's last version answers the
   group-level question, and that question is monotonic across groups.
3. **Algorithm** (`fu1.Solution.findEarliestSupported`):
   - `groups(versions, 0, n, 1)` splits the list into runs that share the first 1 number (MAJOR groups). Each group is
     an `int[]{start, end}` (end exclusive). The list is sorted, so each MAJOR is one contiguous run.
   - The same binary search over the group indices, with predicate "last version of group g is supported"
     (`versions.get(gs.get(g)[1] - 1)`) finds the first MAJOR group with support; narrow `[from, to)` to it.
   - The MINOR level is the same step with `parts = 2` inside `[from, to)`, so both levels are one loop:
     `for (parts = 1; parts <= 2; parts++) { gs = groups(versions, from, to, parts); pick g; from = g[0]; to = g[1]; }`.
   - Inside the final MINOR group, the same binary search with `lo = from, hi = to - 1` on the versions finds the first
     supported patch.
4. **The last group at every level is never queried:** support carries forward, so the last MAJOR group has support,
   the chosen MAJOR's own last MINOR group has support, and the chosen MINOR group's last version is supported. Each
   binary search keeps the "`hi` is supported" invariant for free.
5. **Grouping by string prefix, not by numeric comparison:** `prefix(v, parts)` returns the text before the
   `parts`-th dot (`"103.3.2"` → `"103"` for 1, `"103.3"` for 2). `"1.10"` and `"1.1"` are different groups; comparing
   characters as numbers is a classic bug (tested by "multi-digit numbers group correctly").
6. **Edge cases:** a single version has one group per level, so 0 calls. A MAJOR with one MINOR group or a MINOR
   with one patch costs 0 calls at that level.

### Example
`[1.0.0, 1.0.1, 1.1.0, 1.1.1, 2.0.0, 2.0.1, 2.1.0, 3.0.0]`, supported = `{1.1.1, 2.0.1, 2.1.0, 3.0.0}`
(minor 1.0 has no support, so the list is not globally monotonic).

MAJOR groups: `g0 = "1"` [0,4), `g1 = "2"` [4,7), `g2 = "3"` [7,8).

| level | lo | hi | mid | asks (last of group / version) | answer | update |
|---|---|---|---|---|---|---|
| MAJOR | 0 | 2 | 1 | `2.1.0` | true | hi = 1 |
| MAJOR | 0 | 1 | 0 | `1.1.1` | true | hi = 0 → MAJOR "1" = [0,4) |
| MINOR | 0 | 1 | 0 | `1.0.1` (last of "1.0" = [0,2)) | false | lo = 1 → MINOR "1.1" = [2,4) |
| PATCH | 2 | 3 | 2 | `1.1.0` | false | lo = 3 |

Result: `versions[3] = 1.1.1` in **4 calls**. The last MAJOR group (`3.0.0`), the last MINOR group of MAJOR "1"
and the last patch of MINOR "1.1" were never asked at their own level. (Verified by running the code.)

### Complexity
- Calls: at most ⌈log₂ A⌉ + ⌈log₂ B⌉ + ⌈log₂ C⌉, where A = number of MAJOR groups, B = number of MINOR groups in
  the chosen MAJOR, C = number of versions in the chosen MINOR group. This is O(log n) and ≤ 3⌈log₂ n⌉.
- Time: O(n · L) for building the groups, n = number of versions, L = max version string length (`groups` computes
  `prefix` for every version in the range, MAJOR level over all n, MINOR level over one MAJOR's range). The binary
  searches add O(log n).
- Space: O(n) for the group lists (`List<int[]>`, worst case one group per version) plus O(L) temporary strings.

## Talking points
- **The metric is API calls**, not CPU. Building groups is O(n) local work and costs zero calls, which is why the
  linear grouping pass is acceptable. If asked, the group boundaries could also be found by binary search on the
  prefix (the list is sorted) to make local work O(log n · L) as well.
- **"Never ask about the last one"** saves exactly one call per level; explain the invariant "`hi` is always supported"
  rather than relying on `lo <= hi` searches that may probe `hi`.
- **Group-level predicate trick:** "a group has support ⇔ its last element is supported" turns a non-monotonic
  sequence into three monotonic ones. This is the whole idea of FU1; say it out loud.
- Use `lo + (hi - lo) / 2` to avoid overflow; group by string prefix, never by comparing digits character-by-character.
- If the checker is expensive/remote, cache answers in a `Map<String, Boolean>` (not needed here: no version is
  asked twice).
