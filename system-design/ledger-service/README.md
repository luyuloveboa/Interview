# Ledger Service · system design, step by step

**Company tags:** `Stripe`

PDF: [ledger-service.pdf](ledger-service.pdf)

> Part 2 · Design: every posting is one balanced, idempotent Postgres transaction on the merchant's shard, with per-shard copies of the platform accounts so almost nothing crosses shards (the rare cross-shard one moves through transfer accounts, pending then posted); only an entry that lowers a floored account takes a short row lock and an exact check, everything else is appended without a lock and folded into the balance every second by one worker per shard, which also closes each hour into balance snapshots, an export and a chained hash on write-once storage for as-of reads, audit and daily reconciliation against processor files

The payment flow itself is in [Payment](../payment/README.md), one caller of this ledger; a small single-purpose ledger is in [Courier Pay](../courier-payouts/README.md). This design focuses on the ledger as a shared service: many callers, 10M accounts, platform accounts that every payment touches, and books that must match the outside world.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. Internal callers (payments, refunds, disputes, fees, payouts) post a transaction: entries across accounts that balance per currency, with an idempotency key; they get a transaction id back
2. No overdraft where required: an account with a floor (merchant available balance) never goes below it, checked atomically with the posting (chargebacks and processor fees excepted, DD2)
3. Read an account's current balance, its balance as of any past time, its entries, and any transaction
4. History is immutable: corrections are reversing transactions, and every posting records who posted it and why
5. Reconcile daily against processor settlement files and bank statements

Below the line: opening accounts (POST /accounts), the payment flow (see Payment), fee and pricing logic, FX rate sourcing, merchant statements and tax reports, moving a merchant between shards

### Non-functional requirements

- **Correct:** every transaction balances per currency, is posted once per idempotency key, and never takes a floored account below its floor (same exceptions)
- **Strongly consistent and durable:** an acknowledged posting survives losing a data center zone; a balance read after a post includes it
- **Available and fast:** posting 99.99%, p99 < 100 ms; a shard failure affects only that shard's merchants, for \~30 s
- **Auditable:** history is never updated; rows leave the database after 13 months only once their hour's export and digest verify; 7 years of history, provably unaltered
- **Scale (assumed):** 2M merchants, \~10M accounts; 100M transactions/day (\~1.2k/s, peak 5× ≈ 6k/s), \~4 entries each → 400M entries/day (peak 24k/s); \~300 B per entry with indexes → 120 GB/day; 60% of transactions touch a fee account and 40% a processor receivable; 13 months in the database, 7 years in the object store

### API

- POST /transactions {idempotency_key, owner_id, type, entries: [{account, amount, currency}], external_ref?, processor?} → {txn_id, status: posted / pending}; 422 unbalanced; 409 key reused with a different body; 409 insufficient_funds
- POST /transactions/{txn_id}/reverse {idempotency_key, reason} → {txn_id} of the reversing transaction
- GET /accounts/{id}/balance?as_of= → {balance, currency, as_of} · GET /accounts/{id}/entries?from=&to=&cursor= · GET /transactions/{txn_id}
- In: processor settlement files and bank statements, daily

### Entities

- **account** (on its owner's shard): account_id (embeds the shard), owner_id (a merchant, or platform), type (available, pending, reserve, fee_revenue, processor_receivable), currency, floor (0, −limit, or none), status (open / frozen / closed)
- **balance** (same shard): account_id PK, balance
- **transaction** (same shard, insert-only): txn_id PK (time-ordered, embeds the shard), unique (client_id, owner_id, idempotency_key) where client_id is the posting caller, request_hash, type, external_ref, reverses_txn_id (unique, so a transaction is reversed at most once), reason (for a reversal), posted_at, processor (set with external_ref; copied to recon_item). No status column: the row is never updated
- **entry** (same shard, insert-only): entry_id, txn_id, account_id, amount (signed integer minor units, credit +, debit −), currency, posted_at; index (account_id, posted_at) including amount

Used by the deep dives:

- **more platform account types:** transfer (DD1 cross-shard), fx_position and fx_rounding (DD1), cash_in_transit, cash (money in our bank accounts) and suspense (DD3)
- **unrolled** (same shard): entry_id PK, account_id, amount: entries not yet folded into their balance (DD2)
- **transfer** (home shard): transfer_id (= txn_id), legs with their shards, state (pending / posted / reversed) (DD1)
- **balance_snapshot** (same shard): (account_id, hour_end) PK, balance (DD3)
- **directory** (table on shard 0, cached in the API): merchant_id PK, shard (DD1)
- **recon_item** (table on shard 0): (processor, external_ref) PK, txn_id, ledger amount, file amount, file id, run id (set when matched), state (open / matched / break) (DD3)

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · post:** the API checks that the entries sum to zero, then in one transaction inserts them and updates each account's balance column

**Core 2 · no overdraft:** read the balance, compare, then update

**Core 3 · read:** the balance column for now; sum every entry up to T for as-of

**Core 4 · audit and recon:** the entries table is the history; finance compares daily totals with the processor's report

**Why start here:** the simplest design that covers the core flows

**Problems:**

1. A retry after a timeout posts twice; one Postgres can't hold 13 months (\~47 TB) and its failure stops every merchant
2. Every charge updates the same fee and receivable rows (3.6k/s on one row that takes \~300/s), and read-compare-update lets two refunds both pass the check and overdraw
3. An as-of read sums years of entries, anyone with write access can edit history, and a totals check can't say which of 40M daily items disagree with the processor

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Posting: idempotent, balanced, atomic on one shard

![Step 1 · DD1 Posting: idempotent, balanced, atomic on one shard](diagrams/step-1.png)

#### DD1 · A posting happens exactly once, all entries or none

**Problem:** callers retry; a transaction's entries must commit together; one database is too small and a single point of failure

**Changed:** shard by owner, with one copy of each platform account per shard, so a posting is one local Postgres transaction with its idempotency key

- **Validate and route:** entries must sum to 0 per currency in integer minor units, else 422 (FX goes through fx_position, any remainder to fx_rounding). All of a merchant's accounts live on one shard (the directory, a merchant → shard table on shard 0 cached in the API, maps them; big merchants are placed so no shard carries more than \~2× the average load), and platform accounts (fee_revenue, processor_receivable, transfer, cash_in_transit, cash) exist once per shard and currency, resolved by the API to the home shard's copy. A charge, fee, refund or payout touches one merchant plus platform accounts, so >99% of postings are single-shard
- **Atomic, durable write:** one Postgres transaction on the home shard: insert the transaction row, insert the entries, apply balances (DD2), commit. The commit waits for either of two standbys in other zones, so an acknowledged post survives losing the primary
- **Idempotency:** the transaction row carries unique (client_id, owner_id, idempotency_key) and a request hash. Same key and hash → the stored txn_id; same key, other hash → 409. A concurrent duplicate waits on the first's unique entry, then returns its result. Callers retry from their outbox with the same key; txn_id embeds the shard, so reads route without a lookup
- **Cross-shard, pending → posted (<1%):** e.g., a marketplace paying a seller on another shard. Leg 1 posts the home entries against the home transfer account, writes the transfer row in the same DB transaction and returns pending; the shard worker posts each leg 2 on its shard against that shard's transfer account with key = txn_id + leg, then marks the transfer posted. Home = the shard whose floored accounts are lowered, so leg 2 can't fail a balance check; a refused leg 2 (a frozen account) reverses the legs already posted

**Size:** peak 6k/s ÷ 32 shards ≈ 190 transactions/s and \~750 entries/s per shard; the shard count comes from storage: 120 GB/day × 395 days ≈ 47 TB ÷ 32 ≈ 1.5 TB per shard. Per shard: primary, 2 standbys, 1 async read replica → 128 nodes. Commit ≈ 3 ms, far under the 100 ms p99

**When things fail:** the caller times out after our commit → its retry with the same key gets the original txn_id; a primary fails → a standby with every acknowledged commit is promoted in \~30 s, the other 31 shards don't notice (if it is shard 0, the API keeps routing from its cached directory); the worker crashes after leg 2 → it reposts with the same key and gets the stored result

**Trade-off:** I chose shard-by-owner Postgres with per-shard platform accounts over distributed SQL because >99% of postings become local transactions. Distributed SQL is better when most transactions join arbitrary accounts, like a wallet; I'd switch if cross-shard postings became common.

**In the interview:** "I shard by owner: a merchant's accounts live on one shard, and each shard has its own copy of every platform account, so over 99% of postings are one balanced, local Postgres transaction. It commits once one of two standbys in other zones has it. Idempotency is a unique client, owner and key on the transaction row, written in that same transaction: the same key returns the stored txn_id, a different body gets 409. A rare cross-shard posting returns pending, and the shard worker posts the second leg through transfer accounts with key txn_id plus leg. If a primary fails, a standby is promoted in about 30 seconds and other shards don't notice. I chose this over distributed SQL because almost every posting stays local; I'd switch if cross-shard postings became common. Here I'd do the math: 120 GB a day for 13 months is about 47 TB, so 32 shards of 1.5 TB, and peak 6k a second is about 190 transactions a second per shard."

### Step 2 · DD2 Hot accounts without losing the overdraft check

![Step 2 · DD2 Hot accounts without losing the overdraft check](diagrams/step-2.png)

#### DD2 · Hot accounts never serialize, and floors still hold exactly

**Problem:** a row lock is held until commit (\~3 ms), so one balance row takes \~300 updates/s. Fee postings run at 60% × 6k/s ≈ 3.6k/s: \~110/s per shard copy, up to \~220/s on the busiest shard (≤ 2× average, DD1), under 1.4× headroom at today's peak. A big merchant with 6% of all transactions is 360/s on its own row, over the limit

**Changed:** only entries that lower a floored account lock the balance row; the rest are appended and folded in each second

- **Rule:** per transaction, compute each account's net effect. A net decrease on an account with a floor (available, pending, reserve) takes the lock. Everything else (a merchant credit, every platform entry, since platform accounts have no floor) is inserted into entries and into the small unrolled table, never touching the balance row. Chargebacks and processor fees may go below the floor (a per-client setting), because the money already left; they still take the lock and post without the floor comparison, so a floored account's unrolled rows are only credits
- **Exact check:** SELECT the balance row FOR UPDATE, then SUM the account's unrolled rows (only credits); if balance + unrolled − the debit ≥ floor, update the balance, else roll back with 409 insufficient_funds. Two refunds serialize on the lock and the second sees the first. The lock is the last statement before COMMIT and accounts are locked in account_id order, so locks are short and can't deadlock
- **Roller:** every second the shard worker takes a batch of a few hundred accounts with unrolled rows and, in one transaction, locks their balance rows in account_id order, deletes their unrolled rows with DELETE … RETURNING and adds exactly the sums deleted, so each entry is counted once; a hot platform row is written once a second instead of 110 times
- **Reads and batches:** current balance = balance + SUM(unrolled), one exact query on the primary; only dashboard list and history views read the async replica. A marketplace paying 100k sellers posts 100 transactions of one debit and 1,000 credits each: 100 locks instead of 100k

**Size:** every entry except a locked decrease skips the lock → \~730 of the \~750 entries/s per shard go to unrolled, so the table holds \~1k rows. Locked decreases are \~10% of transactions → \~20 locks/s per shard; the big merchant with 6% of all transactions and 2% refunds gets 6k × 6% × 2% ≈ 7 locked debits/s, \~2% of a row's capacity

**When things fail:** the roller stops → balance rows fall behind, but checks and reads add unrolled, so they stay exact, alert after 1 min; a lock wait over 1 s → lock_timeout, 503, the caller retries with the same key

**Trade-off:** I chose locking only decreases on floored accounts and rolling up everything else over sub-accounts, because credits and floorless accounts can't break a floor, and one rule needs no per-account tuning. Sub-accounts are better for accounts taking hundreds of checked debits per second; I'd add them only there.

**In the interview:** "A balance row lock lasts about 3 ms, so one row takes about 300 updates a second. Only an entry that lowers a floored account takes the lock, and posts only if balance plus unrolled credits minus the debit stays at or above the floor. Two refunds serialize, so the second sees the first. Everything else, including every platform entry, is appended with no lock to an unrolled table, and a roller folds it into balances every second. Reads add unrolled rows, so they stay exact if the roller stops. I chose this over sub-accounts because one rule removes contention; I'd add them only for accounts with hundreds of checked debits a second. Here I'd do the math: fee postings are 60% of 6k, about 110 a second per shard copy and 220 on the busiest, near that limit, and a merchant with 6% of all transactions is 360 a second on one row. Now about 730 of 750 entries per shard skip the lock, leaving about 20 locks."

### Step 3 · DD3 As-of balances, audit trail and reconciliation

![Step 3 · DD3 As-of balances, audit trail and reconciliation](diagrams/step-3.png)

#### DD3 · Any past balance in one index scan, provable history, books that match the processor

**Problem:** summing years of entries is too slow; history must be provably unaltered; 40M processor items a day must each match an entry

**Changed:** insert-only tables; the shard worker closes each hour into snapshots, an export and a chained hash; open receivable items sit in a table on shard 0, not a new database

- **Immutable, never backdated:** the ledger's DB role has no UPDATE or DELETE on transactions and entries, and a trigger refuses both; only an archive role deletes rows older than 13 months, once their hour's export and digest have verified. A mistake is fixed with POST /reverse; the unique reverses_txn_id makes a second reversal fail and return the first. posted_at comes from the shard's clock at insert and a business date never sets it, so an as-of balance for a time before the shard's safe_time never changes once read; a more recent time can still gain entries that are committing
- **Hour close and as-of reads:** the worker closes hour H once safe_time (the start of the shard's oldest open transaction) is past H, so nothing can still commit into it. From the replica it (1) writes a snapshot per account touched: previous snapshot + the hour's sum; (2) exports the hour to the object store; (3) writes SHA-256 of the hour's entries, chained to the previous hour's digest, under object lock (write-once, 7 years). Balance at T = latest snapshot ≤ T + the account's entries in (snapshot, T] from the (account_id, posted_at) index, or from that hour's export once the rows are past 13 months
- **Reconciliation:** processor-facing transactions carry external_ref and post to processor_receivable; the hour close upserts those entries as open recon_item rows on shard 0. Daily, shard 0's worker bulk-loads the settlement file and matches on (processor, external_ref); each run stamps its newly matched items with a run id, then posts them as one settlement transaction per shard, processor and currency with key = (file id, run id, shard, currency), and the bank deposit for that file must equal its cash_in_transit total, which one posting per shard, with key = (file id, shard, currency, cash), then moves to cash (payouts post against cash too). Unmatched after 3 days or a different amount → suspense account, flagged for ops; in the file but not ours → the owning caller re-posts with its usual key

**Size:** \~1M accounts active per hour → 24M snapshots/day × \~40 B ≈ 1 GB/day, 7 years ≈ 2.5 TB (\~80 GB per shard). Worst as-of read: a platform copy on the busiest shard at \~220 entries/s has ≤ 800k entries in an hour, an index-only scan of \~200 ms. Recon: 40% of 100M = 40M items/day (\~8 GB file); open items stay \~1 to 3 days → up to \~120M rows × \~100 B ≈ 12 GB on shard 0

**When things fail:** the replica lags → the close waits, posting is unaffected; the close crashes → rerun: upserts of the same values, and a written digest is verified, not rewritten; a failover → the new primary waits until its clock is past the end of the last closed hour (the latest hour_end in balance_snapshot), so no entry lands in a closed hour; a recon run crashes → the next one first re-posts the stamped items under the same keys, so nothing posts twice

**Trade-off:** I chose hourly snapshots plus a short index scan over a running balance on every entry, because a running balance makes each entry lock its account's last balance, the serialization DD2 removed. A running balance is better when all accounts are cold and statements need per-line balances.

**In the interview:** "History is insert-only: the database refuses updates and deletes, and a mistake is a reversing transaction, with a unique reverses_txn_id so it happens once. Nothing is backdated, so a past balance, once its hour is closed, never changes. Every hour, once no open transaction can still commit into it, the shard worker writes a snapshot for each touched account, exports the hour, and writes a SHA-256 chained to the previous hour on write-once storage. An as-of read is a snapshot plus a short scan. For reconciliation, receivable entries carry the processor's reference and become open items in a table on shard 0; the daily settlement file matches them, and anything unmatched after 3 days goes to suspense. A crashed close reruns. I chose snapshots over a running balance because that would lock each account again. Here I'd do the math: about 1M active accounts an hour is 24M snapshots a day, about 1 GB, and the worst as-of scan is 800k entries, about 200 ms."

**If there's time:**

- Sub-accounts for an account needing more than \~150 checked debits/s: credits round-robin, a debit locks one with enough funds
- An ops tool for breaks and manual adjustments, with a second approver
- A daily re-hash of history from the database against the digest chain
