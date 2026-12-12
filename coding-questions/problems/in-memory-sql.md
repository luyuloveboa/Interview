# Design In-Memory SQL

**Company tags:** `OpenAI`

Design an in-memory database with `SQLManager`:

| Method | Behaviour |
|---|---|
| `createTable(tableName, columnNames)` | new table with fixed columns (names unique, untyped) |
| `insert(tableName, values)` | append a row; row IDs start at 0 per table; each value is a **number** if it is a valid integer (`"123"`), otherwise a **string** |
| `select(tableName, conditions, orderBy)` | IDs of rows matching **all** `[column, op, value]` conditions (`=`, `>`, `<`), sorted ascending by the `orderBy` columns (first column, then second, ...); empty `orderBy` = insertion order |

Code: `src/inmemorysql/base/SQLManager.java`. All queries are valid (tables and columns exist); up to 100 columns.

## base

### Thought process
1. **Storage:** per table, a `Map<column name, position>` and a `List<Object[]> rows`. The row ID is just the
   index in the list, so "auto-increment from 0 per table" is free.
2. **Type inference once, at insert:** `parse(s)` = `Long.parseLong(s)` if it succeeds, else keep the `String`.
   Storing the parsed value (a `Long` or a `String`) means `select` never re-parses rows. `long` instead of `int` so
   `"3000000000"` is still a number; something beyond `long` falls back to a string.
3. **One comparison function** used by both filtering and sorting:
   - number vs number: numeric (`9 < 10`, though as strings `"10" < "9"`);
   - string vs string: lexicographic, case-sensitive (`"Charlie" > "C"` because `"C"` is a prefix);
   - number vs string (a mixed column, or `age < "C"`): the problem doesn't say, so pick a **total order**:
     every number is smaller than every string (SQLite does the same). A total order matters: the sort needs a
     consistent comparator, and filters then behave predictably.
4. **`select`:**
   - resolve each condition once: column position, operator, and the condition value parsed with the same `parse`
     (so `"25"` in a condition is the number 25);
   - scan rows in ID order, keep a row if every condition holds (`compare(cell, value)` is `== 0`, `> 0`, `< 0`
     for `=`, `>`, `<`); stop checking a row at its first failing condition;
   - if `orderBy` is non-empty, sort the IDs with a comparator that walks the order columns and returns the first
     non-zero comparison. `List.sort` is **stable**, and the IDs are already in insertion order, so rows tied on
     every order column keep insertion order.

### Example
The problem's table (IDs 0-3: Alice 30, Bob 25, Charlie 35, Mary 25):

| Query | Matching (in ID order) | Sort | Result |
|---|---|---|---|
| `age > 28` | 0 (30), 2 (35) | none | `[0, 2]` |
| `age > 25`, `name < "C"` | age: 0, 2; name: "Alice" < "C" yes, "Charlie" < "C" no (longer, same prefix) | none | `[0]` |
| `age > 20`, order `name` | 0, 1, 2, 3 | Alice, Bob, Charlie, Mary | `[0, 1, 2, 3]` |
| `age > 24`, order `age, name` | 0, 1, 2, 3 | age 25: Bob (1), Mary (3) by name; then 30 (0), 35 (2) | `[1, 3, 0, 2]` |

### Complexity
Let `R` = rows in the table, `C` = conditions, `K` = order columns, `M` = matching rows.
- `createTable`: O(columns). `insert`: O(columns) (one parse per value).
- `select`: scan O(R * C); sort O(M log M * K). Space O(M) for the result.

## Talking points
- **Parse on write, not on read:** values are typed once at insert; queries compare stored `Long`/`String` objects.
- **Mixed types need a rule.** "Numbers before strings" is a simple total order; the alternative (compare
  everything as strings when types differ) is not transitive across a column (`9 < 10` numerically, `"10" < "9"` as
  strings, `"9" < "9a"`), which can break the sort.
- **Stable sort for ties:** scanning in ID order then a stable sort gives "insertion order" for ties without adding
  the ID as a last sort key (adding it is the safe choice in languages whose default sort isn't stable).
- **Edge cases chosen and tested:** `"007"` is the number 7 (so it equals `"7"`), negative numbers are numbers,
  `""` is a string, values beyond `int` are still numbers, string comparison is case-sensitive (`"B" < "a"`).
- **Scaling the scan:** for frequent equality filters keep a per-column `HashMap<value, List<id>>`; for range
  filters and ordering, a per-column `TreeMap<value, List<id>>` (with the same comparator) gives O(log R + M)
  lookups. Pick the most selective indexed condition, then check the rest on those rows.
- **Extensions:** `OR` (a list of AND-groups), `DESC` per column (negate that column's comparison), `LIMIT`
  (a heap of size k instead of a full sort), typed columns (decide the type from the first value and reject others).
