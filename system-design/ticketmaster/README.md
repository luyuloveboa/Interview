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
- POST /bookings/hold {event_id, seat_ids or section + count} + Idempotency-Key → booking_id, seats, expires_at (15 min); a repeat with the same key and request returns that booking, a different request gets 422
- POST /bookings/{booking_id}/confirm {payment_token} → status (confirmed / pending / failed)
- GET /bookings/{booking_id} → status, tickets (e.g. after a payment timeout)

**Below the line (waiting room)**

- POST /queue/{event_id} → signed queue ticket · GET /queue/{event_id}/status → opened, admitted_upto (CDN-cached) · GET /queue/{event_id}/rank → my rank (once after opening) · POST /queue/{event_id}/admit → admission token (rank ≤ admitted_upto)

Auth: user session; hold and confirm need a logged-in user; for hot events the hold also needs an admission token (DD4)

### Entities

**Core**

- **event**: event_id PK, venue_id FK, performer_ids, name, category, start_time, on_sale_at, price_tiers, status, updated_at
- **venue**: venue_id PK, name, city, geo, seat map (sections, rows, seats)
- **ticket**: (event_id, seat_id) PK, section, price_tier, status (available / held / sold), booking_id, hold_expires_at
- **booking**: booking_id PK, event_id, user_id FK, seat_ids, total, status (held / paying / confirmed / failed / expired), expires_at, idempotency_key (UNIQUE per user_id), payment_token and paying_at (saved at confirm, so the reconciler can find a stuck booking and resend the charge), payment_id, admitted (true if held with an admission token, DD4)

**Used by the deep dives**

- **search doc** (Elasticsearch): event fields + venue city / geo + performer names + price range
- **seat availability** (Redis): per event, counts per section + 2 bits per seat (available / held / sold)
- **queue** (same Redis, per event): sorted set user_id → score (random before opening, then arrival order), admitted_upto; queue ticket is a signed JWT {user_id, event_id, score, exp}; admission token is a signed JWT {user_id, event_id, max_seats, exp}

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · view events:** client → API gateway → Event service reads the event, venue and price tiers from Postgres

**Core 2 · search:** the Event service runs a SQL query (LIKE on names, filters on city and date) on the same Postgres

**Core 3 · book:** Booking service picks the seats, charges the card through the payment provider, then marks the seats sold in Postgres (tickets and bookings tables)

**Why start here:** the shortest path that covers all three core requirements; one database holds events and bookings; make it clear first, then fix problems one at a time

**Problems:**

1. Two users can pay for the same seat at the same time → double booking; or a seat stays locked for the whole payment; in an on-sale \~2k holds/s fight over the same rows
2. LIKE queries are slow and can't rank results, handle typos or search by distance
3. Every page view hits Postgres; one popular event's page can overload it
4. A big on-sale brings millions of users at once: everything times out and who gets tickets is random

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 No double booking: seat holds

![Step 1 · DD1 No double booking: seat holds](diagrams/step-1.png)

#### DD1 · No double booking: hold, then confirm

**Problem:** booking takes minutes (choosing, paying). A seat must never be sold twice, nor stay blocked by someone who walked away, and in an on-sale \~2k holds/s compete for the same seats of one event

**Added:** two-phase booking (hold, then confirm) on one Postgres primary with a synchronous standby; seats are claimed with SKIP LOCKED; the booking row is created at hold time

- Hold, retry first: look up (user_id, idempotency_key); found → return that booking (422 if the request differs), so a retry never finds its own seats "taken". Two copies at once → the loser waits on the unique key until the winner commits, looks again and returns the winner's booking
- Hold: one transaction INSERTs the booking first (held, expires_at = now + 15 min), so a second copy waits there, then runs SELECT ... FOR UPDATE SKIP LOCKED on the asked seats that are still free (`available`, or a hold past hold_expires_at) and UPDATEs those rows to `held`. Fewer rows than asked → roll back; for best available, try the next block of adjacent seats. Locked rows are skipped, not waited on, so buyers of one section never queue behind each other
- Best available picks one block at random among the top few, which spreads contention. Transactions stay tiny (one SELECT, one INSERT, one UPDATE); the payment call is outside any transaction
- Confirm: already `confirmed` → return it. Else one conditional update moves the booking `held` → `paying` and saves the payment_token WHERE expires_at > now (only one confirm wins) and extends its tickets' holds past the payment timeout so they can't expire mid-payment. Then one charge, with booking_id as the idempotency key
- Charge succeeds → one transaction: booking `paying` → `confirmed` and tickets → `sold` WHERE held by this booking (N rows, else roll back). A booking already `confirmed` (a racing retry) is returned as is; if fewer than N rows match because the holds lapsed, the booking goes `failed` and the charge is refunded with key booking_id:refund. Declined → booking `failed` and the tickets it still holds `available` in one transaction
- Reconciler (\~1 min, a loop in the Booking service): a booking still `paying` after \~5 min gets the same charge resent with the same key; the provider returns the first result or charges once, and the same transactions follow. "My bookings" is an index on booking.user_id

**Size:** ≤ \~1B ticket rows (100k live events × \~10k seats, assumed as an upper bound) × \~100 B ≈ 100 GB, fine for one primary; \~2k holds/s × 3 tiny statements at peak

**When things fail:** the charge times out → the client polls GET /bookings/{id} while the reconciler settles it, so the card is never charged twice. The charge succeeds but the sold transaction fails → the seats stay held by this booking and the reconciler finishes it. Primary down → failover to the synchronous standby, so no hold is lost

**Trade-off:** I chose a SKIP LOCKED claim with a hold TTL in one Postgres primary because the DB is already the source of truth, hold and confirm stay single-database transactions, and nothing is locked during payment. A Redis lock per seat also works but adds a second source of truth; past \~10k holds/s, or with several big on-sales at once, I'd shard Postgres by event_id.

**In the interview:** "I book in two phases on one Postgres primary with a synchronous standby. A hold first looks up the idempotency key, so a retry gets its own booking back. Then it's one transaction: insert the booking held for 15 minutes, SELECT FOR UPDATE SKIP LOCKED on the seats still free, and flip those seats to held; fewer rows means roll back and try the next block. Confirm moves the booking from held to paying, so only one confirm wins, extends the holds past the payment timeout, then charges once with booking_id as the idempotency key. Success flips seats to sold and the booking to confirmed in one transaction; a decline frees them. If the holds lapsed anyway, I fail the booking and refund with booking_id:refund. The reconciler resends a timed-out charge with the same key. I chose this over a Redis lock per seat to keep one source of truth; I'd shard by event id past 10k holds a second. Here I'd do the math: 2k holds a second, three tiny statements each, and about 100 GB of tickets fit one primary."

### Step 2 · DD2 Fast search: add Elasticsearch

![Step 2 · DD2 Fast search: add Elasticsearch](diagrams/step-2.png)

#### DD2 · Fast, relevant search

**Problem:** users search by artist, venue, city, date and "near me", with typos; LIKE on Postgres can't rank, can't do geo, and scans the table

**Added:** Elasticsearch; the Event service indexes after each commit, and a re-index cron in the same service catches anything missed

- One search document per event: name, performers, venue, city, geo point, date, category and price range
- Queries use full-text relevance (BM25) with fuzzy matching, filters (date, category), geo-distance sorting; facets from aggregations
- After a Postgres commit, the Event service writes the event's document to Elasticsearch (seconds)
- A cron in the Event service, every \~1 min, re-indexes every event with updated_at at or after the start of its last successful sweep, minus a minute so a write still committing then isn't skipped (a watermark row in Postgres, advanced only when a sweep succeeds), so a failed or crashed index write is fixed within \~1 min and after any outage it catches up from where it stopped. A venue or performer change bumps updated_at on its events so they're re-indexed too
- Seat availability isn't indexed (changes every second); from DD3 search adds "few left / sold out" badges from Redis

**Size:** 100k live events × \~2 KB ≈ 200 MB, one shard; 100M daily users × \~1 search ≈ 1.2k/s, \~10k/s at peak, a few replicas; each one-minute sweep touches only the events that changed

**When things fail:** an index write fails → the cron fixes it within \~1 min. Elasticsearch down → fall back to a rate-limited city + date filter on the Postgres standby (readable as a hot standby), without relevance; the watermark stops advancing, so when Elasticsearch returns the cron catches up on everything changed meanwhile

**Trade-off:** I chose writing after commit plus a re-index cron because events change rarely, there's one writer, and it needs no Kafka or Debezium to run. CDC (Debezium → Kafka → indexer) also works and is better when several services write event data or many indexes consume changes; I'd switch then.

**In the interview:** "For search I add Elasticsearch, one document per event with name, performers, venue, geo point, date and price range. Queries use BM25 with fuzzy matching for typos, filters for date and category, and geo distance sorting for near me. The Event service writes the document right after each commit, and a cron re-indexes everything changed since its last successful sweep, once a minute, so a failed index write heals within about a minute and catches up after any outage. A venue or performer change bumps updated_at on its events, so they're re-indexed too. I chose this over CDC with Debezium and Kafka because events change rarely and there's one writer; I'd switch when several services write event data or many indexes consume changes. If Elasticsearch is down, I fall back to a rate-limited city and date filter on the hot standby. Here I'd do the math: 100k live events at about 2 KB is 200 MB, one shard, and 100M users at one search a day is about 1.2k a second, 10k at peak, so a few replicas carry it."

### Step 3 · DD3 Fast event pages: CDN, seat states in Redis

![Step 3 · DD3 Fast event pages: CDN, seat states in Redis](diagrams/step-3.png)

#### DD3 · Fast event pages and live seat maps

**Problem:** event pages are read \~100× more than anything is written; a hot event page gets millions of views, and its seat map changes every second during an on-sale

**Added:** CDN for event pages and details, seat states in Redis

- Event pages, images and event details (GET /events/{id}) come from the CDN with a short TTL (\~1 min) and stale-while-revalidate; the Event service purges the path when an event changes. Collapsed misses mean \~one DB read per event per TTL
- Seat states live in Redis per event: counts per section plus 2 bits per seat. Booking service updates them on every hold, sale and expiry and serves GET /events/{id}/seats from them, never from Postgres. After DD1's key lookup, a user picking an exact seat that is held gets an instant "taken", with no seat transaction
- Release: a failed booking frees its tickets in the same write; a sweeper (\~10 s) expires bookings still `held` past expires_at and frees only the tickets each still holds. A per-event check against the DB every few minutes repairs bits a crash left wrong
- A hot event's seat map is pushed to the CDN as a snapshot every \~1 s
- The map can be seconds stale; every hold (DD1) is checked against the DB, so it can't cause a double sale

**Size:** collapsed misses ≈ one DB read per event per minute; 50k seats × 2 bits ≈ 12 KB per map, pushed to the CDN about once a second for a hot event

**When things fail:** Redis lost → rebuild the event's seat states from Postgres (one query); show "checking availability" meanwhile. CDN stale → price and availability are re-checked at hold

**Trade-off:** I chose the CDN with stale-while-revalidate over a Redis event cache because event details are the same for everyone, change rarely, and the CDN already absorbs millions of views. A read-through Redis cache also works and is better when pages are personalized; I'd add it if origin misses ever loaded the DB.

**In the interview:** "Event details are the same for everyone, so the CDN serves them with about a one minute TTL and stale-while-revalidate, purged on change. I chose the CDN over a Redis event cache because nothing is personalized and the CDN already absorbs millions of views; I'd add Redis if origin misses ever loaded the database. Seat states live in Redis per event: counts per section plus 2 bits per seat, updated by Booking on every hold, sale and expiry, and a hot event's map goes to the CDN about every second. Seconds stale is fine because every hold is checked against the database. If Redis is lost, I rebuild the event's states from Postgres with one query and show 'checking availability' meanwhile. Here I'd do the math: collapsed misses mean about one database read per event per minute, and a 50k seat map at 2 bits a seat is about 12 KB, cheap to push every second."

### Step 4 · DD4 Hot on-sales: add waiting room

![Step 4 · DD4 Hot on-sales: add waiting room](diagrams/step-4.png)

#### DD4 · Hot on-sales: virtual waiting room

**Problem:** a big on-sale brings \~10M users for \~50k seats within minutes; letting them all hit booking melts the DB, and timeouts turn it into a lottery

**Added:** Waiting room service; its queue lives in the existing Redis

- For a hot event, users join the queue instead of booking: POST /queue does ZADD NX into the event's sorted set and returns a signed ticket carrying the score. Pre-open the score is random (refreshing early gives no edge); after opening it is 1 + INCR, behind all early joiners
- At opening, ZRANK is each user's rank; clients fetch it once (GET /rank, with jitter). Position = rank − admitted_upto. The waiting room advances one counter, admitted_upto, which clients read from the CDN every few seconds
- Admission follows inventory: \~unheld seats ÷ 2.5 per order shoppers at a time, capped at \~2k holds/s
- Your turn → /admit checks ZRANK ≤ admitted_upto and returns an admission token {user_id, event_id, max 4 seats, \~15 min}; Booking checks it on hold and allows one order per admitted user: a partial unique index on booking (event_id, user_id) WHERE admitted AND status IN (held, paying, confirmed) rolls back a second hold, even with a fresh token from /admit. Before its INSERT, the hold transaction expires the user's own lapsed hold for that event as the sweeper would (the tickets it still holds go available), so an unswept hold doesn't block a retry, and a failed or expired booking frees the slot
- Size: 10M × \~100 B ≈ 1 GB per hot event. Bots: CAPTCHA / verified fan before joining, per-IP limits

**When things fail:** Redis primary lost → the replica takes over (AOF on); an entry lost in the async gap is re-added from the signed ticket at its original score. Waiting room down → pause sales for that event. DB slow → the waiting room lowers its admit rate based on booking latency

**Trade-off:** I chose a sorted set with random pre-open scores in the existing Redis because one ZADD and one ZRANK do it and it needs no new store. A stateless keyed permutation of sequence numbers also works and needs no per-user state; I'd switch only if a queue grew to \~100M users (\~10 GB).

**In the interview:** "For a hot on-sale, users join a waiting room. POST queue does ZADD NX into the event's sorted set in Redis and returns a signed ticket. Before opening the score is random, so refreshing early gives no edge; after opening, newcomers queue behind the early ones. At opening each client fetches its rank once, then polls one admitted counter from the CDN. I admit by inventory, unheld seats divided by 2.5 per order, capped at about 2k holds a second. The admission token allows 4 seats and one order: a partial unique index on admitted bookings per event and user rejects a second hold. I chose a sorted set over a stateless keyed permutation because it needs no new store; I'd switch near 100M users. If the Redis primary fails, the replica takes over; an entry lost in the gap is re-added from its signed ticket. Here I'd do the math: 10M users at about 100 bytes is about 1 GB per hot event, fine for the existing Redis."
