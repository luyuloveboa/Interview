# Package Tracking in the Inbox · system design, step by step

**Company tags:** `Rippling`

PDF: [package-tracking.pdf](package-tracking.pdf)

> Part 2 · Design: a new consumer of the mailbox change feed extracts tracking numbers off the ingest path by carrier format, check digit and context, and a carrier lookup confirms each; each (carrier, number) is one tracking DB row that every mailbox mentioning it watches, refreshed by webhooks or polled by stage under a token bucket per carrier; each mailbox keeps its own status copy, so the widget is one small query on the inbox's shard and a deleted email hides its shipment at once

Due rows claimed with FOR UPDATE SKIP LOCKED and a lease work as in [Job Scheduler](../job-scheduler/README.md); token buckets as in [Rate Limiter](../rate-limiter/README.md); backoff and a circuit breaker toward a dependency we don't control as in [Webhook Delivery](../webhook-delivery/README.md). This design focuses on what differs: finding tracking numbers in mail with high precision, and keeping 50M shipments fresh within the carriers' rate limits.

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
- **Precise:** > 99% of shown shipments are real (a fake one is worse than a missed one); a new one shows within \~10 s (p99 < 1 min) if the carrier already knows the number, else at the next retry, minutes later in the first hour (DD1)
- **Fresh:** a status change shows within 1 min for webhook carriers; within the stage interval for polled ones (30 min when out for delivery)
- **Private:** visible only through the owner's session; removed from the widget as soon as its last email is deleted, its link to the mailbox purged within minutes, the unwatched carrier status at its next claim (≤ 3 days), backups as they age out
- **Scale (assumed):** 500M mailboxes; 20B incoming mails/day (\~230k/s, peak \~700k/s); 40M mails/day carry a tracking number; 12M new mailbox-shipments/day (\~140/s, peak \~400/s) for 10M distinct numbers; \~5 days to delivery → \~60M active mailbox-shipments, \~50M active numbers; 60% of numbers at carriers with webhooks, 40% polling-only; 5B inbox loads/day (\~58k/s, peak \~150k/s)

### API

- GET /mailboxes/me/shipments → {shipments: [{shipment_id, carrier, number, merchant, stage, last_event {text, city, time}, eta, updated_at, message_id, carrier_url}]}
- POST /mailboxes/me/shipments/{shipment_id}:hide
- POST /carrier-hooks/{carrier} (signed by the carrier) {number, events}

### Entities

- **user_shipment** (mailbox metadata DB, on the mailbox's own shard): (mailbox_id, carrier, number) PK, shipment_id = carrier:number (unique within the mailbox), merchant, message_ids, hidden, state (pending / active / delivered / exception / returned / not found), status copy (stage, last event, eta), tracking_version, terminal_at
- **tracking** (Tracking DB, Postgres, 4 shards by hash(carrier, number)): (carrier, number) PK, found (unknown / yes / no), stage, events (≤ 30, time-sorted, no names or street), eta, version, unknown_since (drives the not-found retries), next_poll_at, webhook (none / subscribed), terminal_at (+ fanout_pending, see DD2)
- **watch** (same shard as its tracking row): (carrier, number, mailbox_id) PK

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · extract:** ingest runs a regex over each body and writes shipment rows with the message

**Core 2 · show:** the inbox read joins the mailbox's shipments with their status

**Core 3 · refresh:** a cron looks up every shipment at its carrier every 15 min

**Core 4 · privacy:** shipments are read with the mailbox's session, like its messages

**Why start here:** the simplest design that covers the core flows; then fix the problems one by one

**Problems:**

1. Parsing and regex run on every mail inside delivery, and a carrier check there would stall mail during a carrier outage; a bare regex also flags order and phone numbers
2. Polling each mailbox's shipment every 15 min is 60M × 96 ≈ 5.8B lookups/day (\~67k/s), far over any carrier quota; the same number is looked up once per mailbox; carriers that push updates are ignored
3. Every inbox load joins live status; deleting the email leaves the shipment and its number behind, and nothing limits what carrier data we keep

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Precise extraction off the ingest path

![Step 1 · DD1 Precise extraction off the ingest path](diagrams/step-1.png)

#### DD1 · Find tracking numbers with high precision, at no cost to mail delivery

**Problem:** 700k mails/s at peak, almost none about packages; the check must not slow delivery, and a 12-digit string is often an order or phone number

**Changed:** a new consumer group on the existing change feed validates candidates by format, check digit and context; the carrier confirms each one

- **Off the path:** the extractor reads the change feed like sync and search do, after the message is committed, so delivery gets +0 ms and an extractor outage only delays shipments. Spam is skipped; a later "not spam" event is handled like an added mail. Each added-mail event already carries the sender domain and subject (sync and search use them), so a header prefilter (sender domain in a list of \~50k merchants and carriers, or shipping words in the subject) keeps \~3% of mails for a body fetch from the blob store
- **Formats, check digits, context:** one rule per carrier format: length, alphabet, prefix and check digit. A random string passes a mod-10 check 10% of the time, so a match also needs context: a link to that carrier's tracking page with the number in it, the carrier's name within 200 characters, or a shipping word nearby; with none, it is dropped. If a format fits two carriers, each becomes its own pending row and the lookup decides
- **Confirmation:** the extractor writes the user_shipment row as pending on the mailbox's shard, then, in one transaction in the tracking DB, upserts the tracking row (found = unknown, unknown_since = now, due now) and the watch and reads the row; the upsert locks the tracking row, as the merge and the delete of an unwatched row do, so a change can't slip between the read and the watch, and a watch never points at a deleted row; if it is already found, the extractor copies its status when newer than its tracking_version; if it was found = no, the upsert sets it back to unknown, with unknown_since = now, terminal_at cleared and due now, since a new mail may mean the label exists by now. A later change reaches the row by fan-out (DD2) and an earlier one is in that read, so nothing is missed. Lookup: found → active, with each watcher's terminal_at cleared; not found → retried after 1, 5, 15 min and 1 h, then every 6 h up to 48 h (labels often reach carriers a few minutes late), then the tracking row is set found = no and terminal; fan-out (DD2) sets each watcher's row to 'not found' with terminal_at = now. Only found rows are ever shown, so a fake number never appears and a carrier outage delays a new shipment rather than showing an unconfirmed one; never-found rows are cleaned up by the normal terminal expiry (DD2, DD3)
- **Idempotent:** writes are upserts and offsets commit after them, so a replayed event changes nothing; a mailbox's events are handled in feed order

**Size:** header events 700k/s at peak × \~10 µs ≈ 7 cores; bodies 3% → 21k/s × \~20 KB ≈ 420 MB/s from the blob store. Writes: \~460/s to the mailbox DB, peak \~400 new watches/s to the tracking DB. Latency: feed lag \~1 s + body 50 ms + first lookup 1–2 s ≈ 3 s typical

**When things fail:** the extractor lags or is down → mail is untouched, shipments appear late from the feed (kept 3 days); the tracking DB is down → the extractor pauses, mail is untouched; a bad rule ships → its hide rate alerts and the rule is rolled back

**Trade-off:** I chose per-carrier formats, check digits and context, confirmed by the carrier, over an ML extractor, because rules are precise, explainable and nearly free on 21k bodies/s. A model wins on recall (unusual formats, numbers inside images); I'd add one as a fallback, always behind the carrier check.

**In the interview:** "Extraction runs as a new consumer group on the existing mailbox change feed, so delivery pays nothing. A header prefilter keeps about 3 percent of mail for a body fetch. Then per-carrier formats and check digits, plus context: a carrier tracking link, the carrier's name or a shipping word nearby. A random string passes mod-10 10 percent of the time, hence the context. A shipment shows only once the carrier confirms it, usually about 3 seconds later, so a fake number never shows; a miss is retried within minutes, then every 6 hours, and cleaned up after 48. I write the mailbox row first, then the watch with a read of the tracking row, so I never miss a status. I chose rules over an ML extractor because they're precise and cheap; I'd add a model as a fallback for recall, always behind the carrier check. Here I'd do the math: 3 percent of 700k mails a second is 21k bodies a second, about 420 MB a second from the blob store."

### Step 2 · DD2 Fresh status within carrier rate limits

![Step 2 · DD2 Fresh status within carrier rate limits](diagrams/step-2.png)

#### DD2 · Keep 50M shipments fresh without exceeding any carrier's quota

**Problem:** 67k lookups/s at 15 min per mailbox-shipment; carriers allow far less, some push updates, and an out-for-delivery parcel needs fresher status than one in a warehouse

**Changed:** one row per (carrier, number), watched by every mailbox that mentions it; one tracking service takes webhooks and polls the rest by stage under a token bucket per carrier, then copies changes to each watcher

- **One row per number, webhooks first:** each number is looked up once; watches record who sees it. When a row is found at a carrier that pushes, the service subscribes once; its webhook endpoint checks the signature, merges and fans out, and answers 200 only after that, so the carrier's own retries cover our failures. A safety poll runs after 24 h without a webhook, since they can be lost
- **Interval by stage (polling-only carriers):** new: now; label created and exception: every 6 h; in transit: every 3 h, doubling to 12 h after 3 days with no change; out for delivery: every 30 min; delivered, returned, not found after 48 h (DD1), or 30 days with no new event: terminal, no more lookups, next_poll_at = 3 days later for the cleanup below
- **Claim and rate limit:** per carrier and shard, the service selects due rows ordered by priority (new, out for delivery, then the rest), FOR UPDATE SKIP LOCKED, in batches where the carrier allows, and sets next_poll_at = now + 10 min as a lease. Each carrier's quota is a token bucket per (carrier, shard); a 429 halves the rate and over 50% errors opens a breaker. When tokens run short, low-priority rows become overdue. A row with no watch left, or 3 days past terminal, is deleted (and unsubscribed) instead of looked up
- **Merge and fan-out:** events are unioned by (event time, code) and sorted, and the stage comes from the latest event, so a late webhook never moves a delivered parcel back. The write is a compare-and-set on version; a real change sets version = max(version + 1, commit time in ms), so a re-created row never goes backwards, and sets fanout_pending. Fan-out updates each watcher's row only if tracking_version < new version, and sync tells open clients to refetch; fanout_pending is cleared only if version hasn't moved, and the claim also takes rows still flagged after 1 min, so a crashed fan-out is redone

**Size:** lookups per polled number, assuming 1 day with a label, 3 days in transit and 8 h out for delivery: label 4 (1 day at 6 h) + transit 24 (3 days at 3 h) + out for delivery 16 (8 h at 30 min) = 44; 4M/day × 44 = 176M, + safety polls ≤ 6M webhook numbers × 5 days = 30M, + first lookups ≈ 12M (10M numbers plus rows whose format fits two carriers), + not-found retries ≤ 2M × 12 = 24M (assumed 2M never-found candidates/day) ≈ 242M/day ≈ 2.8k/s, \~5.6k/s at daytime peak, vs 67k/s in Step 0 (\~24× less). Webhooks: 48M events/day ≈ 560/s. Tracking DB: 80M rows × 2 KB = 160 GB, \~40 GB per shard. Fan-out: \~96M row updates/day (peak \~3.3k/s) across the mailbox DB fleet

**When things fail:** a carrier is down → its breaker opens, rows stay due, the widget shows "updated 3 h ago", and on recovery overdue rows drain out-for-delivery first. An instance dies mid-batch → the lease expires in 10 min and another repeats the lookups (the merge is idempotent). The webhook endpoint is down → carriers retry, and the safety poll catches the rest within 24 h

**Trade-off:** I chose webhooks plus stage-based polling from our own tracking DB over a third-party aggregator because one row per number serves every mailbox and the stage spends quota where users look. An aggregator is better with hundreds of small carriers or no carrier contracts, at the cost of another party seeing every number.

**In the interview:** "Each carrier and number is one row in the tracking DB, and every mailbox that mentions it gets a watch, so each number is looked up once. Carriers with webhooks push into it, with a safety poll after 24 hours of silence; one tracking service handles both. The rest are polled by stage: 3 hours in transit, 30 minutes out for delivery. Each carrier gets a token bucket per shard; a 429 halves the rate, and when tokens run short, new and out-for-delivery rows go first. The merge sorts events by time, so a late webhook can't move a delivered parcel back, and fan-out copies a change to each watcher only if its version is older. I chose our own tracking DB over a third-party aggregator because one row serves every mailbox and no other party sees every number; I'd switch with hundreds of small carriers. Here I'd do the math: 4M polled numbers a day at about 44 lookups each is 176M; with safety polls and retries about 242M a day, 2.8k a second, versus 67k in the baseline."

### Step 3 · DD3 A cheap read path, deletion and privacy

![Step 3 · DD3 A cheap read path, deletion and privacy](diagrams/step-3.png)

#### DD3 · The widget costs one small query, and a deleted email takes its shipment with it

**Problem:** 150k inbox loads/s at peak, \~90% of mailboxes with no shipment to show; the status must be visible only to the owner and gone with the email

**Changed:** the widget reads only the mailbox's own copy on the inbox's shard, checking that a source email still exists; delete events clean up; carrier data is minimized

- **Read:** one query on the mailbox's shard: its user_shipment rows that are not hidden, found (not pending or not found), not terminal for more than 3 days, and have at least one message_id still present and not in trash or spam (a join on the same shard), ordered out for delivery first, then by ETA. No cache tier: the rows are tiny and hot in a DB that already serves the message list. The client fetches the widget as its own call, in parallel with the message list, so the inbox never waits for it; the widget call times out at 200 ms and simply doesn't render
- **Only the owner, minimal data:** the mailbox_id comes from the session; every user call, hide included, works only on that mailbox, so nobody can probe another one with a tracking number. The shared tracking row holds only carrier status (city and time, never names or streets); we never store body text. Links are built by us to the carrier's own page, never taken from the email, so a phishing mail can't put its link in the widget
- **Delete, hide, expiry:** a permanent delete (trash auto-purge included) removes the message_id from its rows, while trash and spam are only hidden by the read-time join (DD3), so restoring a mail brings its shipment back; when none is left, the watch is deleted, then the row; an unwatched tracking row is deleted on its next claim. A mailbox deleted event does the same for all its rows. The read-time join hides the shipment before the event is processed, so consumer lag never shows a deleted email's package. Hide sets hidden = true, so a later email for the same number doesn't bring it back. Rows are deleted 30 days after they turn terminal, tracking rows 3 days after

**Size:** reads: \~150k/s at peak, each one index range scan returning 0–5 rows of \~600 B. Rows: 12M/day kept \~35 days ≈ 420M rows × 600 B ≈ 250 GB across the fleet. Each delete event costs one cheap index probe, usually finding nothing

**When things fail:** a mailbox shard fails over → the widget is down for \~30 s, like the inbox; the tracking DB is down → statuses freeze with their "updated" time, since the read never touches it

**Trade-off:** I chose a per-mailbox status copy on the mailbox's shard over a separate shipments service with a cache, because each number has \~1.2 watchers, so writes are cheap and reads and deletes stay single-shard. A separate store is better if the mail team won't host the table, or if numbers had thousands of watchers.

**In the interview:** "The widget reads only the mailbox's own status copy, on the shard the inbox already reads: one small indexed query, joined to messages so a shipment shows only while a source email still exists outside trash and spam. That join hides a deleted email's package at once, even while the delete consumer lags; delete events then clean up. There's no cache tier; the rows are tiny and hot. A per-mailbox copy beats a separate shipments service because each number has about 1.2 watchers, so writes are cheap and reads stay single-shard; I'd switch if numbers had thousands of watchers. The client fetches the widget as its own call in parallel, so the inbox never waits; after 200 ms the widget simply doesn't render. Here I'd do the math: 150k reads a second at peak, each returning 0 to 5 rows of 600 bytes; 420M rows is about 250 GB across the fleet."
