# Webhook Delivery Platform · system design, step by step

**Company tags:** `OpenAI`

> Part 2 · Design: services publish events through an outbox into a log; fan-out writes one delivery per subscribed endpoint, keyed by endpoint so one worker owns each endpoint; failures wait in a small retry store with jittered exponential backoff up to 24 h; each endpoint gets its own in-flight window and circuit breaker, so a dead endpoint costs one probe, not thousands of timeouts; every attempt is signed with a timestamped HMAC and logged for 30 days so customers can inspect and replay

Diagrams are Mermaid. Orange = new or changed in that step. The log, partitions keyed for order and consumer groups that commit offsets work as in [Distributed Message Queue](../distributed-message-queue/README.md); idempotency keys, error classes and per-provider circuit breakers come from [Notification System](../notification-system/README.md), where the "provider" was a handful of vendors. This design focuses on what differs: 2M endpoints we don't control, each of which can be slow or dead for a day.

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

- POST /endpoints {url, event_types, max_in_flight?, ordered?} → {endpoint_id, secret} · PATCH / DELETE /endpoints/{id}
- POST /endpoints/{id}/secrets/rotate {old_expires_in?} → new secret
- GET /endpoints/{id}/deliveries?status=&since= · GET /events/{event_id} → payload, its deliveries and attempts
- POST /endpoints/{id}/events/{event_id}/replay · POST /endpoints/{id}/replay {since, until, status}
- To the customer: POST {url} with headers webhook-id (= event_id), webhook-timestamp, webhook-signature; any 2xx = delivered

### Entities

- **endpoint** (Postgres): endpoint_id, account_id, url, event_types, status (enabled / disabled), max_in_flight, ordered, buckets (N), secrets (encrypted, each with expires_at)
- **event** (Cassandra, TTL 30 d): event_id PK, account_id, type, created_at, payload, endpoint_ids with each delivery's bucket (written by fan-out)
- **delivery** (Cassandra, TTL 30 d): partition (endpoint_id, hour, bucket), bucket = hash(event_id) mod N, N set per endpoint from its volume (1 for most, only ever raised); clustering (created_at, event_id), created_at = the event's; status, attempts (time, HTTP code, latency, first 1 KB of the response). A delivery is identified by (endpoint_id, event_id)
- **pending** (Postgres retry store, sharded by endpoint_id): (endpoint_id, event_id) PK, created_at, attempt, release_seq, due_at (null only while parked behind an open breaker), deadline, reason (retry / parked / replay)
- **endpoint_health** (same shard): endpoint_id, breaker (closed / open), failing_since, next_probe_at, pending_count, window (written by the owning worker)

## Part 2 · Design, step by step

### Step 0 · Baseline (high-level design)

```mermaid
flowchart LR
  SVC[Internal services] -- "POST /events" --> API[Webhook API]
  API --> PG[(Postgres: endpoints, events, deliveries)]
  DSP[Dispatchers] -- "poll due deliveries" --> PG
  DSP -- "HTTP POST, retry every 5 min" --> EP[Customer endpoints]
  CU[Customer dashboard] -- "endpoints, delivery log, replay" --> API
```

#### Step 0: works, but has problems

**Core 1 · register:** customers create endpoints and subscriptions through the API; rows in Postgres

**Core 2 · emit:** a service calls POST /events; the API writes the event and one delivery row per subscribed endpoint in one transaction

**Core 3 · deliver:** dispatchers poll due rows, POST, and on failure set next_attempt_at = now + 5 min until 24 h have passed

**Core 4 · log and replay:** the dashboard reads delivery rows; replay sets a row due again

**Why start here:** the simplest thing that meets every functional requirement; then fix the problems one by one

**Problems:**

1. A service that commits a payment and then fails to call POST /events loses the event; fixed 5-minute retries hit a recovering endpoint all at once; one Postgres takes 35k deliveries/s, their retries and 30 days of log
2. A slow endpoint holds a dispatcher thread for a 10 s timeout per delivery and a dead one burns retries all day, so every customer's deliveries wait behind them
3. Receivers can't tell our requests from forged or replayed ones, and customers can only see the last state of a delivery, not why it failed

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 At-least-once fan-out and 24 h retries

```mermaid
flowchart LR
  SVC[Internal services + outbox]:::new -- "relay, event_id" --> EK[Kafka: events]:::new
  EK --> FO[Fan-out]:::new
  FO -- "subscriptions, cached" --> REG[(Postgres: endpoints)]
  FO -- "event + delivery rows" --> LOG[(Cassandra: events, deliveries)]:::new
  FO -- "key = endpoint_id" --> DK[Kafka: deliveries]:::new
  DK --> W[Delivery workers]:::new
  W -- "POST, webhook-id = event_id" --> EP[Customer endpoints]
  W -- "failed: due_at = backoff" --> RS[(Postgres: retry store)]:::new
  POL[Retry poller]:::new -- "due rows" --> RS
  POL --> DK
  classDef new stroke:#f60,stroke-width:3px
  class SVC,EK,FO,LOG,DK,W,RS,POL new
```

#### DD1 · Every event reaches every endpoint at least once, retried for 24 h

**Problem:** an event must survive crashes between the service's commit and our send; 35k deliveries/s and their retries must not all land on one database or on a recovering endpoint at the same second

**Changed:** an outbox and a Kafka events topic; fan-out writes deliveries keyed by endpoint; a small retry store holds only failed deliveries, with jittered exponential backoff

- **Emit:** the service writes the event into an outbox table in the same transaction as the payment; a relay publishes it to Kafka (acks=all) with the event_id set at write time, so a relay retry is the same event. Emitting is a local insert, so our outage never blocks a payment
- **Fan-out:** a consumer group on events (partitioned by account_id) stores the payload, looks up subscriptions in an in-memory copy of the registry (refreshed from its change stream), writes one delivery row per endpoint, adds the endpoint_id list to the event row and produces one message per endpoint to the deliveries topic, keyed by endpoint_id, with the payload inline; then it commits the offset. A re-run writes the same (endpoint_id, event_id) rows, so nothing doubles in the log
- **Send:** a worker POSTs with webhook-id = event_id. That id is the receiver's idempotency key: it is the same on every retry and replay, and a receiver stores ids it has processed and skips repeats. We don't dedup our own rare duplicates (a worker crash before its offset commit) as Notification System did with a Redis claim, because the receiver must dedup anyway
- **Result:** any 2xx → delivered; timeout, connection error, 408, 429 or 5xx → retry (429 honors Retry-After); 410 Gone → disable the endpoint; other 4xx are still retried, since a customer's bad deploy often returns 400 for an hour
- **Backoff:** delay = min(10 s × 2^n, 4 h) × random(0.5, 1.5): 10 s, 20 s, 40 s … doubling to 4 h, then every 4 h, \~16 attempts; the jitter spreads a burst of failures so a recovering endpoint isn't hit by all of them in the same second. After 24 h the delivery is marked failed and stays replayable
- **Retry store:** only failed deliveries go there, as pending rows with due_at and a deadline (event created_at + 24 h). A poller per shard runs every second: SELECT due rows FOR UPDATE SKIP LOCKED, set due_at = now + 30 min (a lease, far above normal topic lag) and release_seq + 1, read each payload from the event row by event_id (pending rows hold none) and produce them back to the deliveries topic with that release_seq; the worker deletes the row on success or sets the next due_at on failure, both only WHERE release_seq matches, so a stale copy's result is dropped and can't re-create a row or overwrite the status. Delivered is terminal: on the failure path only (\~3% of sends) the worker first reads the delivery status and drops its result if it is already delivered, so a duplicate first attempt (no release_seq) can't insert a fresh pending row. A sweeper marks rows past their deadline failed, skipping rows whose lease is still active

**Size:** Kafka: events 17k/s × 2 KB ≈ 34 MB/s and deliveries 35k/s × \~2.5 KB ≈ 90 MB/s at peak, small for the cluster in Distributed Message Queue; 128 delivery partitions. Cassandra at peak: 17k event rows + 35k delivery rows + 35k attempt updates ≈ 90k writes/s. Retry store: 2% of deliveries are flaky (20M/day) and 1% go to dead endpoints (10M/day), so \~30M inserts/day ≈ 350/s; \~10M rows pending in steady state × 300 B ≈ 3 GB; a regional outage (DD2) adds \~25M/h, up to \~600M rows ≈ 180 GB (\~45 GB per shard) if it lasts the full 24 h, still fine on 4 Postgres shards

**When things fail:** fan-out crashes → its partitions move and it re-runs from the last commit, rewriting the same rows; a poller dies after producing, or the topic lags past the lease → the row is produced again with a higher release_seq (one duplicate send, deduped by the receiver; only the newest copy may update the row); the retry store is down → workers keep sending first attempts and hold failures in memory for a minute, then pause the partition (Kafka keeps 7 days)

**Trade-off:** I chose a Postgres retry store holding only failures over the fixed Kafka retry topics used in Notification System, because 16 jittered delays, parking per endpoint (DD2) and replay all need a due time per row and a lookup by endpoint. Retry topics are better when there are a few fixed delays and huge volume; at 10M pending rows the table stays small, and I'd move it to a sharded key-value store only past \~1B pending rows.

**In the interview:** "Services emit through an outbox into Kafka, fan-out writes one delivery per endpoint keyed by endpoint_id, the receiver dedups on the event id, and only failures go to a small retry table with jittered exponential backoff for 24 h."

### Step 2 · DD2 Per-endpoint isolation

```mermaid
flowchart LR
  DK[Kafka: deliveries, key = endpoint_id] --> W[Delivery worker: queue, in-flight limit, breaker per endpoint]:::new
  W -- "async HTTP, 2 s connect, 10 s response timeout" --> EP[Customer endpoints]
  W -- "overflow or breaker open: park" --> RS[(Postgres: retry store + endpoint health)]:::new
  POL[Retry poller: closed endpoints, one probe for open ones]:::new --> RS
  POL --> DK
  HM[Health monitor]:::new -- "failing 3 days: disable" --> REG[(Postgres: endpoints)]
  HM -- "email the customer" --> NS[Notification system]
  classDef new stroke:#f60,stroke-width:3px
  class W,RS,POL,HM new
```

#### DD2 · One slow or dead endpoint delays only itself

**Problem:** 2M endpoints share 128 partitions; a 10 s timeout on one endpoint must not stall the partition, and a dead endpoint must not cost 16 timeouts per delivery all day

**Changed:** inside each worker, a queue per endpoint with its own in-flight limit and circuit breaker; anything that would block the partition is parked in the retry store; the poller releases parked rows only for healthy endpoints

- **One owner per endpoint:** the topic is keyed by endpoint_id and retries go back to the same topic, so a single worker owns each endpoint at a time and enforces its limit exactly in memory, without a shared counter
- **In-flight window:** async HTTP, so a slow endpoint holds connection slots, not threads; connect timeout 2 s, response timeout 10 s. Each endpoint starts at 10 in flight; the window grows by one per 10 fast successes and halves on a timeout or 429, capped at 200 or the customer's max_in_flight (up to 1,000). Endpoints with failures in the last minute, or with a request in flight longer than 2 s, share at most 25% of a worker's slots; past that their messages park, so a hang counts before its first 10 s timeout
- **No head-of-line blocking:** messages wait in the endpoint's in-memory queue; when it holds more than 1,000 or the oldest waited 30 s, the overflow is parked (pending row, reason parked, due_at in 1 min and doubling, not counted as an attempt). The worker commits a partition's offset up to the oldest message still in memory, so commits keep moving
- **Circuit breaker:** after 20 failures in a row (or over 50% failing in a minute), the breaker opens and is written to endpoint_health; new deliveries park at once with no HTTP call and due_at null. The poller releases a single probe at next_probe_at (1 min, doubling to 1 h). A probe success closes the breaker, and the poller releases the backlog oldest first, one window's worth at a time (read from endpoint_health), the next batch only after the last one is done, so almost nothing re-parks; total releases are capped at \~15k/s (\~3.7k/s per shard), the room left on the deliveries topic above typical load
- **Disable:** failing_since older than 3 days → the endpoint is disabled and the account owner is emailed through the notification system; new events are logged as skipped (no request) and can be bulk-replayed after the customer fixes it
- **Ordering:** not guaranteed by default; parallel sends and retries reorder. Each payload carries created_at and the object's version, and receivers keep the newest or fetch the current state. An endpoint marked ordered gets a window of 1; while its pending_count (updated in the same transaction as its pending rows) is above 0 the worker parks every live message, and the poller releases its oldest 100 pending rows in created_at order (one partition, so they arrive in order), the next batch only after the last one is done; the worker sends them one by one and at the first failure sets that row's next due_at and re-parks the rest, so nothing overtakes a failing delivery. Throughput is capped at 1 ÷ latency (\~3/s at 0.3 s), and one bad event blocks it for up to 24 h; offered only for low-volume endpoints

**Size:** healthy endpoints: 35k/s × \~0.3 s ≈ 10k requests in flight at peak; slow endpoints hold at most their window. 32 workers × 2k connections = 64k slots, 4 partitions each. One endpoint's ceiling is window ÷ latency: 200 ÷ 0.3 s ≈ 670/s by default, \~3.3k/s at max_in_flight 1,000; that is a stated limit, and a customer above it falls behind. Dead endpoints get 1% of traffic, \~350/s parked at peak, plus one probe each per hour. Backlog releases: 11.6k/s typical + 15k/s ≈ 27k/s, under the 35k/s the topic is sized for

**When things fail:** a hosting region goes down and 20% of endpoints time out → \~7k/s × 2 s connect timeout ≈ 14k slots, and the 25% cap (16k of 64k) parks anything beyond that even if they hang for the full 10 s, so healthy endpoints keep 48k slots; within a minute their breakers open, \~7k deliveries/s park (\~25M rows an hour, \~45 GB per shard after a full day, see DD1), and slots go back to healthy endpoints; on recovery the poller releases each backlog one window at a time under the 15k/s cap, so a 4-hour outage (\~100M rows) drains in \~2 h and a full day (\~600M) in \~11 h without slowing live traffic. A worker crashes → its partitions move to other workers (consumer group), which read breaker state from endpoint_health and resend uncommitted messages

**Trade-off:** I chose per-endpoint queues inside workers that own endpoint-keyed partitions, plus parking, over a real queue per endpoint (2M queues in a broker or a key-value store, leased by workers), because it reuses the deliveries topic and needs no new component. A queue per endpoint gives perfect isolation and cheap strict ordering; I'd switch if most customers needed ordered delivery.

**In the interview:** "Each endpoint is owned by one worker, with its own queue, an adaptive in-flight window and a circuit breaker; anything that would block the partition is parked in the retry store, so a dead endpoint costs one probe an hour and never delays anyone else."

### Step 3 · DD3 Signed requests, delivery log and replay

```mermaid
flowchart LR
  W[Delivery workers: sign each attempt]:::new -- "id, timestamp, signature" --> EG[Egress proxies: fixed IPs, no private ranges]:::new
  EG --> EP[Customer endpoints]
  W -- "secret, cached, dropped on rotate" --> SEC[(Postgres: endpoint secrets, KMS-encrypted)]:::new
  W -- "attempt: code, latency, response" --> LOG[(Cassandra: events, deliveries)]
  CU[Customer dashboard + API] --> API[Webhook API: log, replay, rotate]:::new
  API --> LOG
  API -- "replay: pending rows, rate-capped" --> RS[(Postgres: retry store)]
  classDef new stroke:#f60,stroke-width:3px
  class W,EG,SEC,API new
```

#### DD3 · Receivers can trust each request, and customers can see and redo every delivery

**Problem:** anyone who knows an endpoint URL can POST a fake "payment succeeded", or replay a captured one; a customer whose server was down needs to see what failed and get it again

**Changed:** each attempt is signed with an HMAC over id, timestamp and body; secrets rotate with an overlap; requests leave through egress proxies; the log keeps every attempt for 30 days and replay reuses the retry store

- **Signature:** webhook-signature = v1, base64 HMAC-SHA256(secret, event_id + "." + timestamp + "." + body). The receiver recomputes it, compares in constant time, rejects a timestamp more than 5 min old, then dedups on webhook-id. Each attempt is signed with a fresh timestamp, so a 20-hour-late retry still passes the window
- **Secrets:** 32 random bytes per endpoint, encrypted with a key from our key-management service (KMS, envelope encryption); workers decrypt on a cache miss and keep the secret in memory, refreshing it every 10 min but keeping the cached copy while KMS errors; a rotate drops it from every worker's cache through the registry's change stream
- **Rotation:** rotate creates a new secret; the old one stays valid for 24 h (the customer can choose up to 7 days, or 0 after a leak), and during the overlap we send both signatures in the header, so receivers can switch whenever they deploy
- **Egress:** requests go out from a few fixed IPs that customers can allowlist; the proxy resolves DNS itself and refuses private and internal address ranges (so a URL can't reach our own network), requires HTTPS, and reads at most 1 KB of the response
- **Log:** each attempt appends to the delivery row: time, HTTP code, latency, error, first 1 KB of the response. GET /endpoints/{id}/deliveries reads the (endpoint_id, hour, bucket) partitions newest first, all N buckets per hour; GET /events/{event_id} reads the event row, then each delivery by its endpoint_ids, buckets and the event's created_at, which give the exact partition and key
- **Replay:** one event → the delivery status goes back to pending and a pending row with reason replay, due now, deadline = min(now + 24 h, the event row's expiry at created_at + 30 d); it goes out with the same webhook-id, so a receiver that already processed it skips it. A range → a replay job walks the log by hour and inserts pending rows in chunks of 10k, the next chunk only after the last one drained, so no row waits long enough to hit its deadline; the poller releases them at 100/s per endpoint by default, behind live traffic, through the same window and breaker

**Size:** log: 1B first attempts + 30M retries ≈ 1.03B attempt records/day × \~300 B ≈ 310 GB/day, 30 days ≈ 9.3 TB, × 3 replicas ≈ 28 TB; events: 500M × 2 KB = 1 TB/day, 30 days = 30 TB, × 3 ≈ 90 TB; \~120 TB at \~4 TB per node ≈ 30 Cassandra nodes; an hourly delivery partition holds 180k rows × \~300 B ≈ 54 MB for a 50/s endpoint (N = 1); a 670/s endpoint writes \~720 MB an hour and one at 3.3k/s \~3.6 GB, so N ≈ rate ÷ 50/s rounded to a power of 2 (16 → \~45 MB, 64 → \~56 MB per partition). HMAC over 2 KB takes microseconds, so 35k/s (70k during a rotation) is under one core. Replaying a day of a 50/s endpoint is 4.3M deliveries ≈ 12 h at 100/s, or 72 min at 1k/s if the customer raises the cap

**When things fail:** KMS is down → workers keep signing with cached secrets past the 10-min refresh, only cache misses (new endpoints, restarted workers) wait; a secret leaks → rotate with 0 overlap, workers drop the old one within seconds of the change event; a customer replays a week of events → its rows drain at the replay cap, behind live traffic, so no one else notices

**Trade-off:** I chose HMAC with a per-endpoint shared secret because every language can verify it in a few lines and it is fast. Asymmetric signatures (we sign with a private key, receivers verify with our public key) mean customers store nothing secret and we can't be impersonated by a leaked customer secret; I'd offer them when customers forward webhooks to third parties who must verify them too.

**In the interview:** "Every attempt is signed with an HMAC over id, a fresh timestamp and body, receivers reject old timestamps and dedup on the id, rotation keeps both secrets valid for a day, and every attempt is logged for 30 days so a replay is just a pending row that goes out with the same id."
