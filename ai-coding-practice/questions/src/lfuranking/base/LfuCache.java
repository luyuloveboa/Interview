package lfuranking.base;

import java.util.*;

/**
 * LFU cache with O(1) get / put. Evicts the least frequently used key; ties go to the least recently used.
 *
 * Layout: values and counts by key, plus one bucket per count holding its keys in recency order
 * (LinkedHashSet: insertion order = recency, first = least recent). minFreq points at the bucket to evict
 * from. A new key always has count 1, so after an insert minFreq is 1.
 */
public class LfuCache<K, V> {
    private final int capacity;
    private final Map<K, V> values = new HashMap<>();
    private final Map<K, Integer> freq = new HashMap<>();
    private final Map<Integer, LinkedHashSet<K>> buckets = new HashMap<>();
    private int minFreq = 0;

    public LfuCache(int capacity) {
        if (capacity <= 0) throw new IllegalArgumentException("capacity must be positive");
        this.capacity = capacity;
    }

    /** The value, or null on a miss. A hit counts as one use. */
    public V get(K key) {
        if (!values.containsKey(key)) return null;
        touch(key);
        return values.get(key);
    }

    /** Inserts or updates; an update counts as one use. Null values are rejected so null always means a miss. */
    public void put(K key, V value) {
        Objects.requireNonNull(value, "null values are not cached");
        if (values.containsKey(key)) {
            values.put(key, value);
            touch(key);
            return;
        }
        if (values.size() == capacity) evict();
        values.put(key, value);
        freq.put(key, 1);
        buckets.computeIfAbsent(1, f -> new LinkedHashSet<>()).add(key);
        minFreq = 1;
    }

    public int size() { return values.size(); }

    /** Use count of a cached key, 0 if absent (for tests and debugging). */
    public int frequency(K key) { return freq.getOrDefault(key, 0); }

    /** Moves the key from bucket f to bucket f + 1 (at the most recent end). */
    private void touch(K key) {
        int f = freq.get(key);
        LinkedHashSet<K> b = buckets.get(f);
        b.remove(key);
        if (b.isEmpty()) {
            buckets.remove(f);
            if (minFreq == f) minFreq = f + 1;                     // the key itself is now in f + 1
        }
        freq.put(key, f + 1);
        buckets.computeIfAbsent(f + 1, x -> new LinkedHashSet<>()).add(key);
    }

    private void evict() {
        LinkedHashSet<K> b = buckets.get(minFreq);
        K victim = b.iterator().next();                            // least recent among the least frequent
        b.remove(victim);
        if (b.isEmpty()) buckets.remove(minFreq);
        values.remove(victim);
        freq.remove(victim);
    }
}
