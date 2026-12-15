# Ledger Service · system design, step by step

**Company tags:** `Stripe`

PDF: [ledger-service.pdf](ledger-service.pdf)

> Part 2 · Design: every posting is one balanced, idempotent Postgres transaction on the merchant's shard, with per-shard copies of the platform accounts so almost nothing crosses shards; the rare transaction that does cross moves through transfer accounts as pending, then posted; only an entry that lowers an account with a floor takes a short row lock and an exact check, everything else is appended without a lock and folded into the balance every second, so hot accounts never serialize; each hour is closed into balance snapshots, an export and a chained hash on write-once storage, which serve as-of reads, the audit trail and daily reconciliation against processor settlement files

The payment flow itself (intents, attempts, idempotent processor calls, timeouts with an unknown outcome) is in [Payment](../payment/README.md), which is one caller of this ledger; a small single-purpose ledger with holds and per-shard platform accounts is in [Courier Pay](../courier-payouts/README.md). This design focuses on the ledger as a shared service: many callers, 10M accounts, platform accounts that every payment touches, and books that must match the outside world.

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

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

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

![Step 1 · DD1 Posting: idempotent, balanced, atomic on one shard](diagrams/step-1.png)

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
- **Home choice:** home = the shard whose floored accounts are lowered, so leg 2 can't fail a balance check; if a second shard's floored accounts are also lowered (rare), its leg 2 runs first; if any leg 2 is refused (insufficient funds or a frozen account), the worker reverses every leg already posted and the transfer ends reversed

**Size:** peak 6k/s ÷ 32 shards ≈ 190 transactions/s and \~750 entries/s per shard, light for Postgres; the shard count comes from storage: 120 GB/day × 395 days ≈ 47 TB ÷ 32 ≈ 1.5 TB per shard. Big merchants are placed so no shard exceeds \~2× average (\~400/s). Per shard: primary, 2 standbys, 1 async read replica → 128 nodes. Latency: \~1 ms of statements + \~2 ms cross-zone commit, p99 far under 100 ms. Transfer worker: <1% of 6k/s → <60 legs/s

**When things fail:** the caller times out after our commit → its retry with the same key gets the original txn_id; a primary fails → a standby with every acknowledged commit is promoted in \~30 s, callers on that shard retry from their outbox, the other 31 shards don't notice; the transfer worker crashes after leg 2 → it posts leg 2 again with the same key and gets the stored result; a stale directory entry → the shard rejects an owner it doesn't hold, the API refreshes and retries

**Trade-off:** I chose shard-by-owner Postgres with per-shard platform accounts over distributed SQL because >99% of postings become local transactions, and the rare cross-shard move is visible money in transfer accounts. Distributed SQL is better when most transactions join arbitrary accounts, like a wallet; I'd switch if cross-shard postings became common.

**In the interview:** "I shard by owner: a merchant's accounts live on one shard, and each shard has its own copy of every platform account, so over 99% of postings are one balanced, local Postgres transaction. It commits once one of two standbys in other zones has it, so an acknowledged post survives losing the primary. Idempotency is a unique client, owner and key on the transaction row, in that same transaction: the same key returns the stored txn_id, a different body gets 409. A rare cross-shard posting returns pending and moves money through transfer accounts. If a primary fails, a standby is promoted in about 30 seconds and other shards don't notice. I chose this over distributed SQL because almost every posting stays local; I'd switch if cross-shard postings became common. Here I'd do the math: 120 GB a day for 13 months is about 47 TB, so 32 shards of 1.5 TB, and peak 6k a second is about 190 transactions a second per shard."

### Step 2 · DD2 Hot accounts without losing the overdraft check

![Step 2 · DD2 Hot accounts without losing the overdraft check](diagrams/step-2.png)

#### DD2 · Hot accounts never serialize, and floors still hold exactly

**Problem:** a row lock is held until commit (\~3 ms with the cross-zone wait), so one balance row takes \~300 updates/s. Fee postings run at 60% × 6k/s ≈ 3.6k/s; per-shard copies get \~110/s, up to \~220/s on the busiest shard (DD1 caps a shard at \~2× average): under 2× headroom at today's peak. A big merchant's own account gets every one of its charges: one at 6% of charges is 360/s on a single row, with no ceiling as it grows

**Changed:** only entries that lower a floored account lock and update the balance row; every other entry is appended without a lock and a roller folds it into the balance each second; big debit runs use batch postings

- **Rule:** per transaction, compute each account's net effect. A net decrease on an account with a floor (available, pending, reserve) takes the lock. Everything else (a charge net of its fee crediting a merchant, every platform entry, since platform accounts have no floor) is inserted into entries and into the small unrolled table, never touching the balance row
- **Exact check:** SELECT the balance row FOR UPDATE, then SUM the account's unrolled rows (only credits, since decreases never go there); if balance + unrolled − amount ≥ floor, update the balance, else roll back with 409 insufficient_funds. The SUM runs after the lock, so under read committed it sees every committed credit and every finished roller run; an uncommitted credit is simply not counted yet, which is safe. Two refunds on one account serialize on the lock and the second sees the first
- **Short lock:** the locking statement is the last before COMMIT, so a lock lasts about one commit. Accounts are locked in account_id order, so two transactions can't deadlock
- **Allowed negative:** a few types (chargebacks, processor fees) pass allow_negative, permitted per client, because the money already left; the account shows negative and payouts withhold until it recovers
- **Roller:** per shard, every second, for each batch of a few hundred accounts with unrolled rows, one transaction locks their balance rows in account_id order (as postings do, so no deadlock), deletes their unrolled rows with DELETE … RETURNING and adds the sums of exactly the rows deleted (a row committed mid-run stays for the next run): \~200 accounts/s per shard is one or two commits, not 200. Delete and add commit together, so each entry is counted exactly once; a hot platform row is written once a second instead of 110 times
- **Reads:** current balance = balance + SUM(unrolled), one query on the primary, exact; GET /accounts/{id}/balance always reads the primary. Only dashboard list and history views read the async replica and show its lag
- **Batching:** a marketplace paying 100k sellers posts 100 transactions of one debit and 1,000 credits each: 100 locks instead of 100k, and one leg 2 per foreign shard per batch (DD1)
- **Sub-accounts, only if needed:** an account needing more than \~150 independent checked debits/s (e.g., a funding account behind card spending) is split into N sub-accounts; credits go round-robin, a debit locks a random one with enough funds, a rebalancer evens them out, the balance is their sum. A debit larger than any one sub-account locks all N in order

**Size:** every entry except a locked decrease skips the lock → \~730 of the \~750 entries/s per shard go to unrolled, deleted within \~1 s, so the table holds \~1k rows. Locked decreases (refunds, plus payouts and pending → available releases, each one posting per merchant per day) are \~10% of transactions → \~20 locks/s per shard spread over thousands of accounts; a top merchant at 3% of charges with 2% refunds gets 6k × 3% × 2% ≈ 4 locked debits/s, \~1% of a row's capacity

**When things fail:** the roller stops → balance rows fall behind, but checks and reads add unrolled, so they stay exact; unrolled grows \~2.6M rows an hour per shard, alert after 1 min; a lock wait over 1 s → lock_timeout, 503, the caller retries with the same key; a crash mid-transaction → Postgres rolls back entries, unrolled rows and balance together

**Trade-off:** I chose locking only decreases on floored accounts and rolling up everything else over sub-accounts, because credits and floorless platform accounts can't break a floor, and one rule removes contention with no per-account tuning. Sub-accounts are better for accounts taking hundreds of checked debits per second; I'd add them only there.

**In the interview:** "A balance row lock lasts about 3 ms, so one row takes about 300 updates a second. Only an entry that lowers a floored account takes the lock, and posts only if balance plus unrolled credits minus amount stays at or above the floor. Two refunds serialize on the lock, so the second sees the first. Everything else, including every platform entry, is appended with no lock to an unrolled table, and a roller folds it into balances every second. Reads add unrolled rows, so they stay exact if the roller stops. I chose this over sub-accounts because one rule removes contention; I'd add them only for accounts with hundreds of checked debits a second. Here I'd do the math: fee postings are 60% of 6k, about 110 a second per shard copy and 220 on the busiest, near that limit, and a merchant with 6% of charges is 360 a second on one row. Now about 730 of 750 entries per shard skip the lock, leaving about 20 locks."

### Step 3 · DD3 As-of balances, audit trail and reconciliation

![Step 3 · DD3 As-of balances, audit trail and reconciliation](diagrams/step-3.png)

#### DD3 · Any past balance in one index scan, provable history, books that match the processor

**Problem:** summing years of entries is too slow; history must be provably unaltered; 40M processor items a day must each match an entry

**Changed:** insert-only tables and no backdating; an hourly close per shard writes balance snapshots, an export and a chained hash; reconciliation matches processor files item by item against open receivable entries

- **Immutable:** the ledger's DB role has no UPDATE or DELETE on transactions and entries, and a trigger refuses both; the only exception is a separate archive role that removes rows older than 13 months, and only for hours whose export and digest have verified; a mistake is fixed with POST /reverse, which posts the opposite entries with reverses_txn_id; its unique index makes a second reversal under another key fail and return the first. Manual adjustments go through an ops tool that needs a second approver. Each transaction records client_id (from mutual TLS), the human principal if any, type and reason
- **No backdating:** posted_at comes from the shard's clock at insert; a business date (e.g., the processor's settlement date) is metadata for reports, never for balances, so a balance once read never changes. A late fact is a new transaction now
- **Safe time:** every second each shard publishes safe_time = the start of its oldest open transaction, or now if none. Entries are stamped after their transaction starts, so nothing at or before safe_time can still commit
- **Hour close:** when safe_time passes H and the replica has replayed past that, a job per shard (1) writes a snapshot for each account with entries in the hour: its previous snapshot + the hour's sum; (2) exports the hour's transactions and entries to the object store; (3) writes SHA-256 of the hour's entries in entry_id order, chained to the previous hour's digest, under object lock (write-once, 7-year retention)
- **As-of read:** balance at T = latest snapshot ≤ T + the account's entries in (snapshot, T], from the (account_id, posted_at) index; T must be ≤ safe_time. Day and hour ends hit a snapshot exactly. Snapshots are kept 7 years, so an older mid-hour T adds that hour's export
- **Internal checks:** each hour close re-checks per-transaction and per-currency zero sums, transfer accounts = pending transfers, the digest chain, and balance + unrolled = snapshot + later entries for every account touched; a daily re-hash from the DB catches edits
- **Reconciliation:** every processor-facing transaction carries external_ref (the processor's reference) and posts to processor_receivable. The hour close adds those entries as open items to the recon DB. Daily, the processor's settlement file is bulk-loaded and matched on (processor, external_ref): equal → matched; then one settlement transaction per shard, processor and currency (debit cash_in_transit, debit processor_fees, credit processor_receivable) with key = (file id, shard, currency). The bank deposit for that file must equal its cash_in_transit total. Check: each receivable total = its open items
- **Breaks:** unmatched after 3 days or amounts differ → suspense account + ops queue; in the file but not ours → the owning caller re-posts with its usual key

**Size:** \~1M accounts active per hour → 24M snapshots/day × \~40 B ≈ 1 GB/day, 7 years ≈ 2.5 TB (\~80 GB per shard). Export: 120 GB/day of rows ≈ 25 GB/day compressed, 7 years ≈ 64 TB. Worst as-of read: a platform copy on the busiest shard at \~220 entries/s has ≤ 800k entries in an hour, an index-only scan of \~200 ms. Recon: 40% of 100M = 40M items/day (\~8 GB file); open items stay \~1–3 days → up to \~120M rows × \~100 B ≈ 12 GB in the recon DB; \~0.1% unmatched on day one, nearly all timing, matched the next day

**When things fail:** the replica lags → the hour close waits, posting is unaffected; the close crashes → rerun: snapshots are upserts of the same values, and an export or digest already written is verified against the recomputed hash, not rewritten; a failover → the new primary waits until its clock is past the last published safe_time, so no entry lands in an hour already closed; a processor file is late → items stay open, no false breaks until day 3; a recon rerun → settlement keys repeat, nothing posts twice; a digest doesn't match → page security, history was changed

**Trade-off:** I chose hourly snapshots plus a short index scan over a running balance on every entry, because a running balance makes each entry lock its account's last balance, the serialization DD2 removed. A per-entry running balance is better when all accounts are cold and statements need per-line balances; even then I'd compute it in the export.

**In the interview:** "History is insert-only: the database refuses updates and deletes, and a mistake is a reversing transaction, with a unique reverses_txn_id so it happens once. Nothing is backdated, so a balance once read never changes. Every hour, once no open transaction can still commit into it, a close job per shard writes a snapshot for each touched account, exports the hour, and writes a SHA-256 chained to the previous hour on write-once storage. An as-of read is a snapshot plus a short scan. For reconciliation, receivable entries carry the processor's reference and become open items; the daily settlement file matches them, and anything unmatched after 3 days goes to suspense. A crashed close reruns. I chose snapshots over a running balance because that would lock each account again; it only wins if every account is cold and statements need per-line balances. Here I'd do the math: about 1M active accounts an hour is 24M snapshots a day, about 1 GB, and the worst as-of scan is 800k entries, about 200 ms."
