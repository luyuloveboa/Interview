# Telemetry Ingestion · system design, step by step

**Company tags:** `Anthropic`

PDF: [telemetry-ingestion.pdf](telemetry-ingestion.pdf)

> Part 2 · Design: stateless receivers only authenticate, rate-limit per source and append raw batches to a replicated log, so a burst or a slow backend becomes a 429 or log lag, never a silent drop; normalizers apply a versioned, declarative mapping per source type (rename, unit scale, label rename and drop) compiled into an in-memory table, send unknown metrics to a capped quarantine namespace, and enforce label allowlists so cardinality stays bounded; dashboards only see canonical names, a mapping change is a new version that is canaried and can be rolled back, and a fix reaches the past by replaying the raw archive and swapping the affected range in one manifest commit

The canonical store (sharded TSDB, blocks in an object store, rollups, late data, alerting) works as in [Metrics Monitoring](../metrics-monitoring/README.md), the log as in [Distributed Message Queue](../distributed-message-queue/README.md) and per-source quotas as in [Rate Limiter](../rate-limiter/README.md); this design focuses on what differs: many sources with their own names, units and labels, and turning them into one schema that can change safely.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. Sources (services, GPU training hosts, third-party agents) send metrics in their own names, units and labels, by push, or by pull for sources that only expose an endpoint
2. Every point is normalized to one canonical schema (name, base unit, label set) by a mapping per source type that its owners can add and change
3. Users query, chart and alert on canonical metrics across sources, e.g. GPU utilization from two different exporters on one chart
4. A mapping fix can be applied to past data (backfill) without breaking dashboards or alerts

Below the line: log and event storage and search (they share the receivers, the log and the label mapping; only their envelope fields are normalized), traces, alert notification (as in Metrics Monitoring), billing

### Non-functional requirements

- **No silent loss:** a point acked with 202 is durable in the raw log and the 30-day archive, then either stored as canonical data or refused with a reason (unparseable, quarantine or series cap, too late) that is counted per source, shown to its owner and replayable; under overload the system pushes back (429 / 503, agent disk buffers) instead of dropping; one noisy source can't hurt the others
- **Fresh:** a point is queryable \~30 s after it was sent (p99); alerts as in Metrics Monitoring
- **One meaning per series:** a canonical metric has one unit and a fixed label set; mapping changes are versioned, reviewable and reversible
- **Bounded cardinality:** per-metric label allowlists and per-tenant series limits
- **Scale (assumed):** 300k service hosts × 200 series every 10 s = 6M points/s; 25k GPU hosts × 8 GPUs × 40 series every 5 s = 1.6M points/s; third-party agents 2M series every 5 s = 0.4M points/s → 8M points/s on average (\~690B/day), 20M/s at peak; 70M active series; 500 source types; \~200 tenants

### API

- POST /v1/ingest (source key; header: exporter and major version; batch in the source's own format, compressed) → 202 | 429 Retry-After | 503
- PUT /v1/canonical/{name} {type, unit, labels} · GET /v1/unmapped?source_type= → top unmapped metrics by volume
- PUT /v1/mappings/{source_type} {rules} → draft version · POST /v1/mappings/{source_type}/versions/{v}:promote {canary_pct} · :rollback
- POST /v1/backfills {exporter_family, version per source_type, from, to} → backfill_id
- GET /v1/query?q=&start=&end= (canonical names only)

### Entities

- **source**: source_id, tenant, key, exporter families it may send, quota points/s (enforced as compressed bytes/s), priority class (critical / normal / bulk)
- **canonical_metric**: name PK, type (gauge / counter / histogram), base unit (seconds, bytes, ratio 0–1), allowed labels, aliases (old names)
- **mapping_version**: (source_type, version) PK, rules [match name → canonical name, scale and offset, label renames, label drops], state (draft / canary / active / retired), effective ranges [from, to)
- **raw batch**: source_id, source_type (exporter and its major version, from the batch header; the mapping key), received_at, bytes; in the log for 24 h, then in hourly files in the object store for 30 days
- **canonical series / point**: as in Metrics Monitoring; the series id hashes canonical name + canonical labels, which always include the exporter family (source_type without its major version, so an exporter upgrade keeps series ids)
- **backfill**: backfill_id, exporter family, version per source_type, [from, to), state, manifest commit id

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · ingest:** sources push batches to the Ingest API, which parses each source's format

**Core 2 · normalize:** each source type has a converter in the Ingest API's code that renames metrics and labels and converts units, then writes to the TSDB

**Core 3 · query:** dashboards and alerts query canonical names through the Querier

**Core 4 · fix a mapping:** change the converter code and deploy; new points use it

**Why start here:** the simplest thing that meets every functional requirement; then fix the problems one by one

**Problems:**

1. Parsing and writing happen inside the request: a slow TSDB or a burst (a fleet reconnecting) means timeouts and dropped points, and one source sending 100× its usual rate slows everyone
2. Mappings live in code: each new source needs a deploy, a unit mistake goes straight into stored data, unknown metrics are either dropped or passed through with any labels, and one label like request_id adds millions of series
3. A fixed mapping only changes new points: history stays wrong, or a renamed metric breaks every dashboard that used the old name, and the original data is gone, so nothing can be recomputed

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 High-volume ingest with backpressure

![Step 1 · DD1 High-volume ingest with backpressure](diagrams/step-1.png)

#### DD1 · Accept 20M points/s at peak, push back instead of dropping

**Problem:** 8M points/s on average and 20M at peak; the backend must never be the reason a point is lost, and one source's burst must not slow the others

**Changed:** receivers do only cheap work and append the raw batch to a log; normalizing moves behind the log; every source has a quota

- **Agents:** batch \~10 s of points, compress, keep a bounded disk buffer, retry with exponential backoff and jitter, and honor Retry-After. Pull-only sources are read by a scraper pool that pushes the result like any agent
- **Receivers (stateless):** check the source key and that the batch header's exporter family is one the key may send, take the batch's compressed bytes from the source's bucket (429 with Retry-After when empty), and append the raw bytes tagged with source_id, the header's source_type and received_at. They answer 202 once the log has replicated the batch. They don't parse the body, so each batch costs a few microseconds of CPU. Normalizers count the actual points per source and tighten the bucket of a source whose points exceed its quota
- **Log:** partitioned by source_id + host hash, so one host's points stay in order and a large source spreads across partitions. Three topics by priority class; each class gets its own consumer group and a reserved share of normalizer capacity, so a third-party backlog never delays GPU health or SLO metrics
- **Overload:** each receiver caps in-flight bytes per class; when the log is slow, bulk is refused first with 503, then normal, critical last. Failing fast moves the waiting into agents' disk buffers, where it costs us nothing
- **Behind the log:** normalizers are consumers, autoscaled on lag; a slow TSDB only grows the lag. A second consumer writes the raw batches to hourly files in the object store, partitioned by source_type and hour, for replay (DD3); a batch that fails to parse goes to a dead-letter prefix there and is counted per source

**Size:** \~335k agents and scrapers every 10 s ≈ 33.5k requests/s, \~240 points each; at \~20 bytes per compressed raw point that is 160 MB/s on average and 400 MB/s at peak → 256 partitions at under 2 MB/s each. Log: 160 MB/s × 86,400 s ≈ 13.8 TB/day, × 3 replicas ≈ 41 TB; raw archive 30 days ≈ 415 TB. Normalizers at \~100k points/s per core: 80 cores on average, 200 at peak; run 240

**When things fail:** log unavailable → receivers answer 503 and agents buffer (100 MB holds \~21 h for a GPU host, \~3 days for a service host); normalizers down for 1 h → 28.8B points wait in the log, and 240 cores minus the live 8M/s leaves 16M/s to catch up in \~30 min, and points by then older than the TSDB's 1 h late window go to the late-data block writer (DD3) instead of the live path; one source floods after a bad deploy → its bucket returns 429 and nobody else notices

**Trade-off:** I chose to log raw batches before normalizing because a mapping bug can then be replayed and backfills have the original data (DD3), and receivers stay trivially cheap. Normalizing in the receiver saves one hop and the raw copy (\~415 TB); I'd switch only if mappings had become stable and the raw storage cost mattered more than the ability to recompute.

**In the interview:** "Receivers do only cheap work: check the source key, take the batch's compressed bytes from that source's token bucket, and append the raw batch to a replicated log. They never parse the body, and normalizers sit behind the log, so a slow TSDB just grows lag. The log has three topics by priority class with reserved normalizer capacity, so a third-party backlog never delays GPU health metrics. Under overload, receivers refuse bulk first with 503, then normal, critical last, and agents wait in their disk buffers. A flooding source just gets 429. I chose logging raw batches before normalizing over normalizing in the receiver because a mapping bug can be replayed from the original data; I'd switch only once mappings were stable. Here I'd do the math: 8M points a second at about 20 bytes is 160 MB a second, 400 at peak, so 256 partitions; at 100k points per core, 240 normalizer cores catch up an hour outage in about 30 minutes."

### Step 2 · DD2 Versioned mapping registry, units and cardinality

![Step 2 · DD2 Versioned mapping registry, units and cardinality](diagrams/step-2.png)

#### DD2 · One canonical schema from 500 source types

**Problem:** source A sends gpu_util in percent with label host; source B sends gpu_utilization as a 0–1 ratio with label instance = "node17:9400". Both must become one metric with one unit, without a code deploy per source, and a stray label must not explode the series count

**Changed:** a registry holds a canonical catalog and declarative mapping versions; normalizers load a compiled bundle and apply it per point; unmapped metrics go to quarantine

- **Canonical catalog:** each metric has a type, a base unit and an allowlist of labels, e.g. gpu.utilization, gauge, ratio, labels {cluster, host, gpu, job}. Every canonical series also carries the exporter family label, so two exporters on the same GPU never overwrite each other and a chart can pick one or compare them
- **Mapping rules:** only a fixed set of operations: match a source metric name (exact or prefix), set the canonical name, multiply by a scale and add an offset, rename labels, rewrite a label value with a regex, drop a label. Source A: gpu_util → gpu.utilization, × 0.01, host → host. Source B: gpu_utilization → gpu.utilization, × 1, instance → host with the port removed. A histogram's bucket bounds are scaled with its values (ms → s); a counter takes a scale but never an offset
- **Compile and load:** the registry compiles every version that has an effective range into one immutable bundle (hash map from (source_type, version, metric name) to rule, plus a prefix trie); normalizers poll and swap it atomically. The batch header gives source_type, so major versions 2 and 3 under one key each get their own rules; the point's timestamp picks the version (DD3); resolved lookups are cached, so steady state is one map read
- **Validate before publish:** the validator runs the draft on a sample of the last hour of raw data: the target unit's range must hold (a ratio stays in 0–1), every source label must be renamed, kept or dropped explicitly, and dropping a label must not merge two series into one; failures block the version
- **Unknown metrics:** no rule → written as unmapped.{source_type}.{name} with the source's labels into a quarantine namespace: queryable, 7-day retention, at most 2k series per (tenant, source_type) and 20k per tenant, so one tenant's flood never fills another tenant's share. GET /v1/unmapped ranks them by volume so owners map the ones that matter. A label the mapping doesn't know on a mapped metric (e.g. added by an exporter minor release) is left off the canonical series and counted per (source, label) in the same report, so dashboards keep working; if leaving it off would merge two series within a batch (one host's points are in one batch), only those points go to quarantine and the owner is alerted, until the next mapping version renames, keeps or drops the label
- **Cardinality:** the allowlist means a request_id label never reaches the TSDB. Value explosions of an allowed label (autoscaled hosts, many jobs) are caught as in Metrics Monitoring: a new-series rate cap in each normalizer and an active-series limit per tenant in the TSDB, with refused series counted

**Size:** 20M points/s at peak at \~100k points/s per core = 200 cores, the same normalizers as DD1 (a parse, one map read and a multiply per point). Bundle: 500 source types × \~400 rules ≈ 200k rules × \~200 bytes ≈ 40 MB per version; a source_type keeps every version that still has an effective range in the last 30 days, \~2 on average, so \~80 MB in each normalizer's memory. Canonical storage at \~1.5 bytes per point ≈ 1 TB/day; quarantine at most 200 tenants × 20k = 4M series

**When things fail:** registry down → normalizers keep the last bundle and ingest continues; a wrong scale slips through (values 100× too large) → normalizers count out-of-range points per rule and alert the owner, and the fix is a rollback plus a backfill (DD3); a source suddenly sends 1,000 new metric names → quarantine caps its tenant's share of that source type at 2k series, and other tenants of that source type are unaffected

**Trade-off:** I chose declarative rules over per-source scripts because they run at \~100k points/s per core, can be validated on real samples before publish and are easy to roll back. Sandboxed functions are more flexible (derived metrics, parsing odd formats); I'd allow them only for the few sources that need them, behind the same validation and canary.

**In the interview:** "A registry holds canonical metrics, each with a type, a base unit and a label allowlist, plus a declarative mapping version per source type. So percent gpu_util gets times 0.01 and instance becomes host with the port removed, and both exporters land on gpu.utilization, kept apart by the exporter family label. The registry compiles every live version into one in-memory bundle that normalizers swap atomically, and a validator runs each draft on a sample of the last hour of raw data, checking unit ranges and merged series. A metric with no rule goes to a quarantine namespace, capped at 2k series per tenant and source type, so one flood can't hurt other tenants. I chose declarative rules over per-source scripts because they're fast, testable and easy to roll back; I'd allow sandboxed functions only for the few odd sources. Here I'd do the math: 200k rules at 200 bytes is about 40 MB a version, about 80 MB in memory."

### Step 3 · DD3 Change a mapping without breaking dashboards, and backfill

![Step 3 · DD3 Change a mapping without breaking dashboards, and backfill](diagrams/step-3.png)

#### DD3 · Mappings change safely, and fixes reach the past

**Problem:** source B was mapped as percent for a week, so its GPU utilization is 100× too small; or a canonical metric is renamed. Fixing new points alone leaves a broken week in every chart, and a rename breaks every dashboard and alert that used the old name

**Changed:** versions roll out through a canary; canonical names and units never change in place; a backfill replays raw data with the new version and swaps the range atomically

- **Dashboards see canonical names only:** a new mapping version that keeps the canonical name, unit and labels changes nothing for them, because the version is not a label and series ids stay the same
- **Rollout:** a new version first runs on 5% of the source's partitions next to the active one, writing to a shadow namespace; the diff report compares series counts and value ranges with the active version. Promote starts a range [T, open) for the whole source type, T a few minutes after the next bundle poll; the bundle holds each source_type's list of effective ranges (from, to → version) for the last 30 days, and each point uses the version whose range holds its timestamp, so T is a clean boundary whichever normalizer handles it, and a point that arrives days late from an agent's buffer still gets the version of its own time, even after two quick promotes. Rollback maps the bad range [T, now) back to the old version within one bundle poll (\~30 s), so late points use the old version; points already written in it are fixed by a backfill
- **Renames and unit changes:** a canonical metric's unit never changes; a new unit means a new metric. A rename adds the new name and keeps the old one as an alias: the Querier expands either name into the union of the new name and its aliases, so pre-rename history stays on the chart, and a lint lists dashboards and alerts still using aliases until they are migrated; the alias stays as long as data under the old name is retained
- **Backfill:** scoped to an exporter family (series carry the family label): it picks a version per source_type in the family and first records [from, T) → that version in the effective ranges, so late points in the range (agents buffer up to \~3 days) are normalized live with it. Workers start at time R ≥ T + 1 h (the late window), so from then on every point in [from, T) lands in late-data blocks tagged with their write time. They replay the family's archive files received from `from` until the commit, keep points stamped in [from, T) and write new blocks. One manifest commit adds those blocks, tagged with the backfill_id, and a tombstone for family = B over [from, T); the Querier hides tombstoned data except the backfill's blocks and late blocks written after R. The Compactor later rewrites old blocks and rollups, and the query cache for the range is dropped
- **If asked, the fence:** R also waits until every normalizer has loaded the new bundle and flushed, and the late-data writer has sealed its open block; a point both written after R and replayed is identical in both copies and dedupes by series and timestamp, so each point shows its old or new value, never both
- **Isolation:** backfills write blocks directly instead of going through the live log, run on their own worker pool and never page (old data doesn't fire alerts, as in Metrics Monitoring)

**Size:** source B is half the GPU fleet, 0.8M points/s; a 7-day fix = 0.8M × 604,800 s ≈ 484B points, \~9.7 TB of raw data at 20 bytes per point. A backfill pool of 100 cores at 10M points/s needs \~13.4 h for the range; waiting until R ≥ T + 1 h adds an hour, and files received after T up to the commit (\~15.7 h) add \~9% of points that are parsed and skipped, so \~14.7 h of work and \~15.7 h from T to the commit. Backfills reach back at most 30 days, the raw archive's retention

**When things fail:** a backfill worker dies → its unfinished blocks are never in the manifest, so a retry starts the range again and readers saw nothing; the new version turns out wrong too → don't commit, or commit another backfill with the next version over the same range, since raw data is unchanged; a canary breaks values → only the shadow namespace saw them

**Trade-off:** I chose storing canonical points and replaying raw data for fixes because queries stay as fast as a plain TSDB with no per-source logic. Mapping raw points at query time makes fixes instant but every query pays the conversion; I'd switch for low-volume third-party sources whose mappings change often.

**In the interview:** "Dashboards only see canonical names, so a new mapping version that keeps the name, unit and labels is invisible to them. A new version canaries on 5% of partitions into a shadow namespace; promote starts an effective range at a time T, and each point uses the version whose range holds its own timestamp, so late points get the right one. Rollback maps the bad range back within one bundle poll. A rename keeps the old name as a query-time alias. To fix the past, I replay the raw archive with the new version into new blocks and swap the range in with one manifest commit plus a tombstone; a crashed backfill never commits, so readers see nothing. I chose replay over mapping raw points at query time because queries stay fast; I'd switch for low-volume sources whose mappings change often. Here I'd do the math: a 7 day fix for 0.8M points a second is about 484B points, about 13 hours on 100 cores at 10M a second."
