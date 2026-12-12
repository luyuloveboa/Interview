package lfuranking.fu1;

import java.util.*;
import java.util.function.Function;

/** Deterministic fake: answers from a function and counts calls, in total and per key. */
public class FakeRankingApi<K, V> implements RankingApi<K, V> {
    private final Function<K, V> answer;
    private final Map<K, Integer> callsByKey = new HashMap<>();
    private int calls = 0;

    public FakeRankingApi(Function<K, V> answer) { this.answer = answer; }

    @Override public V fetch(K key) {
        calls++;
        callsByKey.merge(key, 1, Integer::sum);
        return answer.apply(key);
    }

    public int calls() { return calls; }
    public int calls(K key) { return callsByKey.getOrDefault(key, 0); }
}
