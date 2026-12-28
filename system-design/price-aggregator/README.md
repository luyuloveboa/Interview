# Book Price Aggregator · system design, step by step

**Company tags:** `Databricks`

PDF: [price-aggregator.pdf](price-aggregator.pdf)

> Part 2 · Design: a search server fans out to every seller that carries the ISBN with async I/O, gives each seller its own timeout, circuit breaker and concurrency cap, and streams the lowest prices to the user as they arrive, closing at a 3 s deadline; a shared price cache with a short TTL and a "doesn't carry it" entry cuts seller calls by \~10×, and the price is checked live at checkout; the order row is the work item: workers poll for due orders, claim one with a lease and call the seller with the order id as the idempotency key, asking the seller first on any retry, so a crash, a duplicate or a timeout never loses or doubles an order

Card authorize and capture with idempotency keys work as in [Payment](../payment/README.md); per-endpoint circuit breakers for third parties we don't control come from [Webhook Delivery](../webhook-delivery/README.md); the sharded in-memory cache works as in [Distributed Cache](../distributed-cache/README.md). This design focuses on what differs: asking 200 slow, flaky sellers at once while a user waits, and placing one order with a seller without losing or doubling it.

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
- **Reliable orders:** once the user sees "order received", the order is never lost or doubled across crashes and retries: the seller gets at most one order for it, and it ends placed, or failed with a reason
- **Good citizen:** stay within each seller's rate limit; don't pile onto a seller that is failing
- **Scale (assumed):** 10M searches/day (\~115/s average, \~1,000/s peak); 200 sellers, a typical ISBN carried by \~60 of them; seller answers p50 300 ms, p99 3 s, a few always failing; 2% of searches become orders → 200k orders/day (\~2.3/s average, \~20/s peak)

### API

- GET /search?isbn= → event stream (SSE): offers batches {seller, price, shipping, total, condition, age}, then done {full sorted offer list, answered, timed_out}
- GET /offers/{isbn}/{seller_id}?live=true → the seller's price right now (checkout page)
- POST /orders {isbn, seller_id, expected_total, address, payment_method, idempotency_key} → {order_id, state}
- GET /orders/{order_id} → state, seller_order_id, reason

### Entities

- **seller** (SQL DB): seller_id, adapter config (endpoint, format, currency), rate limit, supports_idempotency_key, supports_lookup_cancel
- **offer** (price cache): (isbn, seller_id) → price, shipping, currency, condition, stock, fetched_at; or "doesn't carry", fetched_at
- **order** (SQL DB): order_id, user_id, idempotency_key (unique per user), isbn, seller_id, expected_total, address, payment_method (processor token), auth_id, created_at, state (pending / placing / review / placed / cancelling / failed), lease_until, attempts, seller_order_id, reason

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · search:** the API calls every registered seller in parallel, one thread per call, waits for all answers, sorts by total price and returns the list

**Core 2 · order:** the API inserts the order row, then publishes a "place order" message; a worker reads it and calls the seller's order API

**Core 3 · status:** the worker writes the seller's answer to the order row; the user polls GET /orders/{order_id}

**Why start here:** the simplest design that covers the core flows; then fix the problems one by one

**Problems:**

1. The page waits for the slowest seller (up to a 10 s timeout), and slow or dead sellers hold threads, so one bad seller slows every search
2. Every search calls all 200 sellers: 1,000 searches/s × 200 = 200k calls/s; sellers rate-limit or block us, and 140 of the 200 don't even carry the book
3. If the insert commits but the publish fails, the order is stuck forever; the queue delivers at least once, so a redelivered message places a second order at the seller

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Async fan-out with deadlines

![Step 1 · DD1 Async fan-out with deadlines](diagrams/step-1.png)

#### DD1 · Ask every seller at once, show prices as they arrive, stop at 3 s

**Problem:** waiting for all sellers makes the page as slow as the worst seller, and thread-per-call lets slow sellers use up every server

**Changed:** one search server owns each search, sends all seller calls with non-blocking I/O, and streams results over one SSE connection; every seller call has its own timeout inside a global 3 s deadline

- **Fan-out:** the search server reads the seller list (cached in memory, refreshed every minute) and starts all calls at once on an event loop, with a keep-alive connection pool per seller; no thread waits on a seller
- **Adapters:** a library, not a service: one config per seller that builds the request and turns the answer into a common offer (currency converted with the day's rate, shipping added to the total)
- **Streaming:** the server keeps the offers sorted and pushes the lowest 10 plus a count every 200 ms, so the page updates a few times a second instead of on every answer; at the deadline it sends done with the full sorted list (\~60 offers) and the sellers that didn't answer
- **Per-seller timeout:** min(2 × the seller's recent p95, time left before the deadline); a fast error (connection refused) is retried once if time remains, a timeout is never retried
- **Circuit breaker:** per seller, per server: more than 50% errors or timeouts in 30 s opens it for 30 s, then one probe call decides; an open seller is skipped and listed as unavailable
- **Concurrency cap:** each seller gets at most N calls in flight per server (bulkhead), so a seller that hangs ties up N sockets, not the whole server

**Size:** before caching (DD2): 1,000 searches/s × 200 sellers = 200k calls/s; at \~0.4 s average per call that is 80k calls in flight; one async server holds \~10k in flight → 8 servers, 12 with 50% headroom. Streams: 1,000/s × 3 s = 3k open SSE connections, trivial

**When things fail:** a seller hangs → its calls time out at its own budget and the rest of the page is unaffected; a seller is down → its breaker opens after a few seconds and later searches skip it at no cost; a search server dies mid-search → the client's stream breaks and it re-sends the search to another server (cheap after DD2, the answers are cached)

**Trade-off:** I chose to fan out inside the search server that holds the user's connection because it needs no queue and no hand-off of results. A queue of seller calls survives a server crash mid-search but adds two components for a 3 s request the client can retry; I'd switch only if a search took minutes.

**In the interview:** "One search server owns each search. It starts every call at once on an event loop, so no thread waits. It keeps the answers sorted and pushes the lowest 10 every 200 ms over one SSE stream; at the 3-second deadline it sends done with the full list and who didn't answer. Each seller gets its own timeout, twice its recent p95 capped by the time left, a circuit breaker that opens past 50% errors in 30 seconds, and a cap on calls in flight, so a hung seller ties up a few sockets, not the server. I chose fanning out inside the server that holds the connection over a queue of seller calls because there's no hand-off; I'd switch only if a search took minutes. If the server dies mid-search, the client re-sends to another. Here I'd do the math: before caching, 1,000 searches a second times 200 sellers is 200k calls, about 80k in flight at 0.4 seconds; at 10k per server that's 8, 12 with headroom."

### Step 2 · DD2 Cache prices without lying to the user

![Step 2 · DD2 Cache prices without lying to the user](diagrams/step-2.png)

#### DD2 · Most prices come from the cache, the checkout price is live

**Problem:** 200k seller calls/s is far beyond what sellers allow, and most of them ask sellers that don't carry the book or repeat a question asked a minute ago

**Changed:** a shared price cache keyed by ISBN holds each seller's last answer, including "doesn't carry it"; a search calls only sellers whose entry is stale or missing, and the chosen offer is re-checked live at checkout

- **Layout:** one hash per ISBN, field = seller_id, value = offer or "doesn't carry", with fetched_at; one read returns every seller's entry. Sharded by ISBN, a replica per shard
- **Freshness:** an offer younger than 10 min is used as is; 10–60 min old it is shown at once with its age and refreshed in the same search; older is dropped. "Doesn't carry" is kept 7 days (catalogs change slowly; out of stock is an offer, kept 10 min), so a repeat search asks \~60 sellers, not 200; only the first search of a book in a week asks all 200
- **Late answers:** the 3 s deadline now only closes the stream; each call runs to its own timeout (2 × p95, at most 10 s) and its answer is still written to the cache, so the next search has the slow seller's price
- **Hot ISBNs:** a new bestseller searched 100 times a second would refresh each seller 100 times; before calling, the server takes a refresh lock per (isbn, seller) in the cache (set-if-absent) that lives as long as the call's timeout (≤ 10 s), and the losers show the cached price (with no entry yet, they re-read the cache once just before the deadline), so each seller gets at most one call per ISBN at a time
- **Rate limit:** each seller's limit is split across the search servers (limit ÷ number of servers, a local token bucket); when the bucket is empty the server shows the stale price with its age or skips the seller, and order calls (DD3) get a reserved share
- **Checkout:** the checkout page calls the chosen seller live; if the price went up the user sees the new one before buying, and expected_total goes into the order so the seller (or our worker) rejects a later rise

**Size:** \~80% of searches hit fresh entries (assumed: popular books dominate; check in logs), the other 20% call stale sellers: 15% are repeat books asking \~60, 5% are a book's first search in a week asking all 200, so seller calls drop to 1,000 × (15% × 60 + 5% × 200) = 19k/s, \~10× fewer than 200k; spread over 200 sellers that is \~100/s each on average, and a big seller that carries nearly every book gets 1,000 × 20% = 200/s. Calls in flight drop to 19k × 0.4 s ≈ 8k, within one server; run 3 for availability. At 50% fresh it is 1,000 × (45% × 60 + 5% × 200) = 37k calls/s, \~15k in flight, still 2 servers plus spares. Cache: 1M distinct ISBNs a day × 60 offers × 200 B = 12 GB, plus a week's \~3M ISBNs × 140 "doesn't carry" × 20 B = 8.4 GB; \~20 GB fits in a few shards. Live checks: \~5% of searches open checkout → 50/s at peak

**When things fail:** cache shard down → searches for its ISBNs call sellers directly within each seller's rate limit, slower but correct; a seller is rate-limiting us → stale prices are shown with their age; a cached price turns out wrong → the live check at checkout catches it before any money moves

**Trade-off:** I chose to pull with a short TTL because it works with every seller's existing price API. Price feeds pushed by sellers would keep the cache fresh without calls, but each seller would need to build one; I'd add feeds for the few big sellers that carry most books and keep pulling for the long tail.

**In the interview:** "A shared cache holds one hash per ISBN, one field per seller, with the last offer or 'doesn't carry'. An offer under 10 minutes old is used as is; 10 to 60 minutes old it's shown with its age and refreshed; 'doesn't carry' lasts 7 days, so a repeat search asks about 60 sellers, not 200. For a hot ISBN, a set-if-absent refresh lock per ISBN and seller means each seller gets at most one call per ISBN at a time. Each seller's rate limit is split across servers. Checkout re-checks the price live, and expected_total goes into the order. I chose pulling with a TTL over seller-pushed feeds because it works with every seller's existing API; I'd add feeds for the few big sellers. If a cache shard is down, we call sellers directly within their limits. Here I'd do the math: assuming 80% of searches hit fresh entries, 15% ask 60 sellers and 5% ask 200, so 19k calls a second, about 10 times fewer."

### Step 3 · DD3 Place each order, never lost or doubled

![Step 3 · DD3 Place each order, never lost or doubled](diagrams/step-3.png)

#### DD3 · The order row is the work item, the order id is the seller's idempotency key

**Problem:** the order row and the queue message can't commit together, so a failed publish strands the order; at-least-once delivery and worker crashes produce duplicates, and a seller call that times out may or may not have placed the order

**Changed:** drop the queue: workers poll the orders table for due orders, claim one with a lease, and call the seller with order_id as the idempotency key; a retry after a crash first asks the seller what happened

- **Accept:** POST /orders inserts the order (pending); (user_id, idempotency_key) is unique, so a double click or client retry returns the same order_id. The user sees "order received" only after the commit, and there is nothing else to publish, so nothing is lost between two systems
- **Claim:** every 100 ms a worker with free slots claims up to 10 due orders (pending, or placing or cancelling with lease_until < now) with FOR UPDATE SKIP LOCKED and in the same transaction sets state = placing, lease_until = now + 2 min, attempts = attempts + 1 (a cancelling order keeps its state); it runs them concurrently, each with a total budget well under the lease; two workers never hold the same order, and an order whose worker died comes back when its lease expires
- **Pay and place:** it authorizes the card (key = order_id:auth); a declined authorization sets failed with the reason (card declined) and the seller is never called, while a timeout or 5xx is retried with the same key; then it calls the seller with order_id as the idempotency key and expected_total, with a 30 s timeout, so no second worker claims while a call is still running; the seller returns the same seller_order_id for a repeated key. On a retry (attempts > 1) it first looks the order up at the seller by order_id; for a seller without idempotency keys we send order_id as its order reference, so this lookup is what prevents a second order. We ask every seller for lookup and cancel by our reference; for one with neither these nor idempotency keys, an unknown outcome is never retried: after a timeout, or when such an order is claimed again (the last worker may have called), the worker sets review, which no worker claims, keeps the authorization, and a person settles it as placed or failed
- **Record:** capture the payment (key = order_id:capture), then UPDATE to placed with seller_order_id WHERE state = placing; payment first, so a crash in between is redone by the next attempt, never left placed but unpaid. A rejection (out of stock, price above expected_total) voids the authorization (key = order_id:void) and sets failed with the reason; if capture is declined (a timeout or 5xx is retried with the same key until there is a clear answer), it voids the authorization (key = order_id:void). If the seller has no cancel, it sets review and stops; else it sets cancelling and cancels the seller order by order_id, setting failed only when the seller confirms the cancel or says "not found"; a failed cancel is retried when the lease expires. The user is notified either way

**Size:** 20 orders/s at peak → 20 inserts/s and \~3 updates per order, \~80 writes/s; polling is \~10 workers (assumed) × 10 polls/s (every 100 ms) ≈ 100 small indexed queries/s on a partial index of due orders: one SQL primary with a replica. Polling adds \~50 ms on average. 200k orders/day × 2 KB ≈ 400 MB/day. Seller order calls: 20/s, taken from the reserved share of each seller's rate limit

**When things fail:** worker dies after the seller call but before recording → the lease expires, the next worker finds the order at the seller by order_id, captures and marks it placed. Seller times out → unknown outcome, so the next attempt retries with the same key or looks up by reference; never a new order. Seller down → after 5 placing attempts or 15 min from creation, whichever comes first, the worker sets review if the seller has no cancel; otherwise it voids the authorization (if the void is refused because the capture went through, it refunds with key order_id:refund) and sets cancelling, and later claims retry only the cancel by order_id until the seller confirms, then the order is failed. DB primary down → POST /orders fails before "order received", and the client retries with the same key

**Trade-off:** I chose workers polling the order table over an outbox, relay and queue because the order row is already the work item and the claim removes duplicates; at 20 orders/s polling is nothing. A queue is better when other consumers need the events or at thousands of orders/s; then I'd add an outbox read from the database log, as in Payment.

**In the interview:** "I drop the queue: the order row is the work item. POST /orders inserts it as pending with an idempotency key, and the user sees 'order received' only after that commit. A worker claims due orders with SKIP LOCKED and sets placing with a 2-minute lease. It authorizes the card; a decline fails the order with a reason. Then it calls the seller with the order id as the idempotency key and expected_total, captures, then marks placed only if still placing. On a retry it first looks the order up at the seller by order id. A seller timeout is an unknown outcome, so the next attempt reuses the key; a seller with no keys and no lookup goes to manual review instead. I chose polling over an outbox and queue because the row is already the work item; I'd add a queue at thousands of orders a second. Here I'd do the math: 20 orders a second at peak is about 80 writes, and 10 workers polling every 100 ms is 100 small polls a second, one SQL primary."
