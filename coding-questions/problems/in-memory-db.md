# Design In-memory Database with Backup

**Company tags:** `Anthropic` `xAI`

An in-memory database: each record is identified by a string `key` and holds `field -> value` pairs; all
keys, fields and values are strings. Missing data reads as `""`, deleting something absent returns `false`.

| Version | Adds |
|---|---|
| base | `setData`, `getData` (missing → `""`), `deleteData` (`true` if deleted, `false` if absent) |
| FU1 | `scanData(key)`, `scanDataByPrefix(key, prefix)`: fields in lexicographic order, formatted `"field(value)"` |
| FU2 | Timestamped versions `xxxAt(..., timestamp)` of every operation; `setDataAtWithTtl`: the field exists during `[timestamp, timestamp + ttl)` |
| FU3 | `backup(timestamp)`: save the state (with remaining TTLs), return the number of non-empty, non-expired records; `restore(timestamp, timestampToRestore)`: restore the latest backup at or before `timestampToRestore`, with TTLs counting again from `timestamp` |

## base: set / get / delete

### Thought process
1. Two-level lookup → `Map<String, Map<String, String>> records` (key → field → value), O(1) per call.
2. `setData`: `computeIfAbsent(key, new HashMap).put(field, value)` (overwrites).
3. `getData`: `""` if the record or field is missing.
4. `deleteData`: `false` if the record is missing or `rec.remove(field) == null`; **when the last field is
   removed, the whole record is removed too**. Storing only non-empty records from the start makes FU3's
   "count non-empty records" trivial.
5. Edge cases (tests "edge"): keys are case-sensitive; deleting twice → second returns `false`; a record that
   became empty can be re-created.

### Example
Test "ex":

| Call | Return | `records` after |
|---|---|---|
| `setData(A, B, E)` | – | `{A: {B: E}}` |
| `setData(A, C, F)` | – | `{A: {B: E, C: F}}` |
| `getData(A, B)` | `"E"` | same |
| `getData(A, D)` | `""` | same |
| `deleteData(A, B)` | `true` | `{A: {C: F}}` |
| `deleteData(A, D)` | `false` | `{A: {C: F}}` |

### Complexity
- Time: O(1) average per operation (plus O(length) for hashing strings).
- Space: O(N), N = total number of stored fields over all records.

## FU1: scan all fields / fields with a prefix, in sorted order

### Thought process
1. Naive: copy the record's fields, filter by `startsWith`, sort: O(F log F) per scan, F = fields in the record.
2. **Key observation:** in sorted order, all fields that start with `prefix` form one contiguous block, and
   that block starts at `prefix` itself (a prefix sorts before every extension of it).
3. Change the inner map to `TreeMap<String, String>` (the one-line `[FU1 CHANGED]`). `scanDataByPrefix` walks
   `rec.tailMap(prefix, true)` and `break`s at the first field that doesn't start with `prefix`.
4. `scanData(key)` = `scanDataByPrefix(key, "")` — every string starts with `""`.
5. Edge cases: missing record → `[]`; an exact match of the prefix is included; ordering is by Java
   `String.compareTo` (UTF-16 code units: uppercase before lowercase, `"B" < "a"`); a prefix that matches
   nothing (e.g. `"A"`, which sorts before `"B"`) visits exactly one entry and stops.

### Example
Test "edge": record `R` = `{b:1, B:2, ab:3, a:4}`; the `TreeMap` order is `B, a, ab, b`.

| Call | `tailMap(prefix, true)` starts at | Walk | Result |
|---|---|---|---|
| `scanData(R)` (prefix `""`) | `B` | B ✓, a ✓, ab ✓, b ✓ | `[B(2), a(4), ab(3), b(1)]` |
| `scanDataByPrefix(R, "a")` | `a` | a ✓, ab ✓, b ✗ → break | `[a(4), ab(3)]` |
| `scanDataByPrefix(R, "ab")` | `ab` | ab ✓, b ✗ → break | `[ab(3)]` |
| `scanDataByPrefix(R, "abc")` | `b` | b ✗ → break | `[]` |
| `scanDataByPrefix(R, "A")` | `B` | B ✗ → break | `[]` |

### Complexity
Let F = fields in the record, m = number of matching fields, p = prefix length.
- Time: set / get / delete O(log F) string comparisons. Scan O(log F + m) entries visited (+1 for the
  breaking entry), each costing O(p) for `startsWith`.
- Space: O(N) for the data (TreeMap nodes); O(m) for the result list.

## FU2: timestamps and TTL

### Thought process
1. Replace the value with `Entry {value, expireAt}`; the field is alive during `[set time, expireAt)`, i.e.
   `aliveAt(t) = t < expireAt`. Fields without TTL use `expireAt = NEVER = Long.MAX_VALUE`.
   `expireAt = (long) timestamp + ttl` — computed in `long` to avoid `int` overflow.
2. **Expiry is just a check**: nothing is ever removed for expiring. The helper `live(key, field, t)` returns the
   entry if `aliveAt(t)`, else `null`, and the scan is FU1's loop plus one `aliveAt` condition. No read can tell
   an expired field from a removed one, so cleaning up would add code without changing any result. **An expired field is identical to a missing one for every
   operation**, so `deleteDataAt` on an expired field returns `false` (example 2, last step).
3. **Overwrite replaces the TTL too**: `setDataAt` over a TTL field makes it permanent, and a new TTL may be
   shorter than the old one.
4. The old API forwards to the new one with a fixed timestamp `NO_TS = 0`. The problem guarantees a test never
   mixes the two APIs, and fields written by the old API never expire, so the fixed time can't change a result.
5. Edge cases: expiry is exclusive (alive at `t + ttl − 1`, gone at `t + ttl`); an expired field can be set again.

### Example
Test "ex2":

| Call | State after (`expireAt`) | Return |
|---|---|---|
| `setDataAt(A, B, C, 1)` | `A: {B: C@∞}` | – |
| `setDataAtWithTtl(X, Y, Z, 2, 15)` | `X: {Y: Z@17}` | – |
| `getDataAt(X, Y, 3)` | 3 < 17 alive | `"Z"` |
| `setDataAtWithTtl(A, D, E, 4, 10)` | `A: {B: C@∞, D: E@14}` | – |
| `scanDataAt(A, 13)` | both alive | `[B(C), D(E)]` |
| `scanDataAt(X, 16)` | 16 < 17 | `[Y(Z)]` |
| `scanDataAt(X, 17)` | Y expired (still stored, skipped) | `[]` |
| `deleteDataAt(X, Y, 20)` | expired = missing | `false` |

Test "ex1" shows the TTL overwrite: `BC` set at 1 with ttl 9 (expires 10), then re-set at 5 with ttl 10
(expires 15); `BD` set at 5 without TTL. Scan at 14 → `[BC(E), BD(F)]`, at 15 → `[BD(F)]`.

### Complexity
Let F = fields in the record, m = fields in the prefix block (alive or expired), N = total stored fields.
- Time: same as FU1 — O(log F) for set / get / delete, O(log F + m) for scans (m counts expired fields too).
- Space: O(N), and N includes every expired field: they are only overwritten or deleted, never cleaned up.

## FU3: backup and restore

### Thought process
1. Backups are looked up by "latest at or before t" → `TreeMap<Integer, snapshot> backups` with
   `floorEntry(timestampToRestore)`.
2. **Store the remaining TTL, not the absolute expiry**: the backup reuses `Entry`, with `expireAt` holding
   `remaining = expireAt − backupTime` (`NEVER` stays `NEVER`). On restore,
   `expireAt = restoreTime + remaining`. E.g. a field set at 1 with TTL 10 (expires at 11), backed up at 5
   (6 left), restored at 10 → now expires at 16.
3. `backup(t)`: for every record, copy only fields alive at `t`; skip records that end up empty; return
   `snap.size()` (= number of non-empty, non-expired records). It does not mutate the live data.
4. `restore(t, t0)`: `records.clear()`, then rebuild from the snapshot, creating **new** `Entry` objects. The
   restore is a full replacement — anything written after the backup disappears. The snapshot is never
   modified, so one backup can be restored many times; all backups are kept, including ones newer than the
   restored one.
5. Edge cases: backup of an empty DB → 0; restore with no backup at or before `t0` → no-op (the problem
   guarantees one exists); restoring at an exact backup time works (`floorEntry` is inclusive).

### Example
Test "ex":

| Call | Live data after (`expireAt`) | Backups | Return |
|---|---|---|---|
| `setDataAtWithTtl(A, B, C, 1, 10)` | `A: {B@11}` | – | – |
| `backup(3)` | same | `3: A{B rem 8}` | 1 |
| `setDataAt(A, D, E, 4)` | `A: {B@11, D@∞}` | | – |
| `backup(5)` | same | `5: A{B rem 6, D rem ∞}` | 1 |
| `deleteDataAt(A, B, 8)` | `A: {D@∞}` | | `true` |
| `backup(9)` | same | `9: A{D rem ∞}` | 1 |
| `restore(10, 7)` | floor(7) = backup 5 → `A: {B@10+6=16, D@∞}` | | – |
| `backup(11)` | same | `11: A{B rem 5, D}` | 1 |
| `scanDataAt(A, 15)` | | | `[B(C), D(E)]` |
| `scanDataAt(A, 16)` | B expired → removed | | `[D(E)]` |

### Complexity
Let N = total stored fields, S = fields in the restored snapshot, F = fields per record, B = number of backups.
- Time: `backup` O(N) (full copy). `restore` O(S log F) (rebuilding TreeMaps) plus O(log B) for `floorEntry`
  (and `records.clear()` of the current data). Other operations unchanged from FU2.
- Space: O(N) live data + O(sum of snapshot sizes) — every backup is a full copy, up to O(B·N).

## Problem errata
- base example's last line shows `{"A": {"c": "F"}}`; it should be uppercase `"C"`.
- FU2 says `deleteDataAt` returns `false` only when the key doesn't exist; it also returns `false` when the
  field doesn't exist or has expired (example 2 is the expired case).
- FU2 example 2's explanation spells the method `setDataAtwithTtl` and the value lowercase `"z"` — typos.
- FU3's example calls the method `setAtWithTtl`; the statement says `setDataAtWithTtl` (the tests use the latter).
- FU3 says the backup saves "the remaining TTL of all records and fields", but TTLs exist only on fields.
- FU3 doesn't say whether backups newer than the restored one remain usable after a restore. The code keeps
  every backup forever and can restore to any of them later.

## Talking points
- Remove empty records eagerly: keeps "count non-empty records" O(1) and avoids ghost keys.
- Sorted map + `tailMap` + early `break` is the standard prefix scan; alternative is a trie per record
  (O(p + m) scans, but more memory and code).
- Expiry by check only vs cleanup: checking `aliveAt` on every read is the simplest correct version, but expired
  data stays in memory. Lazy deletion (remove an expired field when a read meets it) fixes the fields that are
  touched; Redis does that plus a periodic random-sample sweep. An active option
  here: a min-heap of `(expireAt, key, field)` popped at the start of each call (verify it is not stale).
- Relative TTL in backups is the key FU3 insight; storing absolute times would make restored fields expire
  too early (or already be dead).
- Full-copy backups cost O(N) each. If backups are frequent: copy-on-write / persistent data structures
  (path-copying trees) so each backup costs O(changes since the last one); or an operation log + periodic
  snapshots, replaying the log on restore.
- `(long) timestamp + ttl` avoids `int` overflow for huge TTLs.
