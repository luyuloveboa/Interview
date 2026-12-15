# Courier Pay · system design, step by step

**Company tags:** `DoorDash`

PDF: [courier-payouts.pdf](courier-payouts.pdf)

> Part 2 · Design: order events are partitioned by courier and deduplicated; each change recomputes the courier's whole day from its stored events and writes only the difference to a double-entry ledger, so duplicates do nothing and late events become adjustments; every payout is a row with its own id and a ledger hold, sent to the external payment service with that id as the idempotency key and reconciled daily against its settlement file; payout requests are accepted whatever the service's state, instant cash-outs go first, and the weekly batch starts with a \~33 h buffer, so a day-long outage still pays by Wednesday

Idempotency keys against an external payment service, timeouts with an unknown outcome and three-way reconciliation work as in [Payment](../payment/README.md); dedup of an at-least-once event stream as in [Ad Click Aggregator](../ad-click-aggregator/README.md); retries with backoff and a circuit breaker as in [Webhook Delivery](../webhook-delivery/README.md). This design focuses on what differs: pay is a function of a courier's whole day, not of one event, and money goes out to people, not in.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. Compute each courier's pay from order events (accepted, picked up, delivered, cancelled): paid by active minute, at a higher rate when carrying concurrent orders, times a peak multiplier by zone and time
2. Show earnings per order and per day in the app in near real time, with the breakdown
3. Instant cash-out of the available balance, a few times a day for a small fee, through an external payment service
4. Weekly payout of the remaining balance to every courier, automatically

Below the line: dispatch, tips and customer charges, taxes and year-end forms, bank account onboarding (assume the payment service tokenizes the account), fraud

### Non-functional requirements

- **Correct pay:** every order is paid exactly once whatever duplicates, delays or ordering upstream; every change to a balance can be explained
- **Fresh:** a change shows in the app within \~10 s of the event (p99)
- **Pay SLA:** an instant cash-out arrives in \~30 min, or the courier sees why; weekly pay arrives by Wednesday, also if the payment service is down for a day
- **Exactly-once payouts:** nobody is paid twice or not at all; our books match the payment service every day
- **Scale (assumed):** 10M orders/day (\~120/s, peak \~350/s); 4 events per order, delivered at least once with \~5% duplicates and \~1% more than a minute late → \~1.5k events/s at peak; 2M couriers a week (\~1M a day, \~10 orders each), 400k online at peak; 500k instant cash-outs/day (peak \~30/s); up to 2M weekly payouts every Monday; the payment service accepts \~200 payouts/s

### API

- GET /couriers/me/earnings?day= → total, per-order lines (active minutes, concurrency, multiplier), pending orders, available balance
- POST /couriers/me/cashouts {amount, idempotency_key} → {payout_id, state}
- GET /couriers/me/payouts → payouts with state (requested / sending / paid / failed / returned / cancelled)
- POST /couriers/me/payouts/{payout_id}:cancel (only before it is sent)
- In: order events from the event log {event_id, order_id, courier_id, type, event_time, multiplier on accepted}
- Out: payout call with idempotency key = payout_id; the service's webhook {payout_id, status} and its daily settlement file

### Entities

- **order_event** (Ledger DB, sharded by courier_id): (courier_id, event_id) PK, order_id, type, event_time, day (the day its order was accepted), multiplier; unique (courier_id, order_id, type)
- **courier_day** (same shard): (courier_id, day) PK, credited_total, version
- **ledger_entry** (same shard, append-only, double-entry): entry_id, account (courier available / in_payout; per-shard platform accounts pay_expense, payout_clearing, fees), amount (+/−), ref (a courier_day version, or payout_id + step); unique (ref, account), one row per account per step
- **balance** (same shard): courier_id → available, in_payout; kept equal to the sum of entries, updated in the same transaction
- **payout** (same shard): payout_id PK, courier_id, kind (instant / weekly), amount, idempotency_key (unique per courier), state (requested / sending / unknown / paid / failed / returned / cancelled)
- **pay_rule** (config, versioned): rate per active minute by concurrency (1 order $0.30, 2 orders $0.40, 3+ $0.45); peak multipliers by zone and 15-min slot

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · pay:** the pay service reads each event, prices it and adds it to the courier's balance row

**Core 2 · show:** the app reads the balance and the day's orders from the DB

**Core 3 · cash-out:** the API calls the payment service, then subtracts the amount from the balance

**Core 4 · weekly:** a Monday cron loops over all couriers and pays each balance

**Why start here:** the simplest thing that meets every functional requirement; then fix the problems one by one

**Problems:**

1. Events arrive twice, late or out of order: a duplicate "delivered" pays twice, a late "accepted" for a second order changes the concurrency of minutes already paid, and one balance number can't be corrected or explained
2. Cash-out calls the payment service and then writes: a retried timeout pays twice, a crash after the call pays without lowering the balance, and nothing lets us check our books against the service
3. When the payment service is down, every cash-out fails and the Monday cron fails or runs late, so couriers miss pay day

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Correct earnings from duplicate, late and out-of-order events

![Step 1 · DD1 Correct earnings from duplicate, late and out-of-order events](diagrams/step-1.png)

#### DD1 · Duplicates do nothing and late events become adjustments

**Problem:** at-least-once delivery, retries from courier phones and late events mean the same fact arrives twice, or after facts that happened later; adding up pay per event gets both wrong

**Changed:** the earnings service stores each courier's deduplicated events, recomputes the whole courier-day from them on every change, and writes only the difference to the ledger, in the same transaction

- **Keyed by courier:** the event log is partitioned by courier_id, so one consumer owns a courier and applies their events one at a time, with no locks between consumers
- **Dedup:** the event is inserted with PK (courier_id, event_id) and unique (courier_id, order_id, type); a conflict is a redelivery, or the same fact sent by both the phone and the server, and nothing else happens. The transaction commits before the log offset, so a crash in between replays the event and it dedups
- **Recompute, then diff:** pay is a pure function of the day's set of events: sort by event_time, walk the timeline, and for each active minute with k orders pay rate(k), split evenly across them, times each order's multiplier. An order belongs to the day it was accepted and all its events are filed under that day, so one that crosses midnight is priced whole; to count k the walk also counts the neighbouring day's orders active in the same minutes but pays only its own, and an event of an order that overlaps a neighbouring day's order recomputes both days in the same transaction. A day has \~40 events, so this takes microseconds. new_total − credited_total goes to the ledger as one delta with ref (courier_id, day, version+1). Arrival order no longer matters
- **Fixed inputs:** the peak multiplier is locked when the order is accepted (the courier saw it on the offer) and travels on the accepted event; a day uses the pay rule version in force that day, so a recompute months later gives the same answer
- **Gaps:** a delivered without its accepted can't be priced, so the app shows that order as pending; its events are filed with day = null until the accepted is stored, then get its day and that day is recomputed. After 30 min the service fetches the order's timestamps and locked multiplier from the order service and stores them as an event; a real one arriving later hits the unique (order, type) and is dropped
- **Late events:** an event days late still goes into its order's day (a day past the 35 hot days is first reloaded from the object store, never recomputed from a partial set); the delta lands in today's available balance as "adjustment for <day>". A late cancel can make it negative; the balance may go below zero and is taken from future earnings, never pulled back from a bank
- **Near real time:** after the commit the service pushes the new day total and changed order lines to the app; GET /earnings reads a replica, a few hundred ms behind
- **Nightly recompute:** the log is archived to the object store; each night a job compares the last 7 days of every courier's archived events with the stored ones on (courier_id, order_id, type), the dedup key, and re-publishes any missing event to the log, where it dedups and is recomputed as usual (so the fix lives in the stored events and the next recompute keeps it); a recomputed total that still differs is a bug: alert

**Size:** peak \~1.5k events/s → 1.5k single-shard transactions/s; 4 shards (each with a standby) → \~375/s each, each reading a \~12 KB day (40 events × 300 B). Events: 40M/day × 300 B = 12 GB/day, 35 days kept hot ≈ 420 GB (\~105 GB per shard), older ones only in the object store. Ledger: \~2 deltas per order (picked up, delivered), 10M/day × 2 × 2 rows = 40M rows/day (\~8 GB), kept 13 months ≈ 3.2 TB (\~800 GB per shard)

**When things fail:** a consumer crashes → it replays from the last offset and every replayed event dedups; a shard primary fails → its standby takes over in \~30 s, events wait in the log and earnings show \~30 s late; a bad pay rule ships → fix it as a new version for the affected days and recompute them; the deltas correct every balance

**Trade-off:** I chose recompute-the-day-and-diff over event-time windows with a watermark, because a courier-day is tiny and recomputing from the full set makes duplicates and lateness harmless, with no watermark to tune. Windows fit when one key gets too many events to recompute; I'd switch only if a "day" stopped being small.

**In the interview:** "Events arrive twice, late or out of order, so I never add pay per event. The log is partitioned by courier, so one consumer applies a courier's events one at a time. Each event is inserted with a unique key on courier, order and type; a conflict is a duplicate and does nothing. Then I recompute the courier's whole day from the stored events, and write only new total minus credited total to the ledger, in the same transaction. Arrival order stops mattering, and an event days late lands as an adjustment in today's balance. A delivered without its accepted shows as pending; after 30 minutes we fetch the missing data from the order service. I chose recompute and diff over event-time windows with a watermark because a day is tiny; I'd switch only if a day stopped being small. Here I'd do the math: a day is about 40 events, 12 KB, and peak is 1.5k events a second, so 4 shards do about 375 transactions a second each."

### Step 2 · DD2 Exactly-once payouts: ledger and reconciliation

![Step 2 · DD2 Exactly-once payouts: ledger and reconciliation](diagrams/step-2.png)

#### DD2 · Every payout is paid once, and our books match the payment service

**Problem:** money leaves through a service we don't control; a call can time out after it succeeded, and a crash can split the call from our write

**Changed:** a payout row with its own id, created together with a ledger hold, is the only thing a worker sends; that id is the idempotency key at the payment service; every step is a double-entry ledger entry; a daily reconciliation compares us with the service

- **Request:** POST /cashouts inserts the payout (unique per courier and idempotency_key) and moves the money available → in_payout in one transaction, after checking on the locked balance row that available ≥ amount + fee. A retried tap returns the same payout. Earnings of pending orders aren't available yet
- **Weekly:** on Monday the weekly job creates one payout per courier with a positive balance, with payout_id = hash(courier_id, week), so a rerun or a second job instance hits the PK and creates nothing. It pays min(available at the week close, available now), read on the locked balance row in the same transaction as the hold, so money cashed out after the close is not paid twice; available at the close = the locked available now − the sum of the courier's available entries after the close (a few rows, append-only, so exact). Later deltas go to next week; a failed weekly payout's money returns to available and goes out by cash-out or next week
- **Send:** workers take requested payouts (per shard, skip-locked), move each to sending, and call the service with payout_id as the idempotency key. The service keeps keys for 30 days (assumed), so a retry of the same id never pays twice
- **Unknown:** a timeout sets unknown; the worker asks the service for the status by id, or retries with the same id. A payout never gets a new id while its outcome is unknown; only a confirmed failure returns the hold and lets a new payout be created
- **Ledger steps:** each in the same transaction as the payout's state change. Request: available → in_payout, fee → fees (one available row of −(amount + fee)). Paid: in_payout → payout_clearing. Failed or cancelled: in_payout → available, and the fee back fees → available (one available row of +(amount + fee)). Returned by the bank days later: payout_clearing → available, and the app asks the courier to fix the bank account. Entries are never edited, mistakes are fixed with reversals, and each (ref, account) is unique, so a duplicate webhook writes nothing
- **Webhooks:** checked by signature; a webhook for a payout we don't know is an alert
- **Daily reconciliation:** three-way: payout rows ↔ ledger ↔ the service's settlement file (payout_id, amount, status). Also: our payout_clearing total equals what left our funding account at the service, every shard's entries sum to zero, and every cached balance equals its entries. Paid there but unknown here → apply the service's result; ours but missing there for 2 days → alert; failed here but paid there → page and debit the courier's available for it (may go negative, taken from future earnings as in DD1); amounts differ or a payout we never made → page and freeze that courier's payouts

**Size:** Monday: 2M weekly payouts at 200/s ≈ 10,000 s ≈ 2.8 h, plus 500k instant; \~4 ledger rows per weekly payout (hold and settle, 2 each), 5 per instant one (plus the fee) → 2M × 4 + 0.5M × 5 ≈ 10.5M rows, about a quarter of a day's earnings rows. The settlement file has \~2.5M lines and is reconciled in minutes

**When things fail:** a worker crashes after the call → the payout stays in sending; a sweeper moves sending older than 5 min to unknown and resolves it by id; the service pays but its webhook is lost → the status check or the next day's file settles it; a bank rejects a payout → returned, the money goes back to available

**Trade-off:** I chose a double-entry ledger with holds over a balance column, because every cent traces to an order or payout and reconciliation has something exact to compare. A balance column with an audit log is fine for credits that never leave the system; once real money goes out through someone else, I'd use the ledger.

**In the interview:** "Money leaves through a service we don't control, so a payout is a row created together with a ledger hold in one transaction after checking the locked balance. A retried tap hits the unique idempotency key and returns the same payout. Workers send with payout_id as the idempotency key. On a timeout the payout goes to unknown and we ask the service by id or retry the same id; it never gets a new id until a confirmed failure returns the hold. Every step is a double-entry entry, unique per ref and account, so a duplicate webhook writes nothing. Daily I reconcile three ways: payout rows, ledger and the service's settlement file. I chose a ledger with holds over a balance column because real money leaves through someone else and every cent must trace back. Here I'd do the math: 2M weekly payouts at 200 a second is about 2.8 hours, and with instant ones about 10.5M ledger rows on Monday, small next to earnings."

### Step 3 · DD3 Keep the pay SLA when the payment service is down

![Step 3 · DD3 Keep the pay SLA when the payment service is down](diagrams/step-3.png)

#### DD3 · Couriers get paid on time through a day-long outage

**Problem:** the SLA is ours, but the money moves through someone else; when the service is down for minutes or a day, cash-outs fail and the Monday batch misses Wednesday

**Changed:** payouts are accepted into our ledger whatever the service's state and sent from a queue; instant goes before weekly; the weekly batch starts early enough to absorb a day-long outage

- **Accept, then send:** POST /cashouts only writes our DB (DD2), so it works during an outage; the app shows "requested, sending soon" with an estimate. A courier can cancel a payout not yet sent, and the hold and the fee go back to available
- **Breaker and retry:** after a run of errors or timeouts the workers stop sending and probe every 30 s; retries use jittered backoff and the same payout_id. Workers send instant payouts before weekly ones and stay under the service's 200/s, so a recovery doesn't trip its rate limit
- **Weekly buffer:** the week closes Sunday 24:00 local; the batch starts Monday 00:00 and submits 2M payouts in \~3 h. To land by Wednesday the service needs them by Tuesday 12:00 (assumed), so there are \~33 h of buffer
- **Visible state:** the app shows each payout's state; ops sees the breaker, the backlog and the time left to the cutoff. Earnings (DD1) don't depend on the service and keep flowing

**Size:** the service down for 24 h from Monday 00:00: the 2M weekly payouts and \~500k instant ones wait in our ledger, couriers see "sending soon". From Tuesday 00:00, 2.5M at 200/s drain in \~3.5 h, instant first, so weekly pay is submitted by \~03:30 Tuesday, ahead of the 12:00 cutoff. At most \~30/s × 10 s timeout = 300 instant payouts are caught in unknown when it fails

**When things fail:** the service comes back → unknown payouts are resolved by id first, then sending resumes; an outage past \~30 h → weekly pay misses Wednesday, couriers see why and ops is paged well before the cutoff; the service is up but slow → timeouts count as errors for the breaker

**Trade-off:** I chose an accept-then-send queue plus a weekly batch with a \~33 h buffer over a second payment service, because the buffer covers a day-long outage and a delayed cash-out with a clear message meets the SLA. If asked: a second service is better if instant cash-outs must keep flowing during outages; I'd add it only for payouts never sent.

**In the interview:** "The SLA is ours even though money moves through someone else, so I decouple accepting from sending. A cash-out only writes our ledger, so it works during an outage and the app says 'requested, sending soon'. Workers sit behind a circuit breaker that probes every 30 seconds, retry with jittered backoff and the same payout_id, send instant before weekly, and stay under the service's 200 a second. When it comes back, unknown payouts are resolved by id first. I chose this queue plus an early weekly batch over a second payment service because the buffer covers a day-long outage; I'd add a second service only if instant cash-outs had to keep flowing. If the outage passes about 30 hours, couriers see why and ops is paged before the cutoff. Here I'd do the math: the batch starts Monday 00:00 and takes 3 hours, and the cutoff is Tuesday noon, so 33 hours of buffer; after a 24-hour outage, 2.5M payouts drain in 3.5 hours."
