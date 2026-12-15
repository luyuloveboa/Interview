# Orbit Catalog from Ground Sensors · system design, step by step

**Company tags:** `Anduril`

PDF: [orbit-catalog.pdf](orbit-catalog.pdf)

> Part 2 · Design: each site gateway groups measurements into tracklets with a GPS time tag and an id fixed at the site, journals them for 14 days and uploads them in batches, newest first, to an ingest API that inserts if absent and then acks, so a flaky link only delays data; association workers propagate the whole catalog once per observed minute, gate the few nearby candidates with their covariance, and leave ambiguous or unmatched tracklets to a single linker that forms new objects; a match marks its object dirty, and a fitter re-fits the object from every tracklet in its window under a version check, so late and duplicate tracklets are harmless; every orbit commit gets a gap-free catalog sequence that feeds a change feed and 10-minute immutable snapshots, and a tasker re-plans 6 hours of sensor time every 15 minutes from the latest snapshot, highest uncertainty first

Low-frequency question: reported once (Jan 2026, senior ground software role at a defense technology company); keep orbit physics as library calls and spend the time on the distributed system. Uploading only what the center is missing works as in [Sensor Data Pipeline](../sensor-data-pipeline/README.md); recomputing from the stored set so duplicates and late inputs are harmless as in [Courier Pay](../courier-payouts/README.md); leased work rows claimed with SKIP LOCKED as in [Webhook Delivery](../webhook-delivery/README.md); a desired plan version per device and the version it reported as in [Smart Grid Device Control](../smart-grid/README.md). This design focuses on what differs: sites that vanish for days, time tags that the physics trusts blindly, and one object's orbit built from observations that arrive in any order.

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

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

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

![Step 1 · DD1 Ingest from intermittently connected sites](diagrams/step-1.png)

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

**Trade-off:** I chose a journal on each gateway plus idempotent HTTPS batches over running a replicated message log at every site mirrored to the center, because 80 small sites can't each run a broker cluster for a few tracklets per second. A mirrored log fits sites with good links that need sub-second latency, such as tracking a launch live.

**In the interview:** "Each gateway gives every tracklet an id fixed at the site: sensor, journal id and a persisted counter, so a new disk starts a fresh id space. It journals them and uploads batches, with the last 2 hours getting 70% of the link, so after an outage current data comes first. Ingest does insert-if-absent and acks only after the synchronous standby has the commit, so a lost ack just means a deduped resend. Tracklets with over 1 ms of clock error stay out of fits, and a daily calibration against reference satellites catches a lying clock and refits what it touched. I chose a journal plus idempotent HTTPS over a message log at every site, because 80 small sites can't run broker clusters; a mirrored log fits well-connected sites needing sub-second latency. Here I'd do the math: a site makes about 19 MB a day compressed; on half of a 64 kbps link a 3-day backlog drains in about 4 hours, and the newest 2 hours in about 10 minutes."

### Step 2 · DD2 Association and orbit updates keyed by object

![Step 2 · DD2 Association and orbit updates keyed by object](diagrams/step-2.png)

#### DD2 · Arrival order, duplicates and lateness don't change an orbit

**Problem:** any tracklet may belong to any of 100k objects; tracklets arrive late, twice or out of order; two workers must never write one orbit at once; close objects must not be cross-tagged

**Changed:** association runs in parallel and only marks the object dirty; one fitter at a time re-fits the object from its whole stored set under a version check; one linker owns uncorrelated tracklets

- **Sieve once per observed minute:** workers hold the 100 MB catalog in memory, kept current from the change feed. A worker claims new tracklets newest observed minutes first, so live data comes before the backlog, up to 1,000 or 5 distinct observed minutes, whichever is lower (60 s lease; a 3-day backlog spans many minutes per 1,000), and propagates every object to each observed minute with a fast analytic propagator (100k × \~5 µs ≈ 0.5 s); the \~20 objects inside a generous cone around a tracklet's line of sight are its candidates
- **Gate:** for each candidate, predict the tracklet's measurements with the full propagator and covariance (\~2 ms); it passes inside the 99.9% chi-square gate on Mahalanobis distance (measurement noise plus the object's uncertainty). One passes → match. Several pass → the best only if its likelihood is ≥ 100× the next; else ambiguous (state uct, candidates kept), so close objects are never cross-tagged. None → uct
- **Commit the match:** one transaction: UPDATE tracklet SET state = associated, object_id WHERE state = new (a re-run after a lease expiry is a no-op), and upsert the object's fit_queue row with dirty_seq + 1, due_at = least(due_at, now + 30 s), so sensors seeing the same pass share one fit
- **Fit from the set:** a fitter claims due rows (SKIP LOCKED, 60 s lease), reads dirty_seq, the version and every associated tracklet in the fit window (newest tracklet minus \~3 days for low orbits, \~10 for high, never before maneuver_break; skipping tracklets with time error > 1 ms or from a degraded sensor, as in DD1) and runs a batch least-squares fit (library). Recording the tracklet set and force-model version makes the orbit reproducible; a late tracklet just triggers a re-fit, and one older than the window is kept for history only
- **Commit the fit:** one transaction: UPDATE object SET orbit, version = v + 1 WHERE version = v; insert orbit_history; tracklets that fail the gate after convergence go back to uct (up to 20% of the window; beyond that the object is flagged maneuver suspected instead); DELETE the fit_queue row WHERE dirty_seq = the claimed one; last, take the next catalog_seq and stamp it on the already-locked object and orbit_history rows. A tracklet that arrived mid-fit moved dirty_seq, so when the DELETE matches nothing the same commit clears lease_until and sets due_at = now, and the object is re-fit at once; a second fitter after a lease expiry fails the version check
- **Gap-free catalog_seq:** every object commit (a fit, a new object, a status change) takes the next number from catalog_counter as its last statement; the row lock orders commits, so a reader polling catalog_seq > last never skips a number that commits late, as a plain sequence allows. Workers poll this feed every 5 s
- **New objects and maneuvers:** one linker (advisory lock) runs every 10 min over the last 72 h of uct tracklets: it re-gates ambiguous ones, then links groups of ≥ 3 tracklets over ≥ 2 passes that fit one orbit. If that orbit matches an object flagged maneuver suspected or lost, the tracklets join the old id with a maneuver_break and mark it dirty; otherwise it inserts a provisional object and moves the tracklets WHERE state = uct in the same transaction. A provisional object not re-acquired in 3 days is dropped under its version check and its tracklets go back to uct
- **One writer per transition:** workers move new tracklets, the linker moves uct → associated, and associated → uct happens only under the object's version check, so no two writers race

**Size:** association at peak: 40/s × 20 candidates × 2 ms ≈ 1.6 cores plus the sieve; 4 workers × 8 cores. Fits: 900k matches/day coalesce into \~700k fits ≈ 8/s, peak \~25/s × \~0.5 s ≈ 13 cores; 4 fitters × 16 cores. The counter lock is held only through the synchronous commit (\~5 ms), a ceiling of \~200 commits/s (outage recovery needs \~130/s). Storage: 270 GB of hot tracklets, orbit_history \~128 GB/year; one primary, a synchronous standby, 2 read replicas

**When things fail:** a worker or fitter dies → others redo its work after the 60 s lease; state and version checks make that harmless. A 6-hour central outage → its \~250k tracklets and \~80k dirty objects clear in \~15 min. The primary fails → the standby takes over in \~30 s; ingest returns 503 and gateways keep buffering

**Trade-off:** I chose a batch re-fit from the stored set over a sequential filter fed by a log partitioned by object_id, because late and duplicate tracklets become harmless and any fitter can take any object with no rebalancing. A sequential filter on per-object partitions is better at thousands of updates per second or sub-second latency.

**In the interview:** "Association and fitting are split. Workers hold the 100 MB catalog in memory, propagate all objects once per observed minute, and take about 20 candidates per tracklet; each faces a 99.9% chi-square gate. One passing candidate is a match; several are ambiguous unless the best is 100 times likelier, so close objects aren't cross-tagged. A match only marks the object dirty. A fitter claims it with SKIP LOCKED, re-fits from the whole stored set in the window, and commits under a version check, so order, duplicates and lateness don't change the orbit; a tracklet that arrived mid-fit triggers another fit. One linker turns agreeing uncorrelated tracklets into new objects. I chose batch re-fit over a sequential filter on per-object partitions because any fitter can take any object with no rebalancing; I'd switch to it at thousands of updates a second. Here I'd do the math: 900k matches coalesce into about 700k fits a day, peak 25 a second at half a second each, about 13 cores."

### Step 3 · DD3 Sensor tasking loop and versioned catalog reads

![Step 3 · DD3 Sensor tasking loop and versioned catalog reads](diagrams/step-3.png)

#### DD3 · Uncertainty drives tasking, and every reader sees one catalog version

**Problem:** an object's uncertainty can pass its limit within hours; sites may be offline when a plan changes; collision screening compares objects with each other, so it needs every orbit from the same moment while fits commit 25 times a second

**Changed:** a builder writes an immutable snapshot every 10 min; reads come from snapshots and replicas, changes from the gap-free feed; a tasker re-plans from the latest snapshot every 15 min and sends each sensor a versioned plan that its site caches

- **Snapshots:** the builder reads all objects and catalog_counter in one repeatable-read transaction, writes catalog-{seq} and a delta since the last snapshot to the object store, then moves the latest pointer. Because seq follows commit order, the snapshot holds every commit up to that number and none after, so snapshot_id = catalog_seq names exactly one catalog
- **Reads:** GET /objects/{id} from a replica; as_of reads the orbit_history version in force at that time; ephemeris is computed on stateless API servers and cached by (object, version, range); /catalog/changes reads orbit_history by catalog_seq from a replica, which applies commits in order, so a page never has gaps. Screening pins a snapshot and applies changes, never reading object by object while fits commit
- **Uncertainty:** the tasker propagates each object's covariance 6 h ahead (library); score = class weight × predicted 3σ position error at +6 h ÷ class limit; each sensor's daily reference-satellite passes (DD1), provisional objects and objects with a missed task go first; below 0.5 they aren't tasked
- **Greedy plan:** in score order, find each object's visible passes on every sensor over the next 6 h (from the same propagation) and book the earliest free track slot (a phased-array radar holds several \~1 min tracks at once; a telescope \~2 min per field, several objects when they share it) on a sensor whose site checked in (upload or plan fetch) in the last 30 min; high-priority objects get two sensors at different sites. Greedy is fast and good enough with \~30% spare sensor time; an integer-program optimizer pays off only when sensors are scarce. Tasks already sent for the next 30 min stay as they are, so a site isn't changed mid-pass; the rest is re-planned
- **Delivery:** each sensor's plan has a plan_version; the gateway fetches it every minute while connected and at once on reconnect (have=version, 304 if unchanged) and acks what it loaded, so the center knows which plan each site runs. A task carries the object's orbit, not pointing angles, so the site computes pointing itself; task_id makes a re-sent plan harmless. A disconnected site runs its plan until the windows pass, then its local survey pattern
- **Feedback:** a tracklet with a task_id marks it observed; "not found" → missed, priority up and a wider window (3 misses → lost, search pattern); no word from an offline site → unknown, re-tasked elsewhere

**Size:** 1M tracklets/day ÷ 200 sensors ≈ 5k per sensor per day (\~3.5 a minute), so a slot is a share of a sensor, not the whole sensor. Tasked demand: 10k high × 12/day + 60k normal × 4 + 30k debris × 2 = 420k observations/day against \~600k slots set aside for tasking, \~30% headroom for a breakup or a lost site; unused slots and the rest of sensor time go to survey, which finds the other \~580k tracklets. Tasker: 100k covariances × \~2 ms ≈ 200 CPU-s plus visibility checks, \~20 s on 16 cores, well inside 15 min. Snapshot: 100k × 1 KB ≈ 100 MB, \~40 MB compressed. Deltas: \~4.8k fits per 10 min touch \~4k objects ≈ 4 MB, so 1k consumers following deltas pull \~4 GB per 10 min

**When things fail:** the tasker is down → sites run their 6-hour plans, then survey; uncertainty grows over hours, so an alert at 30 min leaves time to restart it. The snapshot builder is down → readers keep the last snapshot plus the change feed. A site goes silent → after 30 min the next re-plan books its tasks elsewhere; its late results still mark tasks observed. The primary fails → snapshots, cached ephemerides and replicas keep serving reads

**Trade-off:** I chose immutable snapshots plus a gap-free change feed over serving every read from the live tables, because screening needs one consistent catalog and reads then never touch the primary. Live-table reads are simpler and fresher, and fine for single-object lookups; I'd drop snapshots only if no consumer compared objects with each other.

**In the interview:** "Collision screening compares objects, so it needs every orbit from the same moment while fits commit 25 times a second. Because catalog_seq is gap-free and follows commit order, a builder writes an immutable snapshot every 10 minutes named by its seq; readers pin one and follow the change feed. Live-table reads on replicas are fine for single lookups; I'd drop snapshots only if no consumer compared objects. For tasking, every 15 minutes the tasker propagates each covariance 6 hours ahead, scores predicted error against the class limit, and greedily books the earliest free slot on a sensor whose site checked in within 30 minutes. The gateway fetches and acks a versioned plan, and a disconnected site runs it, then its survey pattern. A missed task raises priority. Greedy is enough with about 30% spare sensor time; an optimizer pays off only when sensors are scarce. Here I'd do the math: tasked demand is 420k observations a day against 600k slots, and the tasker takes about 20 seconds on 16 cores."
