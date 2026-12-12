package jsonentities.fu1;

import java.util.*;

/** [FU1 NEW] Filter (AND of conditions) then stable multi-key sort. */
public final class Query {
    private Query() {}

    public static List<Entity> run(List<Entity> entities, List<Filter> filters, List<SortKey> sorts) {
        List<Entity> out = new ArrayList<>();
        for (Entity e : entities) {
            boolean ok = true;
            for (Filter f : filters) if (!f.matches(e)) { ok = false; break; }
            if (ok) out.add(e);
        }
        if (!sorts.isEmpty()) out.sort(comparator(sorts));         // List.sort is stable: ties keep input order
        return out;
    }

    static Comparator<Entity> comparator(List<SortKey> sorts) {
        return (x, y) -> {
            for (SortKey k : sorts) {
                Object a = x.get(k.field), b = y.get(k.field);
                if (a == null && b == null) continue;
                if (a == null) return 1;                           // nulls last, whatever the direction
                if (b == null) return -1;
                int c = Values.compareForSort(a, b);
                if (c != 0) return k.ascending ? c : -c;
            }
            return 0;
        };
    }
}
