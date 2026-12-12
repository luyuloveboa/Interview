# Hotel Room Availability · system design, step by step

**Company tags:** `Ramp`

> Part 2 · Design: inventory is one row per (hotel, room type, night), sharded by hotel, so a stay of any length is a single-shard transaction that locks its nights in order and moves rooms into a 10-minute hold; search and hotel pages read an in-memory availability index that every search node holds whole, fed by change data capture a second or two behind; holds and confirms always re-check the database, so a stale index can show a room that is gone but can never sell it; partners push absolute room counts, and we subtract our own sales until the partner's count shows them, so a stale push can't undo a sale; a weekly resync and a daily reservation check catch drift

Diagrams are Mermaid. Orange = new or changed in that step. Hold, then confirm, with a conditional update and an expiry works as in [Ticketmaster](../ticketmaster/README.md); authorize, capture and void with idempotency keys as in [Payment](../payment/README.md); retries for partners that only take bookings by message as in [Webhook Delivery](../webhook-delivery/README.md). This design focuses on what differs: a hotel sells counts of identical rooms per room type, not numbered seats; a booking spans several nights that must all succeed together; and the same rooms are sold on other channels, so our count is never the whole truth.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. Users search a city with check-in, check-out, rooms and guests, and see hotels that have a room type free for every night, with the total price
2. Users open a hotel and see each room type's availability and price for those dates
3. Users book: rooms are held for 10 minutes while they pay, then confirmed; no room is ever sold twice
4. Hotels, through their channel managers, push availability and rates; rooms they sell elsewhere must disappear from our site, and our bookings must reach them

Below the line: free-text and map search, ranking and personalization, rate plans (refundable, breakfast), taxes and currency, minimum-stay rules, reviews, modifying a booking

### Non-functional requirements

- **No overbooking:** we never confirm more rooms than the hotel gave us for any night (strong consistency on hold and confirm)
- **Fast:** search and hotel page < 300 ms at p99; hold < 500 ms; confirm < 10 s including payment and the partner
- **Availability vs consistency:** search and hotel pages may be a few seconds stale and stay up when the inventory database is down; hold and confirm read only the primary
- **Fresh:** a change (a sale, a partner update) shows in search within \~2 s at p99; a hold that fails because the index was stale should be < 1% of holds
- **Scale (assumed):** 1M hotels in 50k cities (largest \~5k hotels), \~5 room types each, sold 365 nights ahead → 5M room types and 1.8B (room type, night) rows; 200M searches/day (\~2.3k/s, peak \~10k/s) plus as many hotel-page views; 3M holds/day (\~35/s, peak \~150/s); 1M bookings/day (\~12/s, peak \~50/s), stays average 3 nights (max 30); partners send 40M updates/day (\~460/s, peak \~1.5k/s), \~10 rows each

### API

- GET /search?city=&checkin=&checkout=&rooms=&guests=&filters=&sort=&cursor= → hotels, cheapest fitting room type and total price for each
- GET /hotels/{id}/availability?checkin=&checkout=&rooms=&guests= → room types, nightly prices, total
- POST /holds {hotel_id, room_type_id, checkin, checkout, rooms} + Idempotency-Key → {booking_id, total, expires_at} or 409 sold out
- POST /bookings/{id}/confirm {payment_token} → state (confirmed / confirming / failed) · GET /bookings/{id} · POST /bookings/{id}/cancel
- From partners: POST /partner/updates [{hotel_id, room_type_id, from, to, available, price, stop_sell, as_of}] → 202
- To partners: reserve and cancel {booking_id (their idempotency key), room type, nights, rooms, guest} → accepted {partner_ts} / rejected

### Entities

- **hotel, room_type** (Postgres catalog): hotel_id, city_id, geo, stars, amenities, partner_id, mode (pooled / allotment), time zone; room_type_id, hotel_id, max_occupancy
- **inventory** (Postgres, sharded by hotel_id): (hotel_id, room_type_id, night) PK, night in the hotel's local date; partner_avail, partner_as_of, unreflected, held, price, stop_sell. available = partner_avail − unreflected − held (never shown below 0)
- **booking** (same shard): booking_id PK (prefixed with hotel_id, so confirm, GET and cancel route to the shard), user_id, hotel_id, room_type_id, checkin, checkout, rooms, total (locked at hold), status (held / paying / confirmed / failed / expired / cancelled), expires_at, idempotency_key (unique per user), partner_ts, payment_status
- **booking_night** (same shard): (hotel_id, room_type_id, night, booking_id) PK, rooms, ack_ts (null in allotment mode), reflected; partial index on reflected = false AND ack_ts not null
- **availability index** (in memory on every search node): per room type 365 cells {available, price, stop_sell}, plus hotel attributes per city

## Part 2 · Design, step by step

### Step 0 · Baseline (high-level design)

```mermaid
flowchart LR
  U[Users] -- "search, hotel page, book" --> API[Hotel API]
  API -- "SQL: hotels in city JOIN nights" --> DB[(Postgres: hotels, inventory, bookings)]
  API -- "charge card" --> PAY[Payment service]
  CM[Partner channel managers] -- "push counts and rates" --> API
```

#### Step 0: works, but has problems

**Core 1 · search:** one SQL query joins the city's hotels with their inventory rows for the nights, keeps room types free on every night, sums the price

**Core 2 · hotel page:** the same query for one hotel

**Core 3 · book:** read the nights, check rooms are free, charge the card, insert the booking and add to sold

**Core 4 · partners:** each push overwrites the rows it covers

**Why start here:** the simplest thing that meets every functional requirement; then fix the problems one by one

**Problems:**

1. Check, then write: two users both see the last room and both book it; a crash after the charge leaves a paid booking with no room
2. A big-city search reads 5k hotels × 5 room types × 3 nights = 75k rows; 10k searches/s is \~750M row reads/s on the database that also takes bookings
3. A partner push computed before our sale reached it overwrites our count, so the room we just sold shows free again; rooms sold elsewhere at the same moment overbook; nothing notices when our counts drift from the hotel's

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Inventory per night, atomic multi-night holds

```mermaid
flowchart LR
  U[Users] -- "hold + Idempotency-Key, confirm" --> BK[Booking service]:::new
  BK -- "one transaction: lock nights in order, held += rooms" --> DB[(Postgres, sharded by hotel_id: inventory, bookings)]:::new
  BK -- "authorize, capture, void" --> PAY[Payment service]
  SW[Hold sweeper, per shard]:::new -- "held past expires_at: expire, held -= rooms" --> DB
  RC[Reconciler]:::new -- "paying over 15 min: fail, void, release; confirmed not captured: capture" --> DB
  classDef new stroke:#f60,stroke-width:3px
  class BK,DB,SW,RC new
```

#### DD1 · No room is sold twice, and an abandoned checkout frees its rooms

**Problem:** a stay is several nights that must all be free at once; payment takes minutes, so rooms must be reserved without locking anything during it, and released if the user walks away

**Changed:** counters per (hotel, room type, night) in a database sharded by hotel_id; a hold moves rooms into `held` for every night in one transaction; confirm moves them out; every status change of a booking updates the counters in the same transaction

- **Hold:** INSERT the booking (held, expires_at = now + 10 min) ON CONFLICT (user_id, idempotency_key) DO NOTHING; a conflict returns the existing booking. Then SELECT the stay's nights ORDER BY night FOR UPDATE; if a night is missing, stop_sell, or has available < rooms, roll back and return 409. Else held += rooms on each night, insert booking_night rows, store total = Σ price × rooms, commit. Locking in night order means two overlapping stays can't deadlock
- **Why one shard:** every row of one hotel lives on one shard, so even a 30-night stay is one local transaction with no two-phase commit
- **Confirm:** held → paying WHERE status = held AND expires_at > now, and expires_at = now + 15 min; a repeat sees paying or confirmed and returns it. Then authorize (key booking_id:auth), then one transaction: held −= rooms and unreflected += rooms on each night, booking → confirmed WHERE status = paying. Then capture (key booking_id:capture). DD3 adds the partner's accept between authorize and this commit
- **Failure:** a decline or error → paying → failed WHERE status = paying, held −= rooms in the same transaction; only if that matched, void (key booking_id:void). The reconciler does the same for paying older than 15 min, and re-sends capture (same key) for confirmed bookings whose payment_status isn't captured, so a crash between commit and capture can't leave a room sold but unpaid. Both transitions are conditional on status under the booking's row lock, so a late success and the reconciler can't both win
- **Expiry:** the sweeper runs every 10 s per shard: held bookings past expires_at, FOR UPDATE SKIP LOCKED; each one, in its own transaction, held → expired WHERE status = held, then held −= rooms. The status change is the guard, so a room is released exactly once; an expired hold that isn't swept yet keeps its rooms out for at most 10 s, which can only under-sell
- **Invariant:** for every night, held = rooms of its held and paying bookings, and unreflected counts only confirmed ones; a nightly audit recomputes both from booking_night and alerts on any difference
- **Price:** the hold reads prices from the rows and locks the total; a later rate push doesn't change it. The client shows it before payment if it differs from the search result
- **What differs from seats:** no row per room; the hotel assigns a room number at check-in, so a count per room type is enough and a stay touches one row per night instead of one per seat. The API rate-limits each user to 3 holds per 10 minutes (bookings are sharded by hotel, so a per-user count isn't a one-shard check), so abandoned holds can't drain a hotel

**Size:** at peak 150 holds/s × 3 nights = 450 row writes/s plus 50 confirms/s × 3 nights = 150, so \~600/s over 8 shards ≈ 75 per shard, nothing for Postgres. Each hold transaction holds its locks \~5 ms, so one room type's nights can take \~200 holds/s, far above the busiest hotel. Inventory: 1.8B rows × \~100 B with index ≈ 180 GB, \~23 GB per shard; a daily job adds the night 365 days out and drops past ones. Bookings: 1M/day × \~1 KB ≈ 1 GB/day, kept online a year

**When things fail:** a shard primary dies → failover to its synchronous standby in \~30 s, no hold lost, holds for its hotels fail meanwhile (search keeps working, DD2); the sweeper stops → expired holds keep rooms off sale, an alert fires, nothing oversells; a client retries a hold after a timeout → same idempotency key, same booking

**Trade-off:** I chose counters with row locks in the sharded inventory database over decrementing counters in Redis as in a flash sale, because a few hundred holds per second fit easily and the hold stays in the same transaction as the booking, with one source of truth. A Redis counter is better when one item gets thousands of holds per second (a flash sale); a row per room unit is better when guests pick a specific room.

**In the interview:** "Inventory is a counter per hotel, room type and night, sharded by hotel; a hold locks the stay's nights in order and moves rooms into held in one transaction with a 10-minute expiry, confirm moves them out, and every status change is conditional, so nothing is released or sold twice."

### Step 2 · DD2 Search at 10k/s: in-memory availability index

```mermaid
flowchart LR
  U[Users] -- "search, hotel page" --> SN[Search nodes: whole index in memory]:::new
  U -- "hold, confirm" --> BK[Booking service]
  BK --> DB[(Postgres shards: inventory, bookings)]
  DB -- "change data capture" --> K[Kafka: inventory changes, key = hotel_id]:::new
  K -- "every node reads all partitions" --> SN
  SN -- "snapshot + offsets every 15 min" --> OBJ[(Object store)]:::new
  classDef new stroke:#f60,stroke-width:3px
  class SN,K,OBJ new
```

#### DD2 · Search reads a derived index; booking re-checks the database

**Problem:** searches outnumber holds 70 to 1; a search touches every hotel in a city for several nights; it must stay under 300 ms and must not load the database that takes bookings

**Changed:** search nodes hold the whole availability index in memory, built from the database's change stream; the hold is the only consistency check

- **Index:** per room type an array of 365 cells of 8 B: available (2 B), price (4 B), flags (stop_sell). Cities map to their hotels and attributes. Every node holds all of it, so any node answers any query and there is no routing by city
- **Query:** for each hotel in the city that passes the filters, for each room type with max_occupancy ≥ guests per room, check available ≥ rooms and not stop_sell on every night in [checkin, checkout), sum price × rooms; keep the cheapest fitting room type; sort and return a page of 30. Page 2 recomputes the same deterministic sort (\~1 ms), so there is no result cache to keep fresh
- **Feed:** change data capture reads each shard's write-ahead log and publishes every changed inventory row, with its full new values and its log position, to Kafka keyed by hotel_id, so one row's changes stay in order. Each node reads all partitions and overwrites the cell with available = max(0, partner_avail − unreflected − held). Full values make a replay harmless. The same capture reads the catalog database, so a new hotel, room type or attribute change reaches every node the same way. Kafka is there because 6+ nodes each need every change and a new node needs to replay
- **Re-check at booking:** the hotel page and search show what the index says; the hold re-reads the rows on the primary (DD1). A stale "available" becomes a 409 "just sold out"; a stale "sold out" only loses a sale for a second or two. The hold's price is the one charged
- **New or restarted node:** loads the latest snapshot (one node writes its index and the Kafka offsets it includes every 15 min) and replays Kafka from those offsets, then joins the load balancer
- **Cache vs consistency:** the index is the cache: one copy per node, updated within seconds, never read for a booking decision. A result cache with a TTL would add a second, staler copy and would rarely hit, because city × dates × rooms × guests × filters spreads queries thin

**Size:** index: 5M room types × 365 × 8 B ≈ 14.6 GB, plus 1M hotels × 1 KB attributes ≈ 1 GB, \~16 GB per node. A 5k-hotel city: 5k × 5 × 3 = 75k cells, sequential memory, \~1–2 ms with filters and sort; 10k searches/s × 2 ms = 20 cores, hotel pages \~0.1 ms each add little. 6 nodes (2 per zone) × 16 cores = 96 cores, \~20% busy at peak and \~31% after losing a zone. Feed: at most \~15k row changes/s (DD3) × \~60 B ≈ 1 MB/s per node. Snapshot \~4 GB compressed loads in \~2 min; replaying 15 min of changes takes seconds. Lag: commit → log → Kafka → node ≈ 1–2 s

**When things fail:** a shard is down → search still answers from the index, holds for its hotels fail until failover; Kafka or capture lags → the index ages, holds keep everything correct, and an alert fires on lag > 30 s and on the stale-hold rate > 1%; a node dies → the load balancer drops it and a new one starts from the snapshot

**Trade-off:** I chose the full index in memory on every node over a search engine with nested per-night documents or a result cache with a short TTL, because 16 GB fits in one machine, the check is a few array reads, and staleness is bounded by the feed, not by a TTL. A search engine is better when text and map search over many attributes dominate; I'd shard the index by city once it outgrows a node, for example with many rate plans per room type.

**In the interview:** "Search reads an in-memory index of availability and price per room type and night that every node holds whole, fed by change data capture a second or two behind; it may show a room that just sold, but the hold re-checks the database, so it can't sell it."

### Step 3 · DD3 Syncing with partners and reconciliation

```mermaid
flowchart LR
  CM[Partner channel managers] -- "push counts, rates, as_of" --> ING[Partner ingest]:::new
  ING --> KP[Kafka: partner updates, key = hotel_id]:::new
  KP --> AP[Applier: newer as_of only, mark our sales reflected]:::new
  AP --> DB[(Postgres shards: inventory, bookings)]
  BK[Booking service] -- "reserve or cancel, key = booking_id" --> CM
  RS[Resync and reservation check]:::new -- "full counts weekly, reservations daily" --> CM
  RS --> KP
  DB -- "change data capture" --> SN[Search nodes]
  classDef new stroke:#f60,stroke-width:3px
  class ING,KP,AP,RS,BK new
```

#### DD3 · Our counts follow the hotel's, and a stale push can't undo our sale

**Problem:** most hotels sell one pool of rooms on many sites; their channel manager pushes the absolute number free now. A push computed before it processed our sale arrives after it and puts the room back; two sites can sell the last room at the same moment; pushes arrive late and out of order

**Changed:** pushes go through Kafka to an applier that keeps the newest as_of per row; we subtract our own sales until a count newer than the partner's acknowledgment arrives; in pooled mode the partner accepts every booking before we confirm it; resyncs catch drift

- **Ingest:** validate, publish to a topic keyed by hotel_id (acks=all), then return 202. The applier writes a message's rows in one transaction, each only if its as_of > partner_as_of, so a late or repeated push does nothing; a row whose count didn't change still gets the newer partner_as_of (and marks sales reflected), or an older push arriving later would win
- **Reflected:** at confirm the partner's accept returns partner_ts, stored as ack_ts on the booking's nights. A push for a night with as_of > ack_ts already counts that booking: in the same transaction the applier marks those booking_night rows reflected and subtracts their rooms from unreflected. Until then our sale stays subtracted, so available = partner_avail − unreflected − held is right before and after the partner sees it. If the row's partner_as_of is already past ack_ts when we commit, the sale is marked reflected at once. Partners without timestamps: a push received more than 2 min after the ack counts it
- **Partner accepts first (pooled mode):** confirm = authorize → reserve with the partner (idempotency key = booking_id, 5 s timeout, so confirm stays < 10 s) → commit (DD1) → capture. Rejected: fail, release, void, and set partner_avail = 0 on those nights until the partner's next count. Timeout: the user sees "confirming", a worker retries the same booking_id for 10 min; any retry after a crash is safe because the partner dedups on it. The 15-min reconciler fails what is still unknown and sends a cancel with the same booking_id, retried until acknowledged
- **Allotment mode:** some hotels give us a fixed number of rooms and never count our sales; their bookings are never marked reflected, so the same formula reads allotment − sold − held, our count is the truth and the booking is delivered with retries as in Webhook Delivery
- **Cancel:** booking → cancelled and its nights marked reflected in one transaction, removing any rooms still in unreflected; a cancel is sent to the partner. Rooms it had already counted come back with its next push, so in between we under-sell, never over-sell
- **Reconciliation:** weekly, each hotel's full 365-night counts are re-pushed or pulled (a seventh of hotels a day), and daily the next 30 nights; daily, our confirmed bookings with arrivals in the next 30 days are compared with the partner's reservation list: missing there → re-send with the same booking_id; cancelled there but confirmed here → a support case. Drift per partner is a metric
- **Still possible:** two sites sell the last room before either count moves; the partner rejects ours at reserve and the user is told before being charged. If a partner accepts and later can't honor it, support moves the guest to a comparable hotel at our cost

**Size:** pushes peak 1.5k/s × 10 rows = 15k row writes/s, \~190 transactions/s and \~1.9k rows/s per shard. Resync: 1.8B ÷ 7 ≈ 260M rows/day + 1M hotels × 5 × 30 nights = 150M rows/day ≈ 410M/day, \~4.7k rows/s if spread over a day, run off-peak at a 10k rows/s cap, below the 15k/s peak the DD2 feed is sized for. Reserve calls: 50/s at peak. unreflected rows: 3M nights booked a day; pooled ones are mostly reflected within seconds, so the partial index (pooled nights only, ack_ts not null) holds thousands of rows; allotment nights stay unreflected by design and are not in it

**When things fail:** a partner stops pushing → its counts age and we alert; pooled bookings still need the partner's accept, so stale counts cost "just sold out" answers, not overbooking; a partner's reserve API is down → its bookings stay "confirming" and fail after 15 min with the card voided; a flood of pushes from one channel manager → Kafka buffers it, ingest caps each partner at its share, and DD2 lag shows it

**Trade-off:** I chose taking the partner's pushed counts and subtracting our unacknowledged sales over asking the partner live on every search, because 10k searches/s across thousands of hotels can't call partner APIs, and the live check happens where it matters, at reserve. Live calls on every search are better for a small catalog whose partners answer fast, and I'd use them on the hotel page for partners whose drift stays high.

**In the interview:** "Partners push absolute counts with a timestamp; we keep only the newest per night and subtract our own sales until a count newer than the partner's acknowledgment arrives, the partner accepts each booking before we capture, and a weekly resync plus a daily reservation check catch drift."
