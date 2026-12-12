package lfuranking.fu1;

/** The slow backend the cache fronts. Returns null when it has no ranking for the key. */
public interface RankingApi<K, V> {
    V fetch(K key);
}
