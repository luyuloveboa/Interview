package inmemorysql;

import inmemorysql.base.SQLManager;
import java.util.*;
import testutil.Check;

public class InMemorySQLTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        base();
        randomVsReference();
    }

    static List<String> row(String... v) { return List.of(v); }
    static List<String> cond(String col, String op, String v) { return List.of(col, op, v); }

    /** The problem's table: users(name, age) with Alice 30, Bob 25, Charlie 35, Mary 25. */
    static SQLManager users() {
        SQLManager db = new SQLManager();
        db.createTable("users", List.of("name", "age"));
        db.insert("users", row("Alice", "30"));
        db.insert("users", row("Bob", "25"));
        db.insert("users", row("Charlie", "35"));
        db.insert("users", row("Mary", "25"));
        return db;
    }

    static void base() {
        Check.section("In-memory SQL: base");
        Check.eq("ex: age > 28", () -> users().select("users", List.of(cond("age", ">", "28")), List.of()), List.of(0, 2));
        Check.eq("ex: age > 25 AND name < C", () -> users().select("users", List.of(cond("age", ">", "25"), cond("name", "<", "C")), List.of()), List.of(0));
        Check.eq("ex: order by name", () -> users().select("users", List.of(cond("age", ">", "20")), List.of("name")), List.of(0, 1, 2, 3));
        Check.eq("ex: order by age, name", () -> users().select("users", List.of(cond("age", ">", "24")), List.of("age", "name")), List.of(1, 3, 0, 2));

        Check.eq("no conditions, no order: every row in insertion order", () -> users().select("users", List.of(), List.of()), List.of(0, 1, 2, 3));
        Check.eq("= on a number", () -> users().select("users", List.of(cond("age", "=", "25")), List.of()), List.of(1, 3));
        Check.eq("= on a string", () -> users().select("users", List.of(cond("name", "=", "Mary")), List.of()), List.of(3));
        Check.eq("nothing matches", () -> users().select("users", List.of(cond("age", ">", "100")), List.of()), List.of());
        Check.eq("contradictory conditions", () -> users().select("users", List.of(cond("age", ">", "30"), cond("age", "<", "30")), List.of()), List.of());
        Check.eq("empty table", () -> {
            SQLManager db = new SQLManager();
            db.createTable("t", List.of("a"));
            return db.select("t", List.of(cond("a", "=", "1")), List.of("a"));
        }, List.of());
        Check.eq("order by age only: ties keep insertion order (Bob 1 before Mary 3)",
                () -> users().select("users", List.of(), List.of("age")), List.of(1, 3, 0, 2));
        Check.eq("full ties on every order column keep insertion order", () -> {
            SQLManager db = new SQLManager();
            db.createTable("t", List.of("a", "b"));
            for (String[] r : new String[][]{{"1", "x"}, {"0", "y"}, {"1", "x"}, {"0", "y"}, {"1", "x"}}) db.insert("t", row(r));
            return db.select("t", List.of(), List.of("a", "b"));
        }, List.of(1, 3, 0, 2, 4));

        // type inference
        Check.eq("numbers compare as numbers: 9 < 10 (as strings \"10\" < \"9\")", () -> {
            SQLManager db = new SQLManager();
            db.createTable("t", List.of("n"));
            for (String v : new String[]{"10", "9", "100", "-5", "0"}) db.insert("t", row(v));
            return db.select("t", List.of(), List.of("n"));
        }, List.of(3, 4, 1, 0, 2));
        Check.eq("non-numbers compare as strings: \"10a\" < \"9a\"", () -> {
            SQLManager db = new SQLManager();
            db.createTable("t", List.of("s"));
            for (String v : new String[]{"9a", "10a"}) db.insert("t", row(v));
            return db.select("t", List.of(), List.of("s"));
        }, List.of(1, 0));
        Check.eq("negative number in a condition", () -> {
            SQLManager db = new SQLManager();
            db.createTable("t", List.of("n"));
            for (String v : new String[]{"-10", "-3", "4"}) db.insert("t", row(v));
            return db.select("t", List.of(cond("n", ">", "-5")), List.of());
        }, List.of(1, 2));
        Check.eq("mixed column: numbers sort before strings", () -> {
            SQLManager db = new SQLManager();
            db.createTable("t", List.of("v"));
            for (String v : new String[]{"b", "20", "a", "3"}) db.insert("t", row(v));
            return db.select("t", List.of(), List.of("v"));
        }, List.of(3, 1, 2, 0));
        Check.eq("number column vs string condition: every number < \"C\"", () -> users().select("users", List.of(cond("age", "<", "C")), List.of()), List.of(0, 1, 2, 3));
        Check.eq("\"007\" is the number 7", () -> {
            SQLManager db = new SQLManager();
            db.createTable("t", List.of("v"));
            db.insert("t", row("007"));
            db.insert("t", row("7"));
            return db.select("t", List.of(cond("v", "=", "7")), List.of());
        }, List.of(0, 1));
        Check.eq("beyond int range is still a number", () -> {
            SQLManager db = new SQLManager();
            db.createTable("t", List.of("v"));
            db.insert("t", row("3000000000"));
            db.insert("t", row("2147483647"));
            return db.select("t", List.of(cond("v", ">", "2147483647")), List.of());
        }, List.of(0));
        Check.eq("empty string is a string (sorts after numbers)", () -> {
            SQLManager db = new SQLManager();
            db.createTable("t", List.of("v"));
            db.insert("t", row(""));
            db.insert("t", row("5"));
            return db.select("t", List.of(), List.of("v"));
        }, List.of(1, 0));
        Check.eq("string compare is case-sensitive: \"B\" < \"a\"", () -> {
            SQLManager db = new SQLManager();
            db.createTable("t", List.of("v"));
            db.insert("t", row("a"));
            db.insert("t", row("B"));
            return db.select("t", List.of(), List.of("v"));
        }, List.of(1, 0));

        // tables and columns
        Check.eq("row ids are per table", () -> {
            SQLManager db = users();
            db.createTable("pets", List.of("kind"));
            db.insert("pets", row("cat"));
            db.insert("pets", row("dog"));
            return db.select("pets", List.of(cond("kind", "=", "dog")), List.of());
        }, List.of(1));
        Check.eq("order by a column that is not first, then a condition on another", () -> {
            SQLManager db = new SQLManager();
            db.createTable("t", List.of("a", "b", "c"));
            db.insert("t", row("x", "3", "keep"));
            db.insert("t", row("y", "1", "keep"));
            db.insert("t", row("z", "2", "drop"));
            db.insert("t", row("w", "0", "keep"));
            return db.select("t", List.of(cond("c", "=", "keep")), List.of("b"));
        }, List.of(3, 1, 0));
        Check.eq("100 columns", () -> {
            SQLManager db = new SQLManager();
            List<String> cols = new ArrayList<>();
            for (int i = 0; i < 100; i++) cols.add("c" + i);
            db.createTable("wide", cols);
            for (int r = 0; r < 3; r++) {
                List<String> vals = new ArrayList<>();
                for (int i = 0; i < 100; i++) vals.add(String.valueOf(i == 99 ? 10 - r : r));
                db.insert("wide", vals);
            }
            return db.select("wide", List.of(cond("c0", ">", "-1")), List.of("c99"));
        }, List.of(2, 1, 0));
        Check.eq("inserts after a select get the next ids", () -> {
            SQLManager db = users();
            db.select("users", List.of(), List.of("name"));
            db.insert("users", row("Aaron", "1"));
            return db.select("users", List.of(), List.of("name"));
        }, List.of(4, 0, 1, 2, 3));
    }

    // ---------- independent reference: regex type check, explicit id tie-break ----------

    static int refCmp(String a, String b) {
        boolean na = a.matches("[+-]?\\d{1,18}"), nb = b.matches("[+-]?\\d{1,18}");
        if (na && nb) return Long.compare(Long.parseLong(a), Long.parseLong(b));
        if (na != nb) return na ? -1 : 1;
        return a.compareTo(b);
    }

    static List<Integer> refSelect(List<String> cols, List<List<String>> rows, List<List<String>> conds, List<String> order) {
        List<Integer> ids = new ArrayList<>();
        for (int id = 0; id < rows.size(); id++) {
            boolean ok = true;
            for (List<String> c : conds) {
                int r = refCmp(rows.get(id).get(cols.indexOf(c.get(0))), c.get(2));
                ok &= c.get(1).equals("=") ? r == 0 : c.get(1).equals(">") ? r > 0 : r < 0;
            }
            if (ok) ids.add(id);
        }
        ids.sort((a, b) -> {
            for (String o : order) {
                int i = cols.indexOf(o), r = refCmp(rows.get(a).get(i), rows.get(b).get(i));
                if (r != 0) return r;
            }
            return Integer.compare(a, b);                            // explicit, not relying on stability
        });
        return ids;
    }

    static final String[] POOL = {"-3", "0", "2", "7", "10", "25", "007", "a", "b", "B", "ab", "10a", "", "Mary", "zz"};

    static void randomVsReference() {
        Check.section("In-memory SQL: random tables and queries vs reference");
        Check.eq("2000 random queries", () -> {
            Random r = new Random(1);
            for (int t = 0; t < 100; t++) {
                SQLManager db = new SQLManager();
                int nc = 1 + r.nextInt(4);
                List<String> cols = new ArrayList<>();
                for (int i = 0; i < nc; i++) cols.add("c" + i);
                db.createTable("t", cols);
                List<List<String>> rows = new ArrayList<>();
                int nr = r.nextInt(30);
                for (int i = 0; i < nr; i++) {
                    List<String> vals = new ArrayList<>();
                    for (int c = 0; c < nc; c++) vals.add(POOL[r.nextInt(POOL.length)]);
                    rows.add(vals);
                    db.insert("t", vals);
                }
                for (int q = 0; q < 20; q++) {
                    List<List<String>> conds = new ArrayList<>();
                    for (int k = r.nextInt(3); k > 0; k--)
                        conds.add(cond(cols.get(r.nextInt(nc)), new String[]{"=", ">", "<"}[r.nextInt(3)], POOL[r.nextInt(POOL.length)]));
                    List<String> order = new ArrayList<>();
                    for (int k = r.nextInt(3); k > 0; k--) order.add(cols.get(r.nextInt(nc)));
                    List<Integer> got = db.select("t", conds, order), exp = refSelect(cols, rows, conds, order);
                    if (!got.equals(exp)) return "table " + t + " query " + q + " " + conds + " order " + order + ": got " + got + " expected " + exp;
                }
            }
            return "ok";
        }, "ok");
        Check.eq("10^4 rows, 3 conditions, 3 order columns", () -> {
            Random r = new Random(2);
            SQLManager db = new SQLManager();
            List<String> cols = List.of("a", "b", "c");
            db.createTable("big", cols);
            List<List<String>> rows = new ArrayList<>();
            for (int i = 0; i < 10_000; i++) {
                List<String> vals = List.of(String.valueOf(r.nextInt(50)), POOL[r.nextInt(POOL.length)], String.valueOf(r.nextInt(1000) - 500));
                rows.add(vals);
                db.insert("big", vals);
            }
            List<List<String>> conds = List.of(cond("a", ">", "5"), cond("a", "<", "45"), cond("c", ">", "-400"));
            List<String> order = List.of("b", "a", "c");
            return db.select("big", conds, order).equals(refSelect(cols, rows, conds, order));
        }, true);
    }
}
