# Telemetry Ingestion · system design, step by step

**Company tags:** `Anthropic`

PDF: [telemetry-ingestion.pdf](telemetry-ingestion.pdf)

> Part 2 · Design: stateless receivers only authenticate, rate-limit per source and append raw batches to a replicated log, so a burst or a slow backend becomes a 429 or log lag, never a silent drop; normalizers apply a versioned, declarative mapping per source type compiled into an in-memory table, send unknown metrics to a capped quarantine namespace in the TSDB, and enforce label allowlists so cardinality stays bounded; dashboards only see canonical names, a mapping change is a new validated version that can be rolled back, and a fix reaches the past by replaying the raw archive and swapping the affected range in one manifest commit

The canonical store (sharded TSDB, blocks in an object store, rollups, late data, alerting) works as in [Metrics Monitoring](../metrics-monitoring/README.md), the log as in [Distributed Message Queue](../distributed-message-queue/README.md) and per-source quotas as in [Rate Limiter](../rate-limiter/README.md); this design focuses on what differs: many sources with their own names, units and labels, and turning them into one schema that can change safely.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. Sources (services, GPU training hosts, third-party agents) push metrics in their own names, units and labels
2. Every point is normalized to one canonical schema (name, base unit, label set) by a mapping per source type that its owners can add and change
3. Users query, chart and alert on canonical metrics across sources, e.g. GPU utilization from two different exporters on one chart
4. A mapping fix can be applied to past data (backfill) without breaking dashboards or alerts

Below the line: pull-only sources (an agent next to them scrapes and pushes), log and event storage, traces, alert notification (as in Metrics Monitoring), billing

### Non-functional requirements

- **No silent loss:** a point acked with 202 is durable in the raw log and the 30-day archive, then either stored as canonical data or refused with a reason (unparseable, quarantine or series cap, too late) that is counted per source, shown to its owner and replayable; under overload the system pushes back (429 / 503, agent disk buffers) instead of dropping; one noisy source can't hurt the others
- **Fresh:** a point is queryable \~30 s after it was sent (p99); alerts as in Metrics Monitoring
- **One meaning per series:** a canonical metric has one unit and a fixed label set; mapping changes are versioned, reviewable and reversible
- **Bounded cardinality:** per-metric label allowlists and per-tenant series limits
- **Scale (assumed):** 300k service hosts × 200 series every 10 s = 6M points/s; 25k GPU hosts × 8 GPUs × 40 series every 5 s = 1.6M points/s; third-party agents (\~10k) 2M series every 5 s = 0.4M points/s → 8M points/s on average (\~690B/day), 20M/s at peak; 70M active series; 500 source types; \~200 tenants

### API

- POST /v1/ingest (source key; header: exporter and major version, host id; batch in the source's own format, compressed) → 202 | 429 Retry-After | 503
- PUT /v1/mappings/{source_type} {rules, new canonical metrics it targets (type, unit, labels, aliases)} → draft version · POST /v1/mappings/{source_type}/versions/{v}:promote · :rollback (promote also adds the new canonical metrics to the catalog)
- POST /v1/backfills {exporter_family, version per source_type, from, to} → backfill_id
- GET /v1/query?q=&start=&end= (canonical names, plus the unmapped.* quarantine namespace)

Below the line: a ranked report of unmapped metrics (owners query the quarantine namespace instead), catalog admin beyond adding metrics

### Entities

- **source**: source_id, tenant, key, exporter families it may send, quota points/s (enforced as compressed bytes/s)
- **canonical_metric**: name PK, type (gauge / counter / histogram), base unit (seconds, bytes, ratio 0–1), allowed labels, aliases (old names)
- **mapping_version**: (source_type, version) PK, rules [match name → canonical name, scale and offset, label renames (with an optional trim, e.g. cut the port), label drops], new canonical metrics it declares (added to the catalog on promote), state (draft / active / retired), effective ranges [from, to)
- **raw batch**: source_id, source_type (exporter and its major version, from the batch header; the mapping key), host (from the header), received_at, bytes; in the log for 24 h, then in hourly files in the object store for 30 days
- **canonical series / point**: as in Metrics Monitoring; the series id hashes canonical name + canonical labels, which always include the exporter family (source_type without its major version, so an exporter upgrade keeps series ids)
- **backfill**: backfill_id, exporter family, version per source_type, [from, to), R (replay start, DD3), state

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · ingest:** sources push batches to the Ingest API, which parses each source's format

**Core 2 · normalize:** each source type has a converter in the Ingest API's code that renames metrics and labels and converts units, then writes to the TSDB

**Core 3 · query:** dashboards and alerts query canonical names through the Querier

**Core 4 · fix a mapping:** change the converter code and deploy; new points use it

**Why start here:** the simplest design that covers the core flows; then fix the problems one by one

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

- **Agents:** batch \~10 s of points, compress, keep a bounded disk buffer, retry with exponential backoff and jitter, and honor Retry-After; a resent batch the log already had (a lost 202) is harmless, since the TSDB keeps one value per (series, timestamp)
- **Receivers (stateless):** check the source key and that the header's exporter family is one the key may send, take the batch's compressed bytes from the source's token bucket (429 with Retry-After when empty), and append the raw bytes tagged with source_id, source_type, host and received_at. They answer 202 once the log has replicated the batch, and never parse the body, so a batch costs a few microseconds of CPU. Normalizers count actual points per source and tighten the bucket of a source over its quota. When the log is slow, receivers cap in-flight bytes and answer 503, which moves the waiting into agents' disk buffers
- **Log:** one topic partitioned by source_id + host hash, so one host's points stay in order and a large source spreads across partitions
- **Behind the log:** normalizers are consumers, autoscaled on lag; a slow TSDB only grows the lag. A second consumer writes the raw batches to hourly files in the object store, by source_type and hour, for replay (DD3); a batch that fails to parse goes to a dead-letter prefix there and is counted per source

**Size:** \~335k agents (300k service, 25k GPU, \~10k third-party) every 10 s ≈ 33.5k requests/s, \~240 points each; at \~20 bytes per compressed raw point that is 160 MB/s on average and 400 MB/s at peak → 256 partitions at under 2 MB/s each. Log: 160 MB/s × 86,400 s ≈ 13.8 TB/day, × 3 replicas ≈ 41 TB; raw archive 30 days ≈ 415 TB. Normalizers at \~100k points/s per core: 80 cores on average, 200 at peak; run 240

**When things fail:** log unavailable → receivers answer 503 and agents buffer (100 MB holds \~21 h for a GPU host, \~3 days for a service host); normalizers down for 1 h → 28.8B points wait in the log, and 240 cores minus the live 8M/s leaves 16M/s to catch up in \~30 min; points by then older than the TSDB's 1 h late window go to the late-data block writer instead of the live path; one source floods after a bad deploy → its bucket returns 429 and nobody else notices

**Trade-off:** I chose to log raw batches before normalizing because a mapping bug can then be replayed and backfills have the original data (DD3), and receivers stay trivially cheap. Normalizing in the receiver saves one hop and the raw copy (\~415 TB); I'd switch only if mappings had become stable and the raw storage cost mattered more than the ability to recompute.

**In the interview:** "Receivers do only cheap work: check the source key, take the batch's compressed bytes from that source's token bucket, and append the raw batch to a replicated log. They never parse the body, and normalizers sit behind the log, so a slow TSDB just grows lag. A flooding source gets 429 from its own bucket, and when the log itself is slow, receivers answer 503 and agents wait in their disk buffers. A second consumer archives raw batches hourly to the object store for replay. I chose logging raw batches before normalizing over normalizing in the receiver because a mapping bug can be replayed from the original data; I'd switch only once mappings were stable and the 415 TB archive cost mattered more. Here I'd do the math: 8M points a second at about 20 bytes is 160 MB a second, 400 at peak, so 256 partitions; at 100k points per core, 240 normalizer cores catch up an hour outage in about 30 minutes."

### Step 2 · DD2 Versioned mapping registry, units and cardinality

![Step 2 · DD2 Versioned mapping registry, units and cardinality](diagrams/step-2.png)

#### DD2 · One canonical schema from 500 source types

**Problem:** source A sends gpu_util in percent with label host; source B sends gpu_utilization as a 0–1 ratio with label instance = "node17:9400". Both must become one metric with one unit, without a code deploy per source, and a stray label must not explode the series count

**Changed:** a registry holds a canonical catalog and declarative mapping versions; normalizers load a compiled bundle and apply it per point; unmapped metrics go to a quarantine namespace in the TSDB

- **Canonical catalog and rules:** the catalog grows only through a promoted mapping version that declares the metrics it targets; each metric has a type, a base unit and a label allowlist, e.g. gpu.utilization, gauge, ratio, labels {cluster, host, gpu, job}, plus the exporter family label, so two exporters on one GPU never overwrite each other. Rules are a fixed set of operations: match a name, set the canonical name, scale and offset, rename, trim (e.g. cut the port) or drop labels. Source A: gpu_util → gpu.utilization, × 0.01. Source B: × 1, instance → host with the port removed. A counter takes a scale but never an offset
- **Compile and validate:** the registry compiles every version that has an effective range into one immutable bundle (a hash map from (source_type, version, metric name) to rule); normalizers poll and swap it atomically, so steady state is one map read per point. Before publish, the validator runs the draft on a sample of the last hour of raw data: the target unit's range must hold, every source label must be renamed, kept or dropped explicitly, and no drop or trim may merge two series; failures block the version
- **Unknown metrics:** no rule → written as unmapped.{source_type}.{name} into a quarantine namespace in the TSDB: queryable, 7-day retention, at most 2k series per (tenant, source_type) and 20k per tenant; owners find them with a normal query on unmapped.*. An unknown label on a mapped metric is left off and counted; if two points in one batch (\~10 s from one host) then map to the same series and timestamp, that metric's points from the batch go to quarantine until the mapping handles the label
- **Cardinality:** the allowlist means a request_id label never reaches the TSDB. Value explosions of an allowed label are caught as in Metrics Monitoring: a new-series rate cap in each normalizer and an active-series limit per tenant, with refused series counted

**Size:** 20M points/s at peak at \~100k points/s per core = 200 cores, the same normalizers as DD1. Bundle: 500 source types × \~400 rules ≈ 200k rules × \~200 bytes ≈ 40 MB per version; \~2 live versions per source_type, so \~80 MB in each normalizer's memory. Canonical storage at \~1.5 bytes per point ≈ 1 TB/day; quarantine at most 200 tenants × 20k = 4M series

**When things fail:** registry down → normalizers keep the last bundle and ingest continues; a wrong scale slips through (values 100× too large) → normalizers count out-of-range points per rule and alert the owner, and the fix is a rollback plus a backfill (DD3); a source suddenly sends 1,000 new metric names → quarantine caps its tenant's share at 2k series

**Trade-off:** I chose declarative rules over per-source scripts because they run at \~100k points/s per core, can be validated on real samples before publish and are easy to roll back. Sandboxed functions are more flexible (derived metrics, odd formats); I'd allow them only for the few sources that need them, behind the same validation.

**In the interview:** "A registry holds canonical metrics, each with a type, a base unit and a label allowlist, plus a declarative mapping version per source type. So percent gpu_util gets times 0.01 and instance becomes host with the port removed, and both exporters land on gpu.utilization, kept apart by the exporter family label. The registry compiles every live version into one in-memory bundle that normalizers swap atomically, and a validator runs each draft on a sample of the last hour of raw data, checking unit ranges and merged series. A metric with no rule goes to a quarantine namespace, capped at 2k series per tenant and source type, so one flood can't hurt other tenants. I chose declarative rules over per-source scripts because they're fast, testable and easy to roll back; I'd allow sandboxed functions only for the few odd sources. Here I'd do the math: 200k rules at 200 bytes is about 40 MB a version, about 80 MB in memory."

### Step 3 · DD3 Change a mapping without breaking dashboards, and backfill

![Step 3 · DD3 Change a mapping without breaking dashboards, and backfill](diagrams/step-3.png)

#### DD3 · Mappings change safely, and fixes reach the past

**Problem:** source B was mapped as percent for a week, so its GPU utilization is 100× too small; or a canonical metric is renamed. Fixing new points alone leaves a broken week in every chart, and a rename breaks every dashboard and alert that used the old name

**Changed:** versions take effect by point time; canonical names and units never change in place; a backfill replays raw data with the new version and swaps the range atomically

- **Effective ranges:** dashboards see canonical names only, and the version is not a label, so a new version that keeps name, unit and labels changes nothing for them. Promote starts a range [T, open) for the source type, T a few minutes after the next bundle poll; the bundle holds each source_type's effective ranges for the last 30 days, and each point uses the version whose range holds its timestamp. So T is a clean boundary whichever normalizer handles it, and a point that arrives days late from an agent's buffer still gets the version of its own time. Rollback maps [T, now) back to the old version within one bundle poll (\~30 s); points already written are fixed by a backfill
- **Renames:** a canonical metric's unit never changes; a new unit means a new metric. A rename is a new canonical metric declared in a mapping version with the old name as its alias: the Querier expands either name into the union of both, so history stays on the chart, and a lint lists dashboards and alerts still using aliases
- **Backfill:** scoped to an exporter family. It first records [from, T) → the new version in the effective ranges, so late points in the range are normalized live with it, then replays the family's raw archive into new blocks on its own worker pool (written directly, not through the live log, and never paging). One manifest commit adds those blocks and a tombstone for that family over [from, T); a crashed backfill never commits
- **Late points during a backfill:** workers start at R ≥ T + 1 h (the late window), after every normalizer has loaded that bundle and the late-data writer has sealed its open block, so every later point in the range lands in late-data blocks. They replay archive files received from `from` until R and keep points stamped in [from, T); the Querier hides tombstoned data except the backfill's blocks and late blocks written after R. A point received just before R but normalized after it (log lag) is both replayed and written late; the copies are identical and dedupe by series and timestamp

**Size:** source B is half the GPU fleet, 0.8M points/s; a 7-day fix = 0.8M × 604,800 s ≈ 484B points, \~9.7 TB of raw data at 20 bytes per point. A backfill pool of 100 cores at 10M points/s needs \~13.4 h for the range; waiting until R ≥ T + 1 h adds an hour, and the files received from T to R add 1 h of points (\~0.6%) that are parsed and skipped, so \~14.5 h from T to the commit. Backfills reach back at most 30 days, the raw archive's retention

**When things fail:** a backfill worker dies → its unfinished blocks are never in the manifest, so a retry starts the range again and readers saw nothing; the new version turns out wrong too → don't commit, or commit another backfill with the next version over the same range, since raw data is unchanged; a bad version passes validation → roll back within one poll, then backfill

**Trade-off:** I chose storing canonical points and replaying raw data for fixes because queries stay as fast as a plain TSDB with no per-source logic. Mapping raw points at query time makes fixes instant but every query pays the conversion; I'd switch for low-volume third-party sources whose mappings change often.

**In the interview:** "Dashboards only see canonical names, so a new mapping version that keeps the name, unit and labels is invisible to them. Promote starts an effective range at a time T, and each point uses the version whose range holds its timestamp, so a point that arrives days late still gets the right one. Rollback maps the bad range back within one bundle poll. A rename keeps the old name as a query-time alias. To fix the past, I replay the raw archive with the new version into new blocks and swap the range in with one manifest commit plus a tombstone; a crashed backfill never commits, so readers see nothing; a point written late and replayed dedupes. I chose replay over mapping raw points at query time because queries stay fast; I'd switch for low-volume sources whose mappings change often. Here I'd do the math: a 7 day fix for 0.8M points a second is about 484B points, about 13 hours on 100 cores at 10M a second."
