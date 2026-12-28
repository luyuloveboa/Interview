# Local Delivery Service · system design, step by step

**Company tags:** `DoorDash` `Salesforce`

Whiteboard (Claude artifact): https://claude.ai/artifact/BNM2C6XuR7ohXmtLZJjLwg · PDF: [local-delivery.pdf](local-delivery.pdf)

> Part 2 · Design: precomputed reachability for fast reads; one transaction per order

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. Customers should be able to query availability of items, deliverable in 1 hour, by location (the effective availability is the union of all inventory in nearby distribution centers, DCs)
2. Customers should be able to order multiple items at the same time

Out of scope: payments, driver routing and deliveries, search and catalog APIs, cancellations and returns, restock and stock-count feeds from DCs (they apply quantity += n on the primary)

### Non-functional requirements

- **Fast availability:** an availability query answers in < 100 ms (p95)
- **No overselling:** two orders can never take the same unit; an order with several items succeeds or fails as a whole (strong consistency for ordering)
- **Availability vs consistency:** availability shown while browsing may be up to \~10 s stale; the order step is the source of truth
- **Durable and available:** a confirmed order survives losing the database primary; ordering resumes within \~30 s of a failure; browsing keeps working throughout
- **Scale:** 10k DCs, \~100k items in the catalog; 10M orders/day (\~120/s average, \~1k/s peak); \~20 availability queries per order (\~2.5k/s average, \~20k/s peak)

### API

**Core**

- GET /availability?lat=&long=&item_ids= → [{item_id, quantity}], summed over the DCs that can deliver within 1 hour
- POST /orders {lat, long, items: [{item_id, qty}]} + Idempotency-Key → order_id, status, dc_ids; 409 with the items that ran out. A retry must reuse the same lat/long; a different address needs a new key (the key is stored with a hash of the request body; same key, different body → 422 "Idempotency-Key reused with different parameters")

**Below the line**

- GET /orders/{id} → status

Auth: customer session

### Entities

**Core**

- **dc**: dc_id PK, location (lat, long)
- **inventory**: (dc_id, item_id) PK, quantity (CHECK ≥ 0)
- **order**: order_id PK, customer_id, delivery location (lat, long), status, idempotency_key, request_hash, created_at; UNIQUE (customer_id, idempotency_key)
- **order_line**: (order_id, item_id, dc_id) PK, qty

**Used by the deep dives**

- **reachability** (S3 snapshot, not in the order DB): cell_id → every (dc_id, drive-time band) that reaches it, nearest first (\~10 on average, capped at the nearest \~20) (cell = \~1 km² geohash cell)

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · availability:** client → API gateway → Availability service, which computes the straight-line distance to every DC, keeps those within \~30 km, and SUMs inventory for the requested items across them in Inventory DB

**Core 2 · order:** Order service checks each item's stock in a nearby DC, then decrements it and saves the order

**Why start here:** the shortest path that covers both core requirements; make it clear first, then fix problems one at a time

**Problems:**

1. \~20k availability queries/s at peak would hammer the same database that orders need
2. Straight-line distance isn't delivery time, and scanning all 10k DCs on every query is wasteful
3. Check-then-decrement lets two customers buy the last unit, and a multi-item order can fail half-way
4. One database with no standby: one failure stops every order in the country and can lose confirmed ones

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Fast availability: replicas and a cache

![Step 1 · DD1 Fast availability: replicas and a cache](diagrams/step-1.png)

#### DD1 · Fast availability queries

**Problem:** \~20k availability queries/s at peak, each summing 20–50 items over the \~10 reachable DCs on average (DD2), must answer in < 100 ms without slowing orders down

**Added:** read replicas; a short in-process cache; the gateway routes by coarse location

- Availability service reads from Postgres read replicas: SELECT dc_id, item_id, quantity FROM inventory WHERE dc_id IN (…) AND item_id IN (…) (the service sums per item), served by the (dc_id, item_id) primary key
- The gateway routes by coarse location, so each instance group covers a few metros. Each instance caches (dc_id, item_id) → quantity for \~5 s (\~2M entries, \~400 MB: its metros' hot pairs), sums cached values and fetches only the misses in one query
- Size: \~20k queries/s × \~500 keys ≈ 10M key reads/s before the cache; popular items near busy DCs repeat, so at \~80% hits ≈ 2M index lookups/s, \~10–20 replicas (\~100–200k lookups/s each). 80% holds if the top \~2k items × top \~100 DCs per metro dominate traffic; verify from query logs
- Numbers shown may be up to \~10 s stale (cache + replica lag); the order step re-checks on the primary (DD3)
- Orders use only the primary, so browsing load stays off it

**When things fail:** replica lag spikes → slightly staler numbers, the order step still decides; a replica down → the others take its share

**Trade-off:** I chose primary-key queries on replicas plus a 5 s cache because Postgres is good at PK lookups, there's no new store, and staleness is bounded. Preloading each metro's stock into memory with delta refreshes is better when hit rates are low or traffic grows 10×; I'd switch if replica CPU became the bottleneck.

**In the interview:** "The Availability service runs one primary-key query on Postgres read replicas: the quantity rows for the reachable DCs and requested items, summed per item in the service. The gateway routes by coarse location, so each instance group covers a few metros, and each instance caches dc and item to quantity for about 5 seconds, summing cached values and fetching only the misses in one query. Numbers can be up to 10 seconds stale, which is fine because the order step re-checks on the primary. I chose primary-key queries on replicas plus a short cache over preloading each metro's stock into memory because Postgres is good at those lookups and there's no new store; I'd switch if hit rates were low or replica CPU became the bottleneck. If replica lag spikes, numbers get a bit staler and the order still decides. Here I'd do the math: 20k queries a second times about 500 keys is 10M key reads a second; at 80% cache hits that's 2M lookups, about 10 to 20 replicas."

### Step 2 · DD2 Which DCs deliver in 1 hour: reachability

![Step 2 · DD2 Which DCs deliver in 1 hour: reachability](diagrams/step-2.png)

#### DD2 · Which DCs can deliver within 1 hour

**Problem:** "deliverable in 1 hour" depends on drive time (roads, traffic) plus picking time, not straight-line distance; calling a routing API on every query is slow and costly

**Added:** Reachability job, routing engine, a snapshot in S3 that Availability and Order services hold in memory

- The map is divided into \~1 km² cells (geohash). Drive budget = 60 min − \~15 min picking = 45 min
- Every \~15 min, the job asks a routing engine (e.g. Valhalla, with traffic) for each DC's isochrones at 15 / 30 / 45 min: \~10k routing calls per refresh, not one per query; busy metros refresh more often
- For each cell it keeps every DC that reaches it (\~10 on average; capped at the nearest \~20 in the densest cells, a stated simplification that bounds the query), with their drive-time band, and writes a new versioned snapshot to S3, never to the order database
- Availability and Order services load the newest snapshot into memory (\~30M (cell, DC) pairs, \~0.5 GB) and poll for new versions: location → cell → DCs is a local lookup in microseconds

**When things fail:**

- Job or routing engine down → keep serving the last snapshot (minutes old is fine)
- A cell with no DC in the table → nothing is deliverable there; never guess from straight-line distance
- A new DC → included from the next refresh

**Trade-off:** I chose loading the 0.5 GB snapshot into each Availability and Order instance because the lookup is local, with no extra hop or service to run. A separate Nearby DC service is better when the table grows past a few GB or many services need it; I'd split it out then.

**In the interview:** "One hour depends on drive time plus picking, not straight-line distance, so I precompute reachability. Every 15 minutes a job asks the routing engine for each DC's 15, 30 and 45 minute isochrones; 45 because about 15 minutes go to picking. For each 1 km cell it keeps every reachable DC, about 10 on average, capped at the nearest 20, and writes a versioned snapshot to S3. The Availability and Order services load it into memory and poll for new versions, so location to cell to DCs is a local lookup. I chose a snapshot in each instance over a separate Nearby DC service because there's no extra hop; I'd split it out past a few GB or if many services needed it. If the routing engine is down, we serve the last snapshot. A cell with no DC means nothing is deliverable. Here I'd do the math: 10k DCs is 10k routing calls per refresh, and about 30M cell and DC pairs is half a gigabyte in memory."

### Step 3 · DD3 No overselling: one transaction per order

![Step 3 · DD3 No overselling: one transaction per order](diagrams/step-3.png)

#### DD3 · No overselling, all-or-nothing orders

**Problem:** two customers can both see 1 unit left and both buy it; an order of 5 items must not take 3 and fail on the 4th

**Changed:** Order service places the whole order in one transaction on the primary

- First, look up (customer_id, Idempotency-Key): if that order exists, return it if request_hash matches, else 422; nothing else runs
- Candidate DCs = the reachable DCs for the delivery cell, nearest first. Plan from the primary's current stock, without locks: one DC with every item if possible, else the fewest DCs (each part is its own delivery)
- Commit in one transaction: insert the order row (UNIQUE (customer_id, key), so a concurrent duplicate waits, then returns the stored order if request_hash matches, else 422); then, in (dc_id, item_id) order to avoid deadlocks, UPDATE inventory SET quantity = quantity − q WHERE dc_id = ? AND item_id = ? AND quantity >= q; then insert the lines
- An update that matches 0 rows → roll back and re-plan with fresh numbers (up to \~3 tries, then 503 with Retry-After). 409 only when the candidate DCs together are short, and after looking up (customer_id, key) once more, in case the first try has just committed, listing those items
- Size: \~1k orders/s at peak; even the hottest row (a popular item in one DC) sees only a few orders/s

**When things fail:** database failover mid-transaction (\~30 s, DD4) → the order committed whole or not at all; the client retries with the same key and gets it back or places it

**Trade-off:** I chose one Postgres transaction with conditional decrements because it is atomic across items and DCs and \~1k orders/s fits easily. Reservations in Redis with a saga back to the DB are better for flash sales where one item takes thousands of orders/s; I'd switch if hot-row lock waits showed up in p99.

**In the interview:** "The Order service first looks up the customer and idempotency key; if the order exists it returns it when the request hash matches, else 422. Then it plans from current stock without locks: one reachable DC with every item if possible, else the fewest DCs. In one transaction on the primary it inserts the order row under the unique key, then, in dc and item order to avoid deadlocks, decrements each row only where quantity is at least q, then inserts the lines. An update matching zero rows rolls back and re-plans, up to 3 tries. I chose one Postgres transaction over Redis reservations with a saga because it's atomic across items and DCs; I'd switch for flash sales with thousands of orders a second on one item. On failover the order committed whole or not at all, so the client just retries with the same key. Here I'd do the math: about 1k orders a second at peak, and even the hottest row sees only a few a second, so one primary handles it easily."

### Step 4 · DD4 Survive failures: a synchronous standby

![Step 4 · DD4 Survive failures: a synchronous standby](diagrams/step-4.png)

#### DD4 · Survive failures with one primary

**Problem:** one database serves every DC and order. Throughput isn't the issue (\~1k orders/s fits one Postgres primary), but a failure must not lose confirmed orders or stop ordering for long

**Changed:** Inventory DB: one Postgres primary with a synchronous standby in another zone, plus the read replicas

- An order is confirmed only once the standby has its commit, so losing the primary loses no confirmed order
- Primary fails → the standby is promoted (\~30 s); orders pause and clients retry with the same Idempotency-Key; browsing continues on replicas and caches
- Reachability snapshots and the catalog don't depend on this database
- Size: stock 10k DCs × \~100k items ≈ 1B rows (\~100 GB with index; less if sparse); orders \~10M/day × \~1 KB ≈ 10 GB/day, kept 90 days (\~1 TB), then archived to S3

**When things fail:** the standby fails → the primary falls back to async commits and pages until a new standby catches up (minutes). In that window a primary failure too would lose the confirmed orders not yet copied; we accept that rare double failure over stopping orders, and if zero loss is a hard rule we run two standbys with a quorum of one, so one standby can fail with commits still synchronous

**Trade-off:** I chose one primary with a synchronous standby because \~1k orders/s and \~1 TB fit one machine and every order stays a single-node transaction. Sharding by region (metro) is better for blast-radius isolation or 10× growth; I'd shard when write load or a regional-outage requirement demanded it, keeping each order on one shard.

**In the interview:** "Throughput isn't the problem, so I keep one Postgres primary with a synchronous standby in another zone. An order is confirmed only once the standby has its commit, so losing the primary loses no confirmed order. When the primary fails, the standby is promoted in about 30 seconds; orders pause, clients retry with the same idempotency key, and browsing continues on replicas. I chose one primary with a sync standby over sharding by metro because every order stays a single-node transaction; I'd shard for regional blast-radius isolation or 10 times growth, keeping each order on one shard. If the standby fails, the primary goes async and pages; until a new standby catches up, losing the primary too could lose recent orders, a rare risk I accept. Here I'd do the math: 10k DCs times 100k items is about 1B stock rows, about 100 GB with index, and 10M orders a day at 1 KB is about 1 TB over 90 days, which fits one machine at 1k orders a second."
