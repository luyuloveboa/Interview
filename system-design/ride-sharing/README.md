# Ride-sharing (Uber) · system design, step by step

**Company tags:** `Salesforce` `DoorDash`

Whiteboard (Claude artifact): https://claude.ai/artifact/VfHukUhj7UavrJa6umGwCQ · PDF: [ride-sharing.pdf](ride-sharing.pdf)

> Part 2 · Design: latest driver positions in Redis H3 cells; one offer at a time, a conditional accept in Postgres

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. Riders should be able to enter a pickup and destination and get a fare estimate
2. Riders should be able to request a ride; nearby available drivers are matched and exactly one accepts
3. Drivers should be able to accept or decline an offer and move the ride through pickup, start and end
4. Riders should see the driver's live location while waiting and during the trip

Out of scope: ratings, scheduled rides, pooling, driver onboarding, payment processing internals (handed to a Payments service)

### Non-functional requirements

- **Low latency:** fare estimate < 500 ms; the first offer goes out < 2 s after the request; the driver's position the rider sees is ≤ \~6 s old (4 s GPS + 2 s poll)
- **Correct matching:** a ride has at most one driver and a driver at most one ride, always (strong consistency for assignment; positions may be a few seconds stale)
- **Availability:** 99.99% for requests and trips; losing one GPS update is fine, losing a ride or charging twice is not
- **Scale (assumed):** 20M rides/day (\~230/s average, \~1k/s peak); 5M drivers online at peak sending GPS every 4 s → \~1.25M updates/s; \~20 min per ride → \~300k trips in progress on average, \~1M at peak

### API

**Core**

- POST /fare-estimates {pickup, destination, product} → {quote_token, price, surge, eta, expires_at}
- POST /rides {quote_token} + Idempotency-Key → ride_id, status
- GET /rides/{id} → status, driver, vehicle, ETA · GET /rides/{id}/driver-location → lat, lng, heading, ts (polled every \~2 s once matched)
- Driver WebSocket: ↑ {lat, lng, heading, ts} every 4 s · ↓ offer {ride_id, pickup, expires_at} · ↑ accept / decline · ↑ arrived / start / end {ride_id, client_event_id}

**Below the line**

- POST /rides/{id}/cancel · ratings · receipts

Auth: OAuth tokens for riders and drivers; a driver's socket is authenticated when it connects

### Entities

**Core**

- **ride** (Ride DB): ride_id PK, city, rider_id, driver_id, status, pickup, destination, quote (price, surge), offered_driver_id, offer_expires_at, lease_until, fare, created_at
- **driver** (Ride DB): driver_id PK, city, vehicle, current_ride_id (NULL when free), offered_ride_id, offer_until
- **driver location**: driver_id → lat, lng, heading, status, ts (a Postgres row at first; Redis in DD1)

**Used by the deep dives**

- **cell** (DD1, Redis): cell:{H3 id} sorted set, driver_id → last-seen ts
- **surge, airport queue** (DD3, Redis): surge:{cell} → multiplier (2 min TTL); airport:{id} sorted set, driver_id → entered_at
- **ride_event, payment outbox** (DD4, Ride DB): (ride_id, seq) → from/to status, client_event_id; ride_id → amount, status, attempts

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · estimate:** Rider app → Ride service → Dispatch, which gets route distance and time from Maps; price = base + per km + per minute, returned as a quote

**Core 2 · request and match:** Ride service stores the ride (requested) in Ride DB and asks Dispatch to match. Dispatch asks Location service for nearby drivers (a lat/lng box query on a Postgres table) and pushes the offer to the nearest few over their sockets; the first accept wins

**Core 3 · trip:** drivers send GPS every 4 s over a WebSocket (one UPDATE each); the rider polls the driver's position; accept, arrived, start and end go over the same socket to Dispatch → Ride service, which updates the status

**Why start here:** the shortest path that covers all four; make it clear first, then fix problems one at a time

**Problems:**

1. 1.25M location writes/s and box queries over 5M rows overwhelm one SQL table
2. Offering several drivers and racing requests can give a ride two drivers, or a driver two rides
3. Concerts, airports, storms: demand jumps 10× in a few cells; prices don't react and requests fight over the same drivers
4. A trip spans \~20 min, two phones on flaky networks and several services; it must never be lost, stuck or charged twice

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Driver locations: H3 cells in Redis

![Step 1 · DD1 Driver locations: H3 cells in Redis](diagrams/step-1.png)

#### DD1 · 1.25M location updates/s, nearby search

**Problem:** 5M drivers × one update per 4 s = 1.25M writes/s, while estimates and matches need "free drivers near this point" in a few ms

**Changed:** Location store moves to a Redis cluster; Location service maps each update to an H3 cell

- Only the latest position is kept: HSET drv:{id} lat, lng, heading, cell, status, ts (TTL 30 s), and, only while free, ZADD cell:{H3 res 8} ts id (ZREM on accept); pipelined
- A res-8 cell is \~0.7 km²; nearby = the pickup cell + its ring (7 cells, \~1.2 km radius), widening to 19 cells if fewer than \~5 free drivers
- Reads ZREMRANGEBYSCORE cell -inf (now − 10 s) (writes do the same on the old cell when a driver changes cell), then HMGET current positions; a mover may sit in two cells ≤ 10 s, so dedup by driver_id
- Dispatch ranks the \~5 closest by straight-line distance, then by Maps ETA
- On accept, Dispatch writes rider_id into drv:{id} via Location service; the rider's poll reads it, and only that rider may

**Size:** ≤ 1M matched rides × 1 poll / 2 s ≈ 500k reads/s; + 2.5M write commands ≈ 3M/s at \~150k per shard → \~20 primaries + replicas; 5M × \~200 B ≈ 1 GB; 5M sockets ÷ \~50k per host ≈ 100 Location hosts

**When things fail:** a Redis primary dies → its replica is promoted; anything lost is rewritten within 4 s, so no persistence is needed. A Location host dies → its drivers reconnect to another within seconds

**Trade-off:** I chose H3 cells as sorted sets in Redis because writes are O(log n) on small keys spread over many shards, stale drivers drop out by score, and data rebuilds every 4 s. Redis GEO with one key per city is simpler and fine for small markets; I'd use it if every city fit one shard.

**In the interview:** "Drivers stream GPS every 4 s; I keep only the latest point in Redis: a hash per driver and a sorted set per H3 cell scored by time. Nearby search reads 7 cells and skips stale drivers."

### Step 2 · DD2 Matching: one offer at a time, conditional accept

![Step 2 · DD2 Matching: one offer at a time, conditional accept](diagrams/step-2.png)

#### DD2 · Never assign twice

**Problem:** two requests can pick the same nearest driver; offering several drivers lets two accept; a phone may never answer

**Changed:** Dispatch offers one driver at a time; Ride service makes every offer and accept a conditional UPDATE in Ride DB

- Offer (same-city drivers only): UPDATE driver SET offered_ride_id = r, offer_until = now() + 10 s WHERE id = d AND current_ride_id IS NULL AND (offer_until IS NULL OR offer_until < now()), and in the same transaction UPDATE ride SET offered_driver_id = d, offer_expires_at = now() + 10 s WHERE status = matching AND previous offer expired; 0 rows → roll back, next driver
- Accept: UPDATE ride SET status = accepted, driver_id = d WHERE id = r AND status = matching AND offered_driver_id = d AND offer_expires_at > now(), plus driver.current_ride_id = r, in one transaction: 1 row → confirmed, 0 → "offer expired"
- Decline or 10 s timeout → next of the \~5 candidates; then re-query and continue; no accept in 2 min → no_driver, rider told
- Rider cancel is the same kind of conditional UPDATE, so cancel and accept can't both win

**Size:** \~1k requests/s peak × \~2 offers + 1 accept ≈ 3k transactions/s; + \~3k lease renewals/s

**When things fail:** a Dispatch instance dies → rides in matching carry lease_until = now + 15 s (renewed every 5 s); a 5 s loop in each instance claims expired ones (SKIP LOCKED) and resumes. A late accept gets 0 rows → "taken"

**Trade-off:** I chose one offer at a time with conditional UPDATEs because the database picks the single winner, it's durable, and drivers aren't spammed. Offering 2–3 drivers at once with the same accept UPDATE is better when acceptance is low; I'd switch if median time to accept passed \~30 s.

**In the interview:** "Dispatch offers one driver at a time for 10 s. Offer and accept are conditional UPDATEs on the ride and driver rows in one transaction, so exactly one driver wins and no driver holds two rides."

### Step 3 · DD3 Peaks: surge per cell, batches, airport queues

![Step 3 · DD3 Peaks: surge per cell, batches, airport queues](diagrams/step-3.png)

#### DD3 · Surge and hot areas

**Problem:** when a concert ends or flights land, requests in a few cells jump 10× while drivers don't; prices must react, and greedy matching sends 20 riders after the same nearest driver

**Changed:** Dispatch prices by cell and batches hot cells; Location service counts demand and keeps airport queues in the existing Redis

- Dispatch has Location service INCR demand:{H3 res 7}:{minute} once per new request (not per nearby lookup); supply = sum of ZCOUNT (last 10 s) over the \~7 res-8 sets inside the res-7 cell (free drivers only, DD1)
- Every 30 s a loop in Dispatch (one owner per city, a lease in Redis) sets surge:{cell} = demand/supply mapped to 1.0–3.0×, smoothed, TTL 2 min
- The quote is a signed token (price, surge, expires_at 2 min): the rider pays what they saw, with no lookup
- Hot cells (demand > supply): requests are held \~1 s (first offer still < 2 s) and matched as a batch by ETA, so each driver is offered once; DD2's conditional UPDATEs still guard
- Airports: drivers inside the geofence join airport:{id} (ZADD NX entered_at), ZREM on leaving, accept or offline; pickups go to the first free head
- Per-rider request limits; no driver within 19 cells → answer at once

**Size:** a big city (\~1,000–1,300 km²) has \~200 res-7 cells (\~5 km² each) → \~200 cells / 30 s ≈ 7 surge writes/s and \~1,400 ZCOUNTs per 30 s; a stadium cell with 3k drivers is a 3k-entry set, easy for one shard

**When things fail:** the surge owner dies → its lease moves in ≤ 30 s; multipliers expire to 1.0× after 2 min, never stuck high

**Trade-off:** I chose a 30 s loop and short batches only in hot cells because they reuse Dispatch and Redis and keep normal matching instant. A streaming job (Flink) is better when pricing uses many signals or ML forecasts; I'd switch if prices had to react in under 10 s.

**In the interview:** "Every 30 s Dispatch compares requests and free drivers per H3 cell and writes a capped multiplier to Redis; quotes are signed with it. Hot cells match in 1 s batches; airports use a FIFO driver queue."

### Step 4 · DD4 Trip durability, payments, recovery

![Step 4 · DD4 Trip durability, payments, recovery](diagrams/step-4.png)

#### DD4 · Never lose, stall or double-charge a trip

**Problem:** a trip lasts \~20 min across two phones on flaky networks and several services; it must never be lost, stuck or charged twice

**Changed:** the ride row is the state machine; Ride DB is sharded by city with standbys; payment goes out through an outbox

- requested → matching → accepted → arrived → in_trip → completed (or canceled / no_driver); each step is UPDATE … WHERE status = <expected>, plus a ride_event row in the same transaction
- Phones send each step with a client_event_id; a retry returns the current state; an offline app queues and replays steps
- The rider pays the quoted price; the end-trip GPS trace (\~300 points) re-prices only on a big route change
- At request, Payments holds the quote. completed and a payment outbox row commit together; a loop in Ride service sends the charge with idempotency key ride_id until Payments confirms
- Shard by city (city in ride_id, so GET /rides/{id} finds it); a driver row moves to the new city only when free (current_ride_id IS NULL), so trip steps never commit across shards; one sync standby each

**Size:** \~6k step (1k rides/s peak × \~6 steps) + \~3k offer + \~3k lease writes ≈ 12k writes/s peak; \~2 KB/ride → \~40 GB/day; monthly partitions, old ones archived

**When things fail:** a shard primary dies → standby promoted in \~30 s, no committed step lost; phones replay. Payments down → outbox rows wait and retry. A 1 min sweep flags in_trip rides whose drv hash is gone (driver offline) for 10 min

**Trade-off:** I chose conditional updates plus an outbox in Postgres because \~12k writes/s fit, steps must commit with the driver row, and the outbox makes the charge happen once. A workflow engine (Temporal) is better when trips gain many long steps (tolls, splits, disputes); I'd switch then.

**In the interview:** "The ride row is the state machine: each step is a conditional UPDATE plus an event row. Completion and a payment outbox row commit together, and a retry loop charges with key ride_id, so nothing is charged twice."
