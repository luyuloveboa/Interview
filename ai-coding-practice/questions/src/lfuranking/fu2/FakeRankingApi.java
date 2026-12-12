package lfuranking.fu2;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/** Deterministic fake: answers from a function and counts calls. [FU2 CHANGED] counters are thread-safe. */
public class FakeRankingApi<K, V> implements RankingApi<K, V> {
    private final Function<K, V> answer;
    private final Map<K, AtomicInteger> callsByKey = new ConcurrentHashMap<>();
    private final AtomicInteger calls = new AtomicInteger();

    public FakeRankingApi(Function<K, V> answer) { this.answer = answer; }

    @Override public V fetch(K key) {
        calls.incrementAndGet();
        callsByKey.computeIfAbsent(key, k -> new AtomicInteger()).incrementAndGet();
        return answer.apply(key);                                  // may block, to force races in tests
    }

    public int calls() { return calls.get(); }
    public int calls(K key) { AtomicInteger c = callsByKey.get(key); return c == null ? 0 : c.get(); }
}
