package txkv.fu2;

import java.util.*;

/**
 * KV store with nested transactions where commit() closes only the innermost transaction.
 * Its changes then belong to the parent, so a later rollback of the parent still undoes them.
 */
public class KVStore {
    private final Map<String, String> data = new HashMap<>();
    private final Map<String, Integer> counts = new HashMap<>();
    private final Deque<Map<String, Optional<String>>> txs = new ArrayDeque<>();

    public void set(String key, String value) {
        remember(key);
        write(key, value);
    }

    public String get(String key) {
        return data.get(key);
    }

    public boolean unset(String key) {
        if (!data.containsKey(key)) return false;
        remember(key);
        write(key, null);
        return true;
    }

    public int numEqualTo(String value) {
        return counts.getOrDefault(value, 0);
    }

    public void begin() {
        txs.push(new HashMap<>());
    }

    public boolean rollback() {
        if (txs.isEmpty()) return false;
        for (var e : txs.pop().entrySet()) write(e.getKey(), e.getValue().orElse(null));
        return true;
    }

    /**
     * Closes the innermost transaction; false when none is open. [FU2 CHANGED]
     * Merge its undo log into the parent: for a key the parent already logged, the parent's
     * older value wins (putIfAbsent), because that is what the parent must restore.
     */
    public boolean commit() {
        if (txs.isEmpty()) return false;
        Map<String, Optional<String>> top = txs.pop();
        Map<String, Optional<String>> parent = txs.peek();
        if (parent != null) top.forEach(parent::putIfAbsent);
        return true;
    }

    /** Number of open transactions. [FU2 NEW] */
    public int depth() {
        return txs.size();
    }

    private void remember(String key) {
        if (!txs.isEmpty()) txs.peek().putIfAbsent(key, Optional.ofNullable(data.get(key)));
    }

    private void write(String key, String value) {
        String old = value == null ? data.remove(key) : data.put(key, value);
        if (old != null) counts.computeIfPresent(old, (v, c) -> c == 1 ? null : c - 1);
        if (value != null) counts.merge(value, 1, Integer::sum);
    }
}
