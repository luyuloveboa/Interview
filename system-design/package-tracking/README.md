# Package Tracking in the Inbox · system design, step by step

**Company tags:** `Rippling`

> Part 2 · Design: tracking numbers are extracted off the ingest path by a new consumer of the mailbox change feed, with per-carrier formats, check digits and nearby context, and a carrier lookup confirms anything uncertain; each (carrier, number) is one row in a small tracking DB that every mailbox mentioning it watches, refreshed by carrier webhooks where offered and otherwise polled at an interval set by its stage, under a token bucket per carrier; each mailbox keeps its own copy of the status next to its messages, so the widget is one small query on the shard the inbox already reads, and deleting the last email that mentions a shipment removes it at once

Diagrams are Mermaid. Orange = new or changed in that step. Due rows claimed with FOR UPDATE SKIP LOCKED and a lease work as in [Job Scheduler](../job-scheduler/README.md); token buckets as in [Rate Limiter](../rate-limiter/README.md); backoff and a circuit breaker toward a dependency we don't control as in [Webhook Delivery](../webhook-delivery/README.md). This design focuses on what differs: finding tracking numbers in mail with high precision, and keeping 50M shipments fresh within the carriers' rate limits.

**About the question:** low-frequency: reported once (Aug 2026) with few details, so the statement here is reconstructed. Assumptions: the mail system already has a metadata DB sharded by mailbox and a per-mailbox change feed (used today by sync and search); we have API contracts with the \~20 carriers that cover most volume; the widget is part of the mail product, so it may add a table to the mailbox DB.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. Detect tracking numbers and their carrier in incoming mail and create a shipment for that mailbox
2. Show the mailbox's active shipments in an inbox widget: carrier, stage, last event, ETA, link to the email and to the carrier's page
3. Keep the status fresh with carrier webhooks where offered, polling otherwise
4. Only the mailbox owner sees a shipment; deleting the email (or every email that mentions it) removes the shipment; the user can hide one

Below the line: order details (items, prices), push notifications ("out for delivery"), merchants' own delivery fleets with no carrier number, delegated or shared mailboxes, returns

### Non-functional requirements

- **No cost to mail:** +0 ms to mail delivery; the widget adds < 20 ms p99 to an inbox load and never blocks or breaks it
- **Precise:** > 99% of shown shipments are real (a fake one is worse than a missed one); a new one shows within \~10 s, p99 < 1 min
- **Fresh:** a status change shows within 1 min for webhook carriers; within the stage interval for polled ones (30 min when out for delivery)
- **Private:** visible only through the owner's session; removed from the widget as soon as its last email is deleted, its link to the mailbox purged within minutes, the unwatched carrier status at its next claim (≤ 3 days), backups as they age out
- **Scale (assumed):** 500M mailboxes; 20B incoming mails/day (\~230k/s, peak \~700k/s); 40M mails/day carry a tracking number; 12M new mailbox-shipments/day (\~140/s, peak \~400/s) for 10M distinct numbers; \~5 days to delivery → \~60M active mailbox-shipments, \~50M active numbers; 60% of numbers at carriers with webhooks, 40% polling-only; 5B inbox loads/day (\~58k/s, peak \~150k/s)

### API

- GET /mailboxes/me/shipments?since_version= → {version, shipments: [{shipment_id, carrier, number, merchant, stage, last_event {text, city, time}, eta, updated_at, message_id, carrier_url}]} or 304
- POST /mailboxes/me/shipments/{shipment_id}:hide
- In: mailbox change events {mailbox_id, message_id, type: added / labels changed / deleted / mailbox deleted}
- In: POST /carrier-hooks/{carrier} (signed by the carrier) {number, events}
- Out: carrier lookup (batches of numbers where the carrier allows) and webhook subscribe / unsubscribe

### Entities

- **user_shipment** (mailbox metadata DB, on the mailbox's own shard): (mailbox_id, number) PK, candidates (carriers not yet ruled out), carrier (once confirmed), confidence (high / medium), merchant, message_ids, rule_version, hidden, state (pending / active / delivered / exception / returned / not found), status copy (stage, last event, eta), tracking_version, terminal_at
- **shipments_version** (same shard): mailbox_id → counter, bumped in every transaction that changes the mailbox's shipments
- **tracking** (Tracking DB, Postgres, 4 shards by hash(carrier, number)): (carrier, number) PK, found (unknown / yes / no), stage, events (≤ 30, time-sorted, no names or street), eta, version, fanout_pending, next_poll_at, webhook (none / subscribed), last_change_at, terminal_at
- **watch** (same shard as its tracking row): (carrier, number, mailbox_id) PK, created_at

## Part 2 · Design, step by step

### Step 0 · Baseline (high-level design)

```mermaid
flowchart LR
  MAIL[Mail ingest: parse, regex for tracking numbers] -- "message + shipments" --> DB[(SQL DB: messages, shipments)]
  CRON[Cron: every 15 min, each shipment] -- "lookup" --> CAR[Carrier APIs]
  CRON -- "status" --> DB
  C[Inbox client] -- "inbox + shipments" --> API[Mail API]
  API --> DB
```

#### Step 0: works, but has problems

**Core 1 · extract:** ingest runs a regex over each body and writes shipment rows with the message

**Core 2 · show:** the inbox read joins the mailbox's shipments with their status

**Core 3 · refresh:** a cron looks up every shipment at its carrier every 15 min

**Core 4 · privacy:** shipments are read with the mailbox's session, like its messages

**Why start here:** the simplest thing that meets every functional requirement; then fix the problems one by one

**Problems:**

1. Parsing and regex run on every mail inside delivery, and a carrier check there would stall mail during a carrier outage; a bare regex also flags order and phone numbers
2. Polling each mailbox's shipment every 15 min is 60M × 96 ≈ 5.8B lookups/day (\~67k/s), far over any carrier quota; the same number is looked up once per mailbox; carriers that push updates are ignored
3. Every inbox load joins live status; deleting the email leaves the shipment and its number behind, and nothing limits what carrier data we keep

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Precise extraction off the ingest path

```mermaid
flowchart LR
  ING[Mail ingest] -- "commit message" --> MDB[(Mailbox metadata DB: messages, user_shipment)]:::new
  ING --> EV[Kafka: mailbox changes, key = mailbox]
  EV --> EX[Extractor: prefilter, formats, check digits, context]:::new
  EX -- "body, prefiltered mail only" --> BLOB[(Mail blob store)]
  EX -- "1: tracking row per candidate + watch" --> TDB[(Tracking DB: tracking, watch)]:::new
  EX -- "2: user_shipment, pending" --> MDB
  POL[Pollers: first lookup, top priority]:::new --> TDB
  POL -- "found or not found" --> CAR[Carrier APIs]
  classDef new stroke:#f60,stroke-width:3px
  class MDB,EX,TDB,POL new
```

#### DD1 · Find tracking numbers with high precision, at no cost to mail delivery

**Problem:** 700k mails/s at peak, almost none about packages; the check must not slow delivery, and a 12- or 20-digit string is often an order or phone number, or valid for two carriers

**Changed:** a new consumer group on the existing mailbox change feed does the work after the message is committed; candidates are validated by format, check digit and context, and anything uncertain is confirmed by the carrier before it shows

- **Off the path:** ingest already commits the message and appends an event to the change feed, keyed by mailbox; the extractor reads it like sync and search do, so delivery gets +0 ms and an extractor outage only delays shipments. Spam is skipped, which drops most fake "your parcel is held" mail
- **Prefilter on headers:** sender domain in a list of \~50k merchants and carriers, or subject words (shipped, on its way, delivery, tracking) in \~40 languages; only these \~3% of mails have their text body fetched from the blob store
- **Formats and check digits:** one rule per carrier format: length, alphabet, prefix and check digit (weighted mod 10, mod 7 or mod 11; the international postal format is 2 letters, 8 digits, a check digit and a country code). A random digit string passes a mod-10 check 10% of the time, so a match also needs context
- **Context score:** high = a link to that carrier's tracking page with the number in it, or the carrier's name within 200 characters; medium = format and check digit plus a shipping word nearby; anything else is dropped. Candidates = formats that pass, narrowed by the carrier named in the mail
- **Confirmation:** for each candidate the extractor first inserts a tracking row if absent (found = unknown, next_poll_at = now) and a watch, then writes the user_shipment row as pending in one transaction on the mailbox's shard, adding the message_id to an existing row if there is one. The pollers (DD2) look up new rows first: found → the first candidate found sets the row's carrier and fans out as active, and the other candidates' watches are deleted; not found → retried every 6 h for 48 h, since labels reach carrier systems late, then that candidate is dropped, and a row with no candidates left is deleted. High-confidence rows show at once as "Checking with carrier"; medium ones only once found
- **Idempotent and ordered:** all writes are upserts keyed by (mailbox, number) and (carrier, number, mailbox), so a replayed event changes nothing; offsets commit after the writes. One consumer handles a mailbox's add and delete events in feed order, so a replayed add is always followed by its replayed delete
- **Watch first:** a visible row always has a watch, so it gets refreshed. If the extractor crashes between the two writes, the orphan watch is removed at the next fan-out (DD2), or with its tracking row
- **Catch-up read:** after its own commit the extractor always reads its candidates' tracking rows and copies a found one's status if newer than its tracking_version; a fan-out that ran before the commit (another mailbox's, or this number's first lookup while the extractor stalled or crashed between its two writes) missed the row, but this read sees at least that version
- **Optional ML fallback:** prefiltered mail with shipping words but no valid number (\~0.5%) can go to a small span-extraction model; its output goes through the same carrier confirmation, so it raises recall without lowering precision

**Size:** header events 700k/s at peak × \~10 µs ≈ 7 cores; bodies 3% → 21k/s × \~20 KB of text ≈ 420 MB/s from the blob store, a small share of its read load, and \~0.2 ms of matching each ≈ 4 cores; \~40 extractor instances with headroom. Writes: 40M matching mails/day ≈ 460/s to the mailbox DB, 12M new watches/day (\~140/s, peak \~400/s) to the tracking DB. Latency: feed lag \~1 s + body 50 ms + first lookup 1–2 s ≈ 3 s typical

**When things fail:** the extractor lags or is down → mail is untouched, shipments appear late from the feed (kept 3 days); the blob store times out → retry with backoff, then skip the mail (precision over recall); the tracking DB is down → the extractor pauses (it must write the watch first), mail is untouched; a bad rule ships → its hide rate alerts, and rows carry rule_version, so that version's rows are deleted and the mail re-extracted

**Trade-off:** I chose per-carrier formats, check digits and context, confirmed by the carrier, over an ML extractor as the main path, because rules are precise, explainable and nearly free on 21k bodies/s, and carrier confirmation removes most remaining false positives. A model wins on recall (unusual formats, numbers only inside links or images); I'd add it as the fallback above, never without the carrier check.

**In the interview:** "Extraction is a new consumer of the existing mailbox change feed, so delivery pays nothing; a header prefilter, per-carrier formats with check digits and nearby context find candidates, and a carrier lookup confirms anything that isn't certain before it shows."

### Step 2 · DD2 Fresh status within carrier rate limits

```mermaid
flowchart LR
  POL[Pollers: one per carrier and shard, token bucket, batches]:::new -- "claim due rows, 10 min lease" --> TDB[(Tracking DB: one row per number, due index, watches)]:::new
  POL -- "lookup" --> CAR[Carrier APIs]
  POL -- "subscribe once per number" --> CAR
  CAR -- "webhooks" --> WH[Webhook receiver: verify, merge]:::new
  WH -- "merge events, CAS on version" --> TDB
  POL -- "changed: copy to each watcher, if newer" --> MDB[(Mailbox metadata DB: user_shipment)]
  WH -- "changed: copy to each watcher" --> MDB
  MDB -- "shipments changed" --> SYNC[Existing sync push to open clients]
  classDef new stroke:#f60,stroke-width:3px
  class POL,TDB,WH new
```

#### DD2 · Keep 50M shipments fresh without exceeding any carrier's quota

**Problem:** 67k lookups/s at 15 min per mailbox-shipment; carriers allow far less, a few push updates, and an out-for-delivery parcel needs fresher status than one sitting in a warehouse

**Changed:** one row per (carrier, number) shared by every mailbox that watches it; webhooks where the carrier offers them; otherwise a poll interval set by the stage; a token bucket per carrier; changes copied to each watcher

- **One row per number:** however many emails and mailboxes mention a number, it is looked up once; watches record who sees it. A new watch and the deletion of an unwatched row both lock the tracking row, so a watch never points at a deleted row
- **Webhooks first:** when a row is found at a carrier that pushes, the poller subscribes once. The receiver checks the carrier's signature, finds the row and merges; it answers 200 only after the commit, so the carrier's own retries cover our failures. Since webhooks can be lost, a safety poll runs after 24 h without one
- **Interval by stage (polling-only carriers):** new: now; label created: every 6 h; in transit: every 3 h, doubling to 12 h after 3 days with no change; out for delivery: every 30 min; exception: every 6 h; delivered, returned, or 30 days with no new event at any stage (a label never shipped, a lost parcel, an unresolved exception; webhook rows too): terminal, no more lookups, next_poll_at = 3 days later. Each lookup sets next_poll_at from the new stage
- **Claim:** per carrier and shard, a poller selects due rows ordered by priority (new, out for delivery, then the rest) and next_poll_at, FOR UPDATE SKIP LOCKED, in batches of up to 30 where the carrier accepts batches, and sets next_poll_at = now + 10 min as a lease. A row with no watch left, or 3 days past its terminal stage, is deleted with its watches instead of looked up (and unsubscribed)
- **Rate limit:** each carrier's quota is split evenly across the 4 shards (numbers hash evenly), a token bucket per (carrier, shard); a 429 halves the rate, which climbs back 5% a minute; over 50% errors opens a breaker with one probe a minute. When tokens run short, new and out-for-delivery rows go first and the others simply become overdue
- **Merge:** events are unioned by (event time, code) and sorted; the stage comes from the latest event, so a late webhook for an older scan never moves a delivered parcel back; carrier fields are mapped to 6 stages and names, signatures and street addresses are dropped. The write is a compare-and-set on version; a real change sets version + 1 and fanout_pending
- **Fan-out:** for each watch, update the mailbox's row WHERE its carrier is this row's carrier, or is still unset with this carrier among its candidates (the first one found sets it and the state; two carriers' versions don't compare), AND tracking_version < new version, and bump shipments_version in the same transaction; the existing sync channel tells open clients to refetch. Then clear fanout_pending only if version hasn't moved since (a newer change keeps its own flag); a sweeper redoes rows still flagged after 1 min. A watch older than 10 min whose mailbox row is gone is deleted (the extractor's upsert resets created_at, so the age guard protects a watch whose row it is still writing, even one left from a crash)

**Size:** lookups per polled number: label 4 (1 day at 6 h) + transit 24 (3 days at 3 h) + out for delivery 16 (8 h at 30 min) = 44; 4M/day × 44 = 176M, + safety polls ≤ 6M × 5 days = 30M, + first lookups 10M × \~1.2 candidates = 12M, + not-found retries (wrong candidates, late labels) ≤ 2M × 8 = 16M ≈ 235M/day ≈ 2.7k/s, \~5.5k/s at daytime peak, vs 67k/s in Step 0 (\~25× less); with batching, requests are lower still. Webhooks: 6M × \~8 events = 48M/day ≈ 560/s, peak \~1.7k/s. Tracking DB: active 50M + 3 days after delivery (30M) = 80M rows × 2 KB = 160 GB, \~40 GB per shard; \~16k row writes/s at peak (each lookup is a claim plus a result write, plus webhook merges, new rows and fanout_pending clears; \~4k per shard). Fan-out: \~80M changes/day × 1.2 watchers ≈ 96M row updates/day (\~1.1k/s, peak \~3.3k/s) across the whole mailbox DB fleet

**When things fail:** a carrier returns 429s or is down → its bucket shrinks or its breaker opens, rows stay due, the widget shows "updated 3 h ago"; on recovery the overdue rows drain out-for-delivery first at the quota. A poller dies mid-batch → the lease expires in 10 min and another poller repeats the lookups (the merge is idempotent). The webhook receiver is down → carriers retry, and the safety poll catches the rest within 24 h. A fan-out crashes → the sweeper redoes it; version guards make a repeat or an out-of-order copy harmless

**Trade-off:** I chose webhooks where offered plus stage-based polling from a due index in our own tracking DB, because one row per number serves every mailbox and the stage puts our quota where users look. A third-party tracking aggregator (one API, it handles every carrier's webhooks and limits) is better when there are hundreds of small carriers and no contracts, at the cost of freshness we don't control and sharing every number with another party.

**In the interview:** "Each carrier and number is one row that every interested mailbox watches; carriers that push update it by webhook, the rest are polled at an interval set by the stage, from 30 minutes out for delivery to 12 hours for a parcel stuck in transit, under a token bucket per carrier, and each change is copied to the watchers with a version check."

### Step 3 · DD3 A cheap read path, deletion and privacy

```mermaid
flowchart LR
  C[Inbox client] -- "GET shipments, since_version" --> API[Mail API: shipments, 200 ms budget]:::new
  API -- "one query on the mailbox's shard" --> MDB[(Mailbox metadata DB: messages, user_shipment)]:::new
  SYNC[Existing sync push] -- "shipments changed" --> C
  EV[Kafka: mailbox changes: trash, spam, delete, mailbox deleted] --> EX[Extractor: drop message from its shipment]:::new
  EX -- "last message gone: delete row" --> MDB
  EX -- "then delete watch" --> TDB[(Tracking DB)]:::new
  POL[Pollers: no watch left: delete row, unsubscribe] --> TDB
  classDef new stroke:#f60,stroke-width:3px
  class API,MDB,EX,TDB new
```

#### DD3 · The widget costs one small query, and a deleted email takes its shipment with it

**Problem:** 150k inbox loads/s at peak, \~90% of mailboxes with no shipment to show; the status must be visible only to the owner and gone with the email

**Changed:** the widget reads only the mailbox's own copy, on the shard the inbox already reads, checking that a source email still exists; delete events clean up our stores; carrier data is minimized

- **Read:** one query on the mailbox's shard: its user_shipment rows that are not hidden, not pending at medium confidence, not terminal for more than 3 days, and have at least one message_id still present and not in trash or spam (a join on the same shard), ordered out for delivery first, then by ETA. The query always runs; the returned version is shipments_version plus a hash of the visible shipment ids, so an email trashed before its event is processed still changes it, and only a match returns 304
- **No cache tier:** this is one more small indexed query per inbox load on a DB that already serves the message list at that rate; the rows are tiny and hot in its buffer cache. Open clients refetch when the sync channel says the shipments changed or a message was trashed or deleted
- **Isolation:** the client loads the widget in parallel with the message list; the API gives up after 200 ms and the widget hides, the inbox loads anyway. The read never touches the tracking DB, so its outage only freezes statuses
- **Only the owner:** the mailbox_id comes from the session; no endpoint takes a tracking number, so nobody can probe which numbers sit in which mailbox. Merchant and email link live only in the owner's row; the shared tracking row holds carrier status that anyone with the number could see on the carrier's site
- **Delete:** trash, spam and delete events remove the message_id from its rows; when none is left, the row is deleted, shipments_version bumps, then the watch is deleted, and a tracking row with no watch left is deleted and unsubscribed on its next claim. Restore from trash is a new add, so it re-extracts. The read-time join already hides the shipment before the event is processed, so consumer lag never shows a deleted email's package. A deleted mailbox: the extractor lists its rows, deletes their watches, then the rows
- **Hide and expiry:** hide keeps the row with hidden = true, so a later "out for delivery" email for the same number doesn't bring it back; it also counts against the rule that found it. Rows are deleted 30 days after they turn terminal, tracking rows 3 days after, so a number a carrier recycles months later starts fresh
- **Minimal data:** we store number, carrier, merchant name and message ids, never body text; carrier events keep city and time, not names, signatures or streets; carrier call logs hash the number and expire in 30 days; backups age out in 35 days. Links are built by us to the carrier's own page, never taken from the email, so a phishing mail can't put its link or a fake status in the widget

**Size:** reads: \~150k/s at peak, each one index range scan returning 0–5 rows of \~600 B. Rows: 12M/day kept until 30 days after they turn terminal (\~35 days) ≈ 420M rows × 600 B ≈ 250 GB across the fleet. Deletes: each shipment is mentioned in \~3 emails, so a row is deleted only when all of them are gone; each delete event costs the extractor one index probe of the mailbox's 0–5 shipment rows, usually finding none, on the shard that already serves it

**When things fail:** a mailbox shard fails over → the widget is down for that shard for \~30 s, like the inbox; the tracking DB is down → statuses freeze with their "updated" time, nothing disappears; the delete consumer lags → the read-time join still hides the shipment at once, and the physical delete follows when it catches up; a fan-out writes to a row deleted a moment earlier → the conditional update matches nothing

**Trade-off:** I chose a per-mailbox copy of the status on the mailbox's own shard, updated on write, over a separate shipments service with a read-time join and a cache, because each number has \~1.2 watchers, so writes are cheap, and reads and deletes become single-shard operations next to the messages. A separate store with a cache is better if the mail team won't host the table or the mailbox DB has no headroom; I'd also switch to read-time joins if one number could have thousands of watchers.

**In the interview:** "Each mailbox keeps its own copy of the status next to its messages, so the widget is one small query on the shard the inbox already reads, joined to the messages so a deleted email hides its shipment at once, and delete events then remove the row, the watch and, when no one watches, the tracking row."
