# Ledger Service · system design, step by step

**Company tags:** `Stripe`

> Part 2 · Design: every posting is one balanced, idempotent Postgres transaction on the merchant's shard, with per-shard copies of the platform accounts so almost nothing crosses shards; the rare transaction that does cross moves through transfer accounts as pending, then posted; only an entry that lowers an account with a floor takes a short row lock and an exact check, everything else is appended without a lock and folded into the balance every second, so hot accounts never serialize; each hour is closed into balance snapshots, an export and a chained hash on write-once storage, which serve as-of reads, the audit trail and daily reconciliation against processor settlement files

Diagrams are Mermaid. Orange = new or changed in that step. The payment flow itself (intents, attempts, idempotent processor calls, timeouts with an unknown outcome) is in [Payment](../payment/README.md), which is one caller of this ledger; a small single-purpose ledger with holds and per-shard platform accounts is in [Courier Pay](../courier-payouts/README.md). This design focuses on the ledger as a shared service: many callers, 10M accounts, platform accounts that every payment touches, and books that must match the outside world.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. Internal callers (payments, refunds, disputes, fees, payouts) post a transaction: entries across accounts that balance per currency, with an idempotency key; they get a transaction id back
2. No overdraft where required: an account with a floor (merchant available balance) never goes below it, checked atomically with the posting
3. Read an account's current balance, its balance as of any past time, its entries, and any transaction
4. History is immutable: corrections are reversing transactions, and every posting records who posted it and why
5. Reconcile daily against processor settlement files and bank statements

Below the line: the payment flow (see Payment), fee and pricing logic, FX rate sourcing, merchant statements and tax reports, moving a merchant between shards

### Non-functional requirements

- **Correct:** every transaction balances per currency, is posted once per idempotency key, and never takes a floored account below its floor
- **Strongly consistent and durable:** an acknowledged posting survives losing a data center zone; a balance read after a post includes it
- **Available and fast:** posting 99.99%, p99 < 100 ms; a shard failure affects only that shard's merchants, for \~30 s
- **Auditable:** nothing is updated or deleted; 7 years of history, provably unaltered
- **Scale (assumed):** 2M merchants, \~10M accounts; 100M transactions/day (\~1.2k/s, peak 5× ≈ 6k/s), \~4 entries each → 400M entries/day (peak 24k/s); \~300 B per entry with indexes → 120 GB/day; 60% of transactions touch a fee account and 40% a processor receivable; 13 months in the database, 7 years in the object store

### API

- POST /transactions {idempotency_key, owner_id, type, entries: [{account, amount, currency}], external_ref?, metadata?, allow_negative?} → {txn_id, status: posted / pending}; 422 unbalanced; 409 key reused with a different body; 409 insufficient_funds
- POST /transactions/{txn_id}/reverse {idempotency_key, reason} → {txn_id} of the reversing transaction
- GET /accounts/{id}/balance?as_of= → {balance, currency, as_of} · GET /accounts/{id}/entries?from=&to=&cursor= · GET /transactions/{txn_id}
- POST /accounts {owner_id, type, currency, floor} → account_id
- In: processor settlement files and bank statements, daily

### Entities

- **account** (on its owner's shard): account_id (embeds the shard), owner_id (a merchant, or platform), type (available, pending, reserve, fee_revenue, processor_fees, processor_receivable, fx_position, fx_rounding, transfer, cash_in_transit, suspense), currency, normal side (debit / credit), floor (0, −limit, or none), status (open / frozen / closed)
- **balance** (same shard): account_id PK, balance, updated_at
- **transaction** (same shard, insert-only): txn_id PK (time-ordered, embeds the shard), unique (client_id, owner_id, idempotency_key), request_hash, type, external_ref, reverses_txn_id (unique, so a transaction is reversed at most once), metadata (FX rate, reason), client_id, principal, posted_at. No status column, since the row is never updated: pending while its transfer is pending, reversed once another transaction reverses it
- **entry** (same shard, insert-only): entry_id, txn_id, account_id, amount (signed integer minor units, debit +, credit −), currency, posted_at; index (account_id, posted_at) including amount
- **unrolled** (same shard): entry_id PK, account_id, amount: entries not yet folded into their balance (DD2)
- **transfer** (home shard): transfer_id (= txn_id), legs with their shards, state (pending / posted / reversed)
- **balance_snapshot** (same shard): (account_id, hour_end) PK, balance
- **recon_item** (recon DB): (processor, external_ref) PK, txn_id, ledger amount, file amount, state (open / matched / break)

## Part 2 · Design, step by step

### Step 0 · Baseline (high-level design)

```mermaid
flowchart LR
  C[Callers: payments, refunds, payouts] -- "POST /transactions" --> API[Ledger API]
  API -- "insert entries, update balance columns" --> PG[(Postgres: accounts, balances, entries)]
  D[Merchant dashboard] -- "balance, entries" --> API
  FIN[Finance: compare totals with processor report] --> PG
```

#### Step 0: works, but has problems

**Core 1 · post:** the API checks that the entries sum to zero, then in one transaction inserts them and updates each account's balance column

**Core 2 · no overdraft:** read the balance, compare, then update

**Core 3 · read:** the balance column for now; sum every entry up to T for as-of

**Core 4 · audit and recon:** the entries table is the history; finance compares daily totals with the processor's report

**Why start here:** the simplest thing that meets every functional requirement; then fix the problems one by one

**Problems:**

1. A caller that times out and retries posts twice; one Postgres can't hold 13 months (\~47 TB) and its failure stops every merchant
2. Every charge updates the same fee and receivable rows (3.6k/s on one row that takes \~300/s), and read-compare-update lets two refunds both pass the check and overdraw
3. An as-of read sums years of entries, anyone with write access can edit history, and a totals check can't say which of 40M daily items disagree with the processor

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Posting: idempotent, balanced, atomic on one shard

```mermaid
flowchart LR
  C[Callers, posting from their outbox] -- "POST /transactions, idempotency key" --> API[Ledger API: validate, route by owner]:::new
  API -- "owner to shard, cached" --> DIR[(Directory: merchant to shard)]:::new
  API -- "one DB transaction" --> S1[(Shard 1 of 32: accounts, balances, transactions, entries)]:::new
  API --> S2[(Shard 2 of 32)]:::new
  S1 -- "commit waits for either standby" --> SB[(2 standbys in other zones)]:::new
  S1 -- "outbox: pending transfer" --> TW[Transfer worker]:::new
  TW -- "leg 2, key = txn_id + leg" --> S2
  classDef new stroke:#f60,stroke-width:3px
  class API,DIR,S1,S2,SB,TW new
```

#### DD1 · A posting happens exactly once, all entries or none

**Problem:** callers retry after timeouts and crashes; a transaction's entries must commit together; one database is too small and a single point of failure

**Changed:** shard by owner, with one copy of each platform account per shard, so a posting is one local Postgres transaction; the idempotency key is a unique column written in that same transaction; the rare cross-shard posting goes through transfer accounts

- **Validate:** amounts are signed integers in minor units in the account's currency; per currency they must sum to 0, else 422. FX goes through the platform's fx_position account in each currency, with the rate in metadata and any rounding remainder booked to fx_rounding, so each currency balances on its own
- **Route:** all of a merchant's accounts live on one shard (the directory maps merchant → shard). Platform accounts (fee_revenue, processor_receivable per processor, fx_position, transfer, cash_in_transit) exist once per shard and currency; callers name them logically and the API resolves them to the home shard's copy. A charge, its fee, a refund, a payout each touch one merchant plus platform accounts, so >99% of postings are single-shard. A platform total is the sum of 32 copies: live as 32 reads, exact at a point in time from the hour close (DD3)
- **Atomic write:** one Postgres transaction on the home shard: insert the transaction row, insert the entries, apply balances (DD2), commit. The commit waits for either of two standbys in other zones (quorum), so an acknowledged post survives losing the primary, and losing one standby doesn't block posting
- **Idempotency:** the transaction row carries unique (client_id, owner_id, idempotency_key) and a hash of the request. Same key and hash → the stored result, same txn_id; same key, other hash → 409. Two concurrent requests with one key: the second insert waits on the first's uncommitted unique entry, then fails once it commits and returns its result, or proceeds if it rolled back. No lease is needed because nothing external happens inside the transaction (unlike the processor call in Payment). The key lives with the row for 13 months, far past any caller's retry window
- **Callers:** post from their own outbox with a key derived from their object (attempt_id + step, as in Payment); a timeout is retried with the same key, never a new one
- **txn_id:** made by the ledger: a time-ordered 64-bit id with the shard number in it, so GET /transactions/{id} routes without a lookup
- **Cross-shard, pending → posted (<1%):** e.g., a marketplace paying a seller on another shard. Leg 1 on the home shard holds the home entries plus, per foreign shard, the net amount on the home transfer account, in the same DB transaction as the transfer row and an outbox row; the API returns pending. The transfer worker posts each leg 2 on its shard (the foreign entries, balanced by that shard's transfer account) with key = txn_id + leg, then marks the transfer posted. Money in flight sits visibly in transfer accounts: across all shards they sum to the pending transfers
- **Home choice:** the home shard is the one whose floored accounts the transaction lowers, so a leg 2 only raises floored accounts or touches platform accounts and can't fail a balance check; if it's refused anyway (account closed or frozen), the worker posts a reversing leg on the home shard and the transaction ends reversed. A transaction that lowers floored accounts on two shards (very rare) runs the lowering legs first and reverses those already done if one fails

**Size:** peak 6k/s ÷ 32 shards ≈ 190 transactions/s and \~750 entries/s per shard, light for Postgres; the shard count comes from storage: 120 GB/day × 395 days ≈ 47 TB ÷ 32 ≈ 1.5 TB per shard. Big merchants are placed so no shard exceeds \~2× average (\~400/s). Per shard: primary, 2 standbys, 1 async read replica → 128 nodes. Latency: \~1 ms of statements + \~2 ms cross-zone commit, p99 far under 100 ms. Transfer worker: <1% of 6k/s → <60 legs/s

**When things fail:** the caller times out after our commit → its retry with the same key gets the original txn_id; a primary fails → a standby with every acknowledged commit is promoted in \~30 s, callers on that shard retry from their outbox, the other 31 shards don't notice; the transfer worker crashes after leg 2 → it posts leg 2 again with the same key and gets the stored result; a stale directory entry → the shard rejects an owner it doesn't hold, the API refreshes and retries

**Trade-off:** I chose shard-by-owner Postgres with per-shard copies of platform accounts over a distributed SQL database with cross-shard transactions, because >99% of postings become local transactions with plain row locks, and the rare cross-shard move is explicit money in transfer accounts that finance can see and reconcile. A distributed SQL database is better when most transactions join arbitrary accounts, like a wallet where any user pays any user; there I'd pay its two-phase commit instead of building legs.

**In the interview:** "Each posting is one balanced Postgres transaction on the merchant's shard, idempotent through a unique key written in that same transaction; per-shard copies of platform accounts keep almost everything local, and the rare cross-shard move goes through transfer accounts as pending, then posted."

### Step 2 · DD2 Hot accounts without losing the overdraft check

```mermaid
flowchart LR
  C[Callers: single or batch posts] --> API[Ledger API: net effect per account]:::new
  API -- "lowers a floored account: lock, check, update, last before commit" --> BAL[(Shard: balance rows)]:::new
  API -- "anything else: entry + unrolled row, no lock" --> ENT[(Same shard: entries, unrolled)]:::new
  RO[Roller, every second per shard]:::new -- "delete unrolled rows" --> ENT
  RO -- "add their sum" --> BAL
  RD[Balance read] -- "balance + sum of unrolled" --> BAL
  classDef new stroke:#f60,stroke-width:3px
  class API,BAL,ENT,RO new
```

#### DD2 · Hot accounts never serialize, and floors still hold exactly

**Problem:** a row lock is held until commit (\~3 ms with the cross-zone wait), so one balance row takes \~300 updates/s. Fee postings run at 60% × 6k/s ≈ 3.6k/s; even per-shard copies get \~110/s, and up to \~220/s on the busiest shard (DD1 caps a shard at \~2× average), near the \~300/s limit. A big merchant's own account gets every one of its charges

**Changed:** only entries that lower a floored account lock and update the balance row; every other entry is appended without a lock and a roller folds it into the balance each second; big debit runs use batch postings

- **Rule:** per transaction, compute each account's net effect. A net decrease on an account with a floor (available, pending, reserve) takes the lock. Everything else (a charge net of its fee crediting a merchant, every platform entry, since platform accounts have no floor) is inserted into entries and into the small unrolled table, never touching the balance row
- **Exact check:** SELECT the balance row FOR UPDATE, then SUM the account's unrolled rows (only credits, since decreases never go there); if balance + unrolled − amount ≥ floor, update the balance, else roll back with 409 insufficient_funds. The SUM runs after the lock, so under read committed it sees every committed credit and every finished roller run; an uncommitted credit is simply not counted yet, which is safe. Two refunds on one account serialize on the lock and the second sees the first
- **Short lock:** the locking statement is the last before COMMIT, so a lock lasts about one commit. Accounts are locked in account_id order, so two transactions can't deadlock
- **Allowed negative:** a few types (chargebacks, processor fees) pass allow_negative, permitted per client, because the money already left; the account shows negative and payouts withhold until it recovers
- **Roller:** per shard, every second, for each batch of a few hundred accounts with unrolled rows, one transaction locks their balance rows in account_id order (as postings do, so no deadlock), deletes their unrolled rows with DELETE … RETURNING and adds the sums of exactly the rows deleted (a row committed mid-run stays for the next run): \~200 accounts/s per shard is one or two commits, not 200. Delete and add commit together, so each entry is counted exactly once; a hot platform row is written once a second instead of 110 times
- **Reads:** current balance = balance + SUM(unrolled), one query on the primary, exact. Dashboards read the async replica and show its lag
- **Batching:** a marketplace paying 100k sellers posts 100 transactions of one debit and 1,000 credits each: 100 locks instead of 100k, and one leg 2 per foreign shard per batch (DD1)
- **Sub-accounts, only if needed:** an account needing more than \~150 independent checked debits/s (e.g., a funding account behind card spending) is split into N sub-accounts; credits go round-robin, a debit locks a random one with enough funds, a rebalancer evens them out, the balance is their sum. A debit larger than any one sub-account locks all N in order

**Size:** every entry except a locked decrease skips the lock → \~730 of the \~750 entries/s per shard go to unrolled, deleted within \~1 s, so the table holds \~1k rows. Locked decreases (refunds, plus payouts and pending → available releases, each one posting per merchant per day) are \~10% of transactions → \~20 locks/s per shard spread over thousands of accounts; a top merchant at 3% of charges with 2% refunds gets 6k × 3% × 2% ≈ 4 locked debits/s, \~1% of a row's capacity

**When things fail:** the roller stops → balance rows fall behind, but checks and reads add unrolled, so they stay exact; unrolled grows \~2.6M rows an hour per shard, alert after 1 min; a lock wait over 1 s → lock_timeout, 503, the caller retries with the same key; a crash mid-transaction → Postgres rolls back entries, unrolled rows and balance together

**Trade-off:** I chose "lock only for decreases on floored accounts, append and roll up the rest" over splitting every hot account into sub-accounts, because credits and floorless platform accounts can't break a floor, so they never needed a lock, and one rule removes contention everywhere with no per-account tuning. Sub-accounts are better for an account taking hundreds of checked debits per second; I'd add them only for those accounts.

**In the interview:** "Only an entry that lowers an account with a floor takes a short row lock and an exact check, everything else is appended without a lock and folded into the balance once a second, so hot platform accounts never serialize and a balance is always the row plus its unrolled entries."

### Step 3 · DD3 As-of balances, audit trail and reconciliation

```mermaid
flowchart LR
  SH[(Shards: entries, balances, snapshots)] -- "async replica" --> HC[Hour close per shard]:::new
  HC -- "balance snapshots" --> SH
  HC -- "entries export + chained digest" --> OBJ[(Object store: write-once, 7 years)]:::new
  HC -- "receivable entries as open items" --> RDB[(Recon DB: open items, breaks)]:::new
  PR[Processor files, bank statements] --> REC[Daily reconciliation]:::new
  REC --> RDB
  REC -- "settlement and suspense postings, idempotent" --> API[Ledger API]
  OPS[Ops tool: breaks, adjustments, second approver]:::new --> API
  classDef new stroke:#f60,stroke-width:3px
  class HC,OBJ,RDB,REC,OPS new
```

#### DD3 · Any past balance in one index scan, provable history, books that match the processor

**Problem:** summing years of entries is too slow; history must be provably unaltered; 40M processor items a day must each match an entry

**Changed:** insert-only tables and no backdating; an hourly close per shard writes balance snapshots, an export and a chained hash; reconciliation matches processor files item by item against open receivable entries

- **Immutable:** the ledger's DB role has no UPDATE or DELETE on transactions and entries, and a trigger refuses both; the only exception is a separate archive role that removes rows older than 13 months, and only for hours whose export and digest have verified; a mistake is fixed with POST /reverse, which posts the opposite entries with reverses_txn_id; its unique index makes a second reversal under another key fail and return the first. Manual adjustments go through an ops tool that needs a second approver. Each transaction records client_id (from mutual TLS), the human principal if any, type and reason
- **No backdating:** posted_at comes from the shard's clock at insert; a business date (e.g., the processor's settlement date) is metadata for reports, never for balances, so a balance once read never changes. A late fact is a new transaction now
- **Safe time:** every second each shard publishes safe_time = the start of its oldest open transaction, or now if none. Entries are stamped after their transaction starts, so nothing at or before safe_time can still commit
- **Hour close:** when safe_time passes H and the replica has replayed past that, a job per shard (1) writes a snapshot for each account with entries in the hour: its previous snapshot + the hour's sum; (2) exports the hour's transactions and entries to the object store; (3) writes SHA-256 of the hour's entries in entry_id order, chained to the previous hour's digest, under object lock (write-once, 7-year retention)
- **As-of read:** balance at T = latest snapshot ≤ T + the account's entries in (snapshot, T], from the (account_id, posted_at) index; T must be ≤ safe_time. Day and hour ends hit a snapshot exactly. Snapshots are kept 7 years, so an older mid-hour T adds that hour's export
- **Internal checks, each hour close:** every transaction sums to 0 per currency; all accounts in a currency sum to 0 across shards; balance + unrolled = snapshot + later entries for every account touched; transfer accounts sum to pending transfers; the digest chain verifies; once a day, the previous day's hours plus a random sample of older ones, re-hashed from the DB, match their stored digests (the chain alone sits on write-once storage, so only a re-hash catches an edit in the DB)
- **Reconciliation:** every processor-facing transaction carries external_ref (the processor's reference) and posts to processor_receivable. The hour close adds those entries as open items to the recon DB. Daily, the processor's settlement file is bulk-loaded and matched on (processor, external_ref): equal → matched; then one settlement transaction per shard, processor and currency (debit cash_in_transit, debit processor_fees, credit processor_receivable) with key = (file id, shard, currency). The bank deposit for that file must equal its cash_in_transit total. Check: each receivable total = its open items
- **Breaks:** ours but not in the file after 3 days → alert; in the file but not ours → page, and the owning caller re-posts with its usual key (a no-op if it had posted) or ops posts it; amounts differ → the difference goes to a suspense account and an ops queue, escalated after 5 days

**Size:** \~1M accounts active per hour → 24M snapshots/day × \~40 B ≈ 1 GB/day, 7 years ≈ 2.5 TB (\~80 GB per shard). Export: 120 GB/day of rows ≈ 25 GB/day compressed, 7 years ≈ 64 TB. Worst as-of read: a platform copy on the busiest shard at \~220 entries/s has ≤ 800k entries in an hour, an index-only scan of \~200 ms. Recon: 40% of 100M = 40M items/day (\~8 GB file); open items stay \~1–3 days → up to \~120M rows × \~100 B ≈ 12 GB in the recon DB; \~0.1% unmatched on day one, nearly all timing, matched the next day

**When things fail:** the replica lags → the hour close waits, posting is unaffected; the close crashes → rerun: snapshots are upserts of the same values, and an export or digest already written is verified against the recomputed hash, not rewritten; a failover → the new primary waits until its clock is past the last published safe_time, so no entry lands in an hour already closed; a processor file is late → items stay open, no false breaks until day 3; a recon rerun → settlement keys repeat, nothing posts twice; a digest doesn't match → page security, history was changed

**Trade-off:** I chose hourly snapshots plus a short index scan over a running balance stored on every entry, because a running balance makes each entry read and lock its account's last balance, which is exactly the hot-account serialization DD2 removed. A running balance per entry is better when every account is cold and statements need a balance on each line; even then I'd compute it in the export, off the write path.

**In the interview:** "Entries are insert-only and never backdated; each hour closes into balance snapshots, an export and a chained hash on write-once storage, so an as-of read is a snapshot plus a short scan; daily, processor files are matched to our receivable entries by external reference, and breaks go to suspense."
