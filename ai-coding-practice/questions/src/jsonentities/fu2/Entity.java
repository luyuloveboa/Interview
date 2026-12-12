package jsonentities.fu2;

import java.util.*;

/**
 * One record. [FU2 CHANGED] Values may be nested objects (Map) and arrays (List); fields are addressed by
 * dotted paths. A field name that itself contains a dot cannot be addressed (say so; an escape syntax would
 * fix it).
 */
public final class Entity {
    private final Map<String, Object> fields;

    public Entity(Map<String, Object> fields) {
        this.fields = Collections.unmodifiableMap(new LinkedHashMap<>(fields));
    }

    /**
     * [FU2 CHANGED] Single value at a path, no fan-out: "a.b.c" walks objects; a numeric segment indexes an
     * array ("items.0.name"). Null when any step is missing (or the value is JSON null).
     */
    public Object get(String path) {
        Object cur = fields;
        for (String seg : split(path)) {
            if (cur instanceof Map) {
                cur = ((Map<?, ?>) cur).get(seg);
            } else if (cur instanceof List && isIndex(seg)) {
                List<?> l = (List<?>) cur;
                int i = Integer.parseInt(seg);
                cur = i < l.size() ? l.get(i) : null;
            } else {
                return null;
            }
        }
        return cur;
    }

    /**
     * [FU2 NEW] Every value a path reaches, fanning out over arrays: a non-numeric segment applied to an array
     * of objects is applied to each element ("items.price" gives every item's price), and an array at the end
     * of the path contributes its elements ("tags"). A missing step contributes nothing; JSON null
     * contributes null.
     */
    public List<Object> values(String path) {
        List<Object> cur = new ArrayList<>();
        cur.add(fields);
        for (String seg : split(path)) {
            List<Object> next = new ArrayList<>();
            for (Object v : cur) step(v, seg, next);
            cur = next;
        }
        List<Object> out = new ArrayList<>();
        for (Object v : cur) {
            if (v instanceof List) out.addAll((List<?>) v);
            else out.add(v);
        }
        return out;
    }

    private static void step(Object v, String seg, List<Object> next) {
        if (v instanceof Map) {
            Map<?, ?> m = (Map<?, ?>) v;
            if (m.containsKey(seg)) next.add(m.get(seg));
        } else if (v instanceof List) {
            List<?> l = (List<?>) v;
            if (isIndex(seg)) {
                int i = Integer.parseInt(seg);
                if (i < l.size()) next.add(l.get(i));
            } else {
                for (Object el : l) {
                    if (el instanceof Map && ((Map<?, ?>) el).containsKey(seg)) next.add(((Map<?, ?>) el).get(seg));
                }
            }
        }
    }

    public boolean has(String path) { return !values(path).isEmpty(); }

    public Set<String> fieldNames() { return fields.keySet(); }

    static String[] split(String path) {
        if (path == null || path.isEmpty()) throw new IllegalArgumentException("empty path");
        String[] segs = path.split("\\.", -1);
        for (String s : segs) if (s.isEmpty()) throw new IllegalArgumentException("empty segment in path '" + path + "'");
        return segs;
    }

    private static boolean isIndex(String seg) {
        if (seg.length() > 9) return false;                        // keeps parseInt in range
        for (int i = 0; i < seg.length(); i++) if (!Character.isDigit(seg.charAt(i))) return false;
        return true;
    }

    @Override public String toString() { return fields.toString(); }
}
