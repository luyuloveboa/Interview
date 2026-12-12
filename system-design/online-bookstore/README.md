# Online Bookstore · system design

**Company tags:** `Databricks`

> Summary: one relational database is the truth for stock, orders and payments; browsing runs off a search index, a cache and a CDN. Stock is taken with one conditional update when checkout starts, held for 10 minutes. The order is written before the payment provider is called, with one payment intent keyed by order id, and every message leaves through an outbox in the same transaction, so a timeout or a failed publish never loses or double-charges an order.

## The prompt

"Design a bookstore." Agreed scope: an online store selling physical books from a few warehouses. Customers search and browse, see price and availability, add to cart, check out and pay through an external payment provider; the store reserves stock and ships. Out of scope: marketplace sellers, reviews, recommendations. E-books come as a follow-up.

## Scale

- 10M titles, 50M daily visitors (~30 requests each), ~50k browse/search requests per second at peak
- ~200k orders a day (~2.3/s average); a big release spikes checkout to ~300/s for minutes
- Browse requests outnumber checkout requests about 170 to 1 even at the checkout peak

So the write path is small and fits one Postgres primary (with a replica); the read path needs caching and a search index.

```mermaid
flowchart LR
  C[Customer] --> CDN[CDN: images, static pages]
  C --> API[API]
  API --> Search[(Search index)]
  API --> Cache[(Cache)]
  API --> DB[(Postgres: catalog, inventory, carts, orders)]
  API --> Pay[Payment provider]
  DB --> Outbox[(outbox table)]
  Outbox --> Relay[Relay] --> T[Topic / SNS]
  T --> Q1[Fulfilment queue] --> Ful[Fulfilment]
  T --> Q2[Indexer queue] --> Indexer[Search indexer]
  T --> Q3[Refund queue] --> Refund[Refund worker] --> Pay
  Sweeper[Sweeper job] --> DB
  Sweeper --> Pay
  Pay -- webhook --> API
```

## Data model

    book(isbn, title, authors, price_cents, version, ...)
    inventory(isbn, warehouse_id, on_hand, reserved)            -- available = on_hand - reserved
    cart(user_id, isbn, qty)
    reservation(id, order_id, isbn, warehouse_id, qty, status) -- HELD | COMMITTED | RELEASED
    orders(id, user_id, idempotency_key, status, total_cents, payment_intent_id, expires_at, created_at)  -- unique (user_id, idempotency_key)
    order_line(order_id, isbn, qty, price_cents)
    outbox(id, topic, key, payload, created_at, sent_at)

Order states: `PENDING_PAYMENT -> PAID -> FULFILLING -> SHIPPED`, with `PENDING_PAYMENT -> CANCELLED` (abandoned or hold expired), `PAID -> REFUNDED`, and `CANCELLED -> REFUNDED` for the rare charge the provider reports after a cancel. A declined card does not cancel: the order stays `PENDING_PAYMENT` so the customer can try another card.

## Deep dive 1 · The last copy

**When to take stock:** not at add-to-cart (carts are abandoned most of the time and would lock stock for nothing), but when the customer starts checkout. The hold lasts 10 minutes.

**How:** first pick a warehouse per line from a plain read of availability. Then, in the transaction that creates the order, run one conditional update per line, in `(isbn, warehouse_id)` order so two orders never deadlock, as the last statements before commit so each row lock is held briefly. If any line matches 0 rows, the transaction rolls back; we pick again (another warehouse may have it) and retry, or tell the customer:

```sql
UPDATE inventory SET reserved = reserved + :qty
 WHERE isbn = :isbn AND warehouse_id = :w AND on_hand - reserved >= :qty;
-- 0 rows updated -> roll back, re-pick warehouses, retry once or say it is sold out
```

Two customers racing for the last copy: the row lock serializes them, the second update matches 0 rows, and the second customer is told before paying. No overselling, no distributed lock.

**Releasing exactly once:** every release is `UPDATE reservation SET status = 'RELEASED' WHERE id = ? AND status = 'HELD'`, and `reserved` is decremented only if that changed a row, in the same transaction as the order's own conditional update. There is one release path for HELD reservations, "cancel the intent at the provider, then release," used by the sweeper and by a customer who abandons checkout, so a retried sweep releases nothing twice. Releases touch inventory rows in the same `(isbn, warehouse_id)` order as checkout, so they never deadlock. Payment success moves HELD to COMMITTED the same way; shipping decrements `on_hand` and `reserved`, and a refund before shipping releases the COMMITTED reservation with the same kind of conditional update.

**Expiry:** a sweeper job (existing job runner) picks orders still `PENDING_PAYMENT` after `orders.expires_at` (on the order, so e-book orders expire too). Before releasing, it cancels the order's payment intent at the provider. If the cancel works, nobody can pay later, so it releases the hold and cancels the order; "already cancelled" (a crash after the cancel) counts as success too. If the provider says the payment succeeded, it marks the order PAID. If the payment is already processing (a bank debit, say), the cancel is refused, so it leaves the hold alone and checks again on its next run. That closes the "paid after the hold expired" hole without a CANCELLED to PAID path. The same provider check also settles orders whose payment result we never heard, so there is no separate reconciliation job.

**The hot release:** 300 checkouts a second on one ISBN means 300 updates a second on one row. Each lock is held until the commit is flushed, 1 to 3 ms with a synchronous replica, so that is near what one row can take. If a release is bigger than that, I split that title's stock into N bucket rows and pick one at random; on 0 rows it tries the other buckets before saying sold out, and listings show the sum.

**Trade-off:** I chose reserve-at-checkout with a 10-minute hold, over reserving at add-to-cart or only checking at payment, because it is the latest point that still tells the customer before they pay; reserving at add-to-cart is better for scarce, timed drops; I'd switch for a limited release.

**In the interview:** "Checkout takes stock with one conditional update, so for the last copy exactly one buyer wins; the hold expires after 10 minutes, after we cancel the payment at the provider."

## Deep dive 2 · Paying exactly once

**Order first, then money:** the order row (`PENDING_PAYMENT`) and the reservations are committed before the payment provider is called. We create one payment intent per order, with the order id as its idempotency key, so a retry from the client, the API or a crashed worker can never charge twice. Starting checkout carries a client idempotency key, and a retry with the same key returns the same order. A partial unique index on `orders(user_id) WHERE status = 'PENDING_PAYMENT'` allows one open order per customer; a new checkout with a changed cart releases the old order through the normal release path, then creates the new one; if the old payment is still processing, checkout returns 409 "previous payment in progress." If a card is declined, the customer retries with another card against the same intent, so a saved decline never blocks them.

**"The payment succeeded, but the order service timed out":** the customer's money moved, our call did not see the answer. The order is still `PENDING_PAYMENT`, and the customer sees "payment processing." Three things settle it, all idempotent:

1.  The provider's webhook arrives and moves the order to `PAID` (conditional on its current state).
2.  If not, the sweeper's provider check (deep dive 1) finds it by the payment intent and marks the order PAID.
3.  The hold cannot expire under an in-flight payment, because the sweeper cancels the intent first and waits while it is processing. If the provider ever reports a charge on a cancelled order anyway, a refund event goes out through the outbox; the refund worker calls the provider with key `refund:{order_id}`, and the order moves to REFUNDED when the provider confirms it.

**"The DB insert succeeds but the SQS publish fails" (and duplicates):** never publish in a second step. The `PAID` update and an `outbox` row commit in one transaction; one relay (or several using `FOR UPDATE SKIP LOCKED`) reads unsent rows, publishes, and marks them sent. Duplicates come from two places: a crash between publish and mark, and SQS itself, which delivers at least once. So consumers dedupe on `(order_id, event)`: fulfilment's shipment table has a unique key on the order id, inserted in the same transaction as its work, so the second copy is a no-op. SNS sends each event to one queue per consumer, because a single SQS message goes to only one consumer.

**Trade-off:** I chose the outbox plus consumer dedupe over trying to make the publish itself exactly once, because the database is already there and at-least-once with an idempotency key is simple; a transactional publish is better if broker and DB share a transaction; I'd switch only if the relay delay mattered.

**In the interview:** "We write the order before charging, keyed by order id; a webhook or sweeper's provider check settles timeouts, and events leave through a same-transaction outbox, deduped by order id."

## Deep dive 3 · Browsing is not buying

**What can be stale:** title, description, images, search results and the "in stock" badge on a listing. These come from the CDN, the cache (5 minutes) and the search index. The search index is updated from catalog and price changes through the same outbox, usually within seconds.

**What must be fresh:** price and stock at checkout. The checkout step re-reads both from Postgres. If the price changed since the page was cached, the customer sees the new price and confirms again; if the stock is gone, the conditional update in deep dive 1 says so.

**Showing availability on listings:** the badge reads a coarse value from the cache: "in stock," "only a few left" (fewer than 5), "out of stock." Coarse values change rarely, so caching them is safe, and a wrong badge is corrected at checkout.

**What breaks first on a big release:** the product page and search get the traffic first; both are cache and CDN hits, so they hold. Checkout is the real limit, so it runs on its own API instances, and browse keeps working even when checkout is slow.

**Out-of-order events:** standard SQS does not keep order, so an older price event can arrive last. Each event carries the row's version, and the indexer writes with that version, so an older one is ignored. Fulfilment checks the order's current state before acting, not only the dedupe key.

**E-books (follow-up):** no stock and no warehouse; the reservation step is skipped and fulfilment grants a download entitlement. The order and payment path is unchanged.

**Trade-off:** I chose to serve listings and badges from caches and the search index, and to re-check only at checkout, over reading Postgres on every page, because browse is over 100 times the buy traffic; reading Postgres is better when traffic is low or every page needs exact stock; I'd switch if stale badges caused real complaints.

**In the interview:** "Pages and search come from the CDN, cache and search index and may be a few seconds stale; checkout re-reads price and stock from the database, which is the only place that has to be exact."
