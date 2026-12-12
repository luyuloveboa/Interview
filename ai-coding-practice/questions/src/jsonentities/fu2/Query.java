package jsonentities.fu2;

import java.nio.charset.StandardCharsets;
import java.util.*;

/** Filter (AND of conditions), stable multi-key sort, [FU2 NEW] and cursor pagination. */
public final class Query {
    private Query() {}

    public static List<Entity> run(List<Entity> entities, List<Filter> filters, List<SortKey> sorts) {
        List<Entity> out = new ArrayList<>();
        for (Entity e : entities) {
            boolean ok = true;
            for (Filter f : filters) if (!f.matches(e)) { ok = false; break; }
            if (ok) out.add(e);
        }
        if (!sorts.isEmpty()) {
            // [FU2 CHANGED] resolve each sort key once per entity, failing clearly on multi-valued paths
            Map<Entity, Object[]> keys = new IdentityHashMap<>();
            for (int i = 0; i < out.size(); i++) keys.put(out.get(i), sortValues(out.get(i), sorts));
            out.sort((x, y) -> compareKeys(keys.get(x), keys.get(y), sorts));
        }
        return out;
    }

    /**
     * [FU2 NEW] One page of run(...). The cursor is opaque to callers: it encodes the offset of the next
     * item plus a fingerprint of the query, so a cursor from a different filter / sort is rejected instead of
     * silently returning the wrong rows. Pass null for the first page.
     */
    public static Page page(List<Entity> entities, List<Filter> filters, List<SortKey> sorts, int limit, String cursor) {
        if (limit <= 0) throw new IllegalArgumentException("limit must be positive");
        int fingerprint = (filters.toString() + "|" + sorts.toString()).hashCode();
        int offset = cursor == null ? 0 : decode(cursor, fingerprint);
        List<Entity> all = run(entities, filters, sorts);
        int end = Math.min(all.size(), offset + limit);
        List<Entity> items = offset >= all.size() ? List.of() : List.copyOf(all.subList(offset, end));
        String next = end < all.size() ? encode(end, fingerprint) : null;
        return new Page(items, next);
    }

    private static String encode(int offset, int fingerprint) {
        String raw = "v1:" + offset + ":" + Integer.toHexString(fingerprint);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    private static int decode(String cursor, int fingerprint) {
        String raw;
        try {
            raw = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("malformed cursor");
        }
        String[] parts = raw.split(":");
        if (parts.length != 3 || !parts[0].equals("v1")) throw new IllegalArgumentException("malformed cursor");
        if (!parts[2].equals(Integer.toHexString(fingerprint))) {
            throw new IllegalArgumentException("cursor belongs to a different query");
        }
        try {
            int off = Integer.parseInt(parts[1]);
            if (off < 0) throw new NumberFormatException();
            return off;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("malformed cursor");
        }
    }

    private static Object[] sortValues(Entity e, List<SortKey> sorts) {
        Object[] out = new Object[sorts.size()];
        for (int i = 0; i < sorts.size(); i++) {
            String path = sorts.get(i).field;
            List<Object> vals = e.values(path);
            if (vals.size() > 1) {
                throw new IllegalArgumentException("sort path '" + path + "' has " + vals.size() + " values in " + e
                        + "; sort needs a single value (use an index like items.0.price)");
            }
            Object v = vals.isEmpty() ? null : vals.get(0);
            if (!Values.isScalar(v)) throw new IllegalArgumentException("sort path '" + path + "' reaches an object in " + e);
            out[i] = v;
        }
        return out;
    }

    private static int compareKeys(Object[] x, Object[] y, List<SortKey> sorts) {
        for (int i = 0; i < sorts.size(); i++) {
            Object a = x[i], b = y[i];
            if (a == null && b == null) continue;
            if (a == null) return 1;                               // nulls last, whatever the direction
            if (b == null) return -1;
            int c = Values.compareForSort(a, b);
            if (c != 0) return sorts.get(i).ascending ? c : -c;
        }
        return 0;
    }
}
