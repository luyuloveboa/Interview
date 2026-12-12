# Cloud Storage System

**Company tags:** `Anthropic`

A flat file store: there are no directories, `/` is just an ordinary character in a name, and every name is one file.
Implement a `CloudStorage` class whose operations grow from add/copy/size, to prefix+suffix search, to per-user
capacity, to compression.

| Version | Adds |
|---|---|
| base | `addFile(name, size)`, `copyFile(from, to)`, `getFileSize(name)` (−1 if missing) |
| FU1 | `findFile(prefix, suffix)`: `"name(size)"` strings, size descending, ties by name ascending |
| FU2 | Users: `addUser(userId, capacity)`, `addFileBy(userId, name, size)` → remaining capacity, `updateCapacity(userId, capacity)` deletes the largest files until it fits; `addFile` belongs to `"admin"` (unlimited); `copyFile` keeps the owner |
| FU3 | `compressFile(userId, name)` → `name.COMPRESSED` at half size; `decompressFile(userId, name.COMPRESSED)` → back to `name` at double size |

## base: add, copy, size

### Thought process
1. Names are flat keys, so a hash map is enough: `Map<String, FileInfo> files`, `FileInfo{name, size}`. No tree of
   directories is needed (`"/dir"` and `"/dir/x"` can both be files).
2. `addFile`: false if the name exists, else put.
3. `copyFile(from, to)`: false if `from` doesn't exist or `to` already exists (including `to == from`); otherwise put
   a new `FileInfo(to, size)`.
4. `getFileSize`: size or −1.
5. Edge cases: size 0 is a real file; names are case-sensitive; any visible ASCII is a valid name; sizes up to 2×10⁹
   fit in an `int`.

### Example
Test `ex`:

| Call | Result | `files` after |
|---|---|---|
| `addFile("/dir1/dir2/file.txt", 10)` | true | {/dir1/dir2/file.txt: 10} |
| `copyFile("/not-existing.file", "/dir1/file.txt")` | false (source missing) | same |
| `copyFile("/dir1/dir2/file.txt", "/dir1/file.txt")` | true | + {/dir1/file.txt: 10} |
| `addFile("/dir1/file.txt", 15)` | false (exists) | same |
| `copyFile("/dir1/file.txt", "/dir1/dir2/file.txt")` | false (target exists) | same |
| `getFileSize("/dir1/file.txt")` | 10 | |
| `getFileSize("/not-existing.file")` | −1 | |

### Complexity
- Time: every operation O(L) average, L = name length (hashing).
- Space: O(N · L), N = number of files.

## FU1: findFile(prefix, suffix)

### Thought process
1. The problem says scanning all files is acceptable. Filter `name.startsWith(prefix) && name.endsWith(suffix)`,
   sort with `BY_SIZE_DESC` (size descending, then `String.compareTo` ascending), and format `name + "(" + size + ")"`.
2. A trie on names would speed up the prefix part, but the suffix condition and the size order still need a filter and
   a sort, so the scan is the right first answer.
3. Edge cases: empty storage → `[]`; ties use plain `String` order, so `"/B" < "/a" < "/b"` (uppercase before
   lowercase); prefix and suffix may overlap (`findFile("/ab", "b")` matches `/ab`); a suffix longer than the name
   never matches; case-sensitive.

### Example
Files `/root/dir/another_dir/file.mp3 (10)`, `/root/file.mp3 (5)`, `/root/music/file.mp3 (7)`, and the copy
`/root/dir/file.mp3 (7)`.

`findFile("/root", ".mp3")`: all 4 match. Sorted: 10 first; the two 7s tie, so by name:
`"/root/dir/file.mp3" < "/root/music/file.mp3"` ('d' < 'm'); then 5. Result:
`[/root/dir/another_dir/file.mp3(10), /root/dir/file.mp3(7), /root/music/file.mp3(7), /root/file.mp3(5)]`.
`findFile("/root", "file.txt")` and `findFile("/dir", "file.mp3")` → `[]`.

### Complexity
- Time: `findFile` O(N · (P + S) + m log m · L), N = files, P/S = prefix/suffix length, m = matches, L = name length
  (string compares in the sort). Other operations unchanged.
- Space: O(m) for the match list and result strings (plus O(N · L) storage).

## FU2: users and capacity

### Thought process
1. **New state:** `FileInfo` gains `owner`. `User{capacity, used, TreeSet<FileInfo> files}` with the set ordered by
   `BY_SIZE_DESC`, so `files.first()` is exactly the file `updateCapacity` must delete next (largest, ties by
   smallest name). `capacity` and `used` are `long`: the sum of many int-sized files can overflow `int`.
2. **Single write path:** every add goes through `put(FileInfo)` and every delete through `remove(name)`. Each one
   updates the global `files` map, the owner's `TreeSet` and `used` together, so they can't drift.
3. **Admin:** `"admin"` is never put in `users`. `users.get(owner) == null` means admin → no capacity checks and no
   per-user set. `addFile` creates files owned by `ADMIN`.
4. **Operations:**
   - `addUser`: false for `"admin"` or an existing id.
   - `addFileBy`: −1 if the user is unknown (including `"admin"`), the name exists, or `size > remaining()`;
     otherwise put and return `remaining()`. Exactly filling the capacity is allowed (remaining 0).
   - `copyFile`: the copy belongs to the **source's owner**, so it must fit in that owner's remaining capacity
     (admin always fits).
   - `updateCapacity`: −1 for unknown users (including `"admin"`) and for a negative capacity (nothing changes;
     otherwise it would delete every file and then crash on `first()`); set the capacity, then
     `while (used > capacity) remove(files.first().name)`; return how many were removed.
5. `findFile` and `getFileSize` are unchanged and see all files (admin and users).

### Example
Test `ex` (user1 capacity 125, user2 capacity 100):

| Call | Result | user1 used / files (TreeSet order) |
|---|---|---|
| `addFileBy(user1, "/dir/file.big", 50)` | 75 | 50: big(50) |
| `addFileBy(user1, "/file.med", 30)` | 45 | 80: big(50), /file.med(30) |
| `addFileBy(user2, "/file.med", 40)` | −1 (name taken) | |
| `copyFile("/file.med", "/dir/another/file.med")` | true (owner user1, 30 ≤ 45) | 110: big, /dir/another/file.med(30), /file.med(30) |
| `copyFile("/file.med", "/dir/another/another/file.med")` | false (30 > 15) | |
| `addFileBy(user1, "/dir/file.small", 10)` | 5 | 120: …, small(10) |
| `addFile("/dir/admin_file", 200)` | true (admin, unlimited) | |
| `addFileBy(user1, "/dir/file.small", 5)` | −1 (exists) | |
| `addFileBy(user1, "/my_folder/file.huge", 100)` | −1 (100 > 5) | |
| `addFileBy(user3, …)` | −1 (no such user) | |
| `updateCapacity(user1, 300)` | 0 | |
| `updateCapacity(user1, 50)` | **2**: remove big(50) → 70 > 50; remove `/dir/another/file.med` (tie at 30, smaller name) → 40 ≤ 50 | 40: /file.med(30), small(10) |
| `updateCapacity(user2, 1000)` | 0 | |

### Complexity
- Time: `addUser` O(1); `addFileBy` and `copyFile` O(L + log f_u), f_u = files of the owner (TreeSet insert, each
  comparison may compare names: O(L)); `updateCapacity` O(r · log f_u · L), r = files removed; `findFile` as in FU1.
- Space: O(N · L + U), U = number of users (each file is referenced from `files` and from one user's TreeSet).

## FU3: compression

### Thought process
1. `compressFile(userId, name)`: −1 if the user is unknown (so admin files can't be compressed), the file is missing,
   the user doesn't own it, or `name + ".COMPRESSED"` already exists (don't overwrite, e.g. a copy took the name).
   Otherwise `remove(name)` + `put(name.COMPRESSED, size / 2)` and return `remaining()`. The new `FileInfo` also keeps
   `originalSize = size`, because `size / 2` loses the low bit for odd sizes. Compression only shrinks, so
   no capacity check is needed.
2. `decompressFile(userId, name)`: −1 for unknown user / missing file / not the owner / name not ending in
   `.COMPRESSED` (the problem guarantees it does). Strip the suffix to get `original`; −1 if `original` exists or the
   file wouldn't fit. The file grows back from `size` to `originalSize`, so the check is
   `f.originalSize - f.size > u.remaining()`. Then
   `remove(name)` + `put(original, originalSize)`. Odd sizes round-trip exactly: 5 → 2 → 5, not 4.
   `copyFile` copies `originalSize` too, so a copy of a compressed file decompresses to the right size.
3. Both reuse `put`/`remove`, so `used` and the TreeSet stay correct automatically.

### Example
Test `ex` (user1 capacity 1000, user2 500):

| Call | Result | user1 used | Why |
|---|---|---|---|
| `addFileBy(user1, "/dir/file.mp4", 500)` | 500 | 500 | |
| `compressFile(user2, "/dir/file.mp4")` | −1 | | not the owner |
| `compressFile(user3, …)` / non-existing file | −1, −1 | | |
| `compressFile(user1, "/dir/file.mp4")` | 750 | 250 | 500 → `/dir/file.mp4.COMPRESSED` (250) |
| `copyFile(".../file.mp4.COMPRESSED", "/file.mp4.COMPRESSED")` | true | 500 | copy owned by user1 |
| `addFileBy(user1, "/dir/file.mp4", 500)` | 0 | 1000 | the original name is free again |
| `decompressFile(user1, "/dir/file.mp4.COMPRESSED")` | −1 | | `/dir/file.mp4` exists |
| `updateCapacity(user1, 2000)` | 0 | 1000 | |
| decompress by user2 / user3 | −1 | | |
| `decompressFile(user1, "/dir/file.mp4.COMPRESSED")` | −1 | | original still exists |
| `decompressFile(user1, "/file.mp4.COMPRESSED")` | 750 | 1250 | `/file.mp4` free, needs 250 ≤ 1000 |

### Complexity
- Time: `compressFile` and `decompressFile` O(L + log f_u · L) (two hash ops, one TreeSet remove and insert, string
  concatenation). Others as in FU2.
- Space: O(L) temporary per call; total O(N · L + U).

## Ambiguities (choices made in the code)
- `"admin"` is not a regular user: `addUser("admin")` returns false; `addFileBy`, `updateCapacity`, `compressFile`,
  `decompressFile` with `"admin"` all return −1 (an int can't express "unlimited remaining"). Admin files can only be
  added with `addFile` and can't be compressed.
- Capacity means total size ≤ capacity; filling it exactly is allowed and leaves 0.
- `compressFile` returns −1 if `name.COMPRESSED` already exists, instead of overwriting.
- `decompressFile` with a name not ending in `.COMPRESSED` returns −1 (the problem guarantees it won't happen).
- The statement spells both `getFilesize` and `getFileSize`; the code uses `getFileSize`.
- Names are case-sensitive; prefix and suffix may overlap.
- FU1 allows sizes up to 2×10⁹; the signatures use `int`, so sizes stay `int` but a user's `used`/`capacity` are
  `long`.

## Talking points
- **Single write path (`put`/`remove`)** keeps three structures (global map, per-user TreeSet, `used`) consistent;
  this is the main design point for FU2/FU3.
- **TreeSet with a total order:** the comparator must break ties by name, otherwise two same-size files compare equal
  and the TreeSet silently drops one. Names are unique, so (size desc, name asc) is a total order.
- **Copy ownership:** the copy counts against the source's owner; that's why the second copy in the FU2 example fails.
- **Odd sizes:** a naive `size / 2` then `* 2` turns 5 into 2 into 4. The code stores `originalSize` in `FileInfo` so
  decompression is exact (tested with 5 → 2 → 5, including a copy of the compressed file).
- **Negative capacity:** rejected with −1 and nothing changes. Without the guard, the loop would delete every file and
  then call `first()` on an empty set (`NoSuchElementException`).
- **Faster findFile:** keep a `TreeMap` of names for prefix ranges (`subMap(prefix, prefix + '￿')`) and filter
  the suffix inside the range; or a trie of names plus a trie of reversed names. Sorting the matches is still needed.
- Compressing a `.COMPRESSED` file again is allowed (`x.COMPRESSED.COMPRESSED`); the problem doesn't forbid it.
