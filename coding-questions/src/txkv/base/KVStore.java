package txkv.base;

import java.util.*;

/**
 * In-memory key-value store that can also count how many keys hold a value.
 * Every operation is O(1).
 */
public class KVStore {
    private final Map<String, String> data = new HashMap<>();
    private final Map<String, Integer> counts = new HashMap<>();   // value -> number of keys holding it

    public void set(String key, String value) {
        String old = data.put(key, value);
        if (old != null) dec(old);
        counts.merge(value, 1, Integer::sum);
    }

    /** Returns the value, or null when the key is not set. */
    public String get(String key) {
        return data.get(key);
    }

    /** Removes the key; returns false when it was not set. */
    public boolean unset(String key) {
        String old = data.remove(key);
        if (old == null) return false;
        dec(old);
        return true;
    }

    public int numEqualTo(String value) {
        return counts.getOrDefault(value, 0);
    }

    private void dec(String value) {
        counts.computeIfPresent(value, (v, c) -> c == 1 ? null : c - 1);
    }
}
