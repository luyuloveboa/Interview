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

Out of scope: vehicle classes (XL, Black), ratings, scheduled rides, pooling, driver onboarding, payment processing internals (handed to a Payments service)

### Non-functional requirements

- **Low latency:** fare estimate < 500 ms; the first offer goes out < 2 s after the request; the driver's position the rider sees is ≤ \~6 s old (4 s GPS + 2 s poll)
- **Correct matching:** a ride has at most one driver and a driver at most one ride, always (strong consistency for assignment; positions may be a few seconds stale)
- **Availability:** 99.99% for requests and trips; losing one GPS update is fine, losing a ride or charging twice is not
- **Scale (assumed):** 20M rides/day (\~230/s average, \~1k/s peak); 5M drivers online at peak sending GPS every 4 s → \~1.25M updates/s; \~20 min per ride → \~300k trips in progress on average, \~1M at peak

### API

**Core**

- POST /fare-estimates {pickup, destination} → {quote_token, price, surge, eta, expires_at}
- POST /rides {quote_token} + Idempotency-Key → ride_id, status
- GET /rides/{id} → status, driver, vehicle, ETA · GET /rides/{id}/driver-location → lat, lng, heading, ts (polled every \~2 s once matched)
- Driver WebSocket: ↑ {lat, lng, heading, ts} every 4 s · ↓ offer {ride_id, pickup, expires_at} · ↑ accept / decline / arrived / start / end {ride_id, client_event_id}

**Below the line**

- POST /rides/{id}/cancel · ratings · receipts

Auth: OAuth tokens for riders and drivers; a driver's socket is authenticated when it connects

### Entities

**Core**

- **ride** (Ride DB): ride_id PK, city, rider_id, idempotency_key (unique with city, rider_id), driver_id, status, pickup, destination, quote (price, surge), lease_until, fare, created_at
- **driver** (Ride DB): driver_id PK, city, vehicle, current_ride_id (NULL when free), offered_ride_id, offer_until
- **driver location**: driver_id → lat, lng, heading, status, ts (a Postgres row at first; Redis in DD1, plus cell, host, rider_id)

**Used by the deep dives**

- **cell** (DD1, Redis): cell:{H3 id} sorted set, driver_id → last-seen ts
- **surge** (DD3, Redis): surge:{cell} → multiplier (2 min TTL); demand:{cell}:{minute} → request count
- **ride_event, payment outbox** (DD4, Ride DB): (ride_id, seq) → from/to status, client_event_id; ride_id → op (charge / release), amount, status, attempts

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

- Only the latest position is kept: HSET drv:{id} lat, lng, heading, cell, status, host, ts (TTL 30 s), and, only while free, ZADD cell:{H3 res 8} ts id (ZREM on accept); pipelined
- A res-8 cell is \~0.7 km²; nearby = the pickup cell + its ring (7 cells, \~1.2 km radius), widening to 19 cells if fewer than \~5 free drivers
- Reads ZREMRANGEBYSCORE cell -inf (now − 10 s) (writes do the same on the old cell when a driver changes cell), then HMGET current positions; a mover may sit in two cells ≤ 10 s, so dedup by driver_id
- Dispatch ranks the \~5 closest by straight-line distance, then by Maps ETA
- On accept, Dispatch writes rider_id into drv:{id} via Location service (retried until acked); the rider's poll reads it, and only that rider may
- On each socket connect, Location service sets host (the Location host holding the socket) and loads status and rider_id from Ride service (driver.current_ride_id → ride.rider_id, one indexed read) before the socket takes the app's queued steps, so a replayed end can't be overwritten by the reload, and a phone back after > 30 s offline, or a lost status write, is repaired

**Size:** ≤ 1M matched rides × 1 poll / 2 s ≈ 500k reads/s; + 2.5M write commands ≈ 3M/s at \~150k per shard → \~20 primaries + replicas; 5M × \~200 B ≈ 1 GB; 5M sockets ÷ \~50k per host ≈ 100 Location hosts

**When things fail:** a Redis primary dies → its replica is promoted; anything lost is rewritten within 4 s, so no persistence is needed. A Location host dies → its drivers reconnect to another within seconds, which resets host and reloads their state

**Trade-off:** I chose H3 cells as sorted sets in Redis because writes are O(log n) on small keys spread over many shards, stale drivers drop out by score, and data rebuilds every 4 s. Redis GEO with one key per city is simpler and fine for small markets; I'd use it if every city fit one shard.

**In the interview:** "I keep only each driver's latest point, in Redis. Each update writes a hash per driver with a 30-second TTL and, only while the driver is free, adds them to a sorted set for their H3 resolution 8 cell, scored by time. Nearby search reads the pickup cell and its ring, 7 cells or about 1.2 km, widening to 19 if needed, and trims entries older than 10 seconds. On connect, Location service notes the socket's host and reloads the driver's ride state from Ride service, so a phone back from a long gap is repaired. If a Redis primary dies, the replica takes over and anything lost is rewritten within 4 seconds. I chose cells over Redis GEO per city because writes spread over many shards; GEO is fine if every city fits one shard. Here I'd do the math: 5M drivers every 4 seconds is 1.25M updates, about 2.5M write commands plus 500k rider polls, so 3M a second at 150k per shard, about 20 primaries."

### Step 2 · DD2 Matching: one offer at a time, conditional accept

![Step 2 · DD2 Matching: one offer at a time, conditional accept](diagrams/step-2.png)

#### DD2 · Never assign twice

**Problem:** two requests can pick the same nearest driver; offering several drivers lets two accept; a phone may never answer

**Changed:** Dispatch offers one driver at a time; Ride service makes every offer and accept a conditional UPDATE in Ride DB. Dispatch stays its own service so the matching and surge loops scale and deploy apart from trip state

- Offer (same-city drivers only): UPDATE driver SET offered_ride_id = r, offer_until = now() + 10 s WHERE id = d AND current_ride_id IS NULL AND (offer_until IS NULL OR offer_until < now()); 0 rows → next driver. The offer lives only on the driver row
- Accept, in one transaction: UPDATE ride SET status = accepted, driver_id = d WHERE id = r AND status = matching, and UPDATE driver SET current_ride_id = r WHERE id = d AND offered_ride_id = r AND offer_until > now(): both match → confirmed, either 0 rows → roll back, "offer expired" (if the ride's driver_id is already d, it is a repeat whose reply was lost: return the ride's current status)
- Offers and answers ride the driver's socket: Dispatch asks Location service, which reads host from drv:{id} and forwards the offer to that host to push; accept or decline comes back the same way to Dispatch, which has Ride service run the UPDATEs
- Decline sets offer_until = now() (WHERE offered_ride_id = r), so the driver can get the next offer at once; decline or 10 s timeout → next of the \~5 candidates; then re-query and continue; no accept in 2 min → no_driver, rider told
- Rider cancel is the same kind of conditional UPDATE, so cancel and accept can't both win

**Size:** \~1k requests/s peak × \~2 offers + 1 accept ≈ 3k transactions/s; + \~3k lease renewals/s

**When things fail:** a Dispatch instance dies, or Ride service dies before handing a new ride over → every ride carries lease_until = now + 15 s from its insert until it is accepted (renewed every 5 s); a 5 s loop in each Dispatch instance claims expired requested or matching ones (SKIP LOCKED), has Ride service repeat the card hold (DD4) with the same key, and resumes. A late accept gets 0 rows → "taken"

**Trade-off:** I chose one offer at a time with conditional UPDATEs because the database picks the single winner, it's durable, and drivers aren't spammed. Offering 2–3 drivers at once with the same accept UPDATE is better when acceptance is low; I'd switch if median time to accept passed \~30 s.

**In the interview:** "I offer one driver at a time, for 10 seconds, so drivers aren't spammed, and the database picks the winner. The offer is a conditional UPDATE on the driver row, only if they have no ride and no live offer; zero rows, next driver. Location service pushes it through the socket host stored in the driver hash. Accept, in one transaction, sets the ride to accepted only if it's still matching, and sets the driver's current ride only if that driver's offer is for this ride and not expired: zero rows means 'offer expired', unless this driver already has the ride. A decline ends the offer at once. Rider cancel is the same kind of update, so cancel and accept can't both win. A dead Dispatch instance's rides are claimed when their 15-second lease expires. I'd offer two or three drivers at once if median time to accept passed 30 seconds. Here I'd do the math: 1k requests a second at peak, two offers and one accept each, is 3k transactions a second plus 3k lease renewals."

### Step 3 · DD3 Peaks: surge per cell, batches

![Step 3 · DD3 Peaks: surge per cell, batches](diagrams/step-3.png)

#### DD3 · Surge and hot areas

**Problem:** when a concert ends or flights land, requests in a few cells jump 10× while drivers don't; prices must react, and greedy matching sends 20 riders after the same nearest driver

**Changed:** Dispatch prices by cell and batches hot cells; Location service counts demand in the existing Redis

- Dispatch has Location service INCR demand:{H3 res 7}:{minute} once per new request (not per nearby lookup); supply = sum of ZCOUNT (last 10 s) over the \~7 res-8 sets inside the res-7 cell (free drivers only, DD1)
- Every 30 s a loop in Dispatch (one owner per city, a lease in Redis) sets surge:{cell} = demand/supply mapped to 1.0–3.0×, smoothed, TTL 2 min
- The quote is a signed token (rider_id, pickup, destination, price, surge, expires_at 2 min): POST /rides checks the signature, the expiry and that rider_id is the caller, so the rider pays what they saw with no lookup, and a quote can't be replayed for another trip or account
- Hot cells (demand > supply): requests are held \~1 s (first offer still < 2 s) and matched as a batch by ETA, so each driver is offered once; DD2's conditional UPDATEs still guard

**Size:** a big city (\~1,000–1,300 km²) has \~200 res-7 cells (\~5 km² each) → \~200 cells / 30 s ≈ 7 surge writes/s and \~1,400 ZCOUNTs per 30 s; a stadium cell with 3k drivers is a 3k-entry set, easy for one shard

**When things fail:** the surge owner dies → its lease moves in ≤ 30 s; multipliers expire to 1.0× after 2 min, never stuck high

**Trade-off:** I chose a 30 s loop and short batches only in hot cells because they reuse Dispatch and Redis and keep normal matching instant. A streaming job (Flink) is better when pricing uses many signals or ML forecasts; I'd switch if prices had to react in under 10 s.

**In the interview:** "Each new request increments a demand counter for its resolution 7 cell, and supply is the count of free drivers seen in the last 10 seconds across its 7 smaller cells. Every 30 seconds one Dispatch loop per city, holding a Redis lease, maps demand over supply to a smoothed multiplier from 1.0 to 3.0 with a 2-minute TTL. The quote is a signed token bound to the rider and the trip, so the rider pays what they saw. In hot cells, requests are held about a second and matched as a batch by ETA, so 20 riders don't chase one driver. If the surge owner dies, its lease moves within 30 seconds, and multipliers expire to 1.0 after 2 minutes. A 30-second loop reuses Dispatch and Redis; I'd move to Flink if prices had to react in under 10 seconds. Here I'd do the math: a big city has about 200 res-7 cells, so about 7 surge writes a second."

### Step 4 · DD4 Trip durability, payments, recovery

![Step 4 · DD4 Trip durability, payments, recovery](diagrams/step-4.png)

#### DD4 · Never lose, stall or double-charge a trip

**Problem:** a trip lasts \~20 min across two phones on flaky networks and several services; it must never be lost, stuck or charged twice

**Changed:** the ride row is the state machine; Ride DB is sharded by city with standbys; payment goes out through an outbox

- requested → matching → accepted → arrived → in_trip → completed (or canceled / no_driver); each step is UPDATE … WHERE status = <expected>, plus a ride_event row in the same transaction; completed or canceled also sets the driver's current_ride_id = NULL in that transaction, and Ride service has Location service mark drv:{id} free and clear rider_id (retried until acked; a reconnect also reloads it from Ride DB, DD1), so the next GPS update re-adds the driver to their cell (DD1)
- Phones send each step with a client_event_id; a retry, accept included, returns the current state and rewrites drv:{id} from the driver row (as on connect, DD1), in case the first try died before that write; an offline app queues and replays steps
- The rider pays the quoted price
- Request once: POST /rides inserts the ride ON CONFLICT (city, rider_id, idempotency_key) DO NOTHING; a retry gets the existing ride back, so it never starts a second match. The card hold uses ride_id:hold as its key, so it is placed once
- At request, Payments places a card hold for the quoted price (from the signed token). completed and a payment outbox row commit together; a loop in Ride service sends the charge with idempotency key ride_id:charge until Payments confirms (a release uses ride_id:release). A ride that ends as no_driver or canceled writes a release row instead, so the hold doesn't sit on the rider's card for days
- Shard by city (city in ride_id, so GET /rides/{id} finds it); a driver row moves to the new city only when free (current_ride_id IS NULL), so trip steps never commit across shards; one sync standby each

**Size:** \~6k step (1k rides/s peak × \~6 steps) + \~3k offer + \~3k lease writes ≈ 12k writes/s peak; \~2 KB/ride → \~40 GB/day; finished rides move to S3 after 30 days, so \~1.2 TB live (no monthly partitions: a Postgres unique index can't span them, and the idempotency key needs one)

**When things fail:** a shard primary dies → standby promoted in \~30 s, no committed step lost; phones replay. Payments down → outbox rows wait and retry. A 1 min sweep flags in_trip rides whose drv hash is gone (driver offline) for 10 min

**Trade-off:** I chose conditional updates plus an outbox in Postgres because \~12k writes/s fit, steps must commit with the driver row, and the outbox makes the charge happen once. A workflow engine (Temporal) is better when trips gain many long steps (tolls, splits, disputes); I'd switch then.

**In the interview:** "The ride row is the state machine: requested, matching, accepted, arrived, in trip, completed. Each step is an UPDATE conditioned on the expected status, plus a ride_event row in the same transaction; completion or cancel also clears the driver's current ride, and Ride service has Location service mark them free, retrying until it acks, so they rejoin their cell. A retried request hits a unique idempotency key and returns the same ride; phones send each step with a client_event_id, so a retry returns the current state. Completion and a payment outbox row commit together, and a loop charges with ride_id:charge as the idempotency key until Payments confirms. Ride DB is sharded by city, so steps never cross shards. A dead primary fails over to its sync standby in about 30 seconds. I chose this over Temporal because 12k writes a second fit and each step commits with the driver row; I'd switch when trips gain tolls, splits or disputes. Here I'd do the math: 1k rides a second at about 6 steps, plus offers and leases, is about 12k writes a second."
