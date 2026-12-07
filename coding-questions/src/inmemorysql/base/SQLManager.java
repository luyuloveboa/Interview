package inmemorysql.base;

import java.util.*;

public class SQLManager {
    private static class Table {
        final Map<String, Integer> col = new HashMap<>();           // column name -> position in a row
        final List<Object[]> rows = new ArrayList<>();               // row id = index; each cell is a Long or a String
    }

    private final Map<String, Table> tables = new HashMap<>();

    public SQLManager() {}

    public void createTable(String tableName, List<String> columnNames) {
        Table t = new Table();
        for (int i = 0; i < columnNames.size(); i++) t.col.put(columnNames.get(i), i);
        tables.put(tableName, t);
    }

    /** Row id = number of rows already in this table (0, 1, 2, ...). Types are inferred once, here. */
    public void insert(String tableName, List<String> values) {
        Object[] row = new Object[values.size()];
        for (int i = 0; i < row.length; i++) row[i] = parse(values.get(i));
        tables.get(tableName).rows.add(row);
    }

    /** IDs of the rows matching every condition, sorted by orderBy (ascending); ties keep insertion order. */
    public List<Integer> select(String tableName, List<List<String>> conditions, List<String> orderBy) {
        Table t = tables.get(tableName);

        // Resolve each condition once: column position, operator, parsed value.
        int n = conditions.size();
        int[] condCol = new int[n];
        String[] op = new String[n];
        Object[] value = new Object[n];
        for (int i = 0; i < n; i++) {
            List<String> c = conditions.get(i);
            condCol[i] = t.col.get(c.get(0));
            op[i] = c.get(1);
            value[i] = parse(c.get(2));
        }

        List<Integer> ids = new ArrayList<>();                       // scanned in id order = insertion order
        for (int id = 0; id < t.rows.size(); id++) {
            Object[] row = t.rows.get(id);
            boolean ok = true;
            for (int i = 0; i < n && ok; i++) {
                int r = compare(row[condCol[i]], value[i]);
                ok = switch (op[i]) {
                    case "=" -> r == 0;
                    case ">" -> r > 0;
                    case "<" -> r < 0;
                    default -> throw new IllegalArgumentException("unknown operator: " + op[i]);
                };
            }
            if (ok) ids.add(id);
        }

        if (!orderBy.isEmpty()) {
            int[] sortCol = new int[orderBy.size()];
            for (int i = 0; i < sortCol.length; i++) sortCol[i] = t.col.get(orderBy.get(i));
            ids.sort((a, b) -> {                                     // List.sort is stable: full ties stay in id order
                Object[] x = t.rows.get(a), y = t.rows.get(b);
                for (int c : sortCol) {
                    int r = compare(x[c], y[c]);
                    if (r != 0) return r;
                }
                return 0;
            });
        }
        return ids;
    }

    /** "123", "-5" -> Long (numeric compare); anything else ("abc", "", "12a", beyond long) -> String. */
    static Object parse(String s) {
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            return s;
        }
    }

    /**
     * Numbers compare numerically, strings lexicographically. A column (or a condition) can mix both, so pick a
     * total order for that case too: every number is smaller than every string (like SQLite).
     */
    static int compare(Object a, Object b) {
        if (a instanceof Long x && b instanceof Long y) return Long.compare(x, y);
        if (a instanceof String x && b instanceof String y) return x.compareTo(y);
        return a instanceof Long ? -1 : 1;
    }
}
