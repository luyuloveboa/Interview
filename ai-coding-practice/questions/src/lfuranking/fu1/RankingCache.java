package lfuranking.fu1;

import java.util.*;

/**
 * [FU1 NEW] Read-through LFU cache in front of a slow RankingApi, plus topN().
 *
 * get(key): a hit counts one use; a miss calls the API once, caches the answer with count 1 (evicting the
 * LFU key, ties to the least recent) and returns it. A null answer is returned but not cached (no negative
 * caching), so the next get calls the API again.
 *
 * topN(n): the n cached keys with the highest use counts, highest first; equal counts: most recently used
 * first. Computed with a size-n min-heap over the cached keys, O(C log n), so get stays O(1).
 */
public class RankingCache<K, V> {
    private final int capacity;
    private final RankingApi<K, V> api;                            // [FU1 NEW]
    private final Map<K, V> values = new HashMap<>();
    private final Map<K, Integer> freq = new HashMap<>();
    private final Map<K, Long> lastUse = new HashMap<>();          // [FU1 NEW] recency tick, for topN ties
    private final Map<Integer, LinkedHashSet<K>> buckets = new HashMap<>();
    private int minFreq = 0;
    private long tick = 0;                                         // [FU1 NEW]

    public RankingCache(int capacity, RankingApi<K, V> api) {
        if (capacity <= 0) throw new IllegalArgumentException("capacity must be positive");
        this.capacity = capacity;
        this.api = Objects.requireNonNull(api);
    }

    /** [FU1 CHANGED] Loads on a miss instead of returning null. */
    public V get(K key) {
        if (values.containsKey(key)) {
            touch(key);
            return values.get(key);
        }
        V v = api.fetch(key);                                      // [FU1 NEW] the slow call
        if (v != null) insert(key, v);
        return v;
    }

    /** Explicit write, e.g. when the ranking is pushed to us. An update counts as one use. */
    public void put(K key, V value) {
        Objects.requireNonNull(value, "null values are not cached");
        if (values.containsKey(key)) {
            values.put(key, value);
            touch(key);
        } else {
            insert(key, value);
        }
    }

    /** [FU1 NEW] The n most frequently used cached keys, highest count first, ties most recent first. */
    public List<K> topN(int n) {
        if (n < 0) throw new IllegalArgumentException("n must be >= 0");
        if (n == 0) return List.of();
        Comparator<K> better = Comparator.<K>comparingInt(freq::get).thenComparingLong(lastUse::get);
        PriorityQueue<K> heap = new PriorityQueue<>(better);        // min-heap: the worst kept key on top
        for (K k : values.keySet()) {
            heap.add(k);
            if (heap.size() > n) heap.poll();
        }
        List<K> out = new ArrayList<>(heap);
        out.sort(better.reversed());
        return out;
    }

    public int size() { return values.size(); }
    public int frequency(K key) { return freq.getOrDefault(key, 0); }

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
        lastUse.put(key, ++tick);                                  // [FU1 NEW]
        buckets.computeIfAbsent(f + 1, x -> new LinkedHashSet<>()).add(key);
    }

    private void evict() {
        LinkedHashSet<K> b = buckets.get(minFreq);
        K victim = b.iterator().next();
        b.remove(victim);
        if (b.isEmpty()) buckets.remove(minFreq);
        values.remove(victim);
        freq.remove(victim);
        lastUse.remove(victim);                                    // [FU1 NEW]
    }
}
