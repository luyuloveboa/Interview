# Donation Platform · system design, step by step

**Company tags:** `DoorDash`

PDF: [donation-platform.pdf](donation-platform.pdf)

> Part 2 · Design: each donation is a row keyed by the donor's idempotency key, written before any charge, and that key is also the processor's idempotency key, so no retry can charge twice; the API accepts a donation in milliseconds and charge workers claim waiting rows from the donation table at the processor's rate, with jittered backoff and a circuit breaker; donations still unresolved after 12 tries are marked unknown and resolved by a lookup, never by charging blindly; a daily cron on the same workers reconciles an append-only ledger against the processor's report and pays charities from it with idempotent transfers and a small reserve

Related: [Payment](../payment/README.md), [Flash Sale](../flash-sale/README.md) and [Webhook Delivery](../webhook-delivery/README.md); this design focuses on a three-day campaign whose peak is 5× the processor's limit, and paying out the money correctly at the end.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. A donor picks a charity, enters an amount and card details, and gets a confirmation and an email receipt
2. Each donation is charged exactly once, even when the donor clicks twice or the processor is slow or fails
3. The site and the TV broadcast show a live campaign total, overall and per charity
4. After the campaign each charity is paid what donors gave it, minus processor fees, refunds and chargebacks, with a statement

Below the line: recurring donations, tax receipts beyond the email, fraud scoring (assume the processor's), charity onboarding and bank checks, card authentication challenges (assume not required for donations in this market)

### Non-functional requirements

- **No double charge, no lost donation:** an accepted donation is charged once, or fails and the donor is told; every charge the processor made is in our books
- **Up through the spike:** Donate answers within 1 s at p99 even at peak; at peak the charge result may take minutes, normally seconds
- **Correct payouts:** every cent paid to a charity is matched to a processor settlement line first
- **Scale (assumed):** 3 days, 6M donations, average $25 → $150M; 500 charities; average \~23 donations/s; TV appeal peak 10k/s for \~1 min; the processor allows 2k charges/s, takes \~1 s at p50 and \~10 s at p99, and sometimes times out or is down for minutes; 1M viewers watch the live total

### API

- POST /donations {charity_id, amount, email, payment_token, idempotency_key} → 202 {donation_id, state}
- GET /donations/{donation_id} → state (received / succeeded / failed / unknown)
- GET /campaign/total → total and per-charity totals (cacheable)
- POST /webhooks/processor (signed by the processor)
- The page sends card details straight to the processor's hosted card form and gets back payment_token (valid 24 h), so card numbers never reach us

### Entities

- **donation** (SQL DB, 4 shards by donation_id, each with a synchronous standby in another zone, so a commit is on both before the 202): donation_id PK (= the client's idempotency key), charity_id, amount, payment_token, email, state, tries, next_try_at (when a worker may claim it: retry backoff or a 60 s lease), created_at; index on (state, next_try_at)
- **ledger_entry** (same shard as its donation): entry_id, donation_id, charity_id, type (donation / fee / refund / chargeback), amount, source_key (unique); append-only
- **receipt_outbox** (same shard as its donation): donation_id PK, kind (receipt / failure), email, sent_at; inserted by the success or failure update, sent by the background worker
- **charity_counter** (every shard): (charity_id, slot 0 to 15) PK, amount; **total** (one row on shard 0): overall amount, per-charity amounts, updated_at, rewritten every 2 s from the counters (DD2)
- **payout** (SQL DB, small table on shard 0): payout_id (campaign, charity, round), charity_id, amount, state (created / sent / paid / failed)
- **exception** (same shard as its donation): donation_id PK (inserted ON CONFLICT DO NOTHING), charity_id, amount, reason, state (open / closed by finance); open amounts are held back from payouts (DD3)
- **charity** (SQL DB, small table on shard 0): charity_id, name, bank account (verified)

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · donate:** the API charges the card through the processor, then writes the donation and answers

**Core 2 · once:** nothing yet; the donor is told not to click twice

**Core 3 · total:** the API sums the donations table on every request

**Core 4 · payout:** after the campaign a script sums each charity's donations and sends bank transfers

**Why start here:** the simplest design that covers the core flows

**Problems:**

1. A timeout after the processor charged shows the donor an error; they click again and are charged twice, or we record nothing for money we took
2. At 10k/s the API waits on a processor that takes 2k/s and up to 10 s each: threads pile up and donations are lost at the moment most people give; 1M viewers summing the table take the DB down
3. The script pays from our own table: fees, refunds, chargebacks and any charge we recorded wrongly make payouts wrong, and a rerun after a crash pays a charity twice

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Idempotency keys: no donor is charged twice

![Step 1 · DD1 Idempotency keys: no donor is charged twice](diagrams/step-1.png)

#### DD1 · One key from the donor's click to the processor's charge

**Problem:** a charge at the processor and our row can't commit together; a retry after a timeout, by the donor or by us, may charge a second time

**Changed:** the donation row is written before the charge, keyed by the donor's idempotency key; the same key goes to the processor; a webhook endpoint on the API and a sweeper in a small background worker finish donations whose outcome we missed

- **Key:** the page makes a UUID when the form loads and keeps it until it shows a result, so a double click, a retry or a reload sends the same key. It becomes donation_id; the insert is ON CONFLICT DO NOTHING, so a repeat returns the existing row. Same key with a different amount or charity → 422
- **Charge:** only after the row exists does the API call the processor, with donation_id as the processor's idempotency key and as our reference on the charge. The processor keeps keys 24 h and returns the first result for a repeat, so every component may retry safely
- **States:** received → succeeded / failed (a decline; giving again is a new donation) or unknown (DD2). Every change is a conditional update WHERE state IN (received, unknown), so whichever answer arrives first wins and the others do nothing. After 10 s the API answers 202 with state received and the page polls GET /donations/{id}
- **Webhook, sweeper, receipt:** the processor's signed charge events hit a webhook endpoint on the API servers and go through the same conditional update. Every minute the background worker takes rows in received for more than 2 min and looks the charge up by reference: found → apply its result; not found → charge again with the same key. The success or failure update also inserts an outbox row, and the same worker sends the receipt or failure email from it

**Size:** 6M rows × \~1 KB ≈ 6 GB; 2 writes per donation (insert, final state), \~50 writes/s on average. If \~0.1% of charges time out, the sweeper does \~6k lookups over the whole campaign

**When things fail:** API crashes after the charge → the webhook or the sweeper finds it by reference; the processor answers late after the sweeper retried → the same key returns the same charge; a donor who submits twice from two devices gets two donations, and support refunds on request

**Trade-off:** I chose to write the row first and pass our id as the processor's idempotency key because then every retry is safe without coordination. A lock per donation stops two calls at the same moment but not a retry after a timeout whose charge went through; I'd add one only if the processor had no idempotency keys.

**In the interview:** "The page makes a UUID when the form loads and keeps it until a result shows, so a double click, a retry or a reload all send the same key. That key is the donation's primary key, and the row is written before any charge so a repeat returns the existing row. The same id goes to the processor as its idempotency key, so a retry from anywhere returns the first charge. Every state change is a conditional update, so whichever answer comes first wins. If the API crashes after the charge, the signed webhook closes it in seconds, and a sweeper looks up rows stuck in received over 2 minutes by reference. A lock per donation would stop two simultaneous calls but not a retry after a timeout that went through; I'd add one only if the processor had no idempotency keys. Here I'd do the math: 6M rows at about 1 KB is 6 GB; at 0.1 percent timeouts the sweeper does about 6k lookups all campaign."

### Step 2 · DD2 Smooth the spike with a work table, retries and a resolver

![Step 2 · DD2 Smooth the spike with a work table, retries and a resolver](diagrams/step-2.png)

#### DD2 · Accept every donation now, charge at the rate the processor can take

**Problem:** the peak is 5× what the processor allows, and its latency rises exactly when we need it most; and 1M viewers need a live total without summing the table

**Changed:** the API only inserts; the background worker grows into the charge workers, which claim rows from the donations table itself (no separate queue) and charge at the processor's limit, and its crons resolve stuck donations and keep the live total

- **Accept:** the API inserts the row (DD1) with state received and next_try_at = now, and answers 202. The row is the work item, so there is no publish step that can fail or be lost
- **Workers:** 50 workers, each capped at 40 charges/s and 200 calls in flight, together 2k/s. A worker claims only as many rows as it has free call slots (at most 200), so it sends every claimed row well inside the lease, on one shard: SELECT … WHERE state = received AND next_try_at <= now ORDER BY next_try_at FOR UPDATE SKIP LOCKED, then sets next_try_at = now + 60 s (a lease) and tries + 1 in the same transaction, so two workers never take the same row and a dead worker's rows come back after 60 s. It charges with the DD1 key and applies the result with the conditional update. A timeout, 5xx or 429 sets next_try_at to a delay doubling from 2 s to a 5 min cap, with full jitter: 12 tries over at most \~24 min. A decline → failed, and the donor is emailed. If over half of a worker's calls fail within 10 s, a breaker stops it claiming for 10 s, then it probes; rows wait without using up tries, so an outage costs time, not donations
- **Resolver:** the DD1 sweeper becomes the resolver cron, so nothing charges outside the workers' rate cap. After 12 tries the worker sets the row to unknown. The resolver cron looks each unknown row up by reference: charged → succeeded; failed → failed; not found and under 24 h since created_at → back to received with tries = 0 and next_try_at = now, same key; otherwise failed, and the donor is emailed. It never re-charges an unknown row without a lookup first
- **Total:** the success update also adds the amount to one of 16 counter rows for that charity on that shard; a cron sums the 32k counter rows every 2 s into one total row, which the API serves and the CDN caches for 2 s. The total counts charged gifts, so at the appeal it trails by a few minutes

**Size:** peak 10k/s for \~1 min = 600k donations; workers take 2k/s, so 480k wait when the minute ends and they clear 4 min later: the slowest donor gets the result \~4 min after giving. The waiting rows are already in the DB, nothing extra to store. DB: 10k inserts/s + 2k claim updates/s + 2k result updates/s = 14k write transactions/s over 4 shards = 3.5k/s each (claims are batched, so fewer statements). The in-flight cap of 50 × 200 = 10k keeps 2k/s even at 5 s mean latency. Total: 1M viewers polling every 5 s = 200k reads/s, all CDN hits

**When things fail:** processor down for 30 min during an evening at 500/s → 900k donations wait as received rows; after it recovers they drain at 2k/s while 500/s still arrive, so \~10 min. A worker dies mid-call → its lease ends after 60 s, another worker claims the row and the retry uses the same key. A shard's primary dies → its standby takes over in \~30 s with every accepted donation; meanwhile that shard's new donations get 503 and the page retries with the same donation_id

**Trade-off:** I chose accept-then-charge with the donations table as the work queue, so nobody is turned away at the peak and no separate queue can lose a publish. A waiting room admitting 2k/s gives an instant answer but turns donors away; I'd use it if the peak fit under the processor's limit. A queue such as SQS takes the charge loop off the donations DB; I'd add one if claim queries loaded the shards.

**In the interview:** "At the appeal 10k donations a second arrive but the processor takes 2k, so I accept now, charge later. The API inserts the row, committed on a synchronous standby too, and answers 202; the row is the work item, so no publish can be lost. 50 workers, each capped at 40 a second, claim rows with SKIP LOCKED and a 60 second lease. Errors retry with jittered backoff, and a breaker pauses a worker when half its calls fail. After 12 tries the row is unknown, and the resolver looks it up before any retry. The live total is 16 counter rows per charity per shard, bumped on success and summed every 2 seconds into one row the CDN caches. A waiting room would turn donors away; I'd add SQS only if claims loaded the DB. Here I'd do the math: a minute at 10k leaves 480k waiting, cleared at 2k a second in 4 minutes; 1M viewers polling every 5 seconds are 200k reads a second, all CDN hits."

### Step 3 · DD3 Reconcile with the processor and pay charities correctly

![Step 3 · DD3 Reconcile with the processor and pay charities correctly](diagrams/step-3.png)

#### DD3 · Every cent paid out is matched to the processor first

**Problem:** our rows can disagree with what the processor actually charged; fees, refunds and chargebacks change what a charity is owed; a retried payout can pay twice

**Changed:** an append-only ledger written with each state change; two more crons on the background workers: one reconciles daily against the processor's settlement report, and one on day 14 pays charities from the reconciled ledger with its own idempotency key

- **Ledger:** the success update writes a donation entry (+amount, charity) in the same transaction, so state and ledger never disagree. Fees, refunds and chargebacks are new negative entries; nothing is edited. Balance = sum of entries − payouts
- **Reconcile:** each day the reconcile cron takes the processor's report of charges, fees, refunds and chargebacks with our reference, loads each line into the shard that owns its donation_id and joins there. Every entry carries a unique source key (the report line id; donation_id for the donation entry, the refund key for a refund we start) and is inserted ON CONFLICT DO NOTHING, so a rerun adds nothing twice. Matched → add the fee entry. Charged but we show unknown → succeeded, through the normal success transaction. Charged but we told the donor it failed → refund it with key "refund:"+donation_id, writing the refund entry first, and book its lines to the platform, since the donor may have given again. We show succeeded but the processor has nothing after 3 days, or amounts differ → an exception for finance, and that amount is held back.
- **Payout:** on day 14, after finance approves a batch whose total equals the reconciled ledger, each charity gets balance − its open exception amounts − a 1% reserve. A payout row (payout_id = campaign, charity, round) is inserted first, then the transfer goes out with payout_id as its idempotency key; a rerun first looks up any created or sent payout and sends only if the processor has none, so a crash can't pay twice even after the 24 h key window. Chargebacks for 120 days come out of the reserve; the rest is paid in round 2, with a statement per charity

**Size:** reports \~2M lines/day. Ledger \~12M entries (donation and fee per charge). Money: $150M gross, fees \~2% = $3M, net \~$147M; first payout 99% ≈ $145.5M over 500 charities, \~$290k each on average; reserve \~$1.5M against expected chargebacks of 0.2% × $150M = $300k

**When things fail:** the report is late or broken → that day's reconciliation waits and payouts wait with it, nothing is paid unmatched; a cron crashes → rerun; entries it already wrote are skipped by their source key; a returned transfer → failed, the balance goes back, and a new round follows

**Trade-off:** I chose to collect into our account and pay charities from a reconciled ledger because charities need no setup with the processor. The processor's split payment routes money straight to each charity; I'd switch if all charities were onboarded with the processor, since it removes our payout step.

**In the interview:** "Our rows can disagree with the processor, so charities are paid only from a reconciled ledger. Each success writes a ledger entry in the same transaction; fees, refunds and chargebacks are new negative entries. Each day a cron matches the processor's report, every entry keyed by its source line, so a rerun adds nothing twice. A charge on a row we show as unknown becomes succeeded; a charge on a row we told the donor failed is refunded, since they may have given again. A mismatch is held back for finance. On day 14 each charity gets its balance minus any amount held for finance and a 1 percent reserve, with payout_id as the transfer's idempotency key and a lookup before any resend. I collect centrally because charities need no processor setup; I'd use split payments if every charity were onboarded. Here I'd do the math: 150M dollars gross, about 147M after 2 percent fees; the 1 percent reserve is about 1.5M, against about 300k of expected chargebacks."

**If there's time:**

- A change of a charity's bank account is verified out of band and holds its payouts for 7 days
- Two charges with one reference: refund the second and book its lines to the platform
