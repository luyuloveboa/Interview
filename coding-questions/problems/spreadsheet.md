# Design a Spreadsheet with Formula Evaluation

**Company tags:** `OpenAI` `Harvey` `Ramp` `Google`

Source: Hack2Hire listing — a variation of LeetCode 3484 Design Spreadsheet. Reported asked by
OpenAI, Ramp, and Harvey AI. Last reported 1 week ago (per the listing). Graph / DFS. Medium.

This pack implements the **follow-up API** (`boolean setCell`, cached O(1) `getCell`). The base
part is the same problem without cycle rejection and without caching; every `setCell` in the
base example below succeeds, so it returns `true` under the follow-up API.

## Part 1 — base: formulas evaluated on demand

Design a simplified spreadsheet that supports a grid of cells addressed like a standard
spreadsheet: columns labeled A through Z and rows numbered 1 through 100. Each cell can hold a
numeric value or a formula that references other cells.

Implement the `Spreadsheet` class:

- `Spreadsheet()` — Initializes the spreadsheet grid. All cells default to the value 0.0.
- `void setCell(String cell, String value)` — Stores a value in the cell identified by `cell`
  (e.g., `"A1"`, `"Z100"`). `value` is either a non-negative numeric string (e.g., `"1"`,
  `"3.14"`) or a formula string beginning with `"="`. A formula has the form
  `"=<term><op><term>"`, where each term is either a cell reference (e.g., `A1`) or a
  non-negative numeric literal, and `"<op>"` is one of `'+'`, `'-'`, `'*'`, `'/'`
  (e.g., `"=A1+5"`, `"=A1-C3"`).
- `double getCell(String cell)` — Returns the current numeric value of `cell` as a double.
  If `cell` has never been set, return 0.0. If `cell` stores a numeric value, return that
  value. If `cell` stores a formula, resolve all referenced cells at the time of this call.
  Values computed during one `getCell` call do not persist to future calls, so any `setCell`
  updates in between are reflected correctly.

Constraints:

- Column is a single uppercase letter `'A'`–`'Z'`.
- Row is an integer with 1 ≤ row ≤ 100.
- Formulas contain exactly two terms and one operator (`'+'`, `'-'`, `'*'`, `'/'`), with no
  whitespace.
- Formulas do not contain parentheses or nested expressions.
- Numeric strings and numeric literals are non-negative.
- Division by zero will not occur.
- It is guaranteed that the input contains no circular dependencies.

### Example 1

Input:

```text
["Spreadsheet", "setCell", "setCell", "setCell", "setCell", "setCell", "getCell", "setCell", "getCell", "getCell"]
[[], ["B1", "3"], ["C1", "=B1+B1"], ["D1", "=C1+B1"], ["E1", "=C1*B1"], ["F1", "=D1+E1"], ["F1"], ["B1", "4"], ["F1"], ["C1"]]
```

Output (base API; under the follow-up API each `setCell` returns `true`):

```text
[null, null, null, null, null, null, 27.0, null, 44.0, 8.0]
```

Explanation:

```text
Spreadsheet sheet = new Spreadsheet();
sheet.setCell("B1", "3");       // B1 stores the literal value 3.
sheet.setCell("C1", "=B1+B1");  // C1 stores a formula depending on B1.
sheet.setCell("D1", "=C1+B1");  // D1 stores a formula depending on C1 and B1.
sheet.setCell("E1", "=C1*B1");  // E1 stores a formula depending on C1 and B1.
sheet.setCell("F1", "=D1+E1");  // F1 stores a formula depending on D1 and E1.
sheet.getCell("F1");            // Returns 27.0. C1 = 3 + 3 = 6, D1 = 6 + 3 = 9, E1 = 6 × 3 = 18,
                                // and F1 = 9 + 18 = 27. During this call, C1 is reachable through
                                // both D1 and E1, but it should be evaluated only once and reused.
sheet.setCell("B1", "4");       // B1 is overwritten with the literal value 4.
sheet.getCell("F1");            // Returns 44.0. The new call reflects the updated B1 value:
                                // C1 = 8, D1 = 12, E1 = 32, and F1 = 44.
sheet.getCell("C1");            // Returns 8.0.
```

## Part 2 — follow-up: cycle rejection + cached values

Continue with the spreadsheet from the previous part. Now modify `setCell` to detect cycles
before accepting a formula. The cell dependency graph must remain a DAG (Directed Acyclic
Graph) at all times.

Update `setCell` as follows:

- `boolean setCell(String cell, String value)` stores `value` in the cell identified by `cell`
  (for example, `"A1"` or `"Z100"`):
  - If `value` is a numeric string, the update succeeds and returns `true`.
  - If `value` is a formula, the update succeeds only if the resulting spreadsheet would not
    contain a circular dependency. If accepting the formula would create a cycle, reject the
    update, leave the spreadsheet and dependency graph unchanged, and return `false`.
- After every successful `setCell` call, recompute and cache the values of the modified cell
  and all cells that directly or indirectly depend on it. Subsequent `getCell` calls must
  return the cached value in O(1) time without recursively evaluating formulas.

All other behavior remains the same as in the previous part. All constraints from the previous
question still apply, except that callers may now submit formulas that would create cycles.

### Example 2

Input:

```text
["Spreadsheet", "setCell", "setCell", "setCell", "getCell", "getCell"]
[[], ["A1", "1"], ["B1", "=A1+1"], ["A1", "=B1+1"], ["A1"], ["B1"]]
```

Output:

```text
[null, true, true, false, 1.0, 2.0]
```

Explanation:

```text
Spreadsheet sheet = new Spreadsheet();
sheet.setCell("A1", "1");       // Returns true.
sheet.setCell("B1", "=A1+1");   // Returns true. References A1. No path from A1 back to B1
                                // exists, so no cycle. Formula is stored.
sheet.setCell("A1", "=B1+1");   // Returns false. References B1. Since B1 → A1 already exists,
                                // adding A1 → B1 would create the cycle A1 → B1 → A1.
                                // Update rejected.
sheet.getCell("A1");            // Returns 1.0. A1 still holds "1" (the rejected update left it
                                // unchanged).
sheet.getCell("B1");            // Returns the cached value 2.0. B1 = A1 + 1 = 1.0 + 1.0 = 2.0.
```

## Files in this pack

| File | Contents |
|---|---|
| `src/spreadsheet/base/Spreadsheet.java` | Base implementation: void setCell, getCell evaluates on demand (per-call memo) |
| `src/spreadsheet/fu1/Spreadsheet.java` | Follow-up implementation: boolean setCell with cycle rejection, cached O(1) getCell |
| `test/spreadsheet/SpreadsheetBaseTest.java` | Base tests: Example 1 verbatim + corner cases |
| `test/spreadsheet/SpreadsheetTest.java` | Follow-up tests: both worked examples verbatim + corner cases (cycles, cache, overwrites) — 74 checks |
| `test/AllTests.java` | Registers the `Spreadsheet base` and `Spreadsheet` suites (run everything with `./run-tests.sh`) |

Run just these suites: `java -cp out AllTests "Spreadsheet base"` and `java -cp out AllTests "Spreadsheet"` (after compiling with `./run-tests.sh`, or `javac -d out $(find src test -name '*.java')` from `coding-questions/`).
