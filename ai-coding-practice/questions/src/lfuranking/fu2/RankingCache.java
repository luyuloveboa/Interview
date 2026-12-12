package lfuranking.fu2;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.ReentrantLock;

/**
 * [FU2 CHANGED] Thread-safe read-through LFU cache with single-flight loading.
 *
 * - One lock guards the LFU structure. Even a hit is a write (it moves the key to the next count bucket),
 *   so a read-write lock gains nothing.
 * - The slow API call runs OUTSIDE the lock, so a miss on one key never blocks hits on others.
 * - Single flight: the first thread to miss a key registers a future in inFlight and calls the API; other
 *   threads that miss the same key meanwhile wait on that future. Every caller then records its use under
 *   the lock (insert if absent, else count + 1), so N concurrent gets give one API call and count N, the same
 *   as N sequential gets.
 * - The value is cached before the future leaves inFlight, so a later miss finds it in the cache: one API
 *   call per key while it stays cached. After an eviction a new miss calls again.
 * - API throws: every waiter gets the exception, nothing is cached, the next get retries.
 */
public class RankingCache<K, V> {
    private final int capacity;
    private final RankingApi<K, V> api;
    private final Map<K, V> values = new HashMap<>();
    private final Map<K, Integer> freq = new HashMap<>();
    private final Map<K, Long> lastUse = new HashMap<>();
    private final Map<Integer, LinkedHashSet<K>> buckets = new HashMap<>();
    private int minFreq = 0;
    private long tick = 0;
    private final ReentrantLock lock = new ReentrantLock();                       // [FU2 NEW]
    private final ConcurrentHashMap<K, CompletableFuture<V>> inFlight = new ConcurrentHashMap<>();   // [FU2 NEW]

    public RankingCache(int capacity, RankingApi<K, V> api) {
        if (capacity <= 0) throw new IllegalArgumentException("capacity must be positive");
        this.capacity = capacity;
        this.api = Objects.requireNonNull(api);
    }

    /** [FU2 CHANGED] Concurrent misses for the same key share one API call. */
    public V get(K key) {
        lock.lock();
        try {
            if (values.containsKey(key)) {
                touch(key);
                return values.get(key);
            }
        } finally {
            lock.unlock();
        }

        CompletableFuture<V> mine = new CompletableFuture<>();
        CompletableFuture<V> running = inFlight.putIfAbsent(key, mine);
        if (running != null) return recordUse(key, await(running));             // a load is in flight: share it

        try {
            V v = peek(key);                                                     // a load may have just finished
            if (v == null) v = api.fetch(key);
            V result = recordUse(key, v);                                        // cache first ...
            mine.complete(v);
            return result;
        } catch (RuntimeException | Error e) {
            mine.completeExceptionally(e);
            throw e;
        } finally {
            inFlight.remove(key, mine);                                          // ... then leave inFlight
        }
    }

    public void put(K key, V value) {
        Objects.requireNonNull(value, "null values are not cached");
        lock.lock();
        try {
            if (values.containsKey(key)) {
                values.put(key, value);
                touch(key);
            } else {
                insert(key, value);
            }
        } finally {
            lock.unlock();
        }
    }

    public List<K> topN(int n) {
        if (n < 0) throw new IllegalArgumentException("n must be >= 0");
        lock.lock();                                                             // [FU2 NEW]
        try {
            if (n == 0) return List.of();
            Comparator<K> better = Comparator.<K>comparingInt(freq::get).thenComparingLong(lastUse::get);
            PriorityQueue<K> heap = new PriorityQueue<>(better);
            for (K k : values.keySet()) {
                heap.add(k);
                if (heap.size() > n) heap.poll();
            }
            List<K> out = new ArrayList<>(heap);
            out.sort(better.reversed());
            return out;
        } finally {
            lock.unlock();
        }
    }

    public int size() {
        lock.lock();
        try { return values.size(); } finally { lock.unlock(); }
    }

    public int frequency(K key) {
        lock.lock();
        try { return freq.getOrDefault(key, 0); } finally { lock.unlock(); }
    }

    /** [FU2 NEW] Cached value without counting a use. */
    private V peek(K key) {
        lock.lock();
        try { return values.get(key); } finally { lock.unlock(); }
    }

    /**
     * [FU2 NEW] Counts one use of a loaded value: +1 if the key is cached (keeping the cached value, which may
     * be a newer put), else inserts it. Returns what the caller should see. A null answer is not cached.
     */
    private V recordUse(K key, V loaded) {
        lock.lock();
        try {
            if (values.containsKey(key)) {
                touch(key);
                return values.get(key);
            }
            if (loaded != null) insert(key, loaded);
            return loaded;
        } finally {
            lock.unlock();
        }
    }

    /** [FU2 NEW] Waits for another thread's load and rethrows its exception unwrapped. */
    private static <V> V await(CompletableFuture<V> f) {
        try {
            return f.join();
        } catch (CompletionException e) {
            Throwable c = e.getCause();
            if (c instanceof RuntimeException r) throw r;
            if (c instanceof Error err) throw err;
            throw e;
        }
    }

    private void insert(K key, V value) {
        if (values.size() == capacity) evict();
        values.put(key, value);
        freq.put(key, 1);
        lastUse.put(key, ++tick);
        buckets.computeIfAbsent(1, f -> new LinkedHashSet<>()).add(key);
        minFreq = 1;
    }

    private void touch(K key) {
        int f = freq.get(key);
        LinkedHashSet<K> b = buckets.get(f);
        b.remove(key);
        if (b.isEmpty()) {
            buckets.remove(f);
            if (minFreq == f) minFreq = f + 1;
        }
        freq.put(key, f + 1);
        lastUse.put(key, ++tick);
        buckets.computeIfAbsent(f + 1, x -> new LinkedHashSet<>()).add(key);
    }

    private void evict() {
        LinkedHashSet<K> b = buckets.get(minFreq);
        K victim = b.iterator().next();
        b.remove(victim);
        if (b.isEmpty()) buckets.remove(minFreq);
        values.remove(victim);
        freq.remove(victim);
        lastUse.remove(victim);
    }
}
