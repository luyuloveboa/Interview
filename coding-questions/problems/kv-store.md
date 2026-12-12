# Design Persistent Key-Value Store

**Company tags:** `OpenAI`

A string-only KV store with `put(key, value)`, `get(key)` (missing key -> `""`), `shutdown()` and `restore()`.
`shutdown()` writes the whole state to a `Medium` as a **custom binary format** (no Java serialization, no JSON);
`restore()` reads it back and **fully replaces** the in-memory data. After `shutdown()`, `get` / `put` must throw.

| Version | Storage |
|---|---|
| base | `Medium` stores one blob (`saveBlob(byte[])` / `getBlob()`, `null` if nothing saved) |
| FU1 | Each file / part holds at most `sizeLimit` bytes: the blob is split into parts on save and joined in order on read |

## base: serialize the map to one blob

### Thought process
1. Naive idea: join entries with separators, e.g. `key=value\n`. Breaks as soon as a key or value contains `=` or
   `\n` (or `:`, `,`, `\0`...), and fixing it needs escaping on write and unescaping on read.
2. Key observation: **length-prefix** every string instead. The reader always knows exactly how many bytes to take,
   so content can be anything and no escaping is needed.
3. Format (all ints big-endian, 4 bytes, written via `ByteBuffer`):
   ```
   [count: int]
   [keyLength: int][key: UTF-8 bytes][valueLength: int][value: UTF-8 bytes]   x count
   ```
   **Lengths are in bytes** (after UTF-8 encoding), not in `String.length()` chars, so Chinese, emoji, empty strings
   and any separator character round-trip exactly.
4. Design of `KVStore`:
   - State: `HashMap<String, String> data`, `boolean closed`, the injected `Medium`.
   - `put` / `get` call `checkOpen()` first, which throws `IllegalStateException` once closed. `get` uses
     `getOrDefault(key, "")`.
   - `shutdown()`: `medium.saveBlob(serialize(data))`, then `closed = true`.
   - `serialize`: `ByteArrayOutputStream`; `writeInt(count)`, then `writeString(key)`, `writeString(value)` per
     entry; `writeString` = `writeInt(bytes.length)` + bytes.
   - `deserialize`: `ByteBuffer.wrap(blob)`; read `count`, then `count` times `readString` (key) and `readString`
     (value). `readString` reads the length, allocates `byte[len]`, `in.get(b)`.
   - `restore()`: `data.clear()` first (full replace: unsaved puts disappear), then if the blob is non-null and
     non-empty, `putAll(deserialize(blob))`. A null blob (nothing ever saved) gives an empty store.
5. Edge cases: empty key / empty value (length 0), overwritten key (only the latest value is in the map), restore
   with nothing saved, 10^4 keys / 10^6 chars (tested).

### Example
`put("a", "1"); put("中", "x"); shutdown()` (verified by running the code; `"中"` is 3 UTF-8 bytes `E4 B8 AD`):

| Bytes | Meaning |
|---|---|
| `00 00 00 02` | count = 2 |
| `00 00 00 01` `61` | key length 1, `"a"` |
| `00 00 00 01` `31` | value length 1, `"1"` |
| `00 00 00 03` `E4 B8 AD` | key length **3** (bytes, not 1 char), `"中"` |
| `00 00 00 01` `78` | value length 1, `"x"` |

Total 26 bytes. (Entry order is the `HashMap` iteration order; it does not matter for correctness.)

Then, as in the problem example: a new `KVStore s2` on the same medium is empty; `s2.put("key4", ...)`;
`s2.restore()` -> `data` cleared, blob read back: `count = 2`, read 1 byte -> `"a"`, 1 byte -> `"1"`, 3 bytes ->
`"中"`, 1 byte -> `"x"`. Now `get("中") = "x"` and `get("key4") = ""` (discarded). On the old store `s1`,
`get` throws `IllegalStateException`.

### Complexity
Let `n` = number of entries, `B` = total UTF-8 bytes of all keys and values.
- Time: `put` / `get` O(1) average (`HashMap`, plus hashing the key); `shutdown` O(n + B); `restore` O(n + B).
- Space: O(n + B) for the map; `shutdown` / `restore` use an extra O(n + B) blob (`4 + 8n + B` bytes) plus the
  medium's defensive copy (`InMemoryMedium` clones on save and on read).

## FU1: each part is at most `sizeLimit` bytes

### Thought process
1. What changes is only **where the bytes live**, not their format. So the split belongs in the storage layer.
2. `fu1.InMemoryMedium(sizeLimit)` (the problem allows changing it):
   - `saveBlob(data)`: loop `i = 0, sizeLimit, 2*sizeLimit, ...` and store
     `Arrays.copyOfRange(data, i, min(len, i + sizeLimit))` into a fresh `List<byte[]>`, then replace `parts` as a
     whole (so a smaller second save does not leave stale parts behind).
   - `getBlob()`: `null` if never saved; otherwise concatenate the parts in order into a `ByteArrayOutputStream`.
   - `partSizes()`: test helper exposing each part's length.
3. **`KVStore` is not changed at all** (the fu1 copy is identical to base): it still writes and reads one logical
   byte stream. Good separation of concerns: format vs. physical storage.
4. Edge cases: `sizeLimit = 1` (one part per byte) and `sizeLimit` larger than the blob (one part) are tested; an
   empty store serializes to the 4-byte header `00 00 00 00`, which is one part and restores to an empty map.
   Parts can split in the middle of an int or a multi-byte UTF-8 character; that is fine because they are joined
   back before decoding.

### Example
Same store as above (26 bytes), `sizeLimit = 8` (verified by running):

| Part | Bytes |
|---|---|
| 0 | `00 00 00 02 00 00 00 01` |
| 1 | `61 00 00 00 01 31 00 00` |
| 2 | `00 03 E4 B8 AD 00 00 00` |
| 3 | `01 78` |

`partSizes() = [8, 8, 8, 2]`. Note part 1 ends in the middle of the length int of `"中"`, and parts 2/3 split the
length int of `"x"`. `getBlob()` concatenates the four parts back to the same 26 bytes, and `restore` decodes them as in
base. A later `shutdown` of a store holding just `x -> y` (4 + 4+1 + 4+1 = 14 bytes) replaces all four parts with
parts `[8, 6]`.

### Complexity
Let `P = ceil(blobSize / sizeLimit)` = number of parts.
- Time: `saveBlob` and `getBlob` are O(blobSize) (each byte copied once; P list operations); `shutdown` / `restore`
  stay O(n + B). `put` / `get` unchanged, O(1) average.
- Space: O(blobSize + P) for the stored parts, plus O(blobSize) temporary for the joined blob on read.

## Talking points
- Why not separators: keys and values may contain any character; separators need escaping, a length prefix is
  simpler and faster to parse.
- Byte lengths vs char lengths: `"中".length() == 1` but it is 3 UTF-8 bytes; `"😀".length() == 2` (surrogate pair)
  but 4 bytes. Always encode first, then measure.
- To save space, encode lengths as **varints** (1 byte for lengths < 128) instead of fixed 4-byte ints.
- Real files: name parts `part-0000`, `part-0001`, ... so order is recoverable, or write a **manifest** (number of
  parts, total length, checksum) so a missing or corrupt part is detected on read. Write new parts first and swap the
  manifest last for atomic replacement (a crash mid-save keeps the old snapshot).
- Robustness extensions: a magic number + version byte at the start of the blob, a CRC per part, validating that
  `count` and lengths do not exceed the remaining bytes before allocating.
- `restore()` also reopens the store (`closed = false`): after `shutdown()` then `restore()`, `get` / `put` work again
  (tested). `fu1.InMemoryMedium` rejects `sizeLimit <= 0` in its constructor, since a step of 0 would loop forever.
- Tests: the problem examples for both versions, Unicode / empty strings / separators, restore as a full replace,
  several `sizeLimit` values (1, 3, 7, 64, 10^6), and 500 random maps (alphabet with `:`, `,`, `|`, `\n`, `\0`,
  `é`, `中`, emoji) round-tripped through both versions.
