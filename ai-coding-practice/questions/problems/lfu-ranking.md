# LFU Cache in Front of a Ranking API

**Company tags:** `LinkedIn`

> The statement is reconstructed from candidate reports. Confirm first: whether a `put` of an existing key
> counts as a use (here yes), whether `topN` ranks only cached keys or all keys ever seen (here cached keys),
> and what to do when the API has no answer (here: return null, do not cache it).

`get(key)` returns the value and counts one use; `put(key, value)` inserts or updates. When a new key would
exceed `capacity`, evict the key with the lowest use count; among equal counts, the least recently used.

| Version | Requirement |
|---|---|
| base | `LfuCache<K, V>`: O(1) `get` / `put`, ties evicted by least recent |
| FU1 | The cache fronts a slow `RankingApi` (interface + fake that counts calls): `get` loads on a miss; `topN(n)` returns the n most frequently used keys |
| FU2 | Thread-safe; concurrent misses for the same key call the API once, with a test that proves it |

## base

### Thought process
1. Three maps: key -> value, key -> count, count -> bucket of keys. A bucket is a `LinkedHashSet`, whose
   insertion order is recency order: first element = least recent with that count.
2. `minFreq` points at the bucket to evict from. A hit moves the key from bucket f to f + 1 (appended, so
   most recent); if bucket f empties and was `minFreq`, `minFreq` becomes f + 1. A new key always has count
   1, so after an insert `minFreq = 1`. Never needs a scan.
3. Evict = first element of `buckets[minFreq]`. Reject null values so a null `get` always means a miss.
4. Trade-off: hand-rolled doubly linked lists per bucket avoid the hash-set overhead, but `LinkedHashSet`
   gives the same O(1) with far less code; say so and offer the linked version if asked.

### Complexity
O(1) per `get` / `put`; O(capacity) memory.

## FU1: read-through cache and topN

### Thought process
1. `RankingApi<K, V> { V fetch(K key); }`, injected. The test fake answers from a function and counts calls
   (total and per key), so tests assert "hit did not call the API".
2. `get` on a miss: `fetch`, insert with count 1 (evicting first if full), return. The miss counts as the
   first use. A null answer is returned but not cached: negative caching would need a TTL, so leave it out
   and say so.
3. `topN(n)`: a size-n min-heap over cached keys ordered by (count, last-use tick), then reverse. O(C log n)
   per call and `get` stays O(1). Trade-off: walking buckets from the max count down gives O(n) for
   `topN`, but needs a sorted bucket map (O(log F) per `get`) or a max pointer that cannot move down cheaply
   on eviction. If `topN` is called far more often than `get`, switch to a `TreeMap` of buckets.
4. Ties in `topN`: most recently used first, matching the eviction order (the last to be evicted ranks
   highest).

### Complexity
`get` O(1) plus one API call per miss; `topN` O(C log n); O(C) memory.

## FU2: thread-safe, one API call per concurrent miss

### Thought process
1. One lock around the LFU structure. Even a hit is a write (it moves the key to another bucket), so a
   read-write lock gains nothing. Lock striping would break exact LFU order, as with LRU.
2. The API call runs outside the lock, otherwise one slow miss blocks every hit.
3. Single flight: `inFlight.putIfAbsent(key, future)`. The winner re-checks the cache (a load may have just
   finished), calls the API, caches the value, completes the future, then removes it. Others `join` the
   future. Caching before removal means a later miss finds the value in the cache: one call per key while
   cached.
4. Counting: every caller, winner or waiter, records one use under the lock (insert if absent, else +1), so
   16 concurrent gets give one API call and count 16, the same as 16 sequential gets. If a `put` landed
   while the load ran, the cached (newer) value wins.
5. API throws: the future completes exceptionally, every waiter rethrows the same exception, nothing is
   cached, the next `get` retries.
6. The proof test: the fake API blocks on a latch; 16 threads call `get("hot")`; the test waits until every
   thread is parked (one inside `fetch`, 15 on the future), asserts 1 call so far, releases, and asserts 1
   call total and count 16. A stress test with 8 threads x 100 shuffled keys checks one call per key.

### Complexity
O(1) under the lock per `get` / `put`; one API call per key per cache residency; all threads serialize
on the lock for bookkeeping only, never for the slow call.

## Running it as an AI-assisted round
- Split first: (1) the LFU core with its invariants, (2) the API interface + fake, (3) `topN`, (4) the
  concurrency layer. Write the invariants yourself before prompting: "minFreq is the smallest non-empty
  bucket", "a bucket's first key is its least recent".
- Prompt 1: "Write a Java `LfuCache<K,V>` with O(1) get/put using key->value, key->count and
  count->LinkedHashSet maps plus a minFreq field. Ties evict least recently used. Reject null values. No
  external libraries."
- Prompt 2: "Add a `RankingApi<K,V>` interface and a fake that counts calls per key. Make `get` load on a miss
  and not cache null answers. Add `topN(n)` using a size-n min-heap on (count, lastUseTick)."
- Prompt 3: "Make it thread-safe: one ReentrantLock for the structure, API call outside the lock, a
  ConcurrentHashMap<K, CompletableFuture<V>> so concurrent misses share one call; cache before removing the
  future. Write a test where the fake blocks on a latch until all 16 threads are parked, then assert one
  call."
- Check its output for: `minFreq` not updated when the touched key's bucket empties; eviction when updating
  an existing key at capacity (must not evict); the future removed before the value is cached (a second
  call slips in); exceptions wrapped in `CompletionException`; tests that use `sleep` instead of a latch.
- Say out loud: whether `put` counts as a use, cached-only `topN`, no negative caching, and why one lock
  (exact LFU) beats striping here.
