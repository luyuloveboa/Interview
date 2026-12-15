# Donation Platform · system design, step by step

**Company tags:** `DoorDash`

PDF: [donation-platform.pdf](donation-platform.pdf)

> Part 2 · Design: each donation is a row keyed by the donor's idempotency key, written before any charge, and that key is also the processor's idempotency key, so no retry can charge twice; the API accepts a donation in milliseconds and a queue feeds charge workers at the processor's rate, with jittered backoff and a circuit breaker; donations still unresolved after 12 tries are marked unknown and resolved by looking the charge up, never by charging blindly; an append-only ledger is reconciled daily against the processor's settlement report, and charities are paid from that ledger with idempotent transfers and a small reserve for chargebacks

The charge state machine and processor recovery work as in [Payment](../payment/README.md), absorbing a spike as in [Flash Sale](../flash-sale/README.md), and retries with backoff as in [Webhook Delivery](../webhook-delivery/README.md); this design focuses on what differs: a three-day campaign whose peak is 5× the processor's limit, and paying out the money correctly at the end.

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

- POST /donations {charity_id, amount, payment_token, idempotency_key} → 202 {donation_id, state}
- GET /donations/{donation_id} → state (received / succeeded / failed / unknown)
- GET /campaign/total → total and per-charity totals (cacheable)
- POST /webhooks/processor (signed by the processor)
- The page sends card details straight to the processor's hosted card form and gets back payment_token (valid 24 h), so card numbers never reach us

### Entities

- **donation** (SQL DB, 4 shards by donation_id): donation_id PK (= the client's idempotency key), body hash, charity_id, amount, payment_token, email, state, created_at
- **ledger_entry** (same shard as its donation): entry_id, donation_id, charity_id, type (donation / fee / refund / chargeback), amount; append-only
- **payout**: payout_id (campaign, charity, round), charity_id, amount, state (created / sent / paid / failed)
- **charity**: charity_id, name, bank account (verified)

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · donate:** the API charges the card through the processor, then writes the donation and answers

**Core 2 · once:** nothing yet; the donor is told not to click twice

**Core 3 · total:** the API sums the donations table on every request

**Core 4 · payout:** after the campaign a script sums each charity's donations and sends bank transfers

**Why start here:** the simplest thing that meets every functional requirement; then fix the problems one by one

**Problems:**

1. A timeout after the processor charged shows the donor an error; they click again and are charged twice, or we record nothing for money we took
2. At 10k/s the API waits on a processor that takes 2k/s and up to 10 s each: threads pile up and donations are lost at the moment most people give; 1M viewers summing the table take the DB down
3. The script pays from our own table: fees, refunds, chargebacks and any charge we recorded wrongly make payouts wrong, and a rerun after a crash pays a charity twice

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Idempotency keys: no donor is charged twice

![Step 1 · DD1 Idempotency keys: no donor is charged twice](diagrams/step-1.png)

#### DD1 · One key from the donor's click to the processor's charge

**Problem:** a charge at the processor and our row can't commit together; a retry after a timeout, by the donor or by us, may charge a second time

**Changed:** the donation row is written before the charge, keyed by the donor's idempotency key; the same key goes to the processor; a webhook and a sweeper finish donations whose outcome we missed

- **Key:** the page makes a UUID when the form loads and keeps it in session storage until it shows a result, so a double click, a retry or a reload sends the same key. It becomes donation_id; the insert is ON CONFLICT DO NOTHING, so a repeat returns the existing row. Same key with a different amount or charity (body hash differs) → 422
- **Charge:** only after the row exists does the API call the processor, with donation_id as the processor's idempotency key and as our reference on the charge. The processor keeps keys 24 h: a repeated call returns the first result instead of charging again, so every component may retry safely
- **States:** received → succeeded / failed (a decline: the donor sees why and can try again, which is a new donation) or unknown (outcome not known, DD2). Every change is a conditional update WHERE state IN (received, unknown), i.e. not yet final, so whichever answer arrives first wins and the others do nothing
- **Timeout:** after 10 s the API answers 202 with state received; the page polls GET /donations/{id}
- **Webhook:** the processor's signed charge.succeeded / failed events go through the same conditional update, so a charge whose response we lost closes in seconds
- **Sweeper:** every minute it takes rows in received for more than 2 min and looks the charge up by reference: found → apply its result; not found → send the charge again with the same key
- **Receipt:** the success update also inserts an outbox row; a mailer sends the receipt from it, so a crash never loses or doubles an email

**Size:** 6M rows × \~1 KB ≈ 6 GB; 2 writes per donation (insert, final state), \~50 writes/s on average. If \~0.1% of charges time out, the sweeper does \~6k lookups over the whole campaign

**When things fail:** API crashes after the charge → the webhook or the sweeper finds it by reference; the processor answers late after the sweeper retried → the same key returns the same charge; a donor who really submits twice from two devices gets two donations, as with any shop, and support refunds on request

**Trade-off:** I chose to write the row first and pass our id as the processor's idempotency key because then every retry is safe without coordination. A lock per donation stops two calls at the same moment but not a retry after a timeout whose charge went through; I'd add one only if the processor had no idempotency keys.

**In the interview:** "The page makes a UUID when the form loads and keeps it until a result shows, so a double click, a retry or a reload all send the same key. That key is the donation's primary key, and the row is written before any charge so a repeat returns the existing row. The same id goes to the processor as its idempotency key, so a retry from anywhere returns the first charge. Every state change is a conditional update, so whichever answer comes first wins. If the API crashes after the charge, the signed webhook closes it in seconds, and a sweeper looks up rows stuck in received over 2 minutes by reference. A lock per donation would stop two simultaneous calls but not a retry after a timeout that went through; I'd add one only if the processor had no idempotency keys. Here I'd do the math: 6M rows at about 1 KB is 6 GB; at 0.1 percent timeouts the sweeper does about 6k lookups all campaign."

### Step 2 · DD2 Smooth the spike with a queue, retries and a resolver

![Step 2 · DD2 Smooth the spike with a queue, retries and a resolver](diagrams/step-2.png)

#### DD2 · Accept every donation now, charge at the rate the processor can take

**Problem:** the peak is 5× what the processor allows, and its latency rises exactly when we need it most

**Changed:** the API only inserts the row and enqueues its id; charge workers call the processor at its limit; retryable errors wait in the queue with backoff, and donations that keep failing are marked unknown for the resolver

- **Accept:** the API inserts the row (DD1) and publishes donation_id, then answers 202 "thank you, we're processing your gift". If publishing fails it answers 503 and the donor's retry with the same key publishes again. For a crash between insert and publish, the resolver re-publishes rows still in received after 10 min, but only while the queue, delayed retries included, is nearly empty
- **Workers:** 50 workers, each capped at 40 charges/s and 200 calls in flight, together 2k/s. Each reads the row first (already succeeded or failed → ack), then charges with the DD1 key and applies the result with the conditional update
- **Retry:** a timeout, 5xx, 429 or network error goes back to the queue with a delay that doubles from 2 s to a 5 min cap, with full jitter so retries don't arrive in waves: 12 tries over at most \~24 min. A decline or invalid token is final → failed, and the donor gets an email with a link to give again
- **Circuit breaker:** if over half of a worker's calls fail within 10 s, it stops pulling for 10 s and then sends a few probes. Messages wait in the queue without using up tries, so an outage costs time, not donations
- **Resolver:** the DD1 sweeper becomes the resolver (the webhook handler stays as it was). After 12 tries the worker sets the row to unknown and acks; it scans rows in unknown and looks each one up by reference (received rows older than 10 min it only re-publishes, no lookup; see Accept): charged → succeeded; failed → failed; not found and under 24 h since the first try → replay to the queue with the same key; otherwise failed, and the donor is emailed. It never re-charges an unknown row without a lookup first (a re-published received row reuses its idempotency key, so a retry is safe)
- **Total:** the success update also adds the amount to one of 16 counter rows for that charity on that shard (picked at random, so no hot row); a job sums the 32k counter rows every 2 s, and the CDN serves /campaign/total with a 2 s TTL. The donation page is static, from the CDN. The total counts charged gifts, so at the appeal it trails accepted ones by a few minutes

**Size:** peak 10k/s for \~1 min = 600k donations; workers take 2k/s, so 480k wait when the minute ends and they clear 4 min later: the slowest donor gets the result \~4 min after giving (5 min after the appeal starts). Queue: 600k × \~1 KB = 600 MB. DB: 10k inserts/s + 2k result updates/s (each one transaction with its counter and outbox rows) = 12k write transactions/s over 4 shards = 3k/s each. In flight: 2k/s × 1 s ≈ 2k calls; the cap of 50 × 200 = 10k keeps 2k/s even if mean latency rises to 5 s. Total: 1M viewers polling every 5 s = 200k reads/s, all CDN hits; the origin sees one read per edge every 2 s

**When things fail:** processor down for 30 min during an evening at 500/s → 900k donations wait in the queue; after it recovers they drain at 2k/s while 500/s still arrive, so \~10 min. A worker dies mid-call → the message becomes visible again and the retry uses the same key. A payment_token expires (24 h) before the charge → failed and the donor is emailed

**Trade-off:** I chose accept-then-charge with a queue, so nobody is turned away at the peak, at the cost of a confirmation that can take minutes. A waiting room admitting 2k/s gives an instant answer but turns donors away during the appeal; I'd use it if the peak fit under the processor's limit.

**In the interview:** "At the TV appeal 10k donations a second arrive, but the processor takes 2k, so I accept now and charge later. The API inserts the row, publishes the id to a queue and answers 202; if publishing fails it returns 503, and the donor's retry publishes again. 50 workers, each capped at 40 a second, charge with the same key; errors retry with jittered backoff from 2 seconds to 5 minutes, and a breaker pauses a worker when over half its calls fail, so an outage costs time, not donations. After 12 tries the row is marked unknown, and the resolver looks it up by reference before any retry. A waiting room gives an instant answer but turns donors away; I'd use it only if the peak fit under the limit. Here I'd do the math: a minute at 10k is 600k donations; 480k are left at the end, cleared at 2k a second in about 4 minutes."

### Step 3 · DD3 Reconcile with the processor and pay charities correctly

![Step 3 · DD3 Reconcile with the processor and pay charities correctly](diagrams/step-3.png)

#### DD3 · Every cent paid out is matched to the processor first

**Problem:** our rows can disagree with what the processor actually charged; fees, refunds and chargebacks change what each charity is owed; a payout that is retried can pay twice

**Changed:** an append-only ledger written with each state change; a daily reconciliation against the processor's settlement report; payouts computed from the reconciled ledger and sent with their own idempotency key

- **Ledger:** the success update writes a donation entry (+amount, charity) in the same transaction, so state and ledger never disagree. Fees, refunds and chargebacks are new negative entries; nothing is edited, mistakes are fixed by reversing entries. A charity's balance = sum of its entries − its payouts
- **Reconcile:** each day the processor publishes a report of charges, fees, refunds and chargebacks with our reference. The reconciler loads each line into the shard that owns its donation_id and joins there. Every entry carries a unique source key (the report line id; donation_id + type for the donation entry) and is inserted ON CONFLICT DO NOTHING, so a rerun never adds an entry twice. Matched → add the fee entry. The processor charged but we show unknown → mark succeeded through the normal success transaction (counter, ledger entry, receipt). The processor charged but we show failed → refund it and email the donor; the donor was told it failed and may have given again, so keeping it could charge them twice for one gift. The row stays failed (the final-state rule holds), and its charge, fee and refund lines are booked to the platform, so the charity's balance and the total are unchanged; the refund's key is "refund:"+donation_id, and a refund entry (source key donation_id + refund) is written before the call; a rerun that finds it looks the refund up instead of sending another. We show succeeded but the processor has nothing after 3 days, or amounts differ → an exception for finance, and that amount is held back from payout. Two charges with one reference → refund the second, and book its charge, fee and refund lines to the platform, not the charity, so the charity's balance is unchanged and the fee is ours
- **When:** daily during the campaign, so problems surface early; the processor settles 2 days after each charge, so the last report arrives on day 5
- **Payout:** on day 14, for each charity with no open exceptions (others wait only for the disputed amount), payout = balance − a 1% reserve. A payout row (payout_id = campaign, charity, round) is inserted first, then the transfer goes out with payout_id as its idempotency key; a rerun first looks up any created or sent payout by payout_id and sends only if the processor has none, so a crash can't pay twice even after the 24 h key window; the processor's payout report moves it to paid. A returned transfer → failed, the balance goes back, and a new round is made once the bank details are fixed
- **Controls:** finance approves the batch only if its total equals the reconciled ledger; a change of a charity's bank account is verified out of band and holds payouts for 7 days; each charity gets a statement listing its donations, fees and deductions
- **Reserve:** chargebacks can arrive for 120 days and are taken from the reserve; after that the rest is paid in round 2

**Size:** reports \~2M lines/day; the join over 6M donations is minutes per day across 4 shards. Ledger \~12M entries (donation and fee per charge). Money: $150M gross, fees \~2% = $3M, net \~$147M; first payout 99% ≈ $145.5M over 500 charities, \~$290k each on average; reserve \~$1.5M against expected chargebacks of 0.2% × $150M = $300k

**When things fail:** the report is late or broken → that day's reconciliation waits and payouts wait with it, nothing is paid unmatched; the reconciler crashes → rerun; entries it already wrote are skipped by their source key; chargebacks beyond the reserve → the charity's balance goes negative and is recovered from later payouts or invoiced

**Trade-off:** I chose to collect into our account and pay charities from a reconciled ledger because charities need no setup with the processor. The alternative is the processor's split payment, which routes each charge's money straight to the charity's account; I'd switch if all charities were already onboarded with the processor, since it removes our payout step and most of the reconciliation.

**In the interview:** "Our rows can disagree with what the processor charged, so charities are paid only from a reconciled ledger. Each success writes a ledger entry in the same transaction; fees, refunds and chargebacks are new negative entries, never edits. Each day the reconciler matches the processor's settlement report, every entry keyed by its source line, so a rerun adds nothing twice. A charge on a row we show as unknown becomes succeeded; a charge on a row we told the donor failed is refunded, since they may have given again. A mismatch is held back for finance. On day 14 each charity gets its balance minus a 1 percent reserve, with payout_id as the transfer's idempotency key and a lookup before any resend. I collect centrally because charities need no processor setup; split payments would remove this step if every charity were onboarded there. Here I'd do the math: 150M dollars gross, about 147M after 2 percent fees; the 1 percent reserve is about 1.5M, against about 300k of expected chargebacks."
