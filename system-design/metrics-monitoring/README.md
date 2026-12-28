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

- POST /v1/metrics (batched, compressed) [{name, type, labels {service, host, …}, timestamp, value}] → 202 once Kafka has stored the batch, listing any refused points (DD1); 429 when the tenant is over its point rate (agents push)
- GET /v1/query?q=&start=&end=&step= → series [{labels, points}], e.g. p99 latency by region: histogram_quantile(0.99, sum by (region, le) (rate(latency_bucket[5m])))
- POST /v1/alerts {name, query, condition "> 500", for "5m", severity, channel_ids} → alert_id
- POST /v1/channels {type: email | slack | pagerduty, target} → channel_id

**Below the line**

- PUT /v1/dashboards/{id} (saved queries + layout) · POST /v1/silences {matchers, until}

Auth: API keys for agents; user session for the UI

### Entities

**Core**

- **series**: series_id PK (hash of tenant_id + metric name + sorted labels), tenant_id, name, type (counter / gauge / histogram), labels
- **point**: (series_id, timestamp) → value, stored compressed in TSDB chunks
- **alert_rule**: rule_id PK, owner_id FK, query, condition, for_duration, severity, channel_ids
- **alert_state**: (rule_id, label set) PK, state (ok / pending / firing / resolved), pending_since, incident_id (DD4)
- **channel**: channel_id PK, type, target

**Used by the deep dives**

- **label index** (in the TSDB): label=value → series_ids
- **rollup**: (series_id, resolution 5 min / 1 h, bucket_start) → min, max, sum, count, last, increase (counters and histogram buckets)
- **silence**: silence_id PK, matchers, until, created_by
- **notification** (DD4, same DB): (rule_id, label set, episode, event: firing / resolved) PK, incident_id, sent_at (empty = still to send)
- **evaluator shard** (DD4): lease epoch, evaluated-through window end

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · ingest:** an agent on each server pushes metrics to the Ingestion service, which writes the points into one time-series DB

**Core 2 · dashboards:** the UI sends queries (filters, aggregations, time range) through the API service to the Query service, which runs them on the DB

**Core 3 · alert rules:** users save rules through the API service into Rule DB

**Core 4 · notify:** the Alert evaluator runs every rule's query once a minute through the Query service; when one fires, it sends email / Slack / PagerDuty to the rule's channels (from Rule DB)

**Why start here:** the shortest path that covers all four core requirements; make it clear first, then fix problems one at a time

**Problems:**

1. 5M points/s is far beyond one DB; a slow DB or a burst means dropped points
2. \~430B points/day: a general-purpose DB stores each point in 50+ bytes, and points arrive late or out of order
3. A 4-week dashboard scans billions of points
4. \~100k rules once a minute on one evaluator: slow and a single point of failure; it can fire on a window that is still missing points, failing hosts flood people with pages, and a crash mid-send can lose one

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Ingest 5M points/s: add Kafka

![Step 1 · DD1 Ingest 5M points/s: add Kafka](diagrams/step-1.png)

#### DD1 · Ingesting 5M points per second

**Problem:** 500k servers × \~10 points/s, with bursts after deploys or network recovery; the database must never be the reason points are dropped

**Added:** Kafka between ingestion and storage; per-tenant rate limits in Ingestion, series limits in the TSDB shards

- Agents batch \~5 s of points, compress, retry (disk buffer)
- Ingestion checks the API key, validates, rate-limits per tenant, produces to Kafka, answers 202 once in-sync replicas have it (acks=all, RF 3 across zones)
- Partitioned by series_id (hash of tenant_id + name + sorted labels), so each series stays in order
- Cardinality (a user_id label → millions of series): Ingestion is stateless and can't tell a new series from an old one, but each TSDB shard knows every series it holds. So each shard enforces its share of the tenant's active-series limit and drops points of series over it, counted in a refused-series metric the tenant sees
- Ingestion refuses timestamps more than \~10 min in the future or older than retention, listed in the 202 response

**Size:** \~250 MB/s (5M × \~50 bytes) → a few hundred partitions; 24 h retained ≈ 21.6 TB, \~65 TB with RF 3

**When things fail:**

- TSDB slow or down → points wait in Kafka; dashboards and alerts lag (DD4), nothing is lost
- Kafka unavailable → agents buffer on disk and retry

**Trade-off:** I chose Kafka plus series limits in the TSDB shards because the shards already track every series (no extra store) and Kafka replays after any crash. A shared series guard (Bloom filters + Redis) is better when tenants must be refused inside the 202 or exactly at the global cap; I'd switch if post-ack drops caused support tickets.

**In the interview:** "I put Kafka between Ingestion and the TSDB so a slow database or a burst never drops points. Ingestion validates, rate-limits per tenant and answers 202 once three replicas across zones have the batch, and partitions are keyed by series_id so each series stays in order. If the TSDB is slow, points wait in Kafka and dashboards lag; if Kafka is down, agents buffer on disk and retry. The hard case is cardinality, like a user_id label creating millions of series: each TSDB shard caps its share of the tenant's active series and counts what it drops in a metric. I chose that over a shared Bloom filter and Redis guard because the shards already track every series; I'd switch if post-ack drops caused tickets. Here I'd do the math: 5M points a second at about 50 bytes is 250 MB a second, a few hundred partitions, and 24 hours is about 65 TB with three replicas."

### Step 2 · DD2 Storage: sharded TSDB, blocks in S3

![Step 2 · DD2 Storage: sharded TSDB, blocks in S3](diagrams/step-2.png)

#### DD2 · Time-series storage and late points

**Problem:** \~430B points/day and \~50M active series; a general-purpose database can't store them cheaply or scan them fast; points arrive late, out of order or twice

**Added:** a sharded time-series DB (the Prometheus TSDB design, as in Mimir or Thanos) with blocks in S3; the Query service becomes a Querier that fans out

- Sharded by series_id; each shard keeps the last \~2 h in memory (the head block) with a write-ahead log. Replicated 3×: three shards consume the same partition; one replica uploads each block (deterministic key, If-None-Match, so a race is harmless); queries merge replicas
- Compression (Gorilla): delta-of-delta timestamps, XOR'd values → \~1.5 bytes per point instead of 16; every 2 h the head becomes an immutable block in S3
- Inverted label index: label=value → series_ids, so {service="api", region="us"} needs no scan. The Querier asks all shards and merges; blocks older than 2 h come from S3. Raw data kept 15 days (rollups for longer, DD3)
- Late data: points are stored by the time they were measured, not when they arrived. A shard accepts points in order within \~1 h (a small per-series buffer merged when the block is cut); older points go to out-of-order blocks; a retry duplicate (same series, same timestamp) is dropped

**Size:** \~50M series × \~3 KB ≈ 150 GB of head → \~20 shards of \~7.5 GB, × 3 replicas = 60 nodes; \~650 GB/day compressed

**When things fail:**

- A replica dies → the other two answer; the replacement replays the WAL / Kafka; everything older than 2 h is safe in S3
- An agent offline for hours sends a backlog → it lands in out-of-order blocks, and the next compaction rebuilds those rollups (DD3)

**Trade-off:** I chose a Prometheus-style TSDB because Gorilla compression gives \~1.5 bytes a point (\~30× less than Postgres or Cassandra rows), the label index avoids scans, and S3 blocks make history cheap. Cassandra with my own chunking (what M3 did) also works and is better for multi-region writes; I'd switch if we needed multi-region active writes.

**In the interview:** "I use a Prometheus-style TSDB, sharded by series_id and replicated three times: three shards consume the same partition, each keeps the last two hours in memory with a write-ahead log, and every two hours the head becomes an immutable block in S3. One replica uploads it with a deterministic key, so a race is harmless. An inverted label index maps label values to series_ids, so filters need no scan. Points are stored by measured time: up to about an hour late they merge in order, older ones go to out-of-order blocks, and a retry duplicate is dropped. If a replica dies, the other two answer and the replacement replays Kafka. I chose this over Cassandra with my own chunking because Gorilla compression gets about 1.5 bytes a point; I'd switch for multi-region active writes. Here I'd do the math: 50M series at about 3 KB is 150 GB of head, about 20 shards, 60 nodes with replicas, and 430B points at 1.5 bytes is about 650 GB a day."

### Step 3 · DD3 Fast queries: read S3 and rollups

![Step 3 · DD3 Fast queries: read S3 and rollups](diagrams/step-3.png)

#### DD3 · Fast queries over weeks

**Problem:** "p99 latency by region over 4 weeks" touches billions of raw points

**Added:** rollups written by the TSDB shards themselves (no separate compactor); the Querier reads S3 blocks

- The Querier reads S3 blocks directly, with index and chunk caches, so data older than 2 h is a normal read
- The replica that uploads a shard's blocks also compacts them once the \~1 h late window has passed: it merges small and out-of-order blocks and writes 5-minute and 1-hour rollups per series (min, max, sum, count, last; for counters and histogram buckets also the reset-adjusted increase, so rate() works on rollups). Each series lives on one shard, so no other service is needed
- Resolution follows the range: < 1 day raw, < 1 week 5-minute, longer 1-hour → a 4-week chart reads \~670 points per series instead of \~240k
- Percentiles: latency is sent as histogram buckets, so p99 by region = histogram_quantile over summed bucket rates (averaging per-host p99s would be wrong)

**Size:** 5-minute rollups for 90 days + 1-hour rollups for 2 years: 50M series × \~43k buckets (25,920 + 17,520) × \~48 B (6 values × 8 B) ≈ 100 TB raw, \~20 to 50 TB in S3 assuming 2 to 5× compression

**When things fail:**

- A slow shard → retried on another replica, then partial results marked as partial
- A compacting replica dies → another replica redoes the same block range; rollup keys are deterministic, so a rerun overwrites with the same result

**Trade-off:** I chose 5-minute and 1-hour rollups because a 1-minute rollup at a 10 s interval holds only 6 points and saves nothing. Querying raw blocks with more Querier fan-out also works and is better when ranges rarely exceed a day; I'd switch if rollups were mostly unread. A separate compactor service is better once compaction slows ingest on the shards.

**If there's time:** cache finished time buckets of popular dashboard queries (outside the \~1 h late window) in the API service

**In the interview:** "For long ranges the Querier reads S3 blocks directly. I add no new service: the replica that uploads a shard's blocks also compacts them once the one-hour late window has passed, merging out-of-order blocks and writing 5-minute and 1-hour rollups per series, including the reset-adjusted increase for counters, so rate still works. Each series lives on one shard, so that's all local. Resolution follows the range: under a day raw, under a week 5-minute, longer 1-hour. Percentiles come from histogram buckets, because averaging per-host p99s would be wrong. A slow shard is retried on another replica, then the result is marked partial. I chose rollups over more fan-out on raw blocks because a 4-week chart would scan billions of points; I'd switch if ranges rarely passed a day. Here I'd do the math: a 4-week chart at 10 seconds is about 240k points per series, at 1 hour about 670, and the rollups are about 100 TB raw, 20 to 50 TB compressed in S3."

### Step 4 · DD4 Reliable alerting in < 1 minute

![Step 4 · DD4 Reliable alerting in < 1 minute](diagrams/step-4.png)

#### DD4 · Reliable alerts and notifications within a minute

**Problem:** \~100k rules such as "p99 > 500 ms for 5 min" must fire within a minute once the condition holds, never on a window still missing points; a crashed evaluator must neither miss nor double-send; 500 failing hosts must not mean 500 pages

**Added:** sharded Alert evaluators, each shard with a leader and a hot standby; alert state in Rule DB, with a small notification table as the outbox; a notify loop inside the evaluators

- **Leader per shard:** rules are split into \~50 shards by rule_id; each has a leader (lease) and a standby that takes over in \~10 s. Only the leader writes alert_state, with compare-and-set on its lease epoch (a deposed leader's write fails), plus the shard's evaluated-through window end. Each rule runs every 10 s (\~10k evaluations/s), batched \~100 rules per Querier request: \~100 requests/s, each fanned out to all shards and answered from the heads in memory
- **State machine:** per (rule, label set): OK → PENDING (pending_since saved) → FIRING once it held for the "for" time → RESOLVED. pending_since identifies the episode, so a failover neither restarts the timer nor sends twice
- **Watermark:** a window ending at E is evaluated only once every partition is consumed up to Kafka append time E + 15 s (append time, so a skewed clock can't move it): at least one of its 3 replicas is past that point, and the Querier reads only replicas that are. A lagging partition makes rules wait, with no transitions, and pages on consumer lag; on catch-up skipped steps run in order, "for" timers in window time
- **Outbox notify:** when an alert starts firing, or a firing one resolves, the same transaction that updates alert_state inserts one notification row, so a long provider outage can't overwrite an unsent event (pending → ok inserts nothing). The shard leader's notify loop, separate from evaluation, sends unsent rows in order (a firing that resolved before any send still pages, then resolves), then sets sent_at with the same lease-epoch check; only the leader sends, so no claim is needed
- **Grouping and silences:** the notify loop takes all of a rule's unsent rows together and sends them as one message ("api p99 high on 47 hosts"): the first group at once, then at most one message per rule per \~15 s, so 500 hosts firing in one evaluation is one page. All of a rule's alerts that fire together share one incident_id (a new one only when the rule has nothing firing and no unsent row), which is the PagerDuty dedup_key for both trigger and resolve. The resolve goes out only when the rule's last firing alert has resolved, so one healthy host can't close a page the other 46 still need. A group's rows are marked in one transaction, so a resend lands on the same incident. A silence holds back only new pages: a silenced firing row stays unsent, and when the silence ends it pages if the alert is still firing, else it and its resolve are marked sent. An incident that has already paged still gets its resolve during a silence, and a silenced alert that never paged doesn't delay it

**Size:** budget ≈ 15 s window lag + seconds of consumer lag + ≤ 10 s interval ≈ 30–35 s, then \~5 s to notify (a later alert of the same rule can also wait up to \~15 s for grouping, so ≤ \~55 s). A few hundred notifications a minute is light for Postgres

**When things fail:** the leader dies → its lease expires and the standby continues from alert_state within \~10 s; a crash before the mark → the new leader resends anything unsent (PagerDuty dedups; email may repeat); a provider is down → rows stay unsent and the next poll retries, and evaluation never waits on providers

**Trade-off:** I chose one leased leader per rule shard because two active evaluators would race on state and double-send, and a \~10 s takeover fits the one-minute budget; a notification table in the same DB as the outbox means no extra queue or notifier service. Active-active evaluators with dedup at notify time are better when failover must be instant; a separate Notifier with its own queue is better once notification volume or provider retries load the evaluators.

**In the interview:** "I split the 100k rules into 50 shards, each with a leased leader and a standby that takes over in 10 seconds. Each rule and label set moves OK, PENDING, FIRING, RESOLVED. Only the leader writes, with a compare-and-set on its lease epoch, and pending_since means a failover neither restarts the timer nor sends twice. A window ending at E waits until every partition is consumed to E plus 15 seconds. Each firing or resolve also inserts a notification row in the same transaction; the notify loop sends unsent rows, then marks them, so a new leader resends anything unmarked. A rule's alerts share one incident key, at most one message per 15 seconds, so 500 failing hosts is one page, resolved when the last recovers. I chose one leader over active-active because two writers would double-send. Here I'd do the math: 100k rules every 10 seconds is 10k evaluations a second, and 15 seconds of lag plus a 10-second interval is about 30 to 35 seconds, then 5 to notify."
