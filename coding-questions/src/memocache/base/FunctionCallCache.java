package memocache.base;

import java.util.*;
import memocache.CachedFunction;
import memocache.Json;

public class FunctionCallCache {
    private final Map<String, Object> cache;

    public FunctionCallCache(int capacity) {
        // access-order LinkedHashMap = LRU: get/put move a key to the end, the eldest is evicted
        cache = new LinkedHashMap<>(16, 0.75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<String, Object> eldest) {
                return size() > capacity;
            }
        };
    }

    /**
     * The part to implement. Canonical JSON of [funcName, args, kwargs]:
     * - Json.stringify sorts map keys (at every level), so kwargs order doesn't matter;
     * - JSON keeps types apart ("1" vs 1) and the 3-element list keeps args and kwargs apart,
     *   so f("a", page=1) and f("a", 1) get different keys;
     * - a String is hashable and immutable, so it is a safe HashMap key.
     */
    public String createCacheKey(String funcName, List<Object> args, Map<String, Object> kwargs) {
        return Json.stringify(Arrays.asList(funcName, args, kwargs));
    }

    /** Provided wrapper: return the cached result, or call func and cache it. */
    public Object callFunc(CachedFunction func, List<Object> args, Map<String, Object> kwargs) {
        String key = createCacheKey(func.name(), args, kwargs);
        if (cache.containsKey(key)) return cache.get(key);           // hit (also marks it most recently used)
        Object result = func.call(args, kwargs);
        cache.put(key, result);                                     // may evict the least recently used
        return result;
    }
}
