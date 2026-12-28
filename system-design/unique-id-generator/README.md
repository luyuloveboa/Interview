# Distributed Unique ID Generator · system design, step by step

**Company tags:** `Microsoft` `JD.com`

PDF: [unique-id-generator.pdf](unique-id-generator.pdf)

> Part 2 · Design: Snowflake-style 64-bit IDs (41-bit milliseconds, 2-bit region, 8-bit worker, 12-bit sequence) made in memory on a small ID service in each region; each node leases its worker id from a row in the region's Postgres and stops serving well before the lease can pass to anyone else; a node never issues a millisecond below the last one it used (or far ahead of the time it last read from the DB), waits out small clock steps back and drains itself on big ones

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. A service gets one unique 64-bit ID, or a batch of up to 1,000, in one call
2. IDs sort roughly by creation time: a later ID is larger, within \~20 ms across nodes (each node within 10 ms of true time; usually < 1 ms)
3. The creation time and region can be read back from an ID with no lookup

Below the line: gap-free or strictly sequential IDs, unguessable IDs (use random tokens), short human-readable codes, per-tenant formats

### Non-functional requirements

- **Never a duplicate:** across all nodes, regions, restarts and clock errors, for the life of the scheme
- **Fast:** p99 < 2 ms per call inside a region
- **Available:** 99.99%, no single point of failure; each region works alone; a lease DB outage of up to \~4.5 min doesn't stop generation
- **Scale (assumed):** 1M IDs/s peak over 3 regions (\~330k/s each), most calls ask for 1 ID; 41 bits of ms = 2^41 ms ≈ 69 years from a 2026-01-01 epoch; 12 bits of sequence = 4,096 IDs per ms per node, a \~4M/s ceiling per node

### API

**Core**

- POST /ids {count ≤ 1,000} → {ids: [string]} (gRPC NextIds(count) → repeated fixed64). JSON carries strings, because JavaScript loses precision above 2^53
- Decode is a client library function, no call: ts = (id >> 22) + epoch, region = (id >> 20) & 3, worker = (id >> 12) & 255, seq = id & 4095

### Entities

**Core**

- **ID** (not stored): 0 sign bit | 41 bits ms since epoch | 2 bits region | 8 bits worker | 12 bits sequence
- **id_seq** (Step 0, ID DB): one Postgres sequence, plus an (id, created_at) table

**Used by the deep dives**

- **worker_lease** (DD2, ID DB, one per region): worker_id PK (0–255), holder (node instance id), lease_until, last_ms (DD3: highest ms issued, saved at each renewal)

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · get IDs:** a service calls ID service, which runs nextval on one Postgres sequence (n values for a batch) and returns them

**Core 2 · sorted:** the sequence only grows, so a later ID is larger

**Core 3 · read time:** ID service inserts (id, created_at) in the same call; decode is a lookup

**Why start here:** a ticket server is the simplest thing that is unique, 64-bit and sorted; then fix its problems one at a time

**Problems:**

1. Every ID is a write on one primary: 1M/s is \~20× what it can take, it adds a round trip, and it is a single point of failure; failing over to an async replica can hand out the same numbers again
2. Making IDs in memory on many nodes needs a unique worker id per node; hand-set ids collide when nodes autoscale, redeploy, pause and come back, or run in a second region
3. Time-based IDs trust the clock: NTP stepping back, or a restart on a slow clock, re-issues the same (ms, worker, seq), and skew between nodes blurs the order

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Snowflake IDs made in memory

![Step 1 · DD1 Snowflake IDs made in memory](diagrams/step-1.png)

#### DD1 · 1M IDs/s with no database on the hot path

**Problem:** one write per ID can't reach 1M/s, adds latency, and makes the DB a single point of failure; we still need 64 bits, time order and a readable timestamp

**Changed:** each ID service node builds IDs in memory from its clock, its worker id and a counter; the DB only gives a node its worker id at start (a hand-set table here, leases in DD2)

- **Layout:** 41 bits ms since 2026-01-01 | 2 bits region | 8 bits worker | 12 bits sequence. Time is the high bits, so IDs sort by ms, then by node, then by counter
- **Generate:** under one lock the node keeps (last_ms, seq). Same ms → seq + 1; a new ms → seq = 0. A batch of n takes n sequence values in one step; if the ms runs out, it waits for the next ms and goes on
- **Sequence overflow:** seq reaches 4,096 within one ms → spin until the clock ticks (≤ 1 ms), never wrap
- **Clients:** gRPC with client-side load balancing over ≥ 2 nodes per zone; a timeout retries on another node. A lost response only leaves a gap, which is allowed
- **A service, not a library:** 256 worker ids per region can't cover thousands of pods, and clocks are watched on \~14 nodes per region, not on every host

**Size:** 1M calls/s at \~50k calls/s per node (4 cores) = 20 nodes; run 2× for zone loss and spikes → \~40 nodes, \~14 per region. Each node at peak: 1M / 20 = 50k IDs/s = 50 per ms, \~1% of 4,096

**When things fail:** a node dies → clients retry on another, IDs it gave out are still unique; the DB is down → running nodes don't notice, only new nodes can't start

**Trade-off:** I chose Snowflake because it is 64 bits, sorted by time and needs no coordination per ID. UUIDv7 is also sorted and needs no worker ids, but takes 128 bits; I'd use it where keys can be 128 bits. Blocks of 1,000 numbers from the DB (segments) give dense IDs with no clock risk, but sort only roughly per block; I'd use them if clocks proved unreliable.

**In the interview:** "I drop the ticket server and make IDs in memory, Snowflake style: 41 bits of milliseconds since a custom epoch, 2 bits of region, 8 bits of worker id, 12 bits of sequence. Time is the high bits, so IDs sort by time and the timestamp is just a shift. Each node keeps the last millisecond and a counter under one lock; a batch takes several counter values at once. If the counter hits 4,096 inside one millisecond, the node waits for the next millisecond instead of wrapping. It runs as a small service, not a library, because 8 worker bits can't cover thousands of pods and I only want to watch clocks on a few nodes. A failed call just retries elsewhere; gaps are fine. I chose it over UUIDv7 because we need 64 bits, and over DB segments because those sort only per block. Here I'd do the math: 1M IDs a second at 50k calls per node is 20 nodes, 40 with headroom, and 50 IDs per millisecond per node is about 1% of the 4,096 the sequence allows."

### Step 2 · DD2 Worker ids from leases, region bits

![Step 2 · DD2 Worker ids from leases, region bits](diagrams/step-2.png)

#### DD2 · No two live nodes ever share a worker id

**Problem:** nodes come and go with autoscaling and deploys; a node can freeze (GC, VM pause) and wake up still believing it owns its id; a second region must not collide with the first

**Changed:** each node leases a worker id from a worker_lease row in the ID DB it already uses; each region has its own ID DB and a fixed region value in the top 2 bits

- **Claim** at start: UPDATE worker_lease SET holder = me, lease_until = now() + 10 min WHERE worker_id = (SELECT worker_id FROM worker_lease WHERE lease_until < now() AND last_ms < now() in ms ORDER BY lease_until LIMIT 1 FOR UPDATE SKIP LOCKED) RETURNING worker_id, last_ms, now(). The node serves only once its own clock is past both last_ms and that claim time (DD3)
- **Renew** every 30 s: UPDATE … SET lease_until = now() + 10 min, last_ms = highest ms issued WHERE worker_id = w AND holder = me. 0 rows → stop serving and restart
- **Stop before anyone can take it:** the node first reads the ms it will put in an ID, then checks that less than 5 min has passed since it sent its last successful renewal, on CLOCK_BOOTTIME (plain CLOCK_MONOTONIC skips suspended time) and on the wall clock; either one past 5 min stops it. The lease runs 10 min from the DB's commit, so the node is silent ≥ 5 min before the id can be claimed again; a node frozen before the check stops when it wakes, and one frozen after it issues only the old ms it had read, which the next owner never uses
- **Release** on shutdown: stop serving, then set lease_until = now() and last_ms; the next holder still waits for its clock to pass last_ms
- **Regions:** region bits come from config (4 regions); worker ids are unique only within a region, so no call ever crosses regions, and a region outage touches no other region

**Size:** 40 nodes renewing every 30 s ≈ 1.3 writes/s, the same Postgres, now off the hot path. A rolling deploy of 14 nodes holds at most \~28 of 256 ids per region (released ids are free at once; crashed ones after 10 min)

**When things fail:** the ID DB is down → running nodes keep serving for 4.5–5 min (a **synchronous** standby is promoted in \~30 s, so no committed claim or renewal is lost), new nodes wait; a node loses its lease → renewal finds 0 rows and it stops; a clock-broken node left a future last_ms → claims skip that id

**Trade-off:** I chose leases in the existing Postgres (with a synchronous standby) because it is already there, needs \~1 write/s, and a conditional UPDATE gives one owner per id. ZooKeeper or etcd sessions are better when the company already runs them for membership; I'd use them then, with the same stop-before-expiry rule.

**In the interview:** "Every node leases its worker id from a row in the region's Postgres, now off the hot path, with a synchronous standby so a failover never loses a claim. At start it claims a free row with an UPDATE using SKIP LOCKED, getting a 10-minute lease, and renews every 30 seconds with a condition on holder, so a stolen lease shows up as zero rows. The key special case is a node that freezes and wakes up: every call reads its millisecond first, then checks a clock that counts suspended time, and stops if 5 minutes have passed since it sent its last good renewal. The lease runs 10 minutes from the commit, so the old owner is silent before anyone can claim the id. On shutdown it releases the row, and the next holder waits until its clock passes the saved last_ms. I chose Postgres over ZooKeeper because it's already there. Here I'd do the math: stopping at 5 minutes against a 10-minute lease leaves at least 5 minutes of silence; 40 nodes renewing every 30 seconds is about 1.3 writes a second, so Postgres is fine."

### Step 3 · DD3 Clocks going backwards

![Step 3 · DD3 Clocks going backwards](diagrams/step-3.png)

#### DD3 · Never re-issue a millisecond, keep nodes in sync

**Problem:** if a node's clock goes back, it would re-issue (ms, worker, seq) values it already used; a node with a bad clock also breaks the time order between nodes

**Changed:** each node refuses any ms below the last one it used (the same ms just continues the counter) or more than 1 s ahead of the DB's time; time sync is set to slew, not step; nodes with a big offset drain themselves

- **Running:** now < last_ms by ≤ 5 ms → sleep until the clock passes last_ms; by more → mark unhealthy, stop serving and alert. The node keeps its lease and last_ms; if its offset is still > 10 ms after 1 min, its VM is replaced (a process restart would not fix the clock; chrony steps only at boot), and DD2's claim rule makes the new node safe
- **Restart or replacement:** last_ms in memory is gone, so DD2's claim rule covers it: serve only when the clock is past the row's last_ms and the claim time. The old owner stopped ≥ 5 min before the lease ended, so its IDs are older than any the new owner makes
- **Clock setup:** chrony against the cloud time service; it may step the clock only at boot, before the node serves; after that it slews at most 500 ppm, so it never goes backwards. Leap seconds are smeared, so no second repeats
- **Order across nodes:** a health check every 10 s reads chrony's offset; > 10 ms → drain, so two serving nodes are at most \~20 ms apart. The cloud service usually keeps offsets < 1 ms, so cross-node order is usually that tight
- **Clock jumps forward:** before each call the node checks the ms against (DB now() at its last renewal + elapsed time); more than 1 s ahead → refuse and drain, so it never issues far-future ms that a crash could leave unsaved. A small jump is saved as last_ms at renewal and keeps that id out of claims until real time passes it

**Size:** slewing at 500 ppm fixes a 10 ms offset in 20 s. A 5 ms wait at 50 IDs per ms delays \~250 calls by ≤ 5 ms on one node, too rare to move the p99; real backward jumps come only from manual steps or VM migrations

**When things fail:** a VM migration steps the clock back 2 s → that node drains, the other 13 in the region carry its load, and since slewing 2 s would take \~67 min its VM is replaced after 1 min, and the new one boots with a stepped clock and serves in \~1–2 min; time sync is lost → offsets grow slowly at a few ppm, and nodes drain one by one past 10 ms, long before a duplicate is possible

**Trade-off:** I chose wait or drain because a duplicate ID is worse than one node out for a few seconds, and the region has \~13 others. Running ahead on a logical clock (keep using last_ms and count up) keeps a lone node serving through a jump; I'd switch to it if each region had very few nodes.

**In the interview:** "The danger is a clock going back and re-issuing IDs. So a node never issues a millisecond below the last one it used; the same millisecond just continues the counter. Behind by 5 milliseconds or less, it waits; further, it stops serving, and if the offset hasn't cleared in a minute its VM is replaced, because chrony steps the clock only at boot. The new node has no memory of last_ms, so the lease row covers it: the new owner serves only when its clock is past the saved last_ms and the claim time. It also refuses a millisecond over a second ahead of the database time it last saw, so a forward jump can't leave unsaved future IDs. Chrony slews at most 500 ppm, leap seconds are smeared, and a health check drains any node more than 10 ms off, so nodes are at most 20 ms apart. I chose drain over a logical clock: a duplicate is worse than one node out briefly. Here I'd do the math: 500 ppm fixes 10 milliseconds in 20 seconds, but a 2-second step would take 67 minutes, hence replacing the VM."
