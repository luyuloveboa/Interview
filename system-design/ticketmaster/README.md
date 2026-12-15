# Ticketmaster · system design, step by step

**Company tags:** `Salesforce`

Whiteboard (Claude artifact): https://claude.ai/artifact/GWDstpPFBUaSnMkbEG6Pgy · PDF: [ticketmaster.pdf](ticketmaster.pdf)

> Part 2 · Design: browse and search favor availability; booking favors consistency

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. Users should be able to view events
2. Users should be able to search for events
3. Users should be able to book tickets to events

Below the line (covered in the deep dives): a waiting room for hot on-sales, picking seats on a seat map

Out of scope: resale and transfers, refunds, dynamic pricing, recommendations, venue tools

### Non-functional requirements

- **No double booking:** a seat is sold to at most one person (strong consistency for booking)
- **Low latency:** event pages and search < 300 ms (p95); a seat hold answers in < 1 s
- **Availability vs consistency:** browsing and search favor availability (seconds stale is fine); booking favors consistency
- **Bursts and fairness:** a hot on-sale brings \~10M users in minutes for \~50k seats; served in arrival order (random order for everyone who arrives before the sale opens), and the system stays up
- **Scale:** 100M daily users, reads:writes ≈ 100:1; \~100k live events; bookings peak at \~1k/s outside on-sales (the daily average is far lower, \~20/s). A hot on-sale sends 50k+ requests/s to the waiting room, but only \~2k holds/s reach booking

### API

**Core**

- GET /events/{id} → event, venue, performers, price tiers (view an event)
- GET /events/search?q=&city=&near=&from=&to=&category=&cursor= → events, next_cursor (search)
- GET /events/{id}/seats → seats left per section + seat map (available / held / sold)
- POST /bookings/hold {event_id, seat_ids or section + count} + Idempotency-Key → booking_id, seats, expires_at (15 min)
- POST /bookings/{booking_id}/confirm {payment_token} → status (confirmed / pending / failed)
- GET /bookings/{booking_id} → status, tickets (e.g. after a payment timeout)

**Below the line (waiting room)**

- POST /queue/{event_id} → signed queue ticket · GET /queue/{event_id}/status → opened, admitted_upto (CDN-cached) · GET /queue/{event_id}/rank → my rank (once after opening) · POST /queue/{event_id}/admit → admission token (rank ≤ admitted_upto)

Auth: user session; hold and confirm need a logged-in user (and, for hot events, an admission token)

### Entities

**Core**

- **event**: event_id PK, venue_id FK, performer_ids, name, category, start_time, on_sale_at, price_tiers, status, updated_at
- **venue**: venue_id PK, name, city, geo, seat map (sections, rows, seats)
- **ticket**: (event_id, seat_id) PK, section, price_tier, status (available / held / sold), booking_id, hold_expires_at
- **booking**: booking_id PK, event_id, user_id FK, seat_ids, total, status (held / paying / confirmed / failed / expired), expires_at, idempotency_key (UNIQUE (user_id, key); a repeat with the same request returns that booking, a different one gets 422), payment_id, payment_status (none / authorized / captured / voided)

**Used by the deep dives**

- **search doc** (Elasticsearch): event fields + venue city / geo + performer names + price range
- **seat availability** (Redis): per event, counts per section + 2 bits per seat (available / held / sold)
- **queue** (same Redis, per event): sorted set user_id → score (random before opening, then arrival order), admitted_upto; queue ticket is a signed JWT {user_id, event_id, score, exp}; admission token is a signed JWT {user_id, event_id, max_seats, exp}

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · view events:** client → API gateway → Event service reads the event, venue and price tiers from Event DB

**Core 2 · search:** Search service runs a SQL query (LIKE on names, filters on city and date) on Event DB

**Core 3 · book:** Booking service picks the seats, charges the card through the payment provider, then marks the seats sold in Booking DB

**Why start here:** the shortest path that covers all three core requirements; make it clear first, then fix problems one at a time

**Problems:**

1. Two users can pay for the same seat at the same time → double booking; or a seat stays locked for the whole payment
2. LIKE queries are slow and can't rank results, handle typos or search by distance
3. Every page view hits Event DB; one popular event's page can overload it
4. A big on-sale brings millions of users at once: everything times out and who gets tickets is random
5. Even with traffic under control, \~2k holds/s compete for the same seats of one event: lock waits and retries

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 No double booking: seat holds

![Step 1 · DD1 No double booking: seat holds](diagrams/step-1.png)

#### DD1 · No double booking: hold, then confirm

**Problem:** booking takes minutes (choosing, paying). A seat must never be sold twice, nor stay blocked by someone who walked away

**Added:** two-phase booking (hold, then confirm); the booking row is created at hold time

- Hold: one transaction inserts a booking (held, expires_at = now + 15 min) and UPDATEs the tickets to `held` only where `available` or hold expired. Fewer rows than seats → roll back
- Confirm: already `confirmed` → return it. Else held|paying → `paying` (conditional), holds extended past the payment timeout. 1. Authorize (key booking_id:auth)
- 2. One transaction: tickets → `sold` WHERE held by, or already sold to, this booking (N rows, else roll back), and booking → `confirmed` WHERE `paying` or `confirmed` (a retry passes; a `failed` one can't revive). 3. Capture (key booking_id:capture)
- Step 2 fails or times out → conditional paying → `failed`; only if it matched, void (key booking_id:void). Else re-read: `confirmed` → capture; `failed` → its failer voids
- Reconciler (\~1 min): captures confirmed-but-authorized; fails + voids `paying` older than \~5 min, same way

**When things fail:** capture fails after the sale → the reconciler retries with the same key; near the authorization's expiry it alerts for manual handling, seats stay sold. The client polls GET /bookings/{id}

**Trade-off:** I chose a conditional UPDATE with a hold TTL in Postgres because the DB is already the source of truth and nothing is locked during payment. A Redis lock per seat also works but adds a second source of truth; past \~10k holds/s I'd shard Postgres by event_id (DD5).

**In the interview:** "I book in two phases: hold, then confirm. A hold is one transaction that inserts the booking as held with a 15 minute expiry and flips the tickets to held only where they're available or their hold expired; fewer rows than seats means roll back. I chose a conditional update in Postgres over a Redis lock per seat because the database is already the source of truth and nothing stays locked during payment; past about 10k holds a second I'd shard by event id. Confirm moves the booking to paying, authorizes with the key booking_id:auth, flips tickets to sold and the booking to confirmed in one transaction, then captures. If the flip fails, a conditional move to failed decides who voids, so a confirmed sale is never voided. If capture fails, the one minute reconciler retries with the same key. Here I'd do the math: holds peak at about 2k a second in an on-sale and 1k otherwise, each a tiny transaction, which one primary handles."

### Step 2 · DD2 Fast search: add Elasticsearch

![Step 2 · DD2 Fast search: add Elasticsearch](diagrams/step-2.png)

#### DD2 · Fast, relevant search

**Problem:** users search by artist, venue, city, date and "near me", with typos; LIKE on Postgres can't rank, can't do geo, and scans the table

**Added:** Elasticsearch; the Event service indexes after each commit, and a re-index cron catches anything missed

- One search document per event: name, performers, venue, city, geo point, date, category and price range
- Queries use full-text relevance (BM25) with fuzzy matching, filters (date, category), geo-distance sorting; facets from aggregations
- After an Event DB commit, the Event service writes the event's document to Elasticsearch (seconds)
- A cron in the Search service re-indexes every event with updated_at in the last few minutes, every \~1 min, so a failed or crashed index write is fixed within \~1 min. A venue or performer change bumps updated_at on its events so they're re-indexed too
- Seat availability isn't indexed (changes every second); from DD3 Search adds "few left / sold out" badges from Seat availability

**When things fail:** an index write fails → the cron fixes it within \~1 min. Elasticsearch down → fall back to a rate-limited city + date filter on an Event DB read replica, without relevance

**Trade-off:** I chose writing after commit plus a re-index cron because events change rarely, there's one writer, and it needs no Kafka or Debezium to run. CDC (Debezium → Kafka → indexer) also works and is better when several services write event data or many indexes consume changes; I'd switch then.

**In the interview:** "For search I add Elasticsearch, one document per event with name, performers, venue, city, geo point, date, category and price range. Queries use BM25 with fuzzy matching for typos, filters for date and category, and geo distance sorting for near me. The Event service writes the document right after each commit, and a cron re-indexes every event updated in the last few minutes, once a minute, so a failed index write heals within about a minute. A venue or performer change bumps updated_at on its events, so they're re-indexed too. I chose this over CDC with Debezium and Kafka because events change rarely and there's one writer; I'd switch when several services write event data or many indexes consume changes. If Elasticsearch is down, I fall back to a rate-limited city and date filter on a read replica. Here I'd do the math: about 100k live events is a small index, and since events change rarely, each one minute sweep touches only the few events that changed."

### Step 3 · DD3 Fast event pages: CDN, seat states in Redis

![Step 3 · DD3 Fast event pages: CDN, seat states in Redis](diagrams/step-3.png)

#### DD3 · Fast event pages and live seat maps

**Problem:** event pages are read \~100× more than anything is written; a hot event page gets millions of views, and its seat map changes every second during an on-sale

**Added:** CDN for event pages and details, Seat availability store (Redis)

- Event pages, images and event details (GET /events/{id}) come from the CDN with a short TTL (\~1 min) and stale-while-revalidate; the Event service purges the path when an event changes. Collapsed misses mean \~one DB read per event per TTL
- Seat availability lives in Redis per event: counts per section plus 2 bits per seat. Booking service updates it on every hold, sale and expiry and serves GET /events/{id}/seats from it, never from Booking DB
- Release: a failed booking frees its tickets in the same write; a sweeper (\~10 s) expires bookings still `held` past expires_at. A per-event check against the DB every few minutes repairs bits a crash left wrong
- A hot event's seat map is pushed to the CDN as a snapshot every \~1 s
- The map can be seconds stale; every hold (DD1) is checked against the DB, so it can't cause a double sale

**When things fail:** Redis lost → rebuild the event's seat states from Booking DB (one query); show "checking availability" meanwhile. CDN stale → price and availability are re-checked at hold

**Trade-off:** I chose the CDN with stale-while-revalidate over a Redis event cache because event details are the same for everyone, change rarely, and the CDN already absorbs millions of views. A read-through Redis cache also works and is better when pages are personalized; I'd add it if origin misses ever loaded the DB.

**In the interview:** "Event details are the same for everyone, so the CDN serves them with about a one minute TTL and stale-while-revalidate, purged on change. I chose the CDN over a Redis event cache because nothing is personalized and the CDN already absorbs millions of views; I'd add Redis if origin misses ever loaded the database. Seat states live in Redis per event: counts per section plus 2 bits per seat, updated by Booking on every hold, sale and expiry, and a hot event's map goes to the CDN about every second. Seconds stale is fine because every hold is checked against the database. If Redis is lost, I rebuild the event's states from Booking DB with one query and show 'checking availability' meanwhile. Here I'd do the math: collapsed misses mean about one database read per event per minute, and a 50k seat map at 2 bits a seat is about 12 KB, cheap to push every second."

### Step 4 · DD4 Hot on-sales: add waiting room

![Step 4 · DD4 Hot on-sales: add waiting room](diagrams/step-4.png)

#### DD4 · Hot on-sales: virtual waiting room

**Problem:** a big on-sale brings \~10M users for \~50k seats within minutes; letting them all hit booking melts the DB, and timeouts turn it into a lottery

**Added:** Waiting room service; its queue lives in the existing Redis

- For a hot event, users join the queue instead of booking: POST /queue does ZADD NX into the event's sorted set and returns a signed ticket carrying the score. Pre-open the score is random (refreshing early gives no edge); after opening it is 1 + INCR, behind all early joiners
- At opening, ZRANK is each user's rank; clients fetch it once (GET /rank, with jitter). Position = rank − admitted_upto. The waiting room advances one counter, admitted_upto, which clients read from the CDN every few seconds
- Admission follows inventory: \~unheld seats ÷ 2.5 per order shoppers at a time, capped at \~2k holds/s
- Your turn → /admit checks ZRANK ≤ admitted_upto and returns an admission token {user_id, event_id, max 4 seats, \~15 min}; Booking checks it on hold
- Size: 10M × \~100 B ≈ 1 GB per hot event. Bots: CAPTCHA / verified fan before joining, per-IP limits

**When things fail:** Redis primary lost → the replica takes over (AOF on); an entry lost in the async gap is re-added from the signed ticket at its original score. Waiting room down → pause sales for that event

**Trade-off:** I chose a sorted set with random pre-open scores in the existing Redis because one ZADD and one ZRANK do it and it needs no new store. A stateless keyed permutation of sequence numbers also works and needs no per-user state; I'd switch only if a queue grew to \~100M users (\~10 GB).

**In the interview:** "For a hot on-sale, users join a waiting room. POST queue does ZADD NX into the event's sorted set in the existing Redis and returns a signed ticket. Before opening the score is random, so refreshing early gives no edge; after opening, newcomers queue behind everyone who came early. At opening each client fetches its rank once, then polls one admitted counter from the CDN. I admit by inventory, unheld seats divided by 2.5 per order, capped at about 2k holds a second, and the admission token allows at most 4 seats. I chose a sorted set over a stateless keyed permutation because it needs no new store; I'd switch only near 100M users. If the Redis primary fails, the replica takes over, and an entry lost in the async gap is re-added from the signed ticket at its original score. Here I'd do the math: 10M users at about 100 bytes is about 1 GB per hot event, which fits the existing Redis."

### Step 5 · DD5 Booking under on-sale load: skip locked seats

![Step 5 · DD5 Booking under on-sale load: skip locked seats](diagrams/step-5.png)

#### DD5 · Booking under on-sale load

**Problem:** behind the waiting room, \~2k holds/s still compete for the same seats of one event: lock waits and retries

**Changed:** one Postgres primary with a synchronous standby; seats claimed with SKIP LOCKED

- \~2k holds/s fits one primary when transactions are tiny: hold = one INSERT + one conditional UPDATE, sale = one transaction; the payment call is outside any transaction
- Best available: for "2 seats in section 102", Booking reads blocks of adjacent free seats from Redis and picks one at random among the top few (spreads contention)
- It claims the block with SELECT ... FOR UPDATE SKIP LOCKED on rows still free (`available` or hold_expires_at < now); then, same transaction, INSERT the booking (held, expires_at = now + 15 min) and UPDATE those rows to `held` WHERE still free. Commit releases the locks with the seats held. Fewer rows than asked → roll back, try the next block
- A user picking an exact seat gets an instant "taken" from the seat states if it's held, no DB retry
- "My bookings" is an index on booking.user_id in the same DB

**When things fail:** primary down → failover to the synchronous standby, so no hold is lost. DB slow → the waiting room lowers its admit rate based on booking latency

**Trade-off:** I chose one primary + sync standby because \~2k tiny transactions/s fit, and hold and confirm stay single-database transactions. Sharding Postgres by event_id also works and is better when several big on-sales run at once; I'd shard past \~10k holds/s.

**In the interview:** "Behind the waiting room, 2k holds a second still fight over one event's seats, so I keep one Postgres primary with a synchronous standby and tiny transactions; the payment call is outside any transaction. For best available, Booking reads blocks of adjacent free seats from Redis and picks one at random among the top few, which spreads contention. It claims the block with SELECT FOR UPDATE SKIP LOCKED on rows still free, then inserts the held booking and updates those rows in the same transaction; a short claim tries the next block instead of waiting. I chose one primary over sharding by event id because hold and confirm stay single-database transactions; I'd shard when several big on-sales run at once. On failover the sync standby loses no hold; if the database slows, the waiting room lowers its admit rate. Here I'd do the math: a hold is one insert and one update, so 2k a second fits one primary; past about 10k I'd shard."
