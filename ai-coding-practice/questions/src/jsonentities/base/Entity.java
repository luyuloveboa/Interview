package jsonentities.base;

import java.util.*;

/** One flat record: field name -> scalar (String, Long, Double, Boolean or null). */
public final class Entity {
    private final Map<String, Object> fields;

    public Entity(Map<String, Object> fields) {
        this.fields = Collections.unmodifiableMap(new LinkedHashMap<>(fields));
    }

    /** The value, or null when the field is missing or JSON null; use has() to tell them apart. */
    public Object get(String field) { return fields.get(field); }

    public boolean has(String field) { return fields.containsKey(field); }

    public Set<String> fieldNames() { return fields.keySet(); }

    @Override public String toString() { return fields.toString(); }
}
