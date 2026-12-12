package jsonentities.base;

import java.util.*;

/** Parses a JSON array of flat objects into entities. */
public final class Entities {
    private Entities() {}

    public static List<Entity> parse(String json) {
        Object root = JsonParser.parse(json);
        if (!(root instanceof List)) throw new IllegalArgumentException("top level must be an array, got " + typeName(root));
        List<Entity> out = new ArrayList<>();
        List<?> items = (List<?>) root;
        for (int i = 0; i < items.size(); i++) {
            if (!(items.get(i) instanceof Map)) {
                throw new IllegalArgumentException("element " + i + " must be an object, got " + typeName(items.get(i)));
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> m = (Map<String, Object>) items.get(i);
            for (Map.Entry<String, Object> e : m.entrySet()) {
                Object v = e.getValue();
                if (v instanceof Map || v instanceof List) {
                    throw new IllegalArgumentException("element " + i + ", field '" + e.getKey() + "': nested "
                            + typeName(v) + " not allowed (flat objects only)");
                }
            }
            out.add(new Entity(m));
        }
        return out;
    }

    static String typeName(Object v) {
        if (v == null) return "null";
        if (v instanceof Map) return "object";
        if (v instanceof List) return "array";
        if (v instanceof String) return "string";
        if (v instanceof Boolean) return "boolean";
        return "number";
    }
}
