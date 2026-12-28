# Online Bookstore · system design, step by step

**Company tags:** `Databricks`

PDF: [online-bookstore.pdf](online-bookstore.pdf)

> Part 2 · Design: one relational database is the truth for stock, orders and payments; browsing runs off a search index, a cache and a CDN. Stock is taken with one conditional update when checkout starts, held for 10 minutes. The order is written before the payment provider is called, with one payment intent keyed by order id, and every message leaves through an outbox in the same transaction, so a timeout or a failed publish never loses or double-charges an order.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements ("Design a bookstore." Agreed scope: an online store selling physical books from a few warehouses; confirm with the interviewer):

1. Customers search and browse books, and see price and availability
2. Customers add books to a cart and check out
3. Customers pay through an external payment provider; a declined card can be retried with another card
4. The store reserves stock and ships each book from one of its warehouses

Out of scope: marketplace sellers, reviews, recommendations. E-books come as a follow-up (DD3).

### Non-functional requirements

- **No overselling:** for the last copy exactly one buyer wins, and the loser is told before paying
- **Pay exactly once:** a timeout or a failed publish never loses an order or charges it twice
- **Fresh where it matters:** listings and the "in stock" badge may be a few minutes stale (5-minute cache), search results a few seconds; price and stock at checkout must be exact
- **Browse survives a release:** a big release that slows checkout must not slow browsing
- **Scale:** 10M titles, 50M daily visitors (\~30 requests each), \~50k browse/search requests per second at peak; \~200k orders a day (\~2.3/s average), and a big release spikes checkout to \~300/s for minutes. Browse requests outnumber checkout requests about 170 to 1 even at the checkout peak. Cart writes, assuming \~10 per order, are \~25/s on average and \~3k/s at a release spike. So the write path is small and fits one Postgres primary (with a replica); the read path needs caching and a search index

### API

**Core**

- GET /search?q= → books with price and a coarse availability badge · GET /books/{isbn} → details, price, badge
- PUT /cart/items {isbn, qty} · GET /cart
- POST /checkout {idempotency_key} → {order_id, total, payment intent}, or sold out, or 409 "previous payment in progress"; a retry with the same key returns the same order
- GET /orders/{id} → status
- POST /webhooks/payment (from the provider; we verify its signature, so a forged call is rejected) → payment succeeded, failed or refunded

**Below the line**

- POST /orders/{id}/cancel to abandon checkout early (the 10-minute hold expiry already covers it)
- Catalog and price edits by staff (they reach search through the outbox, DD3); e-book download entitlements (DD3)

Auth: customers sign in; the card itself goes straight to the payment provider against the order's payment intent

### Entities

**Core**

- **book**: isbn PK, title, authors, price_cents, version, ...
- **inventory**: (isbn, warehouse_id, bucket: 0 unless the title is split), on_hand, reserved; available = on_hand − reserved
- **cart**: (user_id, isbn), qty
- **orders**: id, user_id, idempotency_key (unique with user_id), status, total_cents, payment_intent_id, expires_at. States: PENDING_PAYMENT → PAID → FULFILLING → SHIPPED, with PENDING_PAYMENT → CANCELLED (hold expired, or replaced by a new checkout, DD2), and CANCELLED → REFUNDED for the rare charge the provider reports after a cancel. A declined card does not cancel: the order stays PENDING_PAYMENT so the customer can try another card
- **order_line**: (order_id, isbn), qty, price_cents

**Used by the deep dives**

- **reservation** (DD1): id, order_id, isbn, warehouse_id, qty, bucket (only for a split title), status: HELD / COMMITTED / RELEASED
- **outbox** (DD2): id, topic, key, payload, created_at, sent_at
- **shipment** (DD2, written by fulfilment): (order_id, warehouse_id) PK, shipped_at

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · browse:** search and product pages are SQL queries on Postgres; the page shows price and on_hand

**Core 2 · cart and checkout:** cart rows live in Postgres; checkout reads availability for each line

**Core 3 · pay:** the API charges the card at the provider, then writes the order and decrements on_hand in one transaction

**Core 4 · ship:** after the commit the API publishes "order paid" to fulfilment's queue, which fulfilment reads and ships from a warehouse

**Why one Postgres:** the write path is small (\~2.3 orders/s, \~300/s at a spike) and stock, orders and payments need to change together in transactions

**Problems:**

1. Stock is a plain read before paying and nothing holds it: two customers both see the last copy, both pay, and one book is sold twice
2. Charging and recording are separate calls: a timeout after the charge leaves money moved with no record of the result, a retry charges twice, and a failed publish after the commit means the order never ships
3. \~50k browse/search requests/s hit the same Postgres that takes orders, SQL search over 10M titles is slow, and a big release overloads browse and checkout together

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 The last copy: reserve at checkout with one conditional update

![Step 1 · DD1 The last copy: reserve at checkout with one conditional update](diagrams/step-1.png)

#### DD1 · The last copy

**Problem:** two customers race for the last copy; stock must be taken before anyone pays, released exactly once if they don't pay, and never released under a payment that is still going through

**Options:** take stock at add-to-cart (carts are abandoned most of the time and would lock stock for nothing); only check at payment (the customer finds out after paying); take it when the customer starts checkout, held for 10 minutes (chosen). No distributed lock: the row lock does the job

**Changed:** inventory gets a reserved column and each held line a reservation row; the order is now written (PENDING_PAYMENT) with its holds when checkout starts and paid through a payment intent at the provider, which can be cancelled; a sweeper job (a cron every minute inside the API, no new store or service) expires holds; fulfilment now takes stock off (on_hand and reserved) when it ships, instead of the API at payment

- First pick a warehouse per line from a plain read of availability. Then, in the transaction that creates the order, run one conditional update per line, in (isbn, warehouse_id) order so two orders never deadlock, as the last statements before commit so each row lock is held briefly:

```sql
UPDATE inventory SET reserved = reserved + :qty
 WHERE isbn = :isbn AND warehouse_id = :w AND bucket = :b AND on_hand - reserved >= :qty;
-- 0 rows updated -> roll back, re-pick warehouses, retry once or say it is sold out
```

- Two customers racing for the last copy: the row lock serializes them, the second update matches 0 rows, and the second customer is told before paying. No overselling, no distributed lock
- Releasing exactly once: every release is `UPDATE reservation SET status = 'RELEASED' WHERE id = ? AND status = 'HELD'`, and reserved is decremented only if that changed a row, in the same transaction as the order's own conditional update. There is one release path for HELD reservations, "cancel the intent at the provider, then release," used by the sweeper and by a new checkout that replaces an open order (DD2), so a retried sweep releases nothing twice. Releases touch inventory rows in the same (isbn, warehouse_id) order as checkout, so they never deadlock
- Payment success moves HELD to COMMITTED the same way; shipping decrements on_hand and reserved
- Expiry: the sweeper picks orders still PENDING_PAYMENT after orders.expires_at (on the order, so e-book orders expire too). Before releasing, it cancels the order's payment intent at the provider. If the cancel works, nobody can pay later, so it releases the hold and cancels the order. If the provider says the payment succeeded, it marks the order PAID. That closes the "paid after the hold expired" hole without a CANCELLED to PAID path. The same provider check also settles orders whose payment result we never heard, so there is no separate reconciliation job

**Size:** a big release is 300 checkouts a second on one ISBN, so 300 updates a second on one row. Each lock is held until the commit is flushed, 1 to 3 ms with a synchronous replica, so that is near what one row can take. If a release is bigger than that, I split that title's stock into N bucket rows and pick one at random; on 0 rows it tries the other buckets before saying sold out, and listings show the sum

**Trade-off:** I chose reserve-at-checkout with a 10-minute hold, over reserving at add-to-cart or only checking at payment, because it is the latest point that still tells the customer before they pay; reserving at add-to-cart is better for scarce, timed drops; I'd switch for a limited release.

**When things fail:** a line matches 0 rows → the transaction rolls back, we re-pick (another warehouse may have it) and retry once, or tell the customer it is sold out. The sweeper crashes after the cancel → on its next run "already cancelled" counts as success too. The payment is already processing (a bank debit, say) → the cancel is refused, so the sweeper leaves the hold alone and checks again on its next run

**In the interview:** "I take stock when checkout starts: not at add-to-cart, because most carts are abandoned, and not at payment, because then the customer finds out after paying. In the transaction that creates the order, one conditional update per line adds to reserved only if on_hand minus reserved still covers it. Two buyers of the last copy are serialized by the row lock; the second matches zero rows, we roll back, try another warehouse once or say sold out, before they pay. The hold lasts 10 minutes. The sweeper cancels the payment intent first and releases only if that works; if the payment is processing it waits. A release is a conditional status change, so it happens once. Here I'd do the math: a big release is 300 checkouts a second on one ISBN, each lock held 1 to 3 ms with a synchronous replica, which is near one row's limit; past that I split the title's stock into N bucket rows."

### Step 2 · DD2 Paying exactly once: order first, intent keyed by order id, outbox

![Step 2 · DD2 Paying exactly once: order first, intent keyed by order id, outbox](diagrams/step-2.png)

#### DD2 · Paying exactly once

**Problem:** two failure cases: "the payment succeeded, but the order service timed out" (the customer's money moved, our call did not see the answer), and "the DB insert succeeds but the SQS publish fails"; plus the duplicates any retry creates

**Options:** publish after commit (lost when the publish fails); a transactional publish (needs the broker and the DB in one transaction); an outbox in the same transaction plus consumers that dedupe (chosen)

**Added:** an outbox table and a relay job inside the API (like the sweeper, not a new service) and the provider's webhook; the payment intent is now created with the order id as its idempotency key

- Order first, then money: the order row (PENDING_PAYMENT) and the reservations are committed before the payment provider is called (DD1), so a timeout always leaves a record to settle. We create one payment intent per order, with the order id as its idempotency key, so a retry from the client, the API or a crashed worker can never charge twice
- Starting checkout carries a client idempotency key, so a retry returns the same order; a partial unique index on `orders(user_id) WHERE status = 'PENDING_PAYMENT'` keeps one open order per customer, and a changed cart replaces it through the normal release path (409 if that payment is still processing)
- If a card is declined, the customer retries with another card against the same intent, so a saved decline never blocks them
- "The payment succeeded, but the order service timed out": the order is still PENDING_PAYMENT, and the customer sees "payment processing." Three things settle it, all idempotent:
  1. The provider's webhook arrives and moves the order to PAID (conditional on its current state)
  2. If not, the sweeper's provider check (DD1) finds it by the payment intent and marks the order PAID
  3. The hold cannot expire under an in-flight payment, because the sweeper cancels the intent first and waits while it is processing. If the provider ever reports a charge on a cancelled order anyway (rare), the webhook handler calls the provider's refund with key refund:{order_id} and answers 2xx only after that call succeeds, so the provider's webhook retries repeat the same key; the order moves to REFUNDED when the refund webhook confirms it. No refund queue or worker is needed
- "The DB insert succeeds but the SQS publish fails": never publish in a second step. The PAID update and an outbox row commit in one transaction; a relay job in the API instances (several can run with `FOR UPDATE SKIP LOCKED`) reads unsent rows, publishes, and marks them sent
- Duplicates come from two places: a crash between publish and mark, and SQS itself, which delivers at least once. So consumers dedupe on (order_id, event): fulfilment's shipment table has a unique key on (order_id, warehouse_id), one row per warehouse, inserted in the same transaction as its work, so the second copy is a no-op
- The relay sends order events straight to fulfilment's SQS queue; a topic (SNS) in front of it is added only when a second consumer, such as email, appears

**Size:** \~200k orders/day ≈ 2.3/s, \~300/s at a release spike → at most \~300 outbox rows/s (one PAID row per order) and about as many provider webhooks; small for one Postgres primary

**Trade-off:** I chose the outbox plus consumer dedupe over trying to make the publish itself exactly once, because the database is already there and at-least-once with an idempotency key is simple; a transactional publish is better if broker and DB share a transaction; I'd switch only if the relay delay mattered.

**When things fail:** our call to the provider times out → the webhook or the sweeper's provider check settles the order; the API crashes after the order commits but before the intent is created → the client's retry with the same key creates it (keyed by order id, so still one intent); if no retry comes, the order has no intent the customer can pay, and the sweeper just releases it at expiry; the relay job crashes after publishing → the row is sent again and consumers drop the copy; a charge lands on a cancelled order → the webhook handler refunds it with key refund:{order_id}

**In the interview:** "I write the order as PENDING_PAYMENT, with its reservations, before calling the provider, and create one payment intent per order with the order id as the idempotency key, so no retry can charge twice. If the payment succeeds but our call times out, the customer sees 'payment processing'; the provider's webhook moves the order to PAID, or the sweeper's provider check finds it by the intent. If a charge ever lands on a cancelled order, a refund goes out keyed refund:order_id. For messages I never publish in a second step: the PAID update and an outbox row commit together, a relay job in the API publishes, and since SQS delivers at least once, consumers dedupe with a unique key on order and warehouse. I chose this over a transactional publish because the database is already there. Here I'd do the math: 200k orders a day is 2.3 a second, 300 at a release spike, so one Postgres primary carries orders, reservations and outbox rows easily."

### Step 3 · DD3 Browsing is not buying: CDN, cache and search index

![Step 3 · DD3 Browsing is not buying: CDN, cache and search index](diagrams/step-3.png)

#### DD3 · Browsing is not buying

**Problem:** \~50k browse/search requests/s would swamp the one Postgres that has to take orders, and a big release must not take checkout and browse down together

**Options:** read Postgres on every page (exact, but browse is over 100 times the buy traffic); serve browse from caches and a search index and re-check only at checkout (chosen)

**Added:** a CDN, a cache (5 minutes) and a search index fed through the existing outbox; cache misses read the existing Postgres replica; checkout gets its own API instances, which also run the sweeper and relay jobs

- What can be stale: title, description, images, search results and the "in stock" badge on a listing. These come from the CDN, the cache (5 minutes) and the search index. On a cache miss the browse API reads the Postgres replica and fills the cache: at a \~95% hit rate that is \~2.5k reads/s at peak, easy for one replica, and none of it touches the primary. Catalog and price changes already write outbox rows, and the outbox relay writes those straight to the search index with the row's version, usually within seconds; order events still go to fulfilment's queue. No indexer queue or service
- What must be fresh: price and stock at checkout. The checkout step re-reads both from Postgres. If the price changed since the page was cached, the customer sees the new price and confirms again; if the stock is gone, the conditional update in DD1 says so
- Availability on listings: the badge reads a coarse value from the cache: "in stock," "only a few left" (fewer than 5), "out of stock." Search results take each book's badge from the same cache by isbn. Coarse values change rarely, so caching them is safe, and a wrong badge is corrected at checkout
- What breaks first on a big release: the product page and search get the traffic first; both are cache and CDN hits, so they hold. Checkout is the real limit, so it runs on its own API instances, and browse keeps working even when checkout is slow
- Out-of-order writes: several relays pick rows in parallel, so an older price change can land last. Each row carries the book's version, and the index write uses that version, so an older one is ignored. Standard SQS does not keep order either, so fulfilment checks the order's current state before acting, not only the dedupe key
- E-books (follow-up): no stock and no warehouse; the reservation step is skipped and fulfilment grants a download entitlement. The order and payment path is unchanged

**Size:** 50M visitors × \~30 requests ≈ 1.5B requests a day, \~17k/s average, \~3× that at peak ≈ \~50k/s; checkout peaks at \~300/s, so browse is about 170 times buy even then

**Trade-off:** I chose to serve listings and badges from caches and the search index, and to re-check only at checkout, over reading Postgres on every page, because browse is over 100 times the buy traffic; reading Postgres is better when traffic is low or every page needs exact stock; I'd switch if stale badges caused real complaints.

**When things fail:** checkout slow during a release → browse keeps working on its own instances; an old event arrives last → the version check ignores it; a stale price or badge → corrected at checkout, which re-reads Postgres

**In the interview:** "Browse is far more traffic than buy, so images and static pages come from the CDN, product data and a coarse badge (in stock, only a few left under 5, out of stock) from a 5-minute cache, and search from an index that the outbox relay writes within seconds. They may be stale; checkout re-reads price and stock from Postgres, so a changed price is confirmed again and a gone copy fails the conditional update. I chose this over reading Postgres on every page because browse is over 100 times the traffic; I'd switch if stale badges caused real complaints. Checkout runs on its own API instances, so a release that slows checkout doesn't slow browse. Index writes can land out of order, so each carries the row's version and the index ignores older ones. Here I'd do the math: 50M visitors times 30 requests is 1.5 billion a day, about 50k a second at peak, against 300 checkouts a second at a release, so browse is 170 times buy."
