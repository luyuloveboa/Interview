# Design Durable Function Call Cache

**Company tags:** `Anthropic`

Wrap function calls in an LRU cache (memoization): a call with the same inputs returns the cached result
instead of running the function again. Arguments and return values are JSON-serializable, and `func_name`
uniquely identifies a function. The original problem is in Python (`*args, **kwargs`); this is the Java
version: `callFunc(CachedFunction func, List<Object> args, Map<String, Object> kwargs)`.

| Version | Requirement | Class |
|---|---|---|
| base | Implement `createCacheKey(funcName, args, kwargs)`: deterministic, hashable, independent of kwargs order | `FunctionCallCache` |
| FU1 | Durability: on every access append one JSON line to `file_path`; after a restart replay the log to restore cached values **and** LRU order | `DurableFunctionCallCache` |

Shared helpers (in `src/memocache/`):
- `CachedFunction`: the function being cached; `name()` is the problem's `func_name`.
- `InMemoryFileSystem`: simulated durable storage with `appendLine` / `readLines`, shared across cache objects
  (it "outlives" a restart).
- `Json`: a tiny JSON implementation. Java has no built-in JSON; if the interview environment has Jackson / Gson,
  just use the library (Jackson with `ORDER_MAP_ENTRIES_BY_KEYS` gives the same canonical form).

## base: `createCacheKey`

### Thought process
1. Naive keys and why they fail:
   - `funcName + "," + join(args) + ...`: `f("a,b")` and `f("a", "b")` collide; `"1"` and `1` collide.
   - `args.toString() + kwargs.toString()`: depends on map iteration order, so `f(page=1, limit=10)` and
     `f(limit=10, page=1)` miss each other.
   - Using the `List`/`Map` objects themselves as `HashMap` keys: mutable, and the caller can change them later.
2. **Key observation:** a canonical serialization is exactly what's needed — same value ⇒ same text, different
   value ⇒ different text. JSON with sorted map keys gives that.
3. Design: key = `Json.stringify(Arrays.asList(funcName, args, kwargs))`.
   - `Json.stringify` sorts map keys **at every level** (via a `TreeMap`), so kwargs order and the order of
     maps nested inside args don't matter.
   - JSON keeps types apart (`"1"` vs `1`), escapes separators inside strings, and the 3-element list keeps
     args and kwargs apart, so `f("a", page=1)` ≠ `f("a", 1)`.
   - The result is a `String`: immutable and hashable, a safe `HashMap` key.
4. The provided wrapper `callFunc`: build the key; if `cache.containsKey(key)` return `cache.get(key)` (the
   `get` also marks it most recently used); otherwise call the function and `put` the result.
   The LRU is a `LinkedHashMap(16, 0.75f, accessOrder = true)` with `removeEldestEntry` returning
   `size() > capacity`.
5. Edge cases: a `null` result is cached too (`containsKey`, not `get(key) != null`); list order matters;
   different function names give different keys; capacity 1 works.

### Example
Test "ex", capacity 2, `search(query, **kwargs)` returns `{"query": query, **kwargs}`.
Key of `search("book", page=1, limit=10)` = `["search",["book"],{"limit":10,"page":1}]` — the same text for
`limit=10, page=1`.

| Call | Key (short) | Hit? | Real calls | LRU order after (LRU → MRU) |
|---|---|---|---|---|
| `search("book", page=1, limit=10)` | book | miss | 1 | book |
| `search("book", limit=10, page=1)` | book (same text) | hit | 1 | book |
| `search("movie", page=1, limit=10)` | movie | miss | 2 | book, movie |
| `search("music", page=1, limit=10)` | music | miss → evict book | 3 | movie, music |
| `search("book", page=1, limit=10)` | book | miss → evict movie | 4 | music, book |

### Complexity
Let C = capacity, K = length of the serialized key, V = size of a result, and m = number of entries in a map
being serialized.
- Time per `callFunc`: O(K + Σ m log m) to build the key (each map is sorted through a `TreeMap`), O(K) to hash
  it, O(1) for the LRU operations; plus the function call on a miss.
- Space: O(C·(K + V)) for the cache; O(K) temporary for building a key.

## FU1: durable cache with an append-only log

### Thought process
1. Naive durability: after every call, rewrite the whole cache to the file. Every access then costs
   O(C·(K + V)) — the problem forbids rewriting the whole cache each time.
2. **Key observation:** the LRU state is fully determined by the sequence of accesses. So log the accesses
   (write-ahead / append-only log), and rebuild the state by replaying them.
3. Write path (`callFunc` → `persist`): on **every access, hits and misses alike**, append one line
   `{"key": <key>, "value": <result>}`. The key is already canonical JSON, so it is embedded as is; the value is
   `Json.stringify(result)`. Cost depends only on this record, not on the cache size. Hits must be logged
   too, otherwise the LRU order after a restart would be wrong.
4. Restore (`restore()`, called by the constructor): `cache.clear()`, then replay lines oldest → newest.
   For each line: `Json.parse`; skip it unless it is a map with both `"key"` and `"value"`; re-stringify the key
   (same canonical text as `createCacheKey`); `cache.put(key, value)`. In an access-order map a `put` of an
   existing key counts as an access, so it also moves the key to the most-recently-used position. The last occurrence of a key decides both its value and its position, and
   the LRU map evicts automatically when the size exceeds the capacity (so replaying with a smaller capacity
   than when written also works).
5. Corruption: lines that fail to parse (a write torn by a crash) throw `IllegalArgumentException`, which is
   caught; the line is skipped and the replay continues (corrupted lines anywhere are tolerated).
6. `file_path` empty / `null`, or `file_system == null` → `durable()` is false: a plain in-memory cache, nothing
   is written. A restored cache keeps appending to the same file, and calling `restore()` again is idempotent.

### Example
Test "ex" for FU1, capacity 2, file `cache.log`:

| # | Call | Hit? | Real calls | LRU (LRU → MRU) | Line appended |
|---|---|---|---|---|---|
| 1 | book | miss | 1 | book | `{"key":["search",["book"],{"limit":10,"page":1}],"value":{"limit":10,"page":1,"query":"book"}}` |
| 2 | movie | miss | 2 | book, movie | movie record |
| 3 | book (kwargs reordered) | hit | 2 | movie, book | book record |
| 4 | music | miss → evict movie | 3 | book, music | music record |
| – | (crash leaves a torn line `{"key":["broken"`) | | | | |

Restart: `new DurableFunctionCallCache(2, "cache.log", fs)` replays the 5 lines:

| Line | Action | LRU after |
|---|---|---|
| book | put | book |
| movie | put | book, movie |
| book | remove + put | movie, book |
| music | put → size 3 > 2, evict movie | book, music |
| `{"key":["broken"` | parse fails → skipped | book, music |

Then `book` → hit, `music` → hit, `movie` → miss (it had been evicted before the restart): 1 real call.
A cache on another path (`not_exists.log`) starts empty: all three calls miss.

### Complexity
Let C, K, V as in base; N = number of lines in the log; L = total log size in characters.
- Time: `callFunc` O(K + V) more than base (serialize the value, append one line) — independent of C.
  `restore` O(L) (parse + re-stringify every line, O(1) LRU work per line).
- Space: O(C·(K + V)) in memory; the log on disk is O(L) and grows forever without compaction.
  `readLines` copies the whole file, so restore temporarily needs O(L) memory (streaming the file would be O(K + V)).

## Talking points
- Canonical serialization is the whole trick of the base version: sorted keys, typed values, explicit structure.
  Mention unhashable/unserializable args (objects, functions, NaN) — they need a custom encoder or must bypass the cache.
- Restored values are parsed JSON, so their Java types may differ from the original (e.g. a `Long` that fits in
  an `int` comes back as `Integer`, `Map` comes back as `LinkedHashMap`). Equal as JSON, not necessarily `equals`.
- The log grows forever. Compaction: periodically write the current cache (at most C entries, in LRU order) to a
  new file and atomically rename it over the old log. Doing it only when the log exceeds e.g. 2 × C lines keeps it
  amortized O(1) per operation.
- Real durability also needs `fsync` after each append (or batched fsync / group commit, trading a small window
  of loss for throughput), and checksums per line to detect corrupted records, not just unparseable ones.
- Logging hits doubles as access tracking; if writes are too expensive, log hits lazily/batched and accept that
  the LRU order after a crash is approximate (values stay correct).
- Concurrency: two concurrent misses for the same key both call the function; use a per-key in-flight future
  (single-flight) if the function is expensive. `LinkedHashMap` is not thread-safe.
- Replay relies on `put` moving an existing key to the end, which only an access-order `LinkedHashMap` does. With an
  insertion-order map you would need `remove` before `put`.
