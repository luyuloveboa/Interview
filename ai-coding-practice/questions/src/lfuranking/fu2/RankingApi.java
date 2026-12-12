package lfuranking.fu2;

/** The slow backend the cache fronts. Returns null when it has no ranking for the key. Must be thread-safe. */
public interface RankingApi<K, V> {
    V fetch(K key);
}
