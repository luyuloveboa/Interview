# Orbit Catalog from Ground Sensors · system design, step by step

**Company tags:** `Anduril`

> Part 2 · Design: each site gateway groups measurements into tracklets with a GPS time tag and an id fixed at the site, journals them for 14 days and uploads them in batches, newest first, to an ingest API that inserts if absent and then acks, so a flaky link only delays data; association workers propagate the whole catalog once per observed minute, gate the few nearby candidates with their covariance, and leave ambiguous or unmatched tracklets to a single linker that forms new objects; a match marks its object dirty, and a fitter re-fits the object from every tracklet in its window under a version check, so late and duplicate tracklets are harmless; every orbit commit gets a gap-free catalog sequence that feeds a change feed and 10-minute immutable snapshots, and a tasker re-plans 6 hours of sensor time every 15 minutes from the latest snapshot, highest uncertainty first

Diagrams are Mermaid. Orange = new or changed in that step. Low-frequency question: reported once (Jan 2026, senior ground software role at a defense technology company); keep orbit physics as library calls and spend the time on the distributed system. Uploading only what the center is missing works as in [Sensor Data Pipeline](../sensor-data-pipeline/README.md); recomputing from the stored set so duplicates and late inputs are harmless as in [Courier Pay](../courier-payouts/README.md); leased work rows claimed with SKIP LOCKED as in [Webhook Delivery](../webhook-delivery/README.md); a desired plan version per device and the version it reported as in [Smart Grid Device Control](../smart-grid/README.md). This design focuses on what differs: sites that vanish for days, time tags that the physics trusts blindly, and one object's orbit built from observations that arrive in any order.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. Sites (radars and telescopes) upload observations as tracklets (a short series of measurements of one object in one pass), including over poor or intermittent links
2. Each tracklet is associated with a known object (predict its position, gate, match) or kept as uncorrelated; enough uncorrelated tracklets that agree become a new object
3. Each object's orbit estimate (state + covariance at an epoch) is updated from its tracklets; every version is kept
4. The catalog is queryable: an object's current or past orbit, predicted positions, a consistent whole-catalog snapshot and a change feed
5. Sensors are tasked to re-observe objects whose predicted uncertainty grows past their limit

Below the line: signal processing at the sensor (raw data stays at the site), the physics itself (propagator, orbit fit and orbit-from-tracklets are library calls), collision screening (a consumer of the catalog), live launch tracking, access control and classification levels

### Non-functional requirements

- **No lost observations:** once a sensor records a tracklet, it lands in the catalog exactly once, even after its site was offline for 3 days
- **Fresh:** a tracklet from a connected site updates its object's orbit within 2 min (p99)
- **Correct:** an orbit is a deterministic function of its tracklet set; arrival order, duplicates and lateness don't change it; a lying sensor clock is caught within a day and its tracklets are taken back out of every fit
- **Coverage:** each object's predicted position error stays within its class limit (1 km high priority, 5 km normal, 10 km debris) 95% of the time
- **Available:** catalog reads 99.99%; sites keep observing when the center or their link is down
- **Scale (assumed):** 100k objects; 80 sites, 200 sensors; 1M tracklets/day (\~12/s, peak \~40/s live, \~3k/s for about a minute after a central outage); a tracklet ≈ 20 measurements ≈ 3 KB; \~10% match no object; 20 sites on links of 64 kbps or less that drop for up to 3 days; \~1k catalog consumers

### API

- Site → center: POST /sites/{site_id}/tracklets [{tracklet_id, sensor_id, obs_start, obs_end, measurements, time_quality, task_id?, hash}] → {acked: [ids], conflicts: [ids]}
- GET /sites/{site_id}/plan?have={plan_version} → {plan_version, tasks} or 304 · POST /sites/{site_id}/plan-ack {sensor_id, plan_version} · POST /tasks/{task_id}/result {observed / not_found / skipped}
- GET /objects/{id}?as_of= → {epoch, state, covariance, version, catalog_seq} · GET /objects/{id}/ephemeris?from=&to=&step=
- GET /catalog/snapshots/latest → {snapshot_id (= catalog_seq), url} · GET /catalog/changes?since_seq=&limit=

### Entities

- **sensor** (Postgres): sensor_id, site_id, type (radar / optical), location, noise model, status (ok / degraded since T), bias estimates
- **tracklet** (Postgres, partitioned by day of obs_start, 90 days hot, then object store): tracklet_id = (sensor_id, journal_id, seq), PK (tracklet_id, obs_start) because a partitioned table's unique key must hold the partition key, and obs_start is fixed at the site so a resend days later hits the same partition, hash, obs_start, obs_end, received_at, measurements, time_quality, task_id, state (new / associated / uct), object_id, candidates (when ambiguous), claimed_until
- **object** (Postgres): object_id, status (provisional / active / maneuver suspected / lost / decayed), class, version, catalog_seq, epoch, state, covariance (6×6), maneuver_break, last_obs_at
- **orbit_history** (Postgres, append-only): (object_id, version) PK, catalog_seq, committed_at, epoch, state, covariance, hash of the tracklet set, force-model version, fit stats
- **fit_queue** (Postgres): object_id PK, dirty_seq, due_at, lease_until · **catalog_counter**: one row, last catalog_seq
- **task** (Postgres): task_id, sensor_id, plan_version, object_id, window, status (planned / sent / observed / missed / unknown)
- **snapshot** (object store, immutable): catalog-{seq} file + delta since the previous snapshot

## Part 2 · Design, step by step

### Step 0 · Baseline (high-level design)

```mermaid
flowchart LR
  SEN[Sensors at sites] -- "observations, live" --> ING[Ingest API]
  ING --> PG[(Postgres: observations, catalog)]
  PROC[Processor: nearest predicted object, update orbit] --> PG
  TSK[Tasker: daily plan] -- "plans" --> SEN
  USR[Operators, screening] -- "GET objects" --> API[Catalog API]
  API --> PG
```

#### Step 0: works, but has problems

**Core 1 · ingest:** sensors post each observation as it is made; the API stores it with its arrival time

**Core 2 · associate and update:** a processor compares each observation with every object's predicted position, takes the nearest and applies a sequential update to that orbit

**Core 3 · read:** consumers read objects from the same tables

**Core 4 · task:** once a day a tasker sends each sensor a list of objects

**Why start here:** the simplest thing that meets every functional requirement; then fix the problems one by one

**Problems:**

1. A dropped link loses observations, a retried post stores them twice, and a drifting clock silently bends every orbit it touches
2. Comparing each observation with 100k objects is slow; a late observation can't be applied to a sequential update that has moved past it; two workers updating one object overwrite each other; "nearest" cross-tags close objects; new objects never appear
3. A daily plan misses objects whose uncertainty grows within hours, an offline site idles, and a reader sees the catalog change halfway through reading it

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Ingest from intermittently connected sites

```mermaid
flowchart LR
  SEN[Sensors] -- "measurements, GPS time" --> GW[Site gateway: tracklets, journal 14 days]:::new
  GW -- "batches over mTLS, newest lane first" --> ING[Ingest API: insert if absent, then ack]:::new
  ING -- "acked ids" --> GW
  ING --> PG[(Postgres: tracklets, sensors)]
  CAL[Calibration job: bias from reference satellites]:::new --> PG
  classDef new stroke:#f60,stroke-width:3px
  class GW,ING,CAL new
```

#### DD1 · A flaky link only delays data, and a bad clock is caught

**Problem:** 20 sites sit behind thin links that drop for days; an upload can fail after we stored it, a gateway can lose its disk, and a clock can drift while reporting itself fine. A wrong time tag is worse than no data, because the fit trusts it

**Changed:** a gateway at each site forms tracklets with ids fixed at the site, journals and uploads them in batches; ingest inserts if absent and acks after commit; time quality travels with every tracklet, and a calibration job measures each sensor's bias

- **Id at the site:** the gateway groups a pass into one tracklet and sets tracklet_id = (sensor_id, journal_id, seq): seq is a counter persisted before use, journal_id a random id made with the journal, so a replaced disk or a reinstall starts a new id space instead of reusing old ids. A content hash travels with it
- **Journal:** append-only, on mirrored disks, kept 14 days and never deleted before it is acked
- **Upload:** while the link is up, the gateway sends batches of up to 500 compressed tracklets over mutual TLS every 10 s, in two lanes: the last 2 h and tasked observations get 70% of the link, the backlog oldest first gets the rest, so after an outage the catalog gets current data before history
- **Idempotent ingest:** one transaction per batch: INSERT … ON CONFLICT (tracklet_id, obs_start) DO NOTHING, then ack every id that is stored, new or not, once the commit is on the synchronous standby, so a failover never loses an acked tracklet. A stored id with a different hash comes back as a conflict and alerts (a bug, never a silent drop). The gateway resends anything unacked; a lost ack only means a resend that dedups
- **Time tags:** each measurement is stamped by the sensor's GPS-disciplined clock (stored on a leap-second-free scale), never with arrival time; received_at is only for latency metrics. The gateway adds time quality: locked, holdover with an error estimate that grows with time since lock, or free-running. At 7.5 km/s, 1 ms of error is \~7.5 m along track, so tracklets with an estimate above 1 ms are used to find their object but kept out of fits; an obs time more than 10 s after received_at is quarantined
- **Catching a lying clock:** a daily calibration job fits each sensor's residuals against a few dozen reference satellites whose orbits are known to meters (the tasker books every sensor a few of their passes each day, DD3) and estimates time, range and angle bias. Past the limit, the sensor is marked degraded from when the bias appeared; its tracklets since then stay out of fits, and every object they touched is marked dirty and re-fit without them (DD2)

**Size:** per site \~12.5k tracklets/day × 3 KB = 37.5 MB/day, \~19 MB compressed ≈ 1.8 kbps on average; the journal needs 14 × 37.5 MB ≈ 525 MB. On a 64 kbps link with half of it ours (\~4 KB/s), a 3-day backlog (\~57 MB compressed) drains in \~4 h, and the newest 2 h (\~1.6 MB) in \~10 min at 70% of that. Ingest: \~40/s live; after a central outage the 60 well-connected sites each send 500 per 10 s, \~3k/s for about a minute, \~6 batch inserts per second

**When things fail:** a link is down for 3 days → the site keeps observing from its last plan, then its survey pattern (DD3), and journals \~110 MB; on reconnect current data comes first. Ingest crashes after commit, before the ack → the gateway resends and the insert dedups. The center is down 6 h → every gateway buffers; on return \~250k tracklets arrive in minutes and association catches up (DD2). One gateway disk dies → its mirror carries on; if both die, only tracklets not yet uploaded are lost (minutes on a connected site), and the new journal_id keeps new ids from colliding with old ones

**Trade-off:** I chose a journal on each gateway plus idempotent HTTPS batches over running a replicated message log at every site mirrored to the center, because 80 small sites can't each run a broker cluster and the whole network sends a few tracklets per second. A mirrored log fits sites with good links that need sub-second latency, such as tracking a launch live.

**In the interview:** "Each site journals tracklets with an id fixed at the site and GPS time tags, uploads newest first in batches, and ingest inserts if absent and acks after commit, so a flaky link only delays data; a daily calibration against reference satellites catches a sensor whose clock is lying."

### Step 2 · DD2 Association and orbit updates keyed by object

```mermaid
flowchart LR
  ING[Ingest API] -- "state new" --> PG[(Postgres: tracklets, objects, fit queue, orbit history)]:::new
  AW[Association workers: catalog in memory, sieve, gate]:::new -- "claim new, commit match + dirty row" --> PG
  PG -- "change feed by catalog_seq" --> AW
  FW[Orbit fitters: claim dirty object, re-fit window]:::new -- "orbit with version check" --> PG
  LK[UCT linker, single: new objects, maneuvers]:::new -- "uct to associated" --> PG
  classDef new stroke:#f60,stroke-width:3px
  class PG,AW,FW,LK new
```

#### DD2 · Arrival order, duplicates and lateness don't change an orbit

**Problem:** any tracklet may belong to any of 100k objects; tracklets for one object arrive late, twice or out of order; two workers must never write one orbit at the same time; close objects must not be cross-tagged

**Changed:** association is parallel per tracklet and only marks the object dirty; the fit recomputes the object from its whole stored set, one fitter per object under a lease and a version check; a single linker owns uncorrelated tracklets

- **Sieve once per minute:** workers hold the catalog in memory (100k × \~1 KB = 100 MB), kept current from the change feed. A worker claims up to 1,000 new tracklets, newest obs_start first (SKIP LOCKED, 60 s lease), so a batch spans few observed minutes, groups them by observed minute, and propagates every object to each observed minute with a fast analytic propagator (100k × \~5 µs ≈ 0.5 s), interpolating between neighboring minutes to each tracklet's time (a low orbit moves \~450 km a minute); objects inside a generous cone around a tracklet's line of sight (\~20) are its candidates
- **Gate:** for each candidate, predict the tracklet's measurements with the full propagator and covariance (\~2 ms) and take the Mahalanobis distance using measurement noise plus the object's uncertainty; inside the 99.9% chi-square gate passes. One passes → match. Several pass → the best only if its likelihood is ≥ 100× the next, else ambiguous (state uct, candidates kept), because cross-tagging two close objects corrupts both orbits. None → uct
- **Commit the match:** one transaction: UPDATE tracklet SET state = associated, object_id WHERE state = new (a re-run after a lease expiry finds it taken and does nothing), and upsert the object's fit_queue row with dirty_seq + 1, due_at = least(due_at, now + 30 s); the 30 s lets other sensors seeing the same pass join one fit
- **Fit from the set:** a fitter claims due rows (SKIP LOCKED, 60 s lease), reads dirty_seq and the object's version, then every associated tracklet in the fit window (newest tracklet minus \~3 days for low orbits, \~10 for high, never before maneuver_break) and runs a batch least-squares fit (library). Tracklet set and force-model version are recorded, so the orbit is reproducible; a late tracklet just joins the set and causes a re-fit, and one older than the window is kept for history without changing the current orbit
- **Commit the fit:** one transaction: UPDATE object SET orbit, version = v + 1, catalog_seq WHERE version = v; insert orbit_history; tracklets that fail the gate after convergence go back to uct (at most 20% of the window; above that the object is flagged maneuver suspected and nothing is dropped); DELETE the fit_queue row WHERE dirty_seq = the claimed one. A tracklet that arrived during the fit moved dirty_seq, so the row stays, its lease is cleared and the object is re-fit at once; if two fitters hold one object after a lease expiry, the second to commit fails the version check and drops its result
- **Gap-free catalog_seq:** each object commit (a fit, a new object, a status change) bumps version, appends an orbit_history row and takes the next number from catalog_counter (UPDATE … RETURNING) inside its transaction; the row lock orders commits, so a reader polling catalog_seq > last never skips a number that commits late, as a plain sequence allows. Workers poll this feed every 5 s
- **New objects and maneuvers:** one linker (advisory lock) runs every 10 min over the last 72 h of uct tracklets: it re-gates ambiguous ones against their candidates' current orbits, then asks the orbit-from-tracklets library for groups of ≥ 3 tracklets over ≥ 2 passes that fit one orbit. Before minting an id it compares the orbit with objects flagged maneuver suspected or lost in the last 3 days; a match attaches the tracklets to the old id with a maneuver_break and marks it dirty, so the id survives the maneuver and is re-fit from the new arc. Otherwise it inserts a provisional object and moves its tracklets WHERE state = uct in the same transaction (any miss rolls back, so no tracklet joins two objects); a provisional object is tasked first (DD3) and, if not re-acquired in 3 days, the linker drops it under its version check (so a running fit fails) and releases its tracklets
- **One writer per transition:** new → associated or uct only by association workers; associated → uct only by the object's fitter, or by the linker when it drops a provisional object, both under the object's version check; uct → associated only by the linker; so no two writers race on a tracklet

**Size:** association at peak: 40/s × 20 candidates × 2 ms ≈ 1.6 cores plus \~0.5 s per observed minute; 4 workers × 8 cores. Fits: 900k matches/day coalesce into \~700k fits ≈ 8/s, peak \~25/s × \~0.5 s ≈ 13 cores; 4 fitters × 16 cores. Postgres at peak: \~40 inserts + 40 matches × 2 rows + 25 fits × 4 rows ≈ 220 writes/s; the counter lock is held \~5 ms per fit, a ceiling of \~200 fits/s. Storage: tracklets 1M × 3 KB = 3 GB/day, 90 days ≈ 270 GB hot; orbit_history 700k × \~500 B ≈ 350 MB/day ≈ 128 GB/year; one primary, a synchronous standby, 2 read replicas

**When things fail:** a worker or fitter dies → its leases expire in 60 s and others redo the work, which the state and version checks make harmless. After a 6-hour central outage → 250k tracklets: 360 observed minutes × 0.5 s plus 250k × 40 ms ≈ 10k CPU-s, \~5 min on 32 cores; \~80k dirty objects × 0.5 s ≈ 40k CPU-s, \~10 min on 64 cores. The primary fails → the standby takes over in \~30 s; ingest returns 503 and gateways keep buffering. A breakup makes hundreds of pieces → uct volume jumps and the linker forms new objects over the next passes; matching for everything else is unaffected

**Trade-off:** I chose a batch re-fit from the stored set, with one dirty row per object, over a sequential filter fed by a log partitioned by object_id, because late and duplicate tracklets become harmless and any fitter can take any object with no rebalancing; at \~25 fits/s the database is the queue. A sequential filter on per-object partitions is better at thousands of updates per second or sub-second latency, and then late data needs a rollback to a stored checkpoint.

**In the interview:** "Workers sieve the catalog once per observed minute and gate a few candidates by covariance; a match marks the object dirty, and a fitter re-fits it from its whole stored set under a version check, so order and duplicates don't matter; one linker turns unmatched tracklets into new objects."

### Step 3 · DD3 Sensor tasking loop and versioned catalog reads

```mermaid
flowchart LR
  PG[(Postgres: objects, orbit history, tasks)] --> SB[Snapshot builder, every 10 min]:::new
  SB --> OS[(Object store: snapshots + deltas)]:::new
  OS --> TSK[Tasker, every 15 min: uncertainty, greedy plan]:::new
  TSK -- "plan per sensor, plan_version" --> PG
  GW[Site gateways] -- "fetch plan, ack version, task results" --> ING[Ingest API]
  ING --> PG
  USR[Screening, operators] -- "pin snapshot" --> OS
  USR -- "objects, as_of, ephemeris, changes" --> API[Catalog API, stateless]:::new
  API -- "read replica" --> PG
  classDef new stroke:#f60,stroke-width:3px
  class SB,OS,TSK,API new
```

#### DD3 · Uncertainty drives tasking, and every reader sees one catalog version

**Problem:** an object's uncertainty can pass its limit within hours; sites may be offline when a plan changes; collision screening compares objects with each other, so it needs every orbit from the same moment while fits commit 25 times a second

**Changed:** a builder writes an immutable snapshot every 10 min; reads come from snapshots and replicas, changes from the gap-free feed; a tasker re-plans from the latest snapshot every 15 min and sends each sensor a versioned plan that its site caches

- **Snapshots:** the builder reads all objects and catalog_counter in one repeatable-read transaction, writes catalog-{seq} and a delta since the last snapshot to the object store, then moves the latest pointer. Because seq follows commit order, the snapshot holds every commit up to that number and none after, so snapshot_id = catalog_seq names exactly one catalog
- **Reads:** GET /objects/{id} from a replica; as_of reads the orbit_history version in force at that time; ephemeris is computed on stateless API servers and cached by (object, version, range); /catalog/changes reads orbit_history by catalog_seq from a replica, which applies commits in order, so a page never has gaps. Screening pins a snapshot and applies changes, never reading object by object while fits commit
- **Uncertainty:** the tasker propagates each object's covariance 6 h ahead (library); score = class weight × predicted 3σ position error at +6 h ÷ class limit; each sensor's daily reference-satellite passes (DD1), provisional objects and objects with a missed task go first; below 0.5 they aren't tasked
- **Greedy plan:** in score order, find each object's visible passes on every sensor over the next 6 h (from the same propagation) and book the earliest free track slot (a phased-array radar holds several \~1 min tracks at once; a telescope \~2 min per field, several objects when they share it) on a sensor whose site checked in (upload or plan fetch) in the last 30 min; high-priority objects get two sensors at different sites. Tasks already sent for the next 30 min stay as they are, so a site isn't changed mid-pass; the rest is re-planned
- **Delivery:** each sensor's plan has a plan_version; the gateway fetches it every minute while connected and at once on reconnect (have=version, 304 if unchanged) and acks what it loaded, so the center knows which plan each site runs. A task carries the object's orbit, not pointing angles, so the site computes pointing itself; task_id makes a re-sent plan harmless. A disconnected site runs its plan until the windows pass, then its local survey pattern
- **Feedback:** a tracklet carrying a task_id marks the task observed; "searched, not found" → missed, priority up and a wider search window next time; 3 misses → lost, and a search pattern over the predicted region; a window that passed with no word from an offline site → unknown, re-tasked elsewhere if still needed (a late result still lands through DD1)

**Size:** 1M tracklets/day ÷ 200 sensors ≈ 5k per sensor per day (\~3.5 a minute), so a slot is a share of a sensor, not the whole sensor. Tasked demand: 10k high × 12/day + 60k normal × 4 + 30k debris × 2 = 420k observations/day against \~600k slots set aside for tasking, \~30% headroom for a breakup or a lost site; unused slots and the rest of sensor time go to survey, which finds the other \~580k tracklets. Tasker: 100k covariances × \~2 ms ≈ 200 CPU-s plus visibility checks, \~20 s on 16 cores, well inside 15 min. Snapshot: 100k × 1 KB ≈ 100 MB, \~40 MB compressed; 144/day ≈ 5.8 GB, 30 days ≈ 170 GB, then one per day. Deltas: \~4.8k fits per 10 min touch \~4k objects ≈ 4 MB, so 1k consumers following deltas pull \~4 GB per 10 min

**When things fail:** the tasker is down → sites run their 6-hour plans, then survey; uncertainty grows over hours, so an alert at 30 min leaves time to restart it. The snapshot builder is down → readers keep the last snapshot plus the change feed. A site goes silent → after 30 min the next re-plan books its tasks elsewhere; its late results still mark tasks observed. The primary fails → snapshots, cached ephemerides and replicas keep serving reads

**Trade-off:** I chose a central greedy planner re-run every 15 min with plans cached at sites over an integer-program optimizer, because greedy is fast, explainable and good enough with \~30% spare sensor time; an optimizer pays off when sensors are scarce and many objects compete. I chose immutable snapshots plus a gap-free change feed over serving every read from the live tables, because screening needs one consistent catalog and reads then never touch the primary.

**In the interview:** "Every orbit commit gets a gap-free sequence number, so readers pin a 10-minute immutable snapshot and follow the change feed; a tasker re-plans 6 hours every 15 minutes, highest uncertainty first, with versioned plans that a disconnected site keeps running."
