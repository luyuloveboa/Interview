# Orbit Catalog from Ground Sensors · system design, step by step

**Company tags:** `Anduril`

PDF: [orbit-catalog.pdf](orbit-catalog.pdf)

> Part 2 · Design: site gateways journal tracklets with a random id and upload them newest first to an API that inserts if absent, so a flaky link only delays data; one pool of orbit workers gates a few nearby candidates per tracklet and marks the object dirty, then re-fits it from its whole stored set under a version check, so late and duplicate tracklets are harmless; a gap-free catalog sequence feeds a change feed and 10-minute snapshots, and a leased job in the same pool re-plans sensors every 15 minutes, highest uncertainty first

Low-frequency question: reported once (Jan 2026, senior ground software role at a defense technology company); keep orbit physics as library calls and spend the time on the distributed system. Recomputing from the stored set so duplicates and late inputs are harmless works as in [Courier Pay](../courier-payouts/README.md). This design focuses on what differs: sites that vanish for days, time tags that the physics trusts blindly, and orbits built from observations that arrive in any order.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. Sites (radars and telescopes) upload observations as tracklets (a short series of measurements of one object in one pass), including over poor or intermittent links
2. Each tracklet is associated with a known object (predict its position, gate, match) or kept as uncorrelated; enough uncorrelated tracklets that agree become a new object
3. Each object's orbit estimate (state + covariance at an epoch) is updated from its tracklets; every version is kept
4. The catalog is queryable: an object's current or past orbit, predicted positions, a consistent whole-catalog snapshot and a change feed
5. Sensors are tasked to re-observe objects whose predicted uncertainty grows past their limit

Below the line: signal processing at the sensor (raw data stays at the site), the physics itself (propagator, orbit fit and orbit-from-tracklets are library calls), collision screening (a consumer of the catalog), live launch tracking, maneuver detection, access control and classification levels

### Non-functional requirements

- **No lost observations:** once a sensor records a tracklet, it lands in the catalog exactly once, even after its site was offline for 3 days
- **Fresh:** a tracklet from a connected site updates its object's orbit within 2 min (p99)
- **Correct:** an orbit is a deterministic function of its tracklet set; arrival order, duplicates and lateness don't change it; a lying sensor clock is caught within a day and its tracklets are taken back out of every fit
- **Coverage:** each object's predicted position error stays within its class limit (1 km high priority, 5 km normal, 10 km debris) 95% of the time
- **Available:** catalog reads 99.99%; sites keep observing when the center or their link is down
- **Scale (assumed):** 100k objects; 80 sites, 200 sensors; 1M tracklets/day (\~12/s, peak \~40/s live, \~3k/s for about a minute after a central outage); a tracklet ≈ 20 measurements ≈ 3 KB; \~10% match no object; 20 sites on links of 64 kbps or less that drop for up to 3 days; \~1k catalog consumers

### API

- Site → center: POST /sites/{site_id}/tracklets [{tracklet_id, sensor_id, obs_start, obs_end, measurements, time_quality, task_id?, hash}] → {acked: [ids], conflicts: [ids]}
- GET /sites/{site_id}/plan?have={plan_version} → {plan_version, tasks} or 304
- GET /objects/{id}?as_of= → {epoch, state, covariance, version, catalog_seq} · GET /objects/{id}/ephemeris?from=&to=&step=
- GET /catalog/snapshots/latest → {snapshot_id (= catalog_seq), url} · GET /catalog/changes?since_seq=&limit=

### Entities

- **sensor** (Postgres): sensor_id, site_id, type (radar / optical), location, status (ok / degraded), bad_intervals [(from, to)], last_check_in (the site's last plan fetch)
- **tracklet** (Postgres, partitioned by day of obs_start, 90 days hot, then object store): tracklet_id (random 128-bit id made at the site), PK (tracklet_id, obs_start) since a partitioned table's key must hold the partition key, sensor_id, hash, obs_end, measurements, time_quality, excluded (its sensor was biased then, DD1), task_id, received_at, state (new / associated / uct), object_id
- **object** (Postgres): object_id, status (provisional / active / decayed), class, version, catalog_seq, epoch, state, covariance (6×6)
- **orbit_history** (Postgres, append-only): (object_id, version) PK, catalog_seq, committed_at, status, epoch, state, covariance, hash of the tracklet set
- **task** (Postgres): task_id, sensor_id, plan_version, object_id, window
- **snapshot** (object store, immutable): catalog-{seq} file + delta since the previous snapshot
- Used by DD2 and DD3: **fit_queue** (Postgres): object_id PK, dirty_seq, due_at, lease_until · **catalog_counter**: one row, last catalog_seq · tracklet.claimed_until (the 60 s claim lease)
- Used by DD1 to DD3: **job_lease** (Postgres): job_name PK, holder, lease_until, last_run, so one orbit worker at a time runs each periodic job (calibration, linker, snapshot, tasker)

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · ingest:** sensors post each observation as it is made; the API stores it with its arrival time

**Core 2 · associate and update:** a processor compares each observation with every object's predicted position, takes the nearest and applies a sequential update to that orbit

**Core 3 · read:** consumers read objects from the same tables through the API

**Core 4 · task:** once a day a tasker sends each sensor a list of objects

**Why start here:** the simplest design that covers the core flows; then fix the problems one by one

**Problems:**

1. A dropped link loses observations, a retry stores them twice, and a drifting clock bends every orbit it touches
2. Comparing with 100k objects is slow; a late observation can't join a sequential update that moved past it; two workers overwrite one object; "nearest" cross-tags close objects; new objects never appear
3. A daily plan misses objects whose uncertainty grows within hours, and a reader sees the catalog change mid-read

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Ingest from intermittently connected sites

![Step 1 · DD1 Ingest from intermittently connected sites](diagrams/step-1.png)

#### DD1 · A flaky link only delays data, and a bad clock is caught

**Problem:** 20 sites sit behind thin links that drop for days; an upload can fail after we stored it, and a clock can drift while reporting itself fine. A wrong time tag is worse than no data, because the fit trusts it

**Changed:** a gateway at each site forms tracklets with ids made at the site, journals them and uploads them in batches, newest first; the API inserts if absent and acks after commit; time quality travels with every tracklet, and a daily calibration job, leased in a new orbit worker pool (DD2 and DD3 add their loops and jobs to it), measures each sensor's bias

- **Id at the site and journal:** the gateway groups a pass into one tracklet and gives it a random 128-bit id and a content hash, written to an append-only journal on mirrored disks. Every resend carries the same id. The journal keeps 14 days and never drops an unacked tracklet
- **Upload and idempotent ingest:** while the link is up, the gateway sends batches of up to 500 compressed tracklets over mutual TLS every 10 s, newest unacked first, so after an outage current data comes before history. The API runs one transaction per batch, INSERT … ON CONFLICT (tracklet_id, obs_start) DO NOTHING, and acks every stored id once the commit is on the synchronous standby. A lost ack only means a resend that dedups; the same id with a different hash is a conflict that alerts
- **Time tags:** each measurement carries the sensor's GPS-disciplined time, never arrival time, plus a time quality (locked, holdover with a growing error estimate, or free-running). At 7.5 km/s, 1 ms is \~7.5 m along track, so tracklets over 1 ms help find their object but stay out of fits
- **Catching a lying clock:** the daily calibration job fits each sensor's residuals against a few dozen reference satellites known to meters (the tasker books each sensor a few of their passes a day, DD3) and estimates time, range and angle bias. Past the limit, the sensor is degraded from its last good reference pass (the first bad data may not have uploaded yet). One transaction updates the sensor row, marks its tracklets since then excluded and the objects they touched dirty (DD2), and sets a provisional object left with no usable tracklet to decayed, as a new version on the change feed. The sensor row keeps each bad interval (from that last good pass until recalibration); ingest reads it FOR SHARE, so it can't miss a change being committed, and marks a tracklet excluded if its obs_start falls inside one, however late it uploads. The mark stays on the tracklet, so the bad interval never comes back, and good data from before it still counts

**Size:** per site \~12.5k tracklets/day × 3 KB = 37.5 MB/day, \~19 MB compressed; the journal needs 14 × 37.5 MB ≈ 525 MB. On half of a 64 kbps link (\~4 KB/s), a 3-day backlog (\~57 MB) drains in \~4 h, and the newest 2 h (\~1.6 MB) arrive in \~7 min. Ingest after a central outage: \~3k/s for a minute, \~6 batch inserts per second

**When things fail:** a link is down 3 days → the site observes from its last plan, then survey (DD3), and journals \~110 MB. The API crashes before the ack → the resend dedups. Both gateway disks die → only tracklets not yet uploaded are lost (minutes on a connected site)

**Trade-off:** I chose a journal on each gateway plus idempotent HTTPS batches over a replicated message log at every site, because 80 small sites can't each run a broker cluster for a few tracklets per second. A mirrored log fits well connected sites that need sub-second latency.

**In the interview:** "Each gateway gives every tracklet a random id when it writes it to a 14-day journal on mirrored disks, so every resend carries the same id and a new disk never reuses an old one. It uploads batches of 500, newest first, so after an outage current data comes before history. The API inserts if absent and acks only after the synchronous standby has the commit, so a lost ack just means a resend that dedups. Tracklets with over 1 ms of clock error help find their object but stay out of fits, and a daily calibration against reference satellites catches a lying clock, marks its bad tracklets excluded for good and re-fits what they touched. I chose a journal plus idempotent HTTPS over a message log at every site, because 80 small sites can't run broker clusters. Here I'd do the math: a site makes about 19 MB a day compressed; on half of a 64 kbps link a 3-day backlog drains in about 4 hours, and the newest 2 hours land in about 7 minutes."

### Step 2 · DD2 Association and orbit updates keyed by object

![Step 2 · DD2 Association and orbit updates keyed by object](diagrams/step-2.png)

#### DD2 · Arrival order, duplicates and lateness don't change an orbit

**Problem:** any tracklet may belong to any of 100k objects; tracklets arrive late, twice or out of order; two workers must never write one orbit at once; close objects must not be cross-tagged

**Changed:** the orbit worker pool gains two claim loops: association runs in parallel and only marks the object dirty; one worker at a time re-fits each dirty object from its whole stored set under a version check; a linker job, leased through job_lease, forms new objects

- **Sieve and gate:** each orbit worker keeps the 100 MB catalog in memory from the change feed, claims new tracklets newest first (60 s lease) and propagates every object once per observed minute with a fast propagator (100k × \~5 µs ≈ 0.5 s). The \~20 objects near the line of sight get the full propagator (\~2 ms) and a 99.9% chi-square gate. One passes → match; several → the best only if ≥ 100× likelier, else ambiguous (uct); none → uct, so close objects are never cross-tagged
- **Commit the match:** UPDATE tracklet SET state = associated WHERE state = new (a re-run is a no-op), and in the same transaction upsert the object's fit_queue row with dirty_seq + 1, due_at = least(due_at, now + 30 s), so sensors seeing one pass share one fit
- **Fit from the set:** the second claim loop takes due rows (SKIP LOCKED, 60 s lease) and runs a batch least-squares fit (library) over every associated tracklet in the window (\~3 days for low orbits, \~10 for high), skipping bad clocks and excluded tracklets. One transaction writes the object WHERE version = v, appends orbit_history with the tracklet-set hash, deletes the fit_queue row only if dirty_seq is unchanged (else the object is due again at once) and takes the next catalog_seq last. A stale fit fails the version check. Every object commit, the linker's included, takes catalog_seq from the one-row catalog_counter as its last statement; the row lock orders commits, so a reader polling catalog_seq > last never skips a number that commits late, as a plain sequence allows
- **New objects:** every 10 min the linker re-gates the uct tracklets new since its last run against all orbits, and the last 72 h of uct tracklets (by observation or arrival time) against objects whose orbit changed since then (so a late backlog gives the same result as an early one), then links groups of ≥ 3 of those (never excluded or bad-clock ones), over ≥ 2 passes, that fit one orbit into a provisional object (the fit loop makes it active once a later pass matches), moving them WHERE state = uct and not excluded in one transaction, rolled back if any no longer matches. Only the linker moves uct tracklets, so no two writers race

**Size:** association at peak: 40/s × 20 candidates × 2 ms ≈ 1.6 cores plus the sieve. Fits: 900k matches/day coalesce into \~700k fits ≈ 8/s, peak \~25/s × \~0.5 s ≈ 13 cores; 4 orbit workers × 16 cores leave room for outage recovery. The counter lock is held through the synchronous commit (\~5 ms), a ceiling of \~200 commits/s; even all 64 cores fitting do only 64 ÷ 0.5 s ≈ 128 fits/s, under it. Linker: 100k uct/day ÷ 144 runs ≈ 700 new per run × 40 ms ≈ 30 core-s; re-gating \~300k stored uct against the \~5k orbits changed since the last run ≈ 700 core-s, \~45 s on 16 cores (\~2 min at peak); plus orbit-from-tracklets (library) on candidate groups, inside one worker's 10 min. Storage: 270 GB of hot tracklets; one primary, a synchronous standby, 2 read replicas

**When things fail:** an orbit worker dies → others redo its claims after the 60 s lease and take over its job leases; state and version checks make that harmless. A 6-hour central outage → \~250k tracklets (\~3 min of association at 40 ms each on 64 cores) and \~80k dirty objects (80k ÷ 128 fits/s ≈ 10 min) clear in \~15 min. The primary fails → the standby takes over in \~30 s while gateways buffer

**Trade-off:** I chose a batch re-fit from the stored set over a sequential filter fed by a log partitioned by object_id, because late and duplicate tracklets become harmless and any worker can take any object with no rebalancing. A sequential filter is better at thousands of updates per second or sub-second latency.

**If there's time:** maneuvers (when many tracklets fail an object's gate, the linker's new orbit takes back the old id with a window that starts at the maneuver); dropping provisional objects not seen again within 3 days.

**In the interview:** "Association and fitting are two claim loops in one orbit worker pool. Each worker holds the 100 MB catalog in memory, propagates every object once per observed minute and gates about 20 candidates per tracklet at 99.9% chi-square. Several passing candidates stay ambiguous unless the best is 100 times likelier, so close objects aren't cross-tagged. A match only marks the object dirty. The fit loop claims it with SKIP LOCKED, re-fits from the whole stored set and commits under a version check, so order, duplicates and lateness don't change the orbit; a tracklet that arrived mid-fit leaves the object due again. A leased linker job turns agreeing uncorrelated tracklets into new objects. I chose batch re-fit over a sequential filter on per-object partitions because any worker can take any object with no rebalancing; I'd switch at thousands of updates a second. Here I'd do the math: 900k matches coalesce into 700k fits a day, peak 25 a second at half a second each, about 13 of 64 cores."

### Step 3 · DD3 Sensor tasking loop and versioned catalog reads

![Step 3 · DD3 Sensor tasking loop and versioned catalog reads](diagrams/step-3.png)

#### DD3 · Uncertainty drives tasking, and every reader sees one catalog version

**Problem:** an object's uncertainty can pass its limit within hours; sites may be offline when a plan changes; collision screening compares objects with each other, so it needs every orbit from the same moment while fits commit 25 times a second

**Changed:** the orbit worker pool gains two leased jobs: a snapshot every 10 min, and a re-plan from the latest snapshot every 15 min that gives each sensor a versioned plan its site caches; reads come from snapshots and replicas, changes from the gap-free feed

- **Snapshots and reads:** the snapshot job reads all objects and catalog_counter in one repeatable-read transaction and writes catalog-{seq} plus a delta to the object store. Because seq follows commit order, snapshot_id = catalog_seq names exactly one catalog. Screening pins a snapshot and follows /catalog/changes, which reads orbit_history by seq from a replica with no gaps. Single lookups, as_of and cached ephemeris go to replicas through the stateless API
- **Uncertainty score:** the tasker propagates each covariance 6 h ahead; score = class weight × predicted 3σ error ÷ class limit; reference-satellite passes (DD1) and provisional objects go first. No miss tracking is needed: an object that wasn't seen keeps a growing covariance, so the next plan ranks it higher
- **Greedy plan:** in score order, book each object's earliest free slot over the next 6 h on an ok sensor whose site checked in within 30 min (a degraded one gets only reference passes); high-priority objects get two sites. Tasks already sent for the next 30 min stay, so a site isn't changed mid-pass
- **Delivery:** the gateway fetches its plan every minute and on reconnect (304 if unchanged). A task carries the object's orbit, so the site computes pointing. An offline site runs its plan, then its survey pattern

**Size:** tasked demand: 10k high × 12/day + 60k normal × 4 + 30k debris × 2 = 420k observations/day against \~600k slots set aside for tasking, \~30% headroom; survey finds the other \~580k tracklets. Tasker: 100k covariances × \~2 ms ≈ 200 CPU-s plus visibility checks, \~20 s on 16 cores. Snapshot \~40 MB compressed; 1k consumers pulling 4 MB deltas take \~4 GB per 10 min

**When things fail:** the snapshot or tasker job keeps failing → sites run their 6-hour plans, then survey, and readers keep the last snapshot plus the feed; an alert at 30 min leaves hours to fix it. A site goes silent → the next plan books its tasks elsewhere. The primary fails → snapshots and replicas keep serving reads

**Trade-off:** I chose immutable snapshots plus a gap-free change feed over reading live tables, because screening needs one consistent catalog; I'd drop snapshots only if no consumer compared objects. Greedy tasking is enough with \~30% spare sensor time; an optimizer pays off only when sensors are scarce.

**In the interview:** "Collision screening compares objects, so it needs every orbit from the same moment while fits commit 25 times a second. Because catalog_seq is gap-free and follows commit order, a leased job in the worker pool writes an immutable snapshot every 10 minutes named by its seq; readers pin one and follow the change feed. Replicas serve single lookups; I'd drop snapshots only if no consumer compared objects. Every 15 minutes another leased job propagates each covariance 6 hours ahead, scores predicted error against the class limit and greedily books the earliest free slot on a sensor whose site checked in within 30 minutes. A disconnected site runs its cached plan, then survey. An object we missed keeps a growing covariance, so the next plan ranks it higher. Greedy is enough with 30% spare sensor time; an optimizer pays off only when sensors are scarce. Here I'd do the math: tasked demand is 420k observations a day against 600k slots, and planning takes about 20 seconds on 16 cores."
