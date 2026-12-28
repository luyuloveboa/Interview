# Webhook Delivery Platform · system design, step by step

**Company tags:** `OpenAI`

PDF: [webhook-delivery.pdf](webhook-delivery.pdf)

> Part 2 · Design: services publish events through an outbox into a log; fan-out writes one delivery per subscribed endpoint, keyed by endpoint so one worker owns each endpoint; failures wait as pending rows in the registry Postgres with jittered exponential backoff up to 24 h; each endpoint gets its own in-flight window and circuit breaker, so a dead endpoint costs one probe, not thousands of timeouts; every attempt is signed with a timestamped HMAC and logged for 30 days so customers can inspect and replay

The log, partitions keyed for order and consumer groups that commit offsets work as in [Distributed Message Queue](../distributed-message-queue/README.md); idempotency keys, error classes and per-provider circuit breakers come from [Notification System](../notification-system/README.md), where the "provider" was a handful of vendors. This design focuses on what differs: 2M endpoints we don't control, each of which can be slow or dead for a day.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. Customers register endpoints (a URL) and subscribe them to event types; each endpoint gets a signing secret
2. Internal services emit events (e.g. payment succeeded); each is delivered to every subscribed endpoint at least once, retried with backoff for up to 24 h
3. Every request is signed, so a receiver can check it came from us and is fresh
4. Customers see a delivery log (attempts, response codes) and replay one event or a time range

Below the line: event schema versioning, filters beyond event type, payload transforms, a pull API for events, billing

### Non-functional requirements

- **Never lose an event:** an emitted event reaches every subscribed endpoint at least once, or shows as failed after 24 h
- **Fast:** emit → first attempt < 5 s at p99 for a healthy endpoint, even while other endpoints are down
- **Isolation:** a slow or dead endpoint delays only itself; emitting never blocks the internal service
- **Scale (assumed):** 1M accounts, 2M endpoints; 500M events/day (\~5.8k/s, peak \~17k/s); \~2 subscribed endpoints per event → 1B deliveries/day (\~11.6k/s, peak \~35k/s); payload \~2 KB; \~3% of first attempts fail; log kept 30 days

### API

- POST /endpoints {url, event_types} → {endpoint_id, secret} · PATCH / DELETE /endpoints/{id}
- POST /endpoints/{id}/secrets/rotate {old_expires_in?} → new secret
- GET /endpoints/{id}/deliveries?status=&since= · GET /events/{event_id} → payload, its deliveries and attempts
- POST /endpoints/{id}/events/{event_id}/replay · POST /endpoints/{id}/replay {since, until, status}
- To the customer: POST {url} with headers webhook-id (= event_id), webhook-timestamp, webhook-signature; any 2xx = delivered

### Entities

- **endpoint** (Postgres): endpoint_id, account_id, url, event_types, status (enabled / disabled), max_in_flight (optional, set by the customer), secrets (encrypted, each with expires_at)
- **endpoint_health** (registry Postgres, same shard as the endpoint's pending rows): endpoint_id PK, breaker (closed / open), failing_since, next_probe_at, window, replay_cursor (DD3: next position as hour + created_at + event_id, until, status filter); breaker and window written by the owning worker; next_probe_at and replay_cursor advanced by the poller (FOR UPDATE)
- **event** (Cassandra, TTL 30 d): event_id PK, account_id, type, created_at, payload, endpoint_ids (written by fan-out)
- **delivery** (Cassandra, TTL 30 d): partition (endpoint_id, hour); clustering (created_at, event_id), created_at = the event's; status (absent = pending; delivered / failed; written only by workers and their poller loop, cleared by replay), delivered_at (set only on success, cleared only by replay), attempts (time, HTTP code, latency, first 1 KB of the response). A delivery is identified by (endpoint_id, event_id)
- **pending** (registry Postgres, sharded by endpoint_id): (endpoint_id, event_id) PK, created_at, reason (retry / parked / replay), attempt, due_at (null only while parked behind an open breaker), deadline, release_seq (bumped on each lease, fences stale results)

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · register:** customers create endpoints and subscriptions through the API; rows in Postgres

**Core 2 · emit:** a service calls POST /events; the API writes the event and one delivery row per subscribed endpoint in one transaction

**Core 3 · deliver:** dispatchers poll due rows, POST, and on failure set next_attempt_at = now + 5 min until 24 h have passed

**Core 4 · log and replay:** the dashboard reads delivery rows; replay sets a row due again

**Why start here:** the simplest design that covers the core flows; then fix the problems one by one

**Problems:**

1. A service that commits a payment and then fails to call POST /events loses the event; fixed 5-minute retries hit a recovering endpoint all at once; one Postgres takes 35k deliveries/s, their retries and 30 days of log
2. A slow endpoint holds a dispatcher thread for a 10 s timeout per delivery and a dead one burns retries all day, so every customer's deliveries wait behind them
3. Receivers can't tell our requests from forged or replayed ones, and customers can only see the last state of a delivery, not why it failed

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 At-least-once fan-out and 24 h retries

![Step 1 · DD1 At-least-once fan-out and 24 h retries](diagrams/step-1.png)

#### DD1 · Every event reaches every endpoint at least once, retried for 24 h

**Problem:** an event must survive crashes between the service's commit and our send; 35k deliveries/s and their retries must not all land on one database or on a recovering endpoint at the same second

**Changed:** an outbox and a Kafka events topic; fan-out writes deliveries keyed by endpoint; only failed deliveries become pending rows in the registry Postgres, with jittered exponential backoff; each delivery worker also runs a poller loop over them

- **Emit and fan-out:** the service writes the event into an outbox table in the same transaction as the payment; a relay publishes it to Kafka (acks=all) with the event_id set at write time, so emitting never blocks a payment. Fan-out stores the payload, reads subscriptions from an in-memory copy of the registry (refreshed by registry change events, plus a full reload every minute), writes one delivery row per endpoint (no status, so a re-run can't undo a result), produces one message per endpoint to the deliveries topic keyed by endpoint_id, then commits the offset. A re-run writes the same (endpoint_id, event_id) rows
- **Send and result:** a worker POSTs with webhook-id = event_id, the same on every retry and replay, so the receiver dedups and we don't. Any 2xx → delivered; timeout, connection error, 429 (honoring Retry-After) or 5xx → retry; 410 Gone → disable the endpoint; other 4xx are retried too, since a bad deploy often returns 400 for an hour
- **Backoff:** delay = min(10 s × 2^n, 4 h) × random(0.5, 1.5), \~16 attempts in 24 h; the jitter spreads a burst so a recovering endpoint isn't hit all at once. After 24 h the delivery is marked failed and stays replayable
- **Pending rows and leases:** a failure inserts a pending row with due_at and a deadline (created_at + 24 h). Every second each worker's poller loop selects due rows FOR UPDATE SKIP LOCKED, sets due_at = now + 30 min as a lease and bumps the row's release_seq, reads the payload from the event row and produces it back to the deliveries topic. The same loop marks any row past its deadline failed, parked ones included, once no lease on it is active. The worker deletes or reschedules the row only WHERE release_seq matches, so a stale copy's result is dropped; success sets delivered_at, which only a replay clears

**Size:** Kafka: events 17k/s × 2 KB ≈ 34 MB/s and deliveries 35k/s × \~2.5 KB ≈ 90 MB/s at peak; 128 delivery partitions. Cassandra at peak ≈ 90k writes/s. Pending: \~3% fail, \~30M inserts/day ≈ 350/s; \~10M rows pending × 300 B ≈ 3 GB; a full-day regional outage at peak reaches \~180 GB, \~45 GB per shard on 4 Postgres shards

**When things fail:** fan-out crashes → it re-runs from the last commit, rewriting the same rows. A poller dies after producing, or the topic lags past the lease → the row is produced again with a higher release_seq (one duplicate send, deduped by the receiver). Postgres is down → workers keep sending first attempts and hold failures in memory for a minute, then pause the partition (Kafka keeps 7 days)

**Trade-off:** I chose pending rows in Postgres over fixed Kafka retry topics, because jittered delays, per-endpoint parking and replay need a due time per row and lookup by endpoint. Retry topics are better for a few fixed delays at huge volume; I'd move to a sharded key-value store past \~1B pending rows.

**In the interview:** "The service writes the event to an outbox in the same transaction as the payment, so it can't be lost, and a relay publishes it to Kafka. Fan-out writes one delivery per subscribed endpoint, keyed by endpoint_id; a re-run rewrites the same rows. The worker sends webhook-id equal to event_id so the receiver dedups and we don't have to. Only failures become pending rows in Postgres, with jittered backoff from 10 seconds doubling to 4 hours, for 24 hours. A poller loop inside each worker leases due rows with a release_seq, so a stale copy's result is dropped. I chose this over Kafka retry topics because I need a due time per row and lookup by endpoint; past about 1B pending rows I'd move to a key-value store. Here I'd do the math: 1B deliveries a day is 35k a second at peak; about 3% fail, 30M a day or about 350 inserts a second, and about 10M rows stay pending, about 3 GB."

### Step 2 · DD2 Per-endpoint isolation

![Step 2 · DD2 Per-endpoint isolation](diagrams/step-2.png)

#### DD2 · One slow or dead endpoint delays only itself

**Problem:** 2M endpoints share 128 partitions; a 10 s timeout on one endpoint must not stall the partition, and a dead endpoint must not cost 16 timeouts per delivery all day

**Changed:** inside each worker, a queue per endpoint with its own in-flight window and circuit breaker; anything that would block the partition is parked as a pending row; the poller releases parked rows only for healthy endpoints

- **In-flight window:** the topic is keyed by endpoint_id, so one worker owns each endpoint and enforces its limit in memory. Async HTTP, connect timeout 2 s, response timeout 10 s. The window starts at 10, grows by one per 10 fast successes and halves on a timeout or 429, capped at 200 or a lower max_in_flight the customer can set on the endpoint. Failing or slow endpoints share at most 25% of a worker's slots, so hangs can't starve healthy ones before their first timeout
- **Parking:** when an endpoint's in-memory queue passes 1,000 or its oldest message waited 30 s, the overflow is parked (a pending row with reason = parked instead of retry, due in 1 min and doubling, not an attempt). The worker commits offsets up to the oldest message still in memory, so commits keep moving
- **Circuit breaker:** after 20 failures in a row the owning worker opens the breaker in the endpoint's endpoint_health row; new deliveries park at once with no HTTP call. The poller releases one probe at next_probe_at (1 min, doubling to 1 h). A success closes the breaker, and the poller releases the backlog oldest first, one window at a time, under a release rate cap that keeps live traffic ahead. Failing for 3 days → the endpoint is disabled and the owner is emailed through the notification system

Ordering is not guaranteed; payloads carry created_at and the object's version, so receivers keep the newest.

**Size:** healthy endpoints: 35k/s × \~0.3 s ≈ 10k requests in flight at peak. 32 workers × 2k connections = 64k slots. One endpoint's ceiling is window ÷ latency: 200 ÷ 0.3 s ≈ 670/s by default. Dead endpoints get 1% of traffic, \~350/s parked at peak, plus one probe each per hour

**When things fail:** a hosting region goes down and 20% of endpoints time out → \~7k/s × up to 10 s (endpoints that accept and hang) ≈ 70k slots wanted; the 25% cap stops them at 16k of 64k and parks the rest, so healthy endpoints keep 48k slots; within a minute the breakers open and the backlog parks. On recovery each backlog drains under the release cap; rows that pass their 24 h deadline are marked failed and can be bulk-replayed. A worker crashes → its partitions move to other workers, which read breaker state from endpoint_health

**Trade-off:** I chose per-endpoint queues inside workers that own endpoint-keyed partitions, plus parking, over a real queue per endpoint (2M queues in a broker or a key-value store), because it reuses the deliveries topic and needs no new component. A queue per endpoint gives perfect isolation and cheap strict ordering; I'd switch if most customers needed ordered delivery.

**In the interview:** "Deliveries are keyed by endpoint_id, so one worker owns each endpoint and enforces its limits in memory. Each endpoint gets its own queue and an adaptive in-flight window: start at 10, grow on fast successes, halve on a timeout or 429. Failing or slow endpoints share at most 25% of a worker's slots, so a hang can't starve healthy ones. Anything that would block the partition is parked as a pending row. After 20 failures in a row the breaker opens: new deliveries park, and the poller sends one probe, backing off to once an hour; on success the backlog drains under a rate cap. I chose this over a real queue per endpoint because it reuses the topic with no new component; I'd switch if most customers needed ordering. Here I'd do the math: 35k a second at 0.3 seconds is about 10k in flight, against 64k slots on 32 workers; if 20% of endpoints time out, the cap still leaves healthy ones 48k slots."

### Step 3 · DD3 Signed requests, delivery log and replay

![Step 3 · DD3 Signed requests, delivery log and replay](diagrams/step-3.png)

#### DD3 · Receivers can trust each request, and customers can see and redo every delivery

**Problem:** anyone who knows an endpoint URL can POST a fake "payment succeeded", or replay a captured one; a customer whose server was down needs to see what failed and get it again

**Changed:** each attempt is signed with an HMAC over id, timestamp and body; secrets rotate with an overlap; the log keeps every attempt for 30 days and replay reuses pending rows

- **Signature:** webhook-signature = v1, base64 HMAC-SHA256(secret, event_id + "." + timestamp + "." + body). The receiver recomputes it, compares in constant time, rejects a timestamp more than 5 min old, then dedups on webhook-id. Each attempt gets a fresh timestamp, so a 20-hour-late retry still passes
- **Secrets and rotation:** 32 random bytes per endpoint, envelope-encrypted with our KMS; workers cache decrypted secrets and keep them while KMS errors. Rotate creates a new secret; the old one stays valid for 24 h (0 after a leak), and during the overlap we send both signatures. Workers send from a few fixed IPs, resolve DNS themselves and refuse private ranges, so a URL can't reach our network
- **Log:** each attempt appends to the delivery row: time, HTTP code, latency, first 1 KB of the response. The log reads (endpoint_id, hour) partitions newest first; GET /events finds every delivery through endpoint_ids on the event row
- **Replay:** one event → clear the delivery's status and delivered_at and upsert its pending row (reason = replay, due now, deadline now + 24 h capped at the event row's 30-day expiry, release_seq + 1, so a retry already in flight is fenced); it keeps the same webhook-id, so a receiver that already processed it skips it. A range → the Webhook API sets replay_cursor on the endpoint_health row; when the endpoint has no replay rows left, the poller walks the log from the cursor's position (an hour of a 50/s endpoint holds 180k rows, so a chunk can end mid-hour), clears those deliveries' status (a status filter also takes rows with no status, so a chunk redone after a crash misses none) and upserts the next 10k replay rows, advancing the cursor in the same transaction. The poller releases them at 100/s per endpoint, behind live traffic

**Size:** log: \~1.03B attempts/day × \~300 B ≈ 310 GB/day; events: 500M × 2 KB = 1 TB/day; 30 days × 3 replicas ≈ 120 TB, at \~3 TB per node ≈ 40 Cassandra nodes. HMAC over 2 KB takes microseconds, so 35k/s is under one core. Replaying a day of a 50/s endpoint is 4.3M deliveries ≈ 12 h at 100/s

**When things fail:** KMS is down → workers keep signing with cached secrets; only cache misses wait. A secret leaks → rotate with 0 overlap; workers drop the old one within seconds of the registry change event. A customer replays a week → its rows drain at the replay cap, so no one else notices; a poller restarts mid-replay → the cursor on endpoint_health resumes it

**Trade-off:** I chose HMAC with a per-endpoint secret because every language verifies it in a few lines. Asymmetric signatures mean customers store no secret and a leaked customer secret can't forge our requests; I'd offer them when customers forward webhooks to third parties who must verify too.

**In the interview:** "Every attempt is signed with an HMAC over the event id, a fresh timestamp and the body. The receiver recomputes it, rejects a timestamp over 5 minutes old, then dedups on the id, so a captured request can't be replayed; each attempt gets a new timestamp, so late retries pass. Rotation keeps the old secret valid for 24 hours while we send both signatures; after a leak, the overlap is zero. Every attempt is logged for 30 days, and replay upserts a pending row with the same webhook-id, released at 100 a second per endpoint behind live traffic; a range replay keeps a cursor on the endpoint's health row, so it resumes after a restart. I chose HMAC over asymmetric signatures because it's simple to verify anywhere; I'd offer asymmetric when customers forward webhooks to third parties. Here I'd do the math: about 310 GB of attempts and 1 TB of events a day, kept 30 days with 3 replicas, is about 120 TB, about 40 Cassandra nodes."

**If there's time:** split a very busy endpoint's hour partition into buckets by hash(event_id), recorded on the event row; opt-in ordered endpoints (window 1, live messages park behind any pending row); a separate egress proxy fleet; asymmetric signatures
