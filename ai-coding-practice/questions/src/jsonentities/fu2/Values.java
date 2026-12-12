package jsonentities.fu2;

/** Comparison rules shared by filters and sorting. */
final class Values {
    private Values() {}

    static Object normalize(Object v) {
        if (v instanceof Integer || v instanceof Short || v instanceof Byte) return ((Number) v).longValue();
        if (v instanceof Float) return ((Float) v).doubleValue();
        return v;
    }

    static boolean equal(Object a, Object b) {
        if (a instanceof Number && b instanceof Number) return compareNumbers((Number) a, (Number) b) == 0;
        return a == null ? b == null : a.equals(b);
    }

    static Integer compareSameType(Object a, Object b) {
        if (a instanceof Number && b instanceof Number) return compareNumbers((Number) a, (Number) b);
        if (a instanceof String && b instanceof String) return ((String) a).compareTo((String) b);
        return null;
    }

    /** Total order for sorting non-null scalars: numbers < strings < booleans (false < true). */
    static int compareForSort(Object a, Object b) {
        int ra = rank(a), rb = rank(b);
        if (ra != rb) return Integer.compare(ra, rb);
        if (a instanceof Boolean) return Boolean.compare((Boolean) a, (Boolean) b);
        return compareSameType(a, b);
    }

    /** [FU2 NEW] Objects and arrays can now appear; they are not sortable. */
    static boolean isScalar(Object v) {
        return v == null || v instanceof Number || v instanceof String || v instanceof Boolean;
    }

    private static int rank(Object v) {
        if (v instanceof Number) return 0;
        if (v instanceof String) return 1;
        return 2;
    }

    private static int compareNumbers(Number a, Number b) {
        if (a instanceof Long && b instanceof Long) return Long.compare(a.longValue(), b.longValue());
        double x = a.doubleValue(), y = b.doubleValue();
        return x == y ? 0 : Double.compare(x, y);                   // == first: -0.0 equals 0 like in JSON
    }
}
