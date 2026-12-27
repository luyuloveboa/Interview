# Customer Revenue with Referrals

**Company tags:** `Databricks`

Source: Databricks technical phone screen, “classic customer revenue problem” with a nested-referral variant. Recent reports: [Databricks interview trends 2026 Q4](https://www.1point3acres.com/interview/guides/databricks-interview-trend-2026q4) (“Revenue Tracking System with Referrals”, 5 mentions May–Nov 2026), [PracHub: Track Customer Revenue and Referral Revenue](https://prachub.com/coding-questions/track-customer-revenue-and-referral-revenue) (operation-list form, FU2 here), [PracHub: Customer Revenue Index with Referrals and Threshold Queries](https://prachub.com/interview-questions/design-a-customer-revenue-index-with-referrals-and-threshold-queries) (Aug 2026).

| Version | Requirement |
|---------|-------------|
| base | `insert(revenue)` / `insert(revenue, referrerId)` return ids 0, 1, 2…; total = own + direct referrals’ revenue; `lowestK(k, minTotal)`: k lowest totals strictly above `minTotal`, ties by id |
| FU1 | Nested referrals: total = own + every direct and indirect referral’s revenue |
| FU2 | Operation list `add` / `add_referral` / `top_direct k` / `top_nested k` (highest first), invalid op → `"ERROR"` with no state change; thread-safe |

## base

Keep `own[]`, `total[]` and a `TreeSet<(total, id)>`. A referral changes only the referrer’s total: **remove** its entry, update, **re-insert** (never change a key while it is in the tree). `lowestK` starts at `tailSet((minTotal, MAX_ID), exclusive)`, which skips every total ≤ `minTotal`, and walks k entries. insert O(log n), lowestK O(log n + k). Failed inserts (negative revenue, unknown referrer) are checked before an id is handed out, so they use no id. Totals are `long` (100k × 1e9 overflows `int`).

Trade-off: sorting on every query is O(n log n) and fine when queries are rare; a size-k heap is O(n log k) per query; the ordered set wins when queries are frequent, because each insert touches at most two entries.

## FU1

A new customer is always a leaf and revenue never changes, so an insert adds its revenue to every ancestor: walk the parent chain and remove/update/re-insert each ancestor. O(depth · log n) per insert. Parents always have smaller ids, so there are no cycles.

Trade-off: a long chain (depth ~ n) makes inserts O(n log n). If inserts far outnumber queries, rebuild instead: one reverse pass over ids (children before parents) gives every nested total in O(n), then sort at query time. Euler tour + Fenwick tree gives fast subtree sums for one customer, but ranking still needs every changed total re-ordered, so it doesn’t help `lowestK`.

## FU2

Two `TreeSet`s ordered high-to-low then by id: own revenue (inserted once, never changes) and nested totals (updated along the ancestor chain as FU1). Validation runs fully before any change: op must be `Object[]` with a known name and argument count; numbers must be `Integer` or `Long` (Boolean, Double, String rejected, mirroring Python’s “bool is not an int” rule); revenue in [0, 1e9]; referrer an existing id; at most `maxCustomers` (100,000) customers. k ≤ 0 is valid and returns `[]`. Every public method is `synchronized`, so each op is atomic when the tracker is shared.

## In the interview

“I keep each customer’s total in an array plus a TreeSet ordered by (total, id). When a referral comes in, the referrer’s total changes, so I remove its old entry, update, and re-insert, because mutating a key inside a TreeSet breaks it. lowestK is a tailSet strictly above the threshold, so it costs log n plus k. For nested referrals I walk up the parent pointers and do the same remove/update/insert for every ancestor, which is O(depth log n); if chains are deep and queries rare, I’d recompute all totals in one reverse pass by id instead, since parents always have smaller ids. Totals are longs, failed inserts use no id, and ties go to the smaller id.”
