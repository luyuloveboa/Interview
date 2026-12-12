# Find Duplicate Files

**Company tags:** `Anthropic` `Harvey` `ElevenLabs`

Walk a simulated file system starting at `/` and return every group of files whose contents are
byte-for-byte identical (each group has at least 2 files). File contents are only reachable through
`openStream(path)`, which returns a binary stream. Files can be up to 10⁹ bytes, there are up to 10⁶ files,
and you may assume the standard hash function has no collisions.

| Version | Requirement | Method |
|---|---|---|
| base | Return all groups of duplicate files | `findDuplicateFiles()` |
| FU1 | Each `read` may request at most `limit` bytes; never load a big file into memory | `findDuplicateFiles(int limit)` |

`FileSystem` (`src/duplicatefiles/FileSystem.java`) is the simulated file system with the API from the
problem (`listFiles`, `isDirectory`, `getFileSize`, `openStream`). It also records `bytesRead`,
`largestReadRequest` (the most bytes a single `read` asked for) and `streamsOpened`; the tests use these
counters to check the `limit` and the amount of I/O.

## base: return all groups of duplicate files

### Thought process
1. **Naive:** read every file fully, use the content (or its hash) as a map key. Correct, but it reads all
   10⁶ files even when most of them obviously cannot match, and keeping whole contents as keys would need
   up to 10⁹ bytes per file in memory.
2. **Key observation:** two files with different sizes can never be duplicates, and `getFileSize` costs
   nothing compared with reading content. So group by size first; a size bucket with a single file is
   dropped without ever opening the file.
3. **Algorithm** (`base/DuplicateFileFinder`):
   - `groupBySize()` – iterative DFS with a `Deque<String>` stack starting at `"/"` (no recursion, so a very
     deep tree cannot overflow the call stack). For each entry of `listFiles(dir)`: build the full path with
     `join`, push directories, and put files into `Map<Integer, List<String>> bySize`.
   - `findDuplicateFiles()` – for every size bucket with ≥ 2 files, compute `hash(path)` for each file and
     group them in a `Map<String, List<String>> byHash`; every hash group with ≥ 2 paths goes into the result.
   - `hash(path)` – SHA-256 streamed through a fixed 8 KB buffer (`in.read(buf, 0, buf.length)` in a loop,
     `md.update(buf, 0, n)`), returned as hex. Memory per file is O(1), regardless of the file size.
4. **Edge cases:**
   - `listFiles` may return names or full paths (the problem does not say); `join` handles both (a name
     starting with `/` is used as is; `/` + name at the root; otherwise `dir + "/" + name`).
   - `read` may return fewer bytes than requested, so the loop updates the digest with the actual `n`.
   - Empty files: all have size 0 and the same hash, so they are grouped together.
   - 5000-level deep tree: handled by the explicit stack (a test checks this).

### Example
Files (test `ex`): `/a/x.txt = "hello world"`, `/c/y.txt = "hello world"`, `/b/z.txt = "unique content"`.

DFS (`listFiles` of the simulator returns names in sorted order; the stack pops the last pushed first):

| Step | Pop | Action | Stack after | `bySize` after |
|---|---|---|---|---|
| 1 | `/` | children `a, b, c` are dirs → push | `[/a, /b, /c]` (top `/c`) | `{}` |
| 2 | `/c` | `y.txt`, size 11 | `[/a, /b]` | `{11: [/c/y.txt]}` |
| 3 | `/b` | `z.txt`, size 14 | `[/a]` | `{11: [/c/y.txt], 14: [/b/z.txt]}` |
| 4 | `/a` | `x.txt`, size 11 | `[]` | `{11: [/c/y.txt, /a/x.txt], 14: [/b/z.txt]}` |

- Bucket 14 has one file → skipped, `/b/z.txt` is never opened.
- Bucket 11: both files hash to `SHA-256("hello world")` → `byHash = {b94d27…: [/c/y.txt, /a/x.txt]}`.

Result: `[[/c/y.txt, /a/x.txt]]` (the tests normalize order). `streamsOpened = 2`.

### Complexity
Let N = number of files, D = number of directories, L = average path length, and B = total bytes of
the files that share their size with at least one other file.
- Time: O((N + D)·L) for the walk and building paths + O(B) for hashing. Worst case (all sizes equal) B is
  the total size of all files.
- Space: O(N·L) for the `bySize` / `byHash` maps and the result, O(D·L) for the stack, and an 8 KB buffer
  plus a 32-byte digest per hash — file contents are never held in memory.

## FU1: every `read` asks for at most `limit` bytes

### Thought process
1. Base already streams, so the only hard requirement is `len ≤ limit` on every `read`. But the follow-up is
   really about I/O: with 10⁹-byte files, fully hashing every same-size file is expensive. Most different
   files already differ near the start.
2. **Three rounds of filtering; each round is more expensive, and fewer files take part:**
   1. Group by size (no reads at all) – same `groupBySize()` as base.
   2. Group by the hash of the **first chunk** (at most `limit` bytes): `groupBy(files, p -> hash(p, limit, limit))`.
      Most different files split here after reading very little.
   3. Only groups that still collide: hash the **whole file** `groupBy(samePrefix, p -> hash(p, size, limit))`.
      If `size <= limit`, the first chunk already was the whole file, so the prefix group is a final answer and
      the file is not read again.
3. Code changes (`fu1/DuplicateFileFinder`):
   - `groupBy(paths, keyFn)` – new helper: buckets paths by key and keeps only buckets with ≥ 2 paths.
   - `hash(path, maxBytes, limit)` – hashes only the first `maxBytes` bytes. Buffer size is
     `min(limit, 1 MB)`, each read asks for `min(buf.length, left)` bytes, so no request exceeds `limit`, and
     a huge `limit` does not allocate a huge buffer.
4. **Edge cases:** `limit = 1` works (one byte per read); `limit` bigger than every file → each file is read
   once (test "files that fit in one chunk are read only once": 3 opens for 3 files); short reads are handled
   by subtracting the actual `n` from `left`.

### Example
Test "same first chunk, different tail", `limit = 4`:
`/a = "prefix-AAAA"`, `/b = "prefix-BBBB"`, `/c = "prefix-AAAA"` (all 11 bytes).

| Round | Groups in | Key read per file | Groups out (≥ 2) | Bytes read |
|---|---|---|---|---|
| 1. size | all files | – | `{11: [a, b, c]}` | 0 |
| 2. first chunk | `[a, b, c]` | `"pref"` (one read of 4) | `[[a, b, c]]` (all equal) | 3 × 4 = 12 |
| 3. whole file (11 > 4) | `[a, b, c]` | reads of 4, 4, 3 bytes | `[[a, c]]` (`b`'s tail differs) | 3 × 11 = 33 |

Result `[[/a, /c]]`; `largestReadRequest = 4`, `bytesRead = 45`. Note round 3 reopens the file and
re-reads the first chunk.

Contrast, test "different first chunk": `/a = "AAAA" + 1000×"x"`, `/b = "BBBB" + 1000×"x"`, `limit = 4`.
Round 2 keys differ (`"AAAA"` vs `"BBBB"`), so no group survives and only 8 bytes are read in total, not 2008.

### Complexity
Let N, D, L as in base; k = number of files in size buckets of ≥ 2; B' = total size of files that survive
round 2 and are larger than `limit`.
- Time: O((N + D)·L) walk + O(k·min(limit, size)) for round 2 + O(B') for round 3. Worst case (all files
  identical and large) it is O(total bytes + k·limit), i.e. about one extra chunk per file over base; typical
  case is far less than base because round 2 eliminates most candidates.
- Number of `read` calls per file: ⌈bytes read / min(limit, 1 MB)⌉.
- Space: O(N·L) for the maps, O(D·L) stack, plus a `min(limit, 1 MB)` buffer — independent of file sizes.

## Talking points
- Cheap filters first: size (metadata) → first-chunk hash → full hash. Each stage reads more but on fewer files.
- `listFiles` returning names vs full paths is unspecified; `join` handles both.
- `read` can return fewer bytes than requested: always loop and use the returned `n`.
- If hash collisions cannot be assumed away: for files with equal hashes, compare the bytes chunk by chunk
  (two streams side by side) to confirm they really are equal.
- Round 3 re-reads the first chunk; one could keep the stream open after round 2 and continue the same
  digest (`MessageDigest.clone()`), at the cost of many open file handles.
- Alternatives for the middle filter: hash a chunk from the end or a few sampled offsets (files with the same
  header, e.g. same file format, often differ later).
- 10⁶ files: paths and sizes fit in memory. If much larger, write `(size, path)` to disk and use an external
  sort, then process one size group at a time.
- Parallelism: hashing different files is independent, so it can use a thread pool (I/O bound).
- Symlinks / cycles are not in the simulator; in a real FS track visited inodes to avoid loops and hard-link
  double counting.
