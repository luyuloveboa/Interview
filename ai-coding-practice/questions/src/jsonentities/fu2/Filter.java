package jsonentities.fu2;

import java.util.*;

/**
 * One condition "path op value". Filters in a list are combined with AND.
 *
 * [FU2 CHANGED] The field is a dotted path and may reach several values (arrays): the filter matches when
 * ANY reached value satisfies it ("items.price > 100" = some item costs more than 100). A path that reaches
 * nothing behaves like a single null. NE is still exactly NOT EQ, i.e. "no reached value equals".
 */
public final class Filter {
    public enum Op {
        EQ("="), NE("!="), LT("<"), LE("<="), GT(">"), GE(">=");
        final String symbol;
        Op(String symbol) { this.symbol = symbol; }

        public static Op of(String symbol) {
            for (Op op : values()) if (op.symbol.equals(symbol)) return op;
            throw new IllegalArgumentException("unknown operator '" + symbol + "'");
        }
    }

    public final String field;
    public final Op op;
    public final Object value;

    public Filter(String field, Op op, Object value) {
        Entity.split(field);                                       // [FU2 NEW] reject a bad path up front
        this.field = field;
        this.op = Objects.requireNonNull(op);
        this.value = Values.normalize(value);
        if (value == null && op != Op.EQ && op != Op.NE) {
            throw new IllegalArgumentException("operator " + op.symbol + " needs a non-null value");
        }
    }

    public static Filter of(String field, String op, Object value) { return new Filter(field, Op.of(op), value); }

    public boolean matches(Entity e) {
        List<Object> vals = e.values(field);                       // [FU2 CHANGED]
        if (vals.isEmpty()) vals = Collections.singletonList(null);
        if (op == Op.NE) return !anyMatch(vals, Op.EQ);
        return anyMatch(vals, op);
    }

    private boolean anyMatch(List<Object> vals, Op o) {
        for (Object v : vals) if (test(v, o)) return true;
        return false;
    }

    private boolean test(Object v, Op o) {
        if (o == Op.EQ) return Values.equal(v, value);
        Integer c = Values.compareSameType(v, value);
        if (c == null) return false;
        switch (o) {
            case LT: return c < 0;
            case LE: return c <= 0;
            case GT: return c > 0;
            default: return c >= 0;
        }
    }

    /** Strings are quoted so "5" and 5 print (and fingerprint) differently. */
    @Override public String toString() {
        return field + " " + op.symbol + " " + (value instanceof String ? "\"" + value + "\"" : String.valueOf(value));
    }
}
