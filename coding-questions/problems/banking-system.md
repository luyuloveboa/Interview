# Design Banking System

**Company tags:** `Anthropic`

Implement a bank whose every operation carries a `timestamp`; timestamps are strictly increasing across
calls. Accounts are identified by string IDs and hold an integer balance. Invalid operations return a
sentinel (`false`, `-1` or `""`) and change nothing.

| Version | Adds |
|---|---|
| base | `createAccount`, `deposit`, `transfer` (returns the source's new balance, `-1` on failure) |
| FU1 | `topSpenders(n)`: outgoing total descending, then account ID ascending, formatted `"id(total)"` |
| FU2 | `pay`: withdraw now, and 24 h (86,400,000 ms) later credit 2% back (rounded down); `getPaymentStatus` |
| FU3 | `mergeAccounts(id1, id2)`: fold everything of id2 into id1 and delete id2; `getBalance(timeAt)`: historical balance |

## base: create / deposit / transfer

### Thought process
1. All operations are lookups by ID, so a `HashMap<String, Account>` gives O(1) per call. Nothing smarter is needed.
2. Design for the follow-ups: **every balance change goes through one private method `add(accountId, delta)`**
   that returns the new balance. Later versions (history in FU3) only need to change this one place.
3. Operations (`base/BankingSystem`):
   - `createAccount`: `false` if the ID exists, else put a new `Account` (balance 0).
   - `deposit`: `-1` if the account is missing, else `add(id, amount)`.
   - `transfer`: `-1` if source or target is missing, source == target, or `src.balance < amount`;
     otherwise `add(target, +amount)` then return `add(source, -amount)`.
4. Edge cases (tests "edge"): transfer to self fails even with funds; transferring exactly the whole balance
   is allowed (`<`, not `<=`); deposit of 0 is valid and returns the current balance.

### Example
Test "ex":

| t | Call | Result | Balances after |
|---|---|---|---|
| 1 | `createAccount(account1)` | `true` | a1 = 0 |
| 2 | `createAccount(account1)` | `false` (exists) | a1 = 0 |
| 3 | `createAccount(account2)` | `true` | a1 = 0, a2 = 0 |
| 4 | `deposit(non-existing, 2700)` | `-1` | unchanged |
| 5 | `deposit(account1, 2700)` | `2700` | a1 = 2700 |
| 6 | `transfer(account1 → account2, 2701)` | `-1` (2700 < 2701) | unchanged |
| 7 | `transfer(account1 → account2, 200)` | `2500` | a1 = 2500, a2 = 200 |

### Complexity
- Time: O(1) average per operation (hash map lookups; ID hashing is O(ID length)).
- Space: O(A), A = number of accounts.

## FU1: `topSpenders(n)`

### Thought process
1. "Outgoing" = money successfully transferred out (deposits and received money don't count; a failed
   transfer doesn't count). Add an `int outgoing` field to `Account`, incremented in `transfer` after validation.
2. `topSpenders` copies all IDs into a list and sorts with comparator: `outgoing` descending, then ID
   ascending; takes the first `min(n, size)` and formats `id + "(" + outgoing + ")"`.
3. Edge cases: no accounts → `[]`; `n` larger than the account count → all accounts; `n = 0` → `[]`; ties
   broken alphabetically.

### Example
Test "ex" (balances shown are correct; see the problem errata below):

| t | Call | Return | balance a1/a2/a3 | outgoing a1/a2/a3 |
|---|---|---|---|---|
| 1–3 | create a3, a2, a1 | `true` ×3 | 0/0/0 | 0/0/0 |
| 4–6 | deposit a2 2000, a3 3000, a1 4000 | 2000, 3000, 4000 | 4000/2000/3000 | 0/0/0 |
| 7 | `topSpenders(3)` | `[account1(0), account2(0), account3(0)]` (all tied → by ID) | | |
| 8 | transfer a3 → a2, 500 | `2500` | 4000/2500/2500 | 0/0/500 |
| 9 | transfer a3 → a1, 1000 | `1500` | 5000/2500/1500 | 0/0/1500 |
| 10 | transfer a1 → a2, 2500 | `2500` | 2500/5000/1500 | 2500/0/1500 |
| 11 | `topSpenders(3)` | `[account1(2500), account3(1500), account2(0)]` | | |

### Complexity
Let A = number of accounts.
- Time: `topSpenders` O(A log A) (full sort); all other operations O(1).
- Space: O(A) for the ID list built by `topSpenders`; O(A) overall.

## FU2: `pay` with delayed 2% cashback, `getPaymentStatus`

### Thought process
1. `pay(timestamp, id, amount)`: fails (`""`) if the account is missing or has insufficient funds. Otherwise
   withdraw now, count it as **outgoing**, and schedule a cashback of `amount / 50` (2% rounded down; written
   this way so `amount * 2` cannot overflow) due at `timestamp + 86_400_000`. Return `"payment<k>"` where k
   counts **successful** payments only (`payments.size() + 1`).
2. **Key observation:** `due = timestamp + constant` and timestamps strictly increase, so payments are created
   in due order. A plain FIFO `Deque<Payment> pending` is already sorted by due time; no heap is needed.
3. **Every operation calls `processCashbacks(timestamp)` first**: pop all payments with `due <= timestamp`,
   credit `cashback` via `add`. This gives the required order "at the same timestamp,
   cashback is applied before the operation".
4. `getPaymentStatus(id, paymentId)`: `""` if the account doesn't exist, the payment ID is unknown, or the
   payment belongs to another account; else `CASHBACK_RECEIVED` if `p.due <= timestamp`, otherwise `IN_PROGRESS`.
   No `received` flag: `processCashbacks(timestamp)` has just credited every payment due by now, so "due by now" and
   "received" are the same thing (this relies on timestamps never decreasing, which the problem guarantees).
5. Data: `Payment {accountId, cashback, due}`, `Map<String, Payment> payments`, `Deque<Payment> pending`.
   Cashback is not outgoing.

### Example
Test "ex" (DAY = 86,400,000):

| t | Call | Cashbacks applied first | Return | a1 balance | pending (due: amount) |
|---|---|---|---|---|---|
| 3 | deposit a1 2000 | – | 2000 | 2000 | – |
| 4 | pay a1 1000 | – | `payment1` | 1000 | 86400004: 20 |
| 100 | pay a1 1000 | – | `payment2` | 0 | 86400004: 20, 86400100: 20 |
| 101–103 | status (non-existing / a2 / a1, payment1) | – | `""`, `""`, `IN_PROGRESS` | 0 | same |
| 104 | topSpenders(2) | – | `[account1(2000), account2(0)]` | 0 | same |
| 86400003 | deposit a1 100 | none (due 86400004 > now) | 100 | 100 | same |
| 86400004 | status a1 payment1 | payment1 +20 | `CASHBACK_RECEIVED` | 120 | 86400100: 20 |
| 86400005 | deposit 100 | – | 220 | 220 | same |
| 86400099 | deposit 100 | – | 320 | 320 | same |
| 86400100 | deposit 100 | payment2 +20 (before the deposit) | 440 | 440 | empty |

Rounding (test "edge"): pays of 49, 50, 149 give cashback 0, 1, 2.

### Complexity
Let A = accounts, P = successful payments.
- Time: `pay`, `getPaymentStatus`, `createAccount`, `deposit`, `transfer` O(1) plus the cashback processing;
  each payment is popped from `pending` exactly once, so `processCashbacks` is amortized O(1) per payment
  (O(P) total over the whole run). `topSpenders` still O(A log A).
- Space: O(A + P) (`payments` map keeps every payment forever; `pending` holds the not-yet-due ones).

## FU3: `mergeAccounts` and historical `getBalance`

### Thought process
1. **Merge** `mergeAccounts(id1, id2)`: fails if `id1 == id2` or either is missing. Otherwise remove `id2`,
   add its `balance` (via `add`) and `outgoing` into `id1`, and move its payments. Pending cashback of id2
   must go to id1, and `getPaymentStatus(id2, …)` must now return `""`.
   - Each `Payment` stores its **current owner** `accountId`. Merge scans all payments and re-points those owned by
     id2 (`p.accountId = accountId1`). No per-account payment list to keep in sync; the cost is O(P) per merge.
     `processCashbacks` credits `p.accountId`, so the money lands in id1 automatically.
2. **History** `getBalance(id, timeAt)` = the balance after all operations with timestamp ≤ `timeAt`, or `-1`
   if the account did not exist then.
   - `Map<String, TreeMap<Integer, Integer>> history`: per ID, time → balance after all changes at that time.
     `add(timestamp, id, delta)` writes an entry on every change; `createAccount` calls `add(t, id, 0)` to
     record "exists with 0". Query = `floorEntry(timeAt)`; no entry → `-1`.
   - Merge writes `history[id2].put(t, -1)`: "gone from this moment on".
   - History is keyed by ID, **not stored inside `Account`**, so it survives the account being deleted, and a
     re-created ID continues the same TreeMap (the `-1` entry correctly marks the gap).
   - Cashback is recorded at its **due time** (`add(p.due, …)`), not at the time of the operation that happened
     to process it, so `getBalance` at exactly the due time is right. This is safe: every earlier operation
     had a timestamp < due, so the entry is never written "before" an existing later entry.
3. Edge cases: merge into self / with a missing account → `false`; after a merge, operations on id2 fail;
   the ID can be re-created (problem doesn't say; code allows it).

### Example
Test "ex" (DAY = 86,400,000):

| t | Call | Return | a1 | a2 | history entries written |
|---|---|---|---|---|---|
| 1, 2 | create a1, a2 | `true`, `true` | 0 | 0 | a1{1:0}, a2{2:0} |
| 3, 4 | deposit a1 2000, a2 2000 | 2000, 2000 | 2000 | 2000 | a1{3:2000}, a2{4:2000} |
| 5 | pay a2 300 | `payment1` (cashback 6 due 86400005, owner a2) | 2000 | 1700 | a2{5:1700} |
| 6 | transfer a1 → a2 500 | 1500 | 1500 | 2200 | a2{6:2200}, a1{6:1500} |
| 7, 8 | merge(a1, non-existing), merge(a1, a1) | `false`, `false` | | | |
| 9 | merge(a1, a2) | `true`; payment1 owner → a1 | 3700 | – | a1{9:3700}, a2{9:-1} |
| 10 | deposit a1 100 | 3800 | 3800 | – | a1{10:3800} |
| 11 | deposit a2 100 | -1 | | | |
| 12, 13 | status(a2, p1), status(a1, p1) | `""`, `IN_PROGRESS` | | | |
| 14 | getBalance(a2, 1) | -1 (no entry ≤ 1) | | | |
| 15 | getBalance(a2, 9) | -1 (floor = 9:-1) | | | |
| 16 | getBalance(a1, 11) | 3800 (floor = 10) | | | |
| 86400005 | deposit a1 100 | cashback +6 first → 3806, then 3906 | 3906 | – | a1{86400005:3906} |

Test "edge" adds: re-creating `b` at t=13 → `getBalance(b, 12) = -1` (gap after merge), `getBalance(b, 13) = 0`;
b's cashback (due 6+DAY) goes to `a` and `getBalance(a, 6+DAY) = 502`, `getBalance(a, 6+DAY−1) = 500`.

### Complexity
Let A = accounts, P = payments, Hᵢ = history entries of one
ID, U = total balance changes.
- Time: every balance change now costs O(log Hᵢ) (`TreeMap.put`), so `createAccount`, `deposit`, `transfer`,
  `pay` are O(log U). `mergeAccounts` O(P + log U). `getBalance` O(log Hᵢ). `processCashbacks` amortized
  O(log U) per payment. `topSpenders` O(A log A).
- Space: O(A + P + U) — the history keeps one entry per (ID, timestamp) with a change, forever.

## Problem errata (tests use the corrected values)
- FU1's example lists transfer results 3500 / 2500 / 500, which contradict its own deposits (account3 starts
  at 3000, so after sending 500 it has 2500). Correct values: 2500 / 1500 / 2500.
- FU1's "Output" line shows `["account2(1500)", ...]`, inconsistent with its own explanation (and the math)
  `["account1(2500)", "account3(1500)", "account2(0)"]`. The explanation is followed.
- The examples sometimes call the method `topSenders`; the statement says `topSpenders`.
- Whether a merged-away ID can be re-created is unspecified; the code allows it and history handles the gap.

## Talking points
- Funnel every balance change through one `add()`; follow-ups then touch one method instead of five.
- Lazy event processing: instead of a timer, apply due cashbacks at the start of each call. Order matters:
  cashback before the operation at the same timestamp.
- FIFO instead of a heap works only because the delay is constant; with variable delays use a
  `PriorityQueue` by due time (O(log P) per payment).
- `topSpenders` sorts everything per call. If it is called often: a min-heap of size n gives O(A log n), or
  maintain a `TreeSet` ordered by (−outgoing, id) and update it on each outgoing change (remove + re-insert,
  O(log A)), making the query O(n).
- Merge re-points payments eagerly by scanning all of them (O(P)). With many merges, keep a
  `List<Payment>` per account so a merge costs O(payments of id2) instead. Alternative: union-find over account IDs and resolve the owner
  at cashback time — but re-creating a merged ID makes union-find awkward; eager re-pointing is simpler.
- History alternatives: store snapshots of all balances (huge), or store per-account events and replay
  (slow queries). Per-ID `TreeMap` + `floorEntry` is O(log) for both writes and reads.
- Overflow: `amount / 50` instead of `amount * 2 / 100`; use `long` balances in production.
- Real-world: money as integer cents; concurrency would need per-account locks with a fixed lock order for
  transfers (avoid deadlock).
