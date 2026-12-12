package jsonentities;

import java.util.*;
import java.util.function.Supplier;
import testutil.Check;

public class JsonEntitiesTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        try {
            parserBase();
            entitiesBase();
            filterFu1();
            sortFu1();
            nestedFu2();
            filterSortFu2();
            pagingFu2();
            errorsFu2();
            randomRoundTrip();
        } catch (Exception e) {
            Check.fail("unexpected", e.toString());
        }
    }

    /** Exception class + message (message only when asked), or "no exception". */
    static String err(Supplier<?> r) {
        try { r.get(); return "no exception"; }
        catch (RuntimeException e) { return e.getClass().getSimpleName(); }
    }

    static String msg(Supplier<?> r) {
        try { r.get(); return "no exception"; }
        catch (RuntimeException e) { return e.getMessage(); }
    }

    static void parserBase() {
        Check.section("base: JSON parser");
        Check.eq("object keeps key order", jsonentities.base.JsonParser.parse("{\"b\":1,\"a\":[true,false,null]}"),
                "{b=1, a=[true, false, null]}");
        Check.eq("integer is Long", jsonentities.base.JsonParser.parse("-42").getClass().getSimpleName(), "Long");
        Check.eq("fraction is Double", jsonentities.base.JsonParser.parse("1.5e2"), 150.0);
        Check.eq("huge integer falls back to Double", jsonentities.base.JsonParser.parse("123456789012345678901234"), 1.2345678901234568E23);
        Check.eq("escapes", jsonentities.base.JsonParser.parse("\"a\\\"b\\\\c\\/d\\n\\u00e9\\t\""), "a\"b\\c/d\né\t");
        Check.eq("surrogate pair", jsonentities.base.JsonParser.parse("\"\\ud83d\\ude00\""), "\uD83D\uDE00");
        Check.eq("whitespace everywhere", jsonentities.base.JsonParser.parse(" \n[ 1 , { } , [ ] ]\t"), "[1, {}, []]");
        Check.eq("repeated key: last wins", jsonentities.base.JsonParser.parse("{\"a\":1,\"a\":2}"), "{a=2}");
        String[] bad = {"", "[1,]", "{\"a\" 1}", "[1 2]", "\"abc", "01", "1.", "-", "tru", "{a:1}", "[1]x", "\"\\q\"", "\"\\u12\"", "\"a\nb\""};
        int threw = 0;
        for (String b : bad) if (err(() -> jsonentities.base.JsonParser.parse(b)).equals("JsonException")) threw++;
        Check.eq("14 malformed inputs rejected", threw, bad.length);
        Check.eq("message has offset", msg(() -> jsonentities.base.JsonParser.parse("[1,]")), "unexpected character ']' at offset 3");
    }

    static void entitiesBase() {
        Check.section("base: entities");
        var es = jsonentities.base.Entities.parse("[{\"id\":1,\"name\":\"Ann\",\"vip\":true,\"note\":null},{\"id\":2}]");
        Check.eq("count", es.size(), 2);
        Check.eq("fields", es.get(0).get("name") + "," + es.get(0).get("vip") + "," + es.get(0).get("id"), "Ann,true,1");
        Check.eq("null vs missing", es.get(0).has("note") + "," + es.get(1).has("note") + "," + es.get(1).get("note"), "true,false,null");
        Check.eq("empty array", jsonentities.base.Entities.parse("[]").size(), 0);
        Check.eq("top level object rejected", msg(() -> jsonentities.base.Entities.parse("{\"a\":1}")), "top level must be an array, got object");
        Check.eq("non-object element rejected", msg(() -> jsonentities.base.Entities.parse("[{},3]")), "element 1 must be an object, got number");
        Check.eq("nested value rejected in base", msg(() -> jsonentities.base.Entities.parse("[{\"a\":{\"b\":1}}]")),
                "element 0, field 'a': nested object not allowed (flat objects only)");
        Check.eq("entity is read-only", err(() -> es.get(0).fieldNames().remove("id")), "UnsupportedOperationException");
    }

    static final String PEOPLE = "[" +
            "{\"id\":1,\"name\":\"Ann\",\"age\":34,\"city\":\"Oslo\",\"score\":9.5}," +
            "{\"id\":2,\"name\":\"Bob\",\"age\":27,\"city\":\"Rome\"}," +
            "{\"id\":3,\"name\":\"Cy\",\"age\":34,\"city\":null,\"score\":7}," +
            "{\"id\":4,\"name\":\"Dee\",\"age\":\"unknown\",\"city\":\"Oslo\",\"score\":9.5}," +
            "{\"id\":5,\"name\":\"Eve\",\"age\":41,\"city\":\"Rome\",\"score\":3}]";

    static List<Object> ids1(List<jsonentities.fu1.Entity> es) {
        List<Object> out = new ArrayList<>();
        for (var e : es) out.add(e.get("id"));
        return out;
    }

    static void filterFu1() {
        Check.section("FU1: filters");
        var es = jsonentities.fu1.Entities.parse(PEOPLE);
        java.util.function.Function<List<jsonentities.fu1.Filter>, List<Object>> q =
                fs -> ids1(jsonentities.fu1.Query.run(es, fs, List.of()));
        Check.eq("=", q.apply(List.of(jsonentities.fu1.Filter.of("city", "=", "Oslo"))), List.of(1L, 4L));
        Check.eq(">= skips non-numbers", q.apply(List.of(jsonentities.fu1.Filter.of("age", ">=", 34))), List.of(1L, 3L, 5L));
        Check.eq("AND", q.apply(List.of(jsonentities.fu1.Filter.of("age", "=", 34), jsonentities.fu1.Filter.of("score", ">", 8))), List.of(1L));
        Check.eq("int filter matches double field", q.apply(List.of(jsonentities.fu1.Filter.of("score", "=", 7.0))), List.of(3L));
        Check.eq("= null matches null and missing", q.apply(List.of(jsonentities.fu1.Filter.of("city", "=", null))), List.of(3L));
        Check.eq("= null on missing field", q.apply(List.of(jsonentities.fu1.Filter.of("score", "=", null))), List.of(2L));
        Check.eq("!= is NOT =, includes missing", q.apply(List.of(jsonentities.fu1.Filter.of("city", "!=", "Oslo"))), List.of(2L, 3L, 5L));
        Check.eq("string <", q.apply(List.of(jsonentities.fu1.Filter.of("name", "<", "C"))), List.of(1L, 2L));
        Check.eq("type mismatch never orders", q.apply(List.of(jsonentities.fu1.Filter.of("name", ">", 0))), List.of());
        var zeros = jsonentities.fu1.Entities.parse("[{\"z\":-0.0},{\"z\":0},{\"z\":1e-9}]");
        Check.eq("-0.0 equals 0", jsonentities.fu1.Query.run(zeros, List.of(jsonentities.fu1.Filter.of("z", "=", 0)), List.of()).size(), 2);
        Check.eq("-0.0 equals 0 (FU2)", jsonentities.fu2.Query.run(jsonentities.fu2.Entities.parse("[{\"z\":-0.0}]"),
                List.of(jsonentities.fu2.Filter.of("z", "=", 0)), List.of()).size(), 1);
        Check.eq("no filters keeps all", q.apply(List.of()).size(), 5);
        Check.eq("unknown op", msg(() -> jsonentities.fu1.Filter.of("a", "~", 1)), "unknown operator '~'");
        Check.eq("ordering op with null rejected", err(() -> jsonentities.fu1.Filter.of("a", "<", null)), "IllegalArgumentException");
    }

    static void sortFu1() {
        Check.section("FU1: multi-key sort");
        var es = jsonentities.fu1.Entities.parse(PEOPLE);
        java.util.function.Function<List<jsonentities.fu1.SortKey>, List<Object>> q =
                ks -> ids1(jsonentities.fu1.Query.run(es, List.of(), ks));
        Check.eq("score desc, nulls last, ties stable", q.apply(List.of(jsonentities.fu1.SortKey.desc("score"))), List.of(1L, 4L, 3L, 5L, 2L));
        Check.eq("score asc, nulls still last", q.apply(List.of(jsonentities.fu1.SortKey.asc("score"))), List.of(5L, 3L, 1L, 4L, 2L));
        Check.eq("two keys", q.apply(List.of(jsonentities.fu1.SortKey.desc("score"), jsonentities.fu1.SortKey.desc("name"))), List.of(4L, 1L, 3L, 5L, 2L));
        Check.eq("mixed types: numbers before strings", q.apply(List.of(jsonentities.fu1.SortKey.asc("age"), jsonentities.fu1.SortKey.asc("id"))),
                List.of(2L, 1L, 3L, 5L, 4L));
        Check.eq("city asc, null last", q.apply(List.of(jsonentities.fu1.SortKey.asc("city"))), List.of(1L, 4L, 2L, 5L, 3L));
        var r = jsonentities.fu1.Query.run(es, List.of(jsonentities.fu1.Filter.of("city", "=", "Rome")), List.of(jsonentities.fu1.SortKey.desc("age")));
        Check.eq("filter then sort", ids1(r), List.of(5L, 2L));
        var bools = jsonentities.fu1.Entities.parse("[{\"b\":true},{\"b\":false},{\"b\":1}]");
        Check.eq("booleans after numbers, false < true", jsonentities.fu1.Query.run(bools, List.of(), List.of(jsonentities.fu1.SortKey.asc("b"))).toString(),
                "[{b=1}, {b=false}, {b=true}]");
    }

    static final String ORDERS = "[" +
            "{\"id\":1,\"customer\":{\"name\":\"Ann\",\"address\":{\"city\":\"Oslo\"}},\"items\":[{\"sku\":\"a\",\"price\":5},{\"sku\":\"b\",\"price\":120}],\"tags\":[\"gift\",\"rush\"]}," +
            "{\"id\":2,\"customer\":{\"name\":\"Bob\",\"address\":{\"city\":\"Rome\"}},\"items\":[{\"sku\":\"c\",\"price\":50}],\"tags\":[]}," +
            "{\"id\":3,\"customer\":{\"name\":\"Cy\"},\"items\":[],\"tags\":[\"gift\"]}," +
            "{\"id\":4,\"customer\":null,\"items\":[{\"sku\":\"d\",\"price\":99.5},{\"sku\":\"e\"}]}]";

    static List<Object> ids2(List<jsonentities.fu2.Entity> es) {
        List<Object> out = new ArrayList<>();
        for (var e : es) out.add(e.get("id"));
        return out;
    }

    static void nestedFu2() {
        Check.section("FU2: dotted paths and arrays");
        var es = jsonentities.fu2.Entities.parse(ORDERS);
        var a = es.get(0);
        Check.eq("a.b.c", a.get("customer.address.city"), "Oslo");
        Check.eq("array index", a.get("items.1.sku"), "b");
        Check.eq("index out of range", a.get("items.5.sku"), null);
        Check.eq("missing step", es.get(2).get("customer.address.city"), null);
        Check.eq("through null", es.get(3).get("customer.name"), null);
        Check.eq("fan-out over array of objects", a.values("items.price"), List.of(5L, 120L));
        Check.eq("terminal array expands", a.values("tags"), List.of("gift", "rush"));
        Check.eq("element without the field is skipped", es.get(3).values("items.price"), List.of(99.5));
        Check.eq("has", es.get(1).has("tags") + "," + es.get(2).has("customer.address"), "false,false");
        Check.eq("empty segment rejected", msg(() -> a.get("customer..name")), "empty segment in path 'customer..name'");
        Check.eq("flat input still works", jsonentities.fu2.Entities.parse("[{\"x\":1}]").get(0).get("x"), 1L);
    }

    static void filterSortFu2() {
        Check.section("FU2: filters and sort on paths");
        var es = jsonentities.fu2.Entities.parse(ORDERS);
        java.util.function.Function<List<jsonentities.fu2.Filter>, List<Object>> q =
                fs -> ids2(jsonentities.fu2.Query.run(es, fs, List.of()));
        Check.eq("nested =", q.apply(List.of(jsonentities.fu2.Filter.of("customer.address.city", "=", "Rome"))), List.of(2L));
        Check.eq("any item price > 100", q.apply(List.of(jsonentities.fu2.Filter.of("items.price", ">", 100))), List.of(1L));
        Check.eq("any item price >= 50", q.apply(List.of(jsonentities.fu2.Filter.of("items.price", ">=", 50))), List.of(1L, 2L, 4L));
        Check.eq("array contains", q.apply(List.of(jsonentities.fu2.Filter.of("tags", "=", "gift"))), List.of(1L, 3L));
        Check.eq("!= means none equal", q.apply(List.of(jsonentities.fu2.Filter.of("tags", "!=", "gift"))), List.of(2L, 4L));
        Check.eq("= null when path reaches nothing", q.apply(List.of(jsonentities.fu2.Filter.of("customer.address", "=", null))), List.of(3L, 4L));
        Check.eq("AND with nested", q.apply(List.of(jsonentities.fu2.Filter.of("tags", "=", "gift"), jsonentities.fu2.Filter.of("customer.name", "=", "Cy"))), List.of(3L));
        var sorted = jsonentities.fu2.Query.run(es, List.of(), List.of(jsonentities.fu2.SortKey.asc("customer.name")));
        Check.eq("sort by nested, null last", ids2(sorted), List.of(1L, 2L, 3L, 4L));
        var byFirst = jsonentities.fu2.Query.run(es, List.of(), List.of(jsonentities.fu2.SortKey.desc("items.0.price")));
        Check.eq("sort by indexed path", ids2(byFirst), List.of(4L, 2L, 1L, 3L));
        Check.eq("sort on multi-valued path rejected", err(() -> jsonentities.fu2.Query.run(es, List.of(), List.of(jsonentities.fu2.SortKey.asc("items.price")))),
                "IllegalArgumentException");
        Check.eq("sort on object rejected", err(() -> jsonentities.fu2.Query.run(es, List.of(), List.of(jsonentities.fu2.SortKey.asc("customer")))),
                "IllegalArgumentException");
    }

    static void pagingFu2() {
        Check.section("FU2: cursor pagination");
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < 23; i++) sb.append(i == 0 ? "" : ",").append("{\"id\":").append(i).append(",\"even\":").append(i % 2 == 0).append("}");
        var es = jsonentities.fu2.Entities.parse(sb.append("]").toString());
        List<jsonentities.fu2.Filter> fs = List.of(jsonentities.fu2.Filter.of("even", "=", true));   // 12 items
        List<jsonentities.fu2.SortKey> ks = List.of(jsonentities.fu2.SortKey.desc("id"));
        List<Object> seen = new ArrayList<>();
        List<Integer> sizes = new ArrayList<>();
        String cursor = null;
        int pages = 0;
        do {
            var p = jsonentities.fu2.Query.page(es, fs, ks, 5, cursor);
            seen.addAll(ids2(p.items));
            sizes.add(p.items.size());
            cursor = p.nextCursor;
        } while (cursor != null && ++pages < 10);
        Check.eq("page sizes", sizes, List.of(5, 5, 2));
        Check.eq("all items once, in order", seen, List.of(22L, 20L, 18L, 16L, 14L, 12L, 10L, 8L, 6L, 4L, 2L, 0L));
        var exact = jsonentities.fu2.Query.page(es, fs, ks, 12, null);
        Check.eq("exact fit: no next cursor", exact.items.size() + " " + exact.nextCursor, "12 null");
        Check.eq("empty result", jsonentities.fu2.Query.page(es, List.of(jsonentities.fu2.Filter.of("id", ">", 100)), ks, 5, null).items.size(), 0);
        String c1 = jsonentities.fu2.Query.page(es, fs, ks, 5, null).nextCursor;
        Check.eq("cursor from another query rejected", msg(() -> jsonentities.fu2.Query.page(es, List.of(), ks, 5, c1)), "cursor belongs to a different query");
        Check.eq("cursor rejected when only the value type differs (true vs \"true\")",
                msg(() -> jsonentities.fu2.Query.page(es, List.of(jsonentities.fu2.Filter.of("even", "=", "true")), ks, 5, c1)),
                "cursor belongs to a different query");
        Check.eq("garbage cursor rejected", msg(() -> jsonentities.fu2.Query.page(es, fs, ks, 5, "!!not-base64")), "malformed cursor");
        Check.eq("limit 0 rejected", err(() -> jsonentities.fu2.Query.page(es, fs, ks, 0, null)), "IllegalArgumentException");
    }

    static void errorsFu2() {
        Check.section("FU2: error messages with position");
        java.util.function.Function<String, String> m = s -> msg(() -> jsonentities.fu2.Entities.parse(s));
        Check.eq("missing comma", m.apply("[{\"a\":1 \"b\":2}]"), "expected ',' or '}' after value of \"a\", found '\"' at line 1, column 9 (offset 8)");
        Check.eq("line and column", m.apply("[\n  {\"a\": 1},\n  {\"a\": tru}\n]"), "invalid literal 'tru', expected 'true' at line 3, column 9 (offset 22)");
        Check.eq("trailing comma in top array", m.apply("[{\"a\":1},]"), "expected an object as element 1, found ']' at line 1, column 10 (offset 9)");
        Check.eq("not an array", m.apply("  {\"a\":1}"), "expected '[' to start an array of objects, found '{' at line 1, column 3 (offset 2)");
        Check.eq("element not an object", m.apply("[{}, 7]"), "expected an object as element 1, found '7' at line 1, column 6 (offset 5)");
        Check.eq("unterminated string points at its start", m.apply("[{\"name\":\"Ann}]"), "unterminated string (opened here) at line 1, column 10 (offset 9)");
        Check.eq("bad escape", m.apply("[{\"a\":\"x\\qy\"}]"), "invalid escape '\\q' in string at line 1, column 9 (offset 8)");
        Check.eq("bad unicode escape", m.apply("[{\"a\":\"\\u12g4\"}]"), "invalid \\u escape, expected 4 hex digits at line 1, column 8 (offset 7)");
        Check.eq("raw newline in string", m.apply("[{\"a\":\"x\ny\"}]"), "unescaped control character U+000A in string at line 1, column 9 (offset 8)");
        Check.eq("leading zero", m.apply("[{\"a\":012}]"), "invalid number: leading zeros are not allowed at line 1, column 8 (offset 7)");
        Check.eq("bare minus", m.apply("[{\"a\":-}]"), "invalid number: expected a digit after '-', found '}' at line 1, column 8 (offset 7)");
        Check.eq("unquoted key", m.apply("[{a:1}]"), "expected a string key in object, found 'a' at line 1, column 3 (offset 2)");
        Check.eq("missing colon", m.apply("[{\"a\" 1}]"), "expected ':' after key \"a\", found '1' at line 1, column 7 (offset 6)");
        Check.eq("truncated", m.apply("[{\"a\":[1,2"), "expected ',' or ']' in array, found end of input at line 1, column 11 (offset 10)");
        Check.eq("trailing garbage", m.apply("[] x"), "unexpected 'x' after the end of the JSON value at line 1, column 4 (offset 3)");
        Check.eq("empty input", m.apply(""), "expected '[' to start an array of objects, found end of input at line 1, column 1 (offset 0)");
        var ex = attemptParse("[\n{\"a\":}]");
        Check.eq("exception exposes line/column/offset", ex == null ? "none" : ex.line + ":" + ex.column + ":" + ex.offset, "2:6:7");
        String deep = "[".repeat(10000) + "]".repeat(10000);
        Check.eq("deep nesting is an error, not a stack overflow", msg(() -> jsonentities.fu2.JsonParser.parse(deep)),
                "nesting deeper than 512 levels at line 1, column 513 (offset 512)");
        Check.eq("512 levels is fine", err(() -> jsonentities.fu2.JsonParser.parse("[".repeat(512) + "]".repeat(512))), "no exception");
    }

    static jsonentities.fu2.JsonParseException attemptParse(String s) {
        try { jsonentities.fu2.Entities.parse(s); return null; }
        catch (jsonentities.fu2.JsonParseException e) { return e; }
    }

    /** Random values written with a reference writer must parse back to the same thing in all three parsers. */
    static void randomRoundTrip() {
        Check.section("all versions: random round trip");
        Random r = new Random(11);
        int bad = 0;
        for (int i = 0; i < 300; i++) {
            Object v = randomValue(r, 0);
            String json = write(v, r);
            String want = String.valueOf(v);
            if (!String.valueOf(jsonentities.base.JsonParser.parse(json)).equals(want)) bad++;
            if (!String.valueOf(jsonentities.fu1.JsonParser.parse(json)).equals(want)) bad++;
            if (!String.valueOf(jsonentities.fu2.JsonParser.parse(json)).equals(want)) bad++;
        }
        Check.eq("300 random documents x 3 parsers", bad, 0);
    }

    static Object randomValue(Random r, int depth) {
        int k = r.nextInt(depth > 3 ? 5 : 7);
        switch (k) {
            case 0: return null;
            case 1: return r.nextBoolean();
            case 2: return (long) (r.nextInt(2000) - 1000);
            case 3: return r.nextInt(1000) / 8.0 + 0.5;
            case 4: {
                StringBuilder sb = new StringBuilder();
                String pool = "ab \"\\/\n\té\u0001z";
                for (int i = r.nextInt(6); i > 0; i--) sb.append(pool.charAt(r.nextInt(pool.length())));
                return sb.toString();
            }
            case 5: {
                List<Object> l = new ArrayList<>();
                for (int i = r.nextInt(4); i > 0; i--) l.add(randomValue(r, depth + 1));
                return l;
            }
            default: {
                Map<String, Object> m = new LinkedHashMap<>();
                for (int i = r.nextInt(4); i > 0; i--) m.put("k" + r.nextInt(10), randomValue(r, depth + 1));
                return m;
            }
        }
    }

    static String write(Object v, Random r) {
        String ws = r.nextBoolean() ? "" : " \n";
        if (v == null || v instanceof Boolean || v instanceof Number) return ws + v + ws;
        if (v instanceof String) {
            StringBuilder sb = new StringBuilder("\"");
            for (char c : ((String) v).toCharArray()) {
                if (c == '"' || c == '\\') sb.append('\\').append(c);
                else if (c == '\n') sb.append("\\n");
                else if (c == '\t') sb.append("\\t");
                else if (c < 0x20 || c > 0x7e) sb.append(String.format("\\u%04x", (int) c));
                else sb.append(c);
            }
            return sb.append('"').toString();
        }
        if (v instanceof List) {
            StringJoiner j = new StringJoiner(",", "[", "]");
            for (Object o : (List<?>) v) j.add(write(o, r));
            return ws + j + ws;
        }
        StringJoiner j = new StringJoiner(",", "{", "}");
        for (Map.Entry<?, ?> e : ((Map<?, ?>) v).entrySet()) j.add(ws + "\"" + e.getKey() + "\"" + ws + ":" + write(e.getValue(), r));
        return j.toString();
    }
}
