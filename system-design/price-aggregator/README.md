# Book Price Aggregator · system design, step by step

**Company tags:** `Databricks`

> Part 2 · Design: a search server fans out to every seller that carries the ISBN with async I/O, gives each seller its own timeout, circuit breaker and concurrency cap, and streams the lowest prices to the user as they arrive, closing at a 3 s deadline; a shared price cache with a short TTL and a "doesn't carry it" entry cuts seller calls by \~10×, and the price is checked live at checkout; an order is written with an outbox row in one transaction, a relay publishes it, and workers claim the order and call the seller with the order id as the idempotency key, so a lost publish, a duplicate message or a crash never loses or doubles an order

Diagrams are Mermaid. Orange = new or changed in that step. Card authorize and capture with idempotency keys work as in [Payment](../payment/README.md), where the outbox is read from the database log; per-endpoint circuit breakers for third parties we don't control come from [Webhook Delivery](../webhook-delivery/README.md); the sharded in-memory cache works as in [Distributed Cache](../distributed-cache/README.md). This design focuses on what differs: asking 200 slow, flaky sellers at once while a user waits, and placing one order with a seller exactly once.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. Search a book by ISBN and see offers (seller, price, shipping, condition) from every seller that carries it
2. The lowest prices appear as sellers answer; the list is complete within a few seconds even if some sellers are slow or down
3. Place an order at the chosen seller's offer and see its status (placed or failed, with a reason)

Below the line: title or author search (assume a catalog maps it to an ISBN), seller onboarding, shipping tracking, returns, reviews

### Non-functional requirements

- **Fast:** first offers on screen within \~1 s at p95; the list closes at a 3 s deadline whatever the slowest seller does
- **Fresh enough:** a shown price is at most \~10 min old (or marked with its age); the price at checkout is checked live
- **Reliable orders:** once the user sees "order received", the seller gets the order exactly once: never lost, never doubled, across crashes and retries
- **Good citizen:** stay within each seller's rate limit; don't pile onto a seller that is failing
- **Scale (assumed):** 10M searches/day (\~115/s average, \~1,000/s peak); 200 sellers, a typical ISBN carried by \~60 of them; seller answers p50 300 ms, p99 3 s, a few always failing; 2% of searches become orders → 200k orders/day (\~2.3/s average, \~20/s peak)

### API

- GET /search?isbn= → event stream (SSE): offers batches {seller, price, shipping, total, condition, age}, then done {answered, timed_out}
- GET /offers/{isbn}/{seller_id}?live=true → the seller's price right now (checkout page)
- POST /orders {isbn, seller_id, expected_total, address, payment_method, idempotency_key} → {order_id, state}
- GET /orders/{order_id} → state, seller_order_id, reason

### Entities

- **seller** (SQL DB): seller_id, adapter config (endpoint, format, currency), rate limit, supports_idempotency_key
- **offer** (price cache): (isbn, seller_id) → price, shipping, currency, condition, stock, fetched_at; or "doesn't carry", fetched_at
- **order** (SQL DB): order_id, user_id, idempotency_key (unique per user), isbn, seller_id, expected_total, state (pending / placing / placed / failed), lease_until, attempts, seller_order_id, reason
- **outbox** (same SQL DB): id, order_id, event, payload, created_at, published_at

## Part 2 · Design, step by step

### Step 0 · Baseline (high-level design)

```mermaid
flowchart LR
  US[User] -- "search ISBN" --> API[API servers]
  API -- "call all 200 sellers, wait for all" --> SEL[Seller APIs]
  API --> DB[(SQL DB: sellers, orders)]
  US -- "place order" --> API
  API -- "1 insert order, 2 publish" --> Q[Message queue]
  Q --> W[Order workers]
  W -- "place order" --> SEL
```

#### Step 0: works, but has problems

**Core 1 · search:** the API calls every registered seller in parallel, one thread per call, waits for all answers, sorts by total price and returns the list

**Core 2 · order:** the API inserts the order row, then publishes a "place order" message; a worker reads it and calls the seller's order API

**Core 3 · status:** the worker writes the seller's answer to the order row; the user polls GET /orders/{order_id}

**Why start here:** the simplest thing that meets every functional requirement; then fix the problems one by one

**Problems:**

1. The page waits for the slowest seller (up to a 10 s timeout), and slow or dead sellers hold threads, so one bad seller slows every search
2. Every search calls all 200 sellers: 1,000 searches/s × 200 = 200k calls/s; sellers rate-limit or block us, and 140 of the 200 don't even carry the book
3. If the insert commits but the publish fails, the order is stuck forever; the queue delivers at least once, so a redelivered message places a second order at the seller

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Async fan-out with deadlines

```mermaid
flowchart LR
  US[User] -- "GET /search, SSE stream" --> SS[Search servers: async fan-out]:::new
  SS -- "seller list, cached in memory" --> DB[(SQL DB: sellers, orders)]
  SS -- "per-seller timeout, breaker, concurrency cap" --> AD[Seller adapters]:::new
  AD --> SEL[Seller APIs]
  SS -- "lowest 10 every 200 ms, then done at 3 s" --> US
  classDef new stroke:#f60,stroke-width:3px
  class SS,AD new
```

#### DD1 · Ask every seller at once, show prices as they arrive, stop at 3 s

**Problem:** waiting for all sellers makes the page as slow as the worst seller, and thread-per-call lets slow sellers use up every server

**Changed:** one search server owns each search, sends all seller calls with non-blocking I/O, and streams results over one SSE connection; every seller call has its own timeout inside a global 3 s deadline

- **Fan-out:** the search server reads the seller list (cached in memory, refreshed every minute) and starts all calls at once on an event loop, with a keep-alive connection pool per seller; no thread waits on a seller
- **Adapters:** a library, not a service: one config per seller that builds the request and turns the answer into a common offer (currency converted with the day's rate, shipping added to the total)
- **Streaming:** the server keeps the offers sorted and pushes the lowest 10 plus a count every 200 ms, so the page updates a few times a second instead of on every answer; at the deadline it sends done with the sellers that didn't answer
- **Per-seller timeout:** min(2 × the seller's recent p95, time left before the deadline); a fast error (connection refused) is retried once if time remains, a timeout is never retried
- **Circuit breaker:** per seller, per server: more than 50% errors or timeouts in 30 s opens it for 30 s, then one probe call decides; an open seller is skipped and listed as unavailable
- **Concurrency cap:** each seller gets at most N calls in flight per server (bulkhead), so a seller that hangs ties up N sockets, not the whole server

**Size:** before caching (DD2): 1,000 searches/s × 200 sellers = 200k calls/s; at \~0.4 s average per call that is 80k calls in flight; one async server holds \~10k in flight → 8 servers, 12 with 50% headroom. Streams: 1,000/s × 3 s = 3k open SSE connections, trivial

**When things fail:** a seller hangs → its calls time out at its own budget and the rest of the page is unaffected; a seller is down → its breaker opens after a few seconds and later searches skip it at no cost; a search server dies mid-search → the client's stream breaks and it re-sends the search to another server (cheap after DD2, the answers are cached)

**Trade-off:** I chose to do the fan-out inside the search server that holds the user's connection, because it needs no queue and no hand-off of results. The alternative is a queue of seller calls with workers publishing results back to the connection's server; it survives a server crash mid-search, but adds two components for a 3 s request that the client can simply retry. I'd switch only if a search took minutes, for example sellers that answer by callback.

**In the interview:** "One server fans out to every seller with non-blocking I/O, gives each seller its own timeout, breaker and concurrency cap inside a 3 s deadline, and streams the lowest prices every 200 ms, so a slow seller only loses its own row."

### Step 2 · DD2 Cache prices without lying to the user

```mermaid
flowchart LR
  US[User] -- "GET /search" --> SS[Search servers]
  SS -- "1 read all offers for the ISBN" --> PC[(Price cache: ISBN to offers by seller)]:::new
  SS -- "2 call only stale or missing sellers" --> AD[Seller adapters + rate limit per seller]:::new
  AD --> SEL[Seller APIs]
  SS -- "3 write back answers, late ones too" --> PC
  US -- "checkout: live price" --> SS
  classDef new stroke:#f60,stroke-width:3px
  class PC,AD new
```

#### DD2 · Most prices come from the cache, the checkout price is live

**Problem:** 200k seller calls/s is far beyond what sellers allow, and most of them ask sellers that don't carry the book or repeat a question asked a minute ago

**Changed:** a shared price cache keyed by ISBN holds each seller's last answer, including "doesn't carry it"; a search calls only sellers whose entry is stale or missing, and the chosen offer is re-checked live at checkout

- **Layout:** one hash per ISBN, field = seller_id, value = offer or "doesn't carry", with fetched_at; one read returns every seller's entry. Sharded by ISBN, a replica per shard
- **Freshness:** an offer younger than 10 min is used as is; 10–60 min old it is shown at once with its age and refreshed in the same search; older is dropped. "Doesn't carry" is kept 7 days (catalogs change slowly; out of stock is an offer, kept 10 min), so a repeat search asks \~60 sellers, not 200; only the first search of a book in a week asks all 200
- **Late answers:** the 3 s deadline now only closes the stream; each call runs to its own timeout (2 × p95, at most 10 s) and its answer is still written to the cache, so the next search has the slow seller's price
- **Hot ISBNs:** a new bestseller searched 100 times a second would refresh each seller 100 times; before calling, the server takes a 5 s refresh lock per (isbn, seller) in the cache (set-if-absent), and the losers show the cached price, so each seller gets at most one refresh per ISBN per few seconds
- **Rate limit:** each seller's limit is split across the search servers (limit ÷ number of servers, a local token bucket); when the bucket is empty the server shows the stale price with its age or skips the seller, and order calls (DD3) get a reserved share
- **Checkout:** the checkout page calls the chosen seller live; if the price went up the user sees the new one before buying, and expected_total goes into the order so the seller (or our worker) rejects a later rise

**Size:** \~80% of searches hit fresh entries (popular books dominate), the other 20% call stale sellers: 15% are repeat books asking \~60, 5% are a book's first search in a week asking all 200, so seller calls drop to 1,000 × (15% × 60 + 5% × 200) = 19k/s, \~10× fewer than 200k; spread over 200 sellers that is \~100/s each on average, and a big seller that carries nearly every book gets 1,000 × 20% = 200/s. Calls in flight drop to 19k × 0.4 s ≈ 8k, within one server; run 3 for availability. Cache: 1M distinct ISBNs a day × 60 offers × 200 B = 12 GB, plus a week's \~3M ISBNs × 140 "doesn't carry" × 20 B = 8.4 GB; \~20 GB fits in a few shards. Live checks: \~5% of searches open checkout → 50/s at peak

**When things fail:** cache shard down → searches for its ISBNs call sellers directly within each seller's rate limit, slower but correct; a seller is rate-limiting us → stale prices are shown with their age; a cached price turns out wrong → the live check at checkout catches it before any money moves

**Trade-off:** I chose to pull with a short TTL because it works with every seller's existing price API. Price feeds pushed by sellers would keep the cache fresh without calls, but each seller would need to build one; I'd add feeds for the few big sellers that carry most books and keep pulling for the long tail.

**In the interview:** "A shared cache keyed by ISBN keeps each seller's last answer for 10 minutes and a 'doesn't carry it' answer for a week, a refresh lock stops stampedes on hot books, and the chosen price is checked live at checkout, so we call sellers 10 times less without selling at a stale price."

### Step 3 · DD3 Place each order exactly once

```mermaid
flowchart LR
  US[User] -- "POST /orders + idempotency key" --> OS[Order service]:::new
  OS -- "one transaction: order row + outbox row" --> DB[(SQL DB: orders, outbox)]:::new
  RE[Outbox relay]:::new -- "poll unpublished rows" --> DB
  RE -- "publish, then mark published" --> Q[Message queue]
  Q --> W[Order workers: claim, call, record]:::new
  W -- "authorize and capture, key = order_id" --> PSP[Payment provider]
  W -- "place order, key = order_id" --> SEL[Seller APIs]
  REC[Reconciler]:::new -- "stuck or unknown orders" --> DB
  classDef new stroke:#f60,stroke-width:3px
  class OS,DB,RE,W,REC new
```

#### DD3 · Outbox for the publish, idempotency keys for the seller

**Problem:** the order row and the queue message can't commit together, so a failed publish strands the order; at-least-once delivery, relay retries and worker crashes all produce duplicates, and a seller call that times out may or may not have placed the order

**Changed:** the order and an outbox row are written in one transaction and a relay publishes from the outbox; a worker claims the order with a conditional update and calls the seller with order_id as the idempotency key; a reconciler finishes anything stuck

- **Accept:** POST /orders inserts the order (pending) and an outbox row in one transaction; (user_id, idempotency_key) is unique, so a double click or client retry returns the same order_id. The user sees "order received" only after the commit
- **Relay:** every 100 ms it reads unpublished outbox rows (skipping rows locked by another relay), publishes each with order_id as the message key, then sets published_at. A crash between the publish and the update publishes the row again: duplicates are expected and handled below
- **Claim:** the worker runs UPDATE order SET state = placing, lease_until = now + 2 min, attempts = attempts + 1 WHERE order_id = ? AND (state = pending OR (state = placing AND lease_until < now)); if no row changes, another worker has it or it is done, so it acks and stops
- **Pay and place:** it authorizes the card with order_id as the payment key, then calls the seller with order_id as the idempotency key and expected_total, with a 30 s timeout, well under the 2 min lease, so no second worker claims while a call is still running; the seller returns the same seller_order_id for a repeated key. For a seller without idempotency keys we send order_id as its order reference and look it up before any retry
- **Record:** capture the payment (key = order_id), then UPDATE to placed with seller_order_id WHERE state = placing, then ack; payment first, so a crash in between is redone by the next attempt, never left placed but unpaid. A rejection (out of stock, price above expected_total) voids the authorization, then sets failed with the reason; the user is notified either way
- **Reconciler:** every minute it re-publishes pending orders older than 5 min (a lost message) and re-checks placing orders whose lease expired by asking the seller by order_id: found → capture (key = order_id) and mark placed; not found → set it back to pending and re-publish, so it is retried with the same key; after 2 h of a seller being down it fails the order and voids the authorization, and when the seller is back it looks up the order_id and cancels any order it finds

**Size:** 20 orders/s at peak → 40 inserts/s (order + outbox) and \~3 updates per order, \~100 writes/s: one SQL primary with a replica. The relay adds \~50 ms on average. 200k orders/day × 2 KB ≈ 400 MB/day; outbox rows are deleted after 7 days. Seller order calls: 20/s, taken from the reserved share of each seller's rate limit

**When things fail:** queue down → orders are still accepted and wait in the outbox; the relay catches up when it returns. Relay publishes twice → the second message finds the order placing or placed and is acked. Worker dies after the seller call but before recording → the lease expires, the reconciler finds the order at the seller by order_id, captures and marks it placed. Seller times out → unknown outcome, so we retry with the same key or look up by reference; never a new order

**Trade-off:** I chose a polling relay over the outbox table because at 20 orders/s a query every 100 ms is nothing and it needs no extra component. Reading the database's change log (as in Payment) removes the polling and the added latency; I'd switch at thousands of orders per second. At this rate workers could even poll the outbox directly with no queue; I keep the queue because notifications and analytics read the same events.

**In the interview:** "The order and an outbox row commit in one transaction, a relay publishes from the outbox so a failed publish is just retried, and a worker claims the order with a conditional update and calls the seller with the order id as the idempotency key, so duplicates and timeouts never place a second order."
