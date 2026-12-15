# Metrics Monitoring · system design, step by step

**Company tags:** `xAI` `Salesforce` `CoreWeave`

Whiteboard (Claude artifact): https://claude.ai/artifact/8UacYgCqFr1J6ex9iv2mLD · PDF: [metrics-monitoring.pdf](metrics-monitoring.pdf)

> Part 2 · Design: Kafka buffers ingest; recent data from the TSDB, long ranges from S3 rollups

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. The platform should be able to ingest metrics (CPU, memory, latency, custom counters) from services
2. Users should be able to query and visualize metrics on dashboards with filters, aggregations and time ranges
3. Users should be able to define alert rules with thresholds over time windows (e.g. "alert if p99 latency > 500 ms for 5 minutes")
4. Users should receive notifications when alerts fire (email, Slack, PagerDuty)

Below the line (covered in the deep dives): retention and downsampling, late data, alert grouping and silences

Out of scope: logs and traces, anomaly detection, deploying agents, billing

### Non-functional requirements

- **Ingest scale:** 5M points/s from 500k servers (\~10 points/s each), \~430B points/day, \~50M active series (500k hosts × \~100)
- **Fast queries:** dashboards return within seconds, even over days or weeks
- **Fast alerts:** \~100k alert rules; an alert notifies < 1 minute after its condition (including its "for" duration) is met
- **Availability:** highly available; dashboards may be eventually consistent, but alert evaluation must be reliable (no missed alerts on stored points that arrive within the \~15 s evaluation lag; late backfill fills dashboards and rollups but doesn't page after the fact)
- **Late data:** late or out-of-order points (network delays) are handled gracefully

### API

**Core**

- POST /v1/metrics (batched, compressed) [{name, type, labels {service, host, …}, timestamp, value}] → 202 once Kafka has stored the batch; points with bad timestamps and series over the tenant's new-series rate are listed as refused in the response; 429 when the tenant is over its point rate. Series over the tenant's active-series limit are dropped later by the TSDB and counted in a refused-series metric (agents push)
- GET /v1/query?q=&start=&end=&step= → series [{labels, points}], e.g. p99 latency by region: histogram_quantile(0.99, sum by (region, le) (rate(latency_bucket[5m])))
- POST /v1/alerts {name, query, condition "> 500", for "5m", severity, channel_ids} → alert_id
- POST /v1/channels {type: email | slack | pagerduty, target} → channel_id

**Below the line**

- PUT /v1/dashboards/{id} (saved queries + layout) · POST /v1/silences {matchers, until}

Auth: API keys for agents; user session for the UI

### Entities

**Core**

- **series**: series_id PK (hash of metric name + sorted labels), name, type (counter / gauge / histogram), labels
- **point**: (series_id, timestamp) → value, stored compressed in TSDB chunks
- **alert_rule**: rule_id PK, owner_id FK, query, condition, for_duration, severity, channel_ids
- **alert_state**: (rule_id, label set) PK, state (ok / pending / firing / resolved / no_data), pending_since, last_change, claimed_at, notified_at (NULL = notification still to send), notified_event (episode + event last sent); **evaluator shard**: lease epoch, evaluated-through window end
- **channel**: channel_id PK, type, target

**Used by the deep dives**

- **label index** (in the TSDB): label=value → series_ids
- **rollup**: (series_id, resolution 5 min / 1 h, bucket_start) → min, max, sum, count, last, increase (counters and histogram buckets)
- **silence**: silence_id PK, matchers, until, created_by

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · ingest:** an agent on each server pushes metrics to the Ingestion service, which writes the points into one time-series DB

**Core 2 · dashboards:** the UI sends queries (filters, aggregations, time range) through the API service to the Query service, which runs them on the DB

**Core 3 · alert rules:** users save rules through the API service into Rule DB

**Core 4 · notify:** the Alert evaluator runs every rule's query once a minute through the Query service; when one fires, the Notifier sends email / Slack / PagerDuty to the rule's channels (from Rule DB)

**Why start here:** the shortest path that covers all four core requirements; make it clear first, then fix problems one at a time

**Problems:**

1. 5M points/s is far beyond one DB; a slow DB or a burst means dropped points
2. \~430B points/day: a general-purpose DB stores each point in 50+ bytes
3. A 4-week dashboard scans billions of points; many people open the same dashboards
4. \~100k rules once a minute on one evaluator: slow, and a single point of failure
5. Points arrive late or out of order
6. Failing hosts flood people with pages, and a crash mid-send can lose one

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Ingest 5M points/s: add Kafka

![Step 1 · DD1 Ingest 5M points/s: add Kafka](diagrams/step-1.png)

#### DD1 · Ingesting 5M points per second

**Problem:** 500k servers × \~10 points/s, with bursts after deploys or network recovery; the database must never be the reason points are dropped

**Added:** Kafka between ingestion and storage; series limits in Ingestion and the TSDB

- Agents batch \~5 s of points, compress, retry (disk buffer)
- Ingestion checks the API key, validates, rate-limits per tenant, produces to Kafka, answers 202 once in-sync replicas have it (acks=all, RF 3 across zones)
- Partitioned by series_id (hash of name + sorted labels), so each series stays in order
- Cardinality (a user_id label → millions of series): agents are routed by host hash to one Ingestion instance, which caps each tenant's new series/s (not in its recently-seen cache) at ceil(global cap ÷ instance count, from service discovery). Every instance reloads the active-series snapshot (\~50M × 8 B ≈ 400 MB) every few minutes, so a rerouted host looks new only for series from the last few minutes. The TSDB drops series over a tenant's active-series limit, counted in a refused-series metric

**Size:** \~250 MB/s (5M × \~50 bytes) → a few hundred partitions; 24 h retained ≈ 21.6 TB, \~65 TB with RF 3

**When things fail:**

- TSDB slow or down → points wait in Kafka; dashboards and alerts lag (DD5), nothing is lost
- Kafka unavailable → agents buffer on disk and retry

**Trade-off:** I chose Kafka plus limits in Ingestion and the TSDB shards because the shards already track every series (no extra store) and Kafka replays after any crash. A shared series guard (Bloom filters + Redis) is better when tenants must be refused inside the 202 or exactly at the global cap; I'd switch if post-ack drops caused support tickets.

**In the interview:** "I put Kafka between Ingestion and the TSDB so a slow database or a burst never drops points. Ingestion validates, rate-limits per tenant and answers 202 once three replicas across zones have the batch, and partitions are keyed by series_id so each series stays in order. If the TSDB is slow, points wait in Kafka and dashboards lag; if Kafka is down, agents buffer on disk and retry. The hard case is cardinality, like a user_id label creating millions of series: each Ingestion instance caps a tenant's new series a second at its share of the global cap, and the shards drop series over the active-series limit, counted in a metric. I chose that over a shared Bloom filter and Redis guard because the shards already track every series; I'd switch if post-ack drops caused tickets. Here I'd do the math: 5M points a second at about 50 bytes is 250 MB a second, a few hundred partitions, and 24 hours is about 65 TB with three replicas."

### Step 2 · DD2 Storage: sharded TSDB, blocks in S3

![Step 2 · DD2 Storage: sharded TSDB, blocks in S3](diagrams/step-2.png)

#### DD2 · Time-series storage

**Problem:** \~430B points/day and \~50M active series; a general-purpose database can't store them cheaply or scan them fast

**Added:** a sharded time-series DB (the Prometheus TSDB design, as in Mimir or VictoriaMetrics) with blocks in S3; the Query service becomes a Querier that fans out

- Sharded by series_id; each shard keeps the last \~2 h in memory (the head block) with a write-ahead log. Replicated 3×: three shards consume the same partition; one replica uploads each block (deterministic key, If-None-Match, so a race is harmless); queries merge replicas
- Compression (Gorilla): delta-of-delta timestamps, XOR'd values → \~1.5 bytes per point instead of 16
- Every 2 h the head becomes an immutable block uploaded to S3
- Inverted label index: label=value → series_ids, so {service="api", region="us"} needs no scan
- Series are hashed, so the Querier asks all shards and merges; blocks older than 2 h come from S3. Raw data kept 15 days (rollups for longer, DD3)

**Size:** \~50M series × \~3 KB ≈ 150 GB of head → \~20 shards of \~7.5 GB, × 3 replicas = 60 nodes; \~650 GB/day compressed

**When things fail:**

- A replica dies → the other two answer; the replacement replays the WAL / Kafka; everything older than 2 h is safe in S3

**Trade-off:** I chose a Prometheus-style TSDB because Gorilla compression gives \~1.5 bytes a point (\~30× less than Postgres or Cassandra rows), the label index avoids scans, and S3 blocks make history cheap. Cassandra with my own chunking (what M3 did) also works and is better for multi-region writes; I'd switch if we needed multi-region active writes.

**In the interview:** "I use a Prometheus-style TSDB, sharded by series_id and replicated three times: three shards consume the same partition, each keeps the last two hours in memory with a write-ahead log, and every two hours the head becomes an immutable block in S3. One replica uploads it with a deterministic key, so a race is harmless. An inverted label index maps label values to series_ids, so filters need no scan. If a replica dies, the other two answer and the replacement replays the WAL and Kafka; anything older than two hours is already in S3. I chose this over Cassandra with my own chunking because Gorilla compression gets about 1.5 bytes a point, around 30 times less than rows; I'd switch if we needed multi-region active writes. Here I'd do the math: 50M series at about 3 KB is 150 GB of head, so about 20 shards of 7.5 GB, 60 nodes with replicas, and 430B points at 1.5 bytes is about 650 GB a day."

### Step 3 · DD3 Fast queries: read S3, rollups, cache

![Step 3 · DD3 Fast queries: read S3, rollups, cache](diagrams/step-3.png)

#### DD3 · Fast queries over weeks

**Problem:** "p99 latency by region over 4 weeks" touches billions of raw points, and popular dashboards rerun the same queries all day

**Added:** Compactor (rollups), Query cache (Redis); the Querier reads S3 blocks

- The Querier reads S3 blocks directly, with index and chunk caches, so data older than 2 h is a normal read
- The Compactor merges small blocks and writes 5-minute and 1-hour rollups per series (min, max, sum, count, last; for counters and histogram buckets also the reset-adjusted increase, so rate() works on rollups)
- Resolution follows the range: < 1 day raw, < 1 week 5-minute, longer 1-hour → a 4-week chart reads \~670 points per series instead of \~240k
- Percentiles: latency is sent as histogram buckets, so p99 by region = histogram_quantile over summed bucket rates (averaging per-host p99s would be wrong)
- The API service splits a query by time bucket and caches finished buckets in Redis; buckets inside the \~1 h late window aren't cached, and a late backlog invalidates its range

**Size:** 5-minute rollups for 90 days + 1-hour rollups for 2 years ≈ 20–45 TB in S3

**When things fail:**

- Cache down → slower, still correct
- A slow shard → retried on another replica, then partial results marked as partial

**Trade-off:** I chose 5-minute and 1-hour rollups plus a bucket cache because a 1-minute rollup at a 10 s interval holds only 6 points and saves nothing, and most dashboard loads repeat. Querying raw blocks with more Querier fan-out also works and is better when ranges rarely exceed a day; I'd switch if rollups were mostly unread.

**In the interview:** "For long ranges the Querier reads S3 blocks directly, and the Compactor writes 5-minute and 1-hour rollups per series, including the reset-adjusted increase for counters, so rate still works. Resolution follows the range: under a day raw, under a week 5-minute, longer 1-hour. Percentiles come from histogram buckets, because averaging per-host p99s would be wrong. The API service splits a query by time bucket and caches finished buckets in Redis; buckets inside the one-hour late window aren't cached, and a late backlog invalidates its range. If the cache is down it's slower but correct; a slow shard is retried on another replica, then the result is marked partial. I chose rollups over more fan-out on raw blocks because a 4-week chart would scan billions of raw points; I'd switch if ranges rarely passed a day. Here I'd do the math: a 4-week chart at 10 seconds is about 240k points per series, but at 1 hour it's about 670, and the rollups cost 20 to 45 TB in S3."

### Step 4 · DD4 Reliable alerting in < 1 minute

![Step 4 · DD4 Reliable alerting in < 1 minute](diagrams/step-4.png)

#### DD4 · Reliable alerts within a minute

**Problem:** \~100k rules such as "p99 > 500 ms for 5 min" must fire within a minute once the condition holds, and a crashed evaluator must neither miss nor double-send alerts

**Added:** sharded Alert evaluators, each shard with a leader and a hot standby; alert state in Rule DB

- Rules are split into shards by rule_id; each shard has a leader (lease) and a standby that takes over in \~10 s
- Only the leader writes alert_state, with compare-and-set on its lease epoch (a deposed leader's write fails), plus the shard's evaluated-through window end. A state change is written with notified_at empty, which is the notification to send (DD6)
- A state machine per (rule, label set): OK → PENDING (pending_since saved) → FIRING once it held for the "for" time → RESOLVED. pending_since identifies the episode, so a failover neither restarts the timer nor sends twice
- Each rule runs every 10 s (\~10k evaluations/s): each evaluator shard (\~50) sends the Querier one batch per step, split per TSDB shard: \~100 requests/s, answered from the head in memory

**Size:** budget ≈ 15 s window lag (DD5) + seconds of consumer lag + ≤ 10 s interval ≈ 30–35 s, then \~5 s to notify

**When things fail:** the leader dies → its lease expires and the standby continues from alert_state within \~10 s

**Trade-off:** I chose one leased leader per rule shard because two active evaluators would race on state and double-send, and a \~10 s takeover fits the one-minute budget. Active-active evaluators with dedup at notify time also work and are better when failover must be instant; I'd switch if takeovers broke the alert SLO.

**In the interview:** "I split the 100k rules into about 50 shards by rule_id, each with a leased leader and a hot standby that takes over in about 10 seconds. Each rule and label set has a state machine: OK, PENDING with pending_since saved, FIRING once it has held for the 'for' time, then RESOLVED. Only the leader writes alert_state, with a compare-and-set on its lease epoch, so a deposed leader's write fails. Because pending_since lives in Rule DB and identifies the episode, a failover neither restarts the timer nor sends twice. I chose one leader per shard over active-active evaluators because two writers would race on state and double-send; I'd switch if takeovers broke the alert SLO. Here I'd do the math: 100k rules every 10 seconds is 10k evaluations a second, about 100 batched Querier requests a second from memory, and the budget is 15 seconds of window lag, some consumer lag and a 10-second interval, about 30 to 35 seconds, then 5 to notify."

### Step 5 · DD5 Late and out-of-order data

![Step 5 · DD5 Late and out-of-order data](diagrams/step-5.png)

#### DD5 · Late and out-of-order data

**Problem:** a point measured at 12:00:00 may arrive at 12:03; agents retry and resend; server clocks drift

**Changed:** the TSDB, the Compactor and the Alert evaluators all allow for lateness

- Points are stored by the time they were measured, not when they arrived
- The TSDB accepts points in order within \~1 h (a small per-series buffer merged when the block is cut); older points go to out-of-order blocks; a retry duplicate (same series, same timestamp) is dropped
- The Compactor builds rollups only after the late window has passed, merging the out-of-order blocks first
- Alerts evaluate a window ending at E only once every partition is consumed up to Kafka append time E + 15 s (append time, so a skewed clock can't move it). A lagging partition makes rules wait, with no transitions, and pages on consumer lag; on catch-up skipped steps run in order, "for" timers in window time
- Ingestion refuses timestamps > \~10 min in the future or older than retention in the 202 response; a host clock behind by > 15 s raises a clock-skew alert

**When things fail:** an agent offline for hours sends a backlog → accepted into out-of-order blocks; the next compaction rebuilds the rollups for those hours

**Trade-off:** I chose to make every rule wait for the watermark because it's one simple rule and never fires or resolves on partial data; 15 s keeps the budget under a minute. Firing monotone rules (max, count) early on partial data also works and is better when lagging partitions are common; I'd switch if lag pages showed rules waiting often.

**In the interview:** "I store points by the time they were measured, not when they arrived. The TSDB accepts points up to about an hour late, older ones go to out-of-order blocks, and a retry duplicate with the same series and timestamp is dropped. For alerts, a window ending at E is evaluated only once every partition is consumed up to Kafka append time E plus 15 seconds; append time, so a skewed host clock can't move it. If a partition lags, rules wait with no transitions and we page on consumer lag; on catch-up the skipped steps run in order. An agent offline for hours lands in out-of-order blocks and the next compaction rebuilds those rollups. I chose waiting for the watermark over firing max or count rules early because it never acts on partial data; I'd switch if rules waited often. Here I'd do the math: 15 seconds of wait inside the one-minute budget still leaves room for the 10-second interval and about 5 seconds to notify."

### Step 6 · DD6 Notifications: outbox rows, claim → send → mark

![Step 6 · DD6 Notifications: outbox rows, claim → send → mark](diagrams/step-6.png)

#### DD6 · Notifications without spam

**Problem:** 500 failing hosts would mean 500 pages; providers can be down; a crash mid-send must neither lose nor repeat a page

**Changed:** alert_state rows in Rule DB act as the outbox; a Notifier polls, claims → sends → marks

- Every state change (firing / resolved) is written with notified_at NULL in the same row (DD4): one write
- Notifiers poll for rows with notified_at NULL and claim one with a conditional UPDATE (claimed_at empty or > \~30 s old) that sets claimed_at = now as its token and notes last_change
- It sends every event between notified_event and the current state, in order: a firing that resolved before any send still pages, then resolves; a new episode first resolves the old one
- Each send has an idempotency key (PagerDuty dedup_key = rule + labels + episode + event). The mark runs only if claimed_at = my token: it sets notified_event, clears claimed_at, sets notified_at only if last_change = :claimed (else claimable at once). Crash before the mark → claim ages out; another Notifier resends (PagerDuty dedups; email may repeat)
- Grouping: a rule's first alert goes out at once; more within \~30 s are batched ("api p99 high on 47 hosts")
- Reminders, silences, per-channel rate limits, fallbacks; all from Rule DB

**When things fail:** a Notifier dies or a provider is down → rows stay unsent and the next poll picks them up; evaluation never waits on providers

**Trade-off:** I chose the alert_state row as the outbox because state change and "to send" are one write with no extra queue, and a few hundred notifications a minute is light for Postgres. A notification_log (one row per event, same transaction) is better if every event must be kept as its own row; I'd switch if the catch-up rule grew or polling loaded Rule DB.

**In the interview:** "I don't add a queue: the alert_state row is the outbox. Every firing or resolved change is written with notified_at empty in the same row, so state and 'to send' are one write. Notifiers claim a row with a conditional UPDATE that sets claimed_at as a token, if it's empty or older than about 30 seconds. The Notifier sends every event since notified_event in order, so an alert that fired and resolved before any send still pages, then resolves. Each send carries PagerDuty's dedup_key of rule, labels, episode and event, and the mark only succeeds if claimed_at is still my token. If it crashes before the mark, the claim ages out and another Notifier resends; PagerDuty dedups, email may repeat. For 500 failing hosts, the first alert goes at once and the rest within 30 seconds are batched. I'd switch to a notification log if polling loaded Rule DB. Here I'd do the math: a few hundred notifications a minute is a few a second, light for Postgres."
