# JSON Entities: Parse, Filter, Sort, Page

**Company tags:** `LinkedIn`

> The statement is reconstructed from candidate reports. Confirm first: whether a library parser is allowed
> (here no: write it), how numbers should compare (here 1 == 1.0), where nulls sort (here last in both
> directions), and what a filter on an array field means (here: any element matches).

Input is a JSON string holding an array of objects. Turn it into entities, then query them.

| Version | Requirement |
|---|---|
| base | Small JSON parser (objects, arrays, strings with escapes, numbers, true/false/null); `Entities.parse` returns entities from an array of flat objects |
| FU1 | `Query.run(entities, filters, sorts)`: filters `field op value` (=, !=, <, <=, >, >=) combined with AND; multi-key sort, asc / desc, nulls last |
| FU2 | Dotted paths `a.b.c`, arrays of objects (`items.price`, `items.0.price`), cursor pagination, malformed-JSON errors with line / column |

## base

### Thought process
1. Recursive descent over one index `pos`: `value()` dispatches on the first character to `object()`,
   `array()`, `string()`, `number()` or a literal. Skip whitespace between tokens only.
2. Java mapping: object -> `LinkedHashMap` (keeps key order; a repeated key: last wins), array ->
   `ArrayList`, integer that fits -> `Long`, else `Double`, plus `String`, `Boolean`, `null`.
3. Strings: all eight escapes plus `\uXXXX`; a surrogate pair comes out right by appending both halves as
   chars. Raw control characters are an error (the spec requires escaping them).
4. Numbers follow the grammar exactly: `-?(0|[1-9]\d*)(\.\d+)?([eE][+-]?\d+)?`, so `01`, `1.`, `-` fail.
5. After the value, only whitespace may remain. `Entities.parse` checks the shape (array of objects, scalar
   values) separately from syntax, so the parser stays generic.

### Complexity
O(n) time in the input length; O(n) memory, recursion depth = nesting depth.

## FU1: filter and multi-key sort

### Thought process
1. `Filter(field, op, value)`; a list of filters is an AND, so a row is dropped at its first failing filter.
2. Comparison rules live in one place (`Values`), used by both filter and sort: numbers compare by value
   across Long / Double; `=` on other types is plain equality; ordering ops only for number-number or
   string-string, anything else is "no match" rather than an exception, because real data is dirty
   (`"age": "unknown"`).
3. Null / missing: both equal `null`; `!=` is exactly NOT `=`, so a row without the field passes
   `city != "Oslo"`. An ordering op with a null value is rejected when the filter is built.
4. Sort: one comparator walks the keys in order; nulls go last regardless of direction (direction flips
   only the non-null comparison). Mixed types get a fixed rank (numbers < strings < booleans) so the order is
   total. `List.sort` is stable, so equal rows keep input order.
5. Trade-off: SQL three-valued logic would make `!=` skip nulls; the two-valued rule is easier to explain,
   pick one and say it.

### Complexity
Filter O(n x f); sort O(n log n x k) for k sort keys.

## FU2: nested paths, arrays, pagination, positioned errors

### Thought process
1. Paths: `get("a.b.c")` walks maps; a numeric segment indexes an array (`items.0.price`). Missing step ->
   null. `values(path)` fans out: a non-numeric segment on an array of objects applies to each element, and
   a terminal array contributes its elements, so `items.price > 100` and `tags = "gift"` mean "any element"
   (the common document-store rule). `!=` stays NOT `=`, i.e. "no element equals".
2. Sorting needs one value per row: a path that reaches several values or an object throws with the path
   and row named, and suggests an index. Sort values are resolved once per row, not per comparison.
3. Pagination: the cursor is opaque Base64 of `v1:offset:queryFingerprint`. The fingerprint (filters and sorts as text,
   string values quoted so `"5"` and `5` differ) rejects a cursor reused with another filter / sort; the version tag lets the format change later. Trade-off: an offset
   cursor can skip or repeat rows if the data changes between pages; a keyset cursor (last row's sort values
   plus a unique id) fixes that but needs a unique field, so use it once the data is live.
4. Errors: `JsonParseException` with offset, line and column (computed only when throwing), and every
   message says what was expected and what was found (`found '}'`, `found end of input`, `U+000A` for
   control characters). An unterminated string points at its opening quote, a bad escape at its backslash.
   The top-level array is parsed by `parseEntities` itself, so "expected an object as element 1" carries
   the element's position.
5. Depth cap (512) turns hostile `[[[[...` input into an error instead of a `StackOverflowError`.

### Complexity
Parsing O(n). Filtering O(total values reached by the paths). Each page re-runs the query: O(n log n)
per page; caching the sorted result per fingerprint would make later pages O(limit).

## Running it as an AI-assisted round
- Split first: (1) parser, (2) entity shape check, (3) comparison rules, (4) query + paging, (5) error
  messages. Decide the comparison rules yourself and write them in the prompt; the assistant will
  otherwise pick inconsistent ones per operator.
- Prompt 1: "Write a recursive-descent JSON parser in Java 17, no libraries, one class over a String and an
  int pos. Map objects to LinkedHashMap, integers to Long (Double if it overflows), strict number grammar,
  all escapes including \uXXXX. Throw on trailing content."
- Prompt 2: "Add Filter(field, op, value) with = != < <= > >= ANDed, and SortKey(field, asc). Rules: numbers
  compare across Long/Double, ordering ops on mismatched types never match, != is NOT =, nulls sort last in
  both directions, stable sort. Put all comparisons in one helper class."
- Prompt 3: "Support dotted paths with array fan-out (any-element semantics) and numeric indexes, an opaque
  Base64 cursor with a query fingerprint, and parse errors that report line, column, expected and found."
- Check its output for: `1.` / `01` / `-` accepted; `\u` reading past the end; `peek()` at end of input;
  `Integer` vs `Long` equality (`Long.equals(Integer)` is false); nulls-last broken in desc order (negating
  the whole comparator); recursion with no depth cap. Run a random write-then-parse round trip.
- Say out loud: any-element filter semantics, `!=` on missing fields, offset vs keyset cursors, and why
  shape errors are separate from syntax errors.
