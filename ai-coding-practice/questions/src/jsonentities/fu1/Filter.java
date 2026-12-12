package jsonentities.fu1;

import java.util.Objects;

/**
 * [FU1 NEW] One condition "field op value". Filters in a list are combined with AND.
 *
 * Semantics (say them out loud, they are design calls):
 * - EQ / NE: numbers compare by value (1 == 1.0); other types must match exactly. NE is exactly NOT EQ, so a
 *   missing field is != 5. A missing field and JSON null both equal null.
 * - LT / LE / GT / GE: only number vs number or string vs string; anything else (type mismatch, missing
 *   field, null) does not match. An ordering op with a null value is rejected up front.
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
        this.field = Objects.requireNonNull(field);
        this.op = Objects.requireNonNull(op);
        this.value = Values.normalize(value);
        if (value == null && op != Op.EQ && op != Op.NE) {
            throw new IllegalArgumentException("operator " + op.symbol + " needs a non-null value");
        }
    }

    public static Filter of(String field, String op, Object value) { return new Filter(field, Op.of(op), value); }

    public boolean matches(Entity e) {
        Object v = e.get(field);
        switch (op) {
            case EQ: return Values.equal(v, value);
            case NE: return !Values.equal(v, value);
            default:
                Integer c = Values.compareSameType(v, value);
                if (c == null) return false;
                switch (op) {
                    case LT: return c < 0;
                    case LE: return c <= 0;
                    case GT: return c > 0;
                    default: return c >= 0;
                }
        }
    }

    /** Strings are quoted so "5" and 5 print (and fingerprint) differently. */
    @Override public String toString() {
        return field + " " + op.symbol + " " + (value instanceof String ? "\"" + value + "\"" : String.valueOf(value));
    }
}
