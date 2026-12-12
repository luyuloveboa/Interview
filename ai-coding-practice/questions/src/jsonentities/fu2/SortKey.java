package jsonentities.fu2;

import java.util.Objects;

/** [FU1 NEW] One sort key. Missing / null values go last in both directions. */
public final class SortKey {
    public final String field;
    public final boolean ascending;

    public SortKey(String field, boolean ascending) {
        this.field = Objects.requireNonNull(field);
        this.ascending = ascending;
    }

    public static SortKey asc(String field) { return new SortKey(field, true); }
    public static SortKey desc(String field) { return new SortKey(field, false); }

    @Override public String toString() { return field + (ascending ? " asc" : " desc"); }
}
