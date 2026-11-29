package memocache;

import java.util.*;

/** A function the cache can wrap. name() uniquely identifies it (the problem's func_name). */
public interface CachedFunction {
    String name();

    Object call(List<Object> args, Map<String, Object> kwargs);
}
