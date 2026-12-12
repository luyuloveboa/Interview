package txkv.fu1;

import java.util.*;

/**
 * KV store with nested transactions. commit() makes every open transaction permanent.
 *
 * Each open transaction keeps an undo log: the value each key had before this transaction first
 * touched it (Optional.empty() = the key was not set). Rollback replays the log of the innermost
 * transaction, so it costs O(keys it changed), not O(store size).
 */
public class KVStore {
    private final Map<String, String> data = new HashMap<>();
    private final Map<String, Integer> counts = new HashMap<>();
    private final Deque<Map<String, Optional<String>>> txs = new ArrayDeque<>();   // [FU1 NEW] innermost on top

    public void set(String key, String value) {
        remember(key);                                             // [FU1 NEW]
        write(key, value);
    }

    public String get(String key) {
        return data.get(key);
    }

    public boolean unset(String key) {
        if (!data.containsKey(key)) return false;
        remember(key);                                             // [FU1 NEW]
        write(key, null);
        return true;
    }

    public int numEqualTo(String value) {
        return counts.getOrDefault(value, 0);
    }

    public void begin() {                                          // [FU1 NEW]
        txs.push(new HashMap<>());
    }

    /** Undoes the innermost transaction; false when none is open. */
    public boolean rollback() {                                    // [FU1 NEW]
        if (txs.isEmpty()) return false;
        for (var e : txs.pop().entrySet()) write(e.getKey(), e.getValue().orElse(null));
        return true;
    }

    /** Makes every open transaction permanent; false when none is open. */
    public boolean commit() {                                      // [FU1 NEW]
        if (txs.isEmpty()) return false;
        txs.clear();
        return true;
    }

    /** Records the key's value before the innermost transaction first changes it. */
    private void remember(String key) {                            // [FU1 NEW]
        if (!txs.isEmpty()) txs.peek().putIfAbsent(key, Optional.ofNullable(data.get(key)));
    }

    /** Sets (value != null) or removes (value == null) the key and keeps the counts right. */
    private void write(String key, String value) {                 // [FU1 CHANGED] shared by set, unset, rollback
        String old = value == null ? data.remove(key) : data.put(key, value);
        if (old != null) counts.computeIfPresent(old, (v, c) -> c == 1 ? null : c - 1);
        if (value != null) counts.merge(value, 1, Integer::sum);
    }
}
