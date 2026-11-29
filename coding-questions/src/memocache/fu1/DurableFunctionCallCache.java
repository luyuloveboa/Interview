package memocache.fu1;

import java.util.*;
import memocache.CachedFunction;
import memocache.InMemoryFileSystem;
import memocache.Json;

public class DurableFunctionCallCache {
    private final Map<String, Object> cache;
    private final String filePath;                                  // [FU1 NEW]
    private final InMemoryFileSystem fileSystem;                    // [FU1 NEW]

    public DurableFunctionCallCache(int capacity, String filePath, InMemoryFileSystem fileSystem) {   // [FU1 CHANGED]
        // access-order LinkedHashMap = LRU: get/put move a key to the end, the eldest is evicted
        cache = new LinkedHashMap<>(16, 0.75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<String, Object> eldest) {
                return size() > capacity;
            }
        };
        this.filePath = filePath;                                   // [FU1 NEW]
        this.fileSystem = fileSystem;                               // [FU1 NEW]
        restore();                                                  // [FU1 NEW]
    }

    /**
     * Canonical JSON of [funcName, args, kwargs]:
     * - Json.stringify sorts map keys (at every level), so kwargs order doesn't matter;
     * - JSON keeps types apart ("1" vs 1) and the 3-element list keeps args and kwargs apart,
     *   so f("a", page=1) and f("a", 1) get different keys;
     * - a String is hashable and immutable, so it is a safe HashMap key.
     */
    public String createCacheKey(String funcName, List<Object> args, Map<String, Object> kwargs) {
        return Json.stringify(Arrays.asList(funcName, args, kwargs));
    }

    /** Return the cached result, or call func and cache it. Every access is logged. */
    public Object callFunc(CachedFunction func, List<Object> args, Map<String, Object> kwargs) {
        String key = createCacheKey(func.name(), args, kwargs);
        Object result;                                              // [FU1 CHANGED] log hits and misses alike
        if (cache.containsKey(key)) {
            result = cache.get(key);                                // hit (also marks it most recently used)
        } else {
            result = func.call(args, kwargs);
            cache.put(key, result);                                 // may evict the least recently used
        }
        persist(key, result);                                       // [FU1 NEW]
        return result;
    }

    // [FU1 NEW] Append-only log: one line per access, {"key": <key>, "value": <result>}.
    //           The cost is the size of one record, never the size of the cache.
    private void persist(String key, Object value) {
        if (durable()) fileSystem.appendLine(filePath, "{\"key\":" + key + ",\"value\":" + Json.stringify(value) + "}");
    }

    // [FU1 NEW] Replay the log oldest -> newest. Each record moves its key to the most recently used
    //           position, so the last occurrence decides both value and order; the LRU map evicts
    //           when it goes over capacity. Lines that don't parse (a truncated last write) are skipped.
    public void restore() {
        if (!durable()) return;
        cache.clear();
        for (String line : fileSystem.readLines(filePath)) {
            try {
                Object rec = Json.parse(line);
                if (!(rec instanceof Map) || !((Map<?, ?>) rec).containsKey("key") || !((Map<?, ?>) rec).containsKey("value")) continue;
                Map<?, ?> r = (Map<?, ?>) rec;
                String key = Json.stringify(r.get("key"));          // same canonical text as createCacheKey
                cache.remove(key);                                  // re-insert = move to most recently used
                cache.put(key, r.get("value"));
            } catch (IllegalArgumentException corrupted) {
                // ignore the line and keep going
            }
        }
    }

    private boolean durable() {                                      // [FU1 NEW]
        return fileSystem != null && filePath != null && !filePath.isEmpty();
    }
}
