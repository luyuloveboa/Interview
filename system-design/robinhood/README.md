# Robinhood (stock brokerage) · system design, step by step

**Company tags:** `Robinhood` `Uber`

PDF: [robinhood.pdf](robinhood.pdf)

> Part 2 · Design: a Price service conflates the exchange feed to the latest quote per symbol and sends every symbol to every SSE gateway, so a hot stock costs nothing extra; orders are written first with our order_id as the exchange's ClOrdID, and one Exchange gateway per FIX session sends them and applies execution reports in sequence order, so nothing is lost or sent twice; buying power and shares are reserved by a conditional update in the same transaction as the order, and every fill moves cash and shares in the transaction that records it

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. Users should see live prices for the stocks on their screen
2. Users should be able to place market and limit orders to buy and sell; we route them to an external exchange (we are a broker, not a matching engine)
3. Users should be able to cancel an open order
4. Users should see each order's status (open, partly filled, filled, canceled, rejected) and their positions and buying power

Below the line: charts and price history, options and crypto, margin and short selling, deposits and transfers, settlement (T+1) and the clearing firm's internals, fractional shares, orders outside market hours (rejected with 422 while the market is closed), news, tax reports

### Non-functional requirements

- **Low latency:** a price change shows on screen < 1 s after the exchange (p99); an order is accepted by us < 200 ms and reaches the exchange < 500 ms
- **Correctness:** an order is never lost and never sent twice; a user can never spend more cash or sell more shares than they have; our positions match the clearing firm's every night (strong consistency for orders and balances; prices may skip intermediate ticks)
- **Availability:** 99.99% for orders during market hours; if prices fail, screens show "delayed"; limit orders still work and market orders are refused (they need a live quote)
- **Scale (assumed):** 20M users, 5M connected at the market open, \~20 symbols on screen each; \~10k symbols; the feed peaks at \~500k messages/s; 5M orders/day over 6.5 h (23,400 s) ≈ 214/s average, peak \~5× ≈ 1k/s at the open; \~3 execution reports per order → \~3k/s at peak

### API

**Core**

- GET /stream?symbols=AAPL,TSLA,… (SSE) → a snapshot, then every 500 ms {delayed, quotes: [{symbol, bid, ask, last, seq}]} with the symbols that changed
- POST /orders {symbol, side, type: market | limit, qty, limit_price?, time_in_force: day} + Idempotency-Key → {order_id, status}
- POST /orders/{id}/cancel → {status: pending_cancel}
- GET /orders/{id} → status, filled_qty, avg_price · GET /orders?status=open · GET /portfolio → buying_power, positions

**To the exchange (FIX)**

- ↑ NewOrderSingle {ClOrdID = order_id} · OrderCancelRequest {OrigClOrdID = order_id} · OrderStatusRequest
- ↓ ExecutionReport {ClOrdID, ExecID, status, last_qty, last_px, cum_qty} · OrderCancelReject

**Below the line**

- order history, deposits, watchlist editing, price alerts, push notifications

Auth: OAuth token on every call and on the SSE connect

### Entities

**Core**

- **account** (Brokerage DB): account_id PK, user_id, cash, held (reserved for open buys); buying power = cash − held
- **position** (Brokerage DB): (account_id, symbol) PK, qty, held_qty (reserved for open sells)
- **order** (Brokerage DB): order_id PK, account_id, idempotency_key (unique per account), symbol, side, type, qty, limit_price, status, filled_qty, avg_price, created_at
- **quote** (in memory on Price service): symbol → bid, ask, last, seq, ts

**Used by the deep dives**

- **order, more fields** (DD2, DD3): session_id, cancel_requested, cancel_sent_at, sent_at; send_price (the limit, or the collar for a market order), reserve_left
- **fill** (DD2): (order_id, exec_id) PK, qty, price, ts
- **fix_session** (DD2): session_id PK, owner, epoch, lease_until, in_seq (last applied inbound sequence number), out_seq (last outbound sequence number used)

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · prices:** Price service reads the market data feed and keeps the latest quote per symbol in memory; the app polls GET /quotes every second for the symbols on screen

**Core 2 · place:** Order service reads the account, checks cash (or shares), inserts the order, calls the exchange's order API and waits for the answer

**Core 3 · cancel:** Order service calls the exchange's cancel API and marks the order canceled

**Core 4 · status:** the exchange calls back on each fill; Order service updates the order, cash and position; the app reads GET /orders and GET /portfolio

**Why start here:** the shortest path that covers all four; make it clear first, then fix problems one at a time

**Problems:**

1. 5M users polling every second is 5M requests/s, and prices are still up to a second old before the request even starts
2. The exchange call times out: was the order placed? A retry may buy twice; callbacks get lost, repeated or reordered; a crash between our insert and the call strands the order
3. Check, then write: two orders from two phones both pass the cash check; a market order fills above the price we checked; a fill and a cancel race

**Next:** each deep dive fixes one problem; new or changed parts get an orange outline

### Step 1 · DD1 Live prices: conflate, then send every symbol to every gateway

![Step 1 · DD1 Live prices: conflate, then send every symbol to every gateway](diagrams/step-1.png)

#### DD1 · Live prices to 5M screens

**Problem:** the feed peaks at \~500k messages/s for \~10k symbols; 5M phones each want \~20 of them within a second; a meme stock can be on half the screens at once

**Changed:** Price service conflates the feed into 250 ms batches; new Stream gateways hold SSE connections and get every symbol

- **Conflate:** Price service keeps only the latest quote per symbol (bid, ask, last, and a per-symbol seq taken from the feed). Every 250 ms it sends one batch with the symbols that changed since the last batch, so at most 10k × 4 = 40k symbol updates/s leave it, however fast the feed is. Prices are latest-value data: skipping a tick loses nothing a screen can show
- **Broadcast, not routing:** each Stream gateway streams the whole batch from a Price service replica over gRPC and keeps the full price table in memory (10k × \~64 B ≈ 640 KB) plus a map symbol → connections. No per-symbol pub/sub to keep in sync, and a hot symbol costs the same as any other: cost is per connection, and the load balancer spreads connections
- **Two replicas:** both Price service replicas read the feed; a gateway uses either and keeps the highest seq per symbol, so switching replicas can't move a price backwards
- **Client:** opens GET /stream with the symbols on screen; the gateway sends their current prices from memory at once, then a frame every 500 ms with only the symbols that changed. SSE is one-way, so a new screen reopens the stream with the new list; the snapshot comes from memory, so there's no gap and nothing to replay
- **Stale feed:** if the feed (its heartbeat or sequence) has been silent for 5 s during market hours, every frame marks prices delayed; a quiet illiquid symbol is not stale; orders never use the screen's price (DD3 reads Price service)

**Size:** into Price service: 500k messages/s × \~100 B ≈ 50 MB/s per replica. To gateways: 40k updates/s × \~40 B ≈ 1.6 MB/s each; 200 gateways split over 2 replicas → 100 × 1.6 ≈ 160 MB/s (\~1.3 Gbps) per replica. To phones: 5M connections ÷ 25k per gateway = 200 gateways; 2 frames/s × 25k = 50k frames/s per gateway × \~300 B ≈ 15 MB/s; 3 GB/s in total. Latency: ≤ 250 ms batch + ≤ 500 ms frame + \~100 ms network < 1 s

**When things fail:** a Price replica dies → its gateways reconnect to the other within \~1 s; a gateway dies → its phones' SSE clients reconnect through the load balancer and get a fresh snapshot; the feed drops → the vendor's recovery snapshot refills the table, screens show delayed meanwhile; a slow phone → the gateway drops frames for it and keeps only the latest

**Trade-off:** I chose to send all symbols to every gateway because the conflated feed is only \~1.6 MB/s, so routing by symbol would add a pub/sub layer and save almost nothing. Per-symbol subscriptions (Redis pub/sub or Kafka) are better when the universe is huge, like options chains with millions of contracts; I'd switch when the feed to each gateway passed \~100 MB/s.

**In the interview:** "Prices are latest-value data, so the first move is conflation. Price service reads the feed, keeps only the newest quote per symbol, and every 250 ms sends one batch of the symbols that changed. Then I broadcast instead of routing: every Stream gateway gets every symbol and keeps the whole price table in memory, just 640 KB. Phones hold an SSE connection listing the symbols on screen; the gateway sends a snapshot at once, then a frame every 500 ms with only what changed. A new screen just reopens the stream, and since the snapshot is in memory there's nothing to replay. A meme stock costs nothing extra, because cost is per connection, not per symbol. Two Price replicas both read the feed, and per-symbol sequence numbers keep a switch from moving a price backwards. I'd move to per-symbol pub/sub only for options-scale universes. Here I'd do the math: 10k symbols times 4 batches is 40k updates a second, about 1.6 MB/s per gateway; 5M connections at 25k each is 200 gateways and about 3 GB/s out."

### Step 2 · DD2 Orders to the exchange: write first, FIX sessions, reconcile

![Step 2 · DD2 Orders to the exchange: write first, FIX sessions, reconcile](diagrams/step-2.png)

#### DD2 · Never lose an order, never send it twice

**Problem:** the exchange is outside our control; a timeout leaves the order unknown; reports arrive late, twice or after our crash; a cancel can lose to a fill

**Changed:** Order service only writes the order; a new Exchange gateway owns the FIX sessions, sends orders with our order_id as ClOrdID, and applies execution reports in sequence order; a nightly check against the clearing firm

- **Write first:** POST /orders inserts the order (pending_new) ON CONFLICT (account_id, idempotency_key) DO NOTHING, together with the hold (DD3), and returns 202 with order_id; a retried request returns the same order (the key is looked up before the price and market-hours checks)
- **Sessions:** we have 8 FIX sessions with the exchange; an account's orders all use session hash(account_id) % 8, stored on the order, so a cancel goes on the same session. Each session has one owner, a lease in fix_session (10 s, renewed every 2 s, with an epoch); a standby takes over when it lapses. The exchange allows one logon per session, and every write checks the epoch, so a stale owner can't apply anything. Every outbound message (order, cancel, status request, heartbeat) takes its number from out_seq in the same update that records it, so a standby logs on with out_seq + 1 and answers the exchange's resend request with a gap fill
- **Send:** the owner polls pending_new orders for its session every 20 ms (a partial index); it marks one sent (UPDATE … WHERE status = pending_new), then sends NewOrderSingle with ClOrdID = order_id. No ack in 5 s, or a crash after marking → OrderStatusRequest; the session is ordered, so "unknown order" means it never arrived: it is resent with the same ClOrdID, or, if cancel_requested is set, canceled locally with its hold released. On reconnect we never auto-resend old orders (gap fill); the status check decides
- **Reports:** FIX numbers every inbound message; the owner applies them in order, in batches of whatever has arrived, up to 50 per transaction: insert fill (exec_id unique, so a resent report is skipped), move the order forward only (accepted → partly filled → filled, canceled, rejected or expired), move cash and shares (DD3), and set in_seq. After a restart it asks the exchange to resend from in_seq + 1, so no report is lost
- **Cancel:** an order still pending_new is canceled locally (UPDATE … WHERE status = pending_new, hold released in the same transaction), so either the cancel or the owner's mark-sent wins, never both. Otherwise it sets cancel_requested. The owner's 20 ms poll also picks up orders with cancel_requested and no cancel_sent_at, sets cancel_sent_at, then sends OrderCancelRequest; a new owner re-sends cancels that got no reply. The order is canceled only when the exchange says so, or says it never got the order (Send); if a fill wins, the exchange rejects the cancel and the user sees filled. Day orders the exchange expires at the close release their holds the same way
- **Status to the user:** the app polls GET /orders/{id} every 1 s while an open order is on screen; most market orders fill in under a second
- **Reconcile:** each night the gateway compares our fills and positions with the clearing firm's file; a difference raises an alert and an adjusting entry, never a silent overwrite

**Size:** 1k orders/s at the open ÷ 8 sessions ≈ 125 orders/s per session plus cancels, inside an assumed \~200 messages/s session limit; 3k reports/s ÷ 8 ≈ 375/s per session, applied in batches of up to 50, so at most 375 commits/s per session (fewer when reports bunch up). Database: \~2k order commits/s (place + mark-sent) + up to \~3k report commits/s; 1k × 2 rows (order, hold) + 1k × 2 rows (mark-sent, out_seq) + 3k × \~3 rows ≈ 13k row writes/s, which one Postgres primary with a synchronous standby and group commit handles; shard by account_id if volume triples. Status polls: 1k orders/s × \~10 s on screen ≈ 10k primary-key reads/s

**When things fail:** a gateway dies → the lease lapses in ≤ 10 s, the standby logs on and asks for a resend from in_seq + 1, orders wait meanwhile; the exchange rejects (halted symbol, bad price) → rejected, hold released; the database fails over (\~30 s) → POST /orders returns 503, the app retries with the same key, reports wait in the exchange's resend buffer; a fill the clearing firm doesn't have → alert, fixed by hand

**Trade-off:** I chose FIX sessions with persisted sequence numbers because the exchange then resends anything we missed, in order, and our order_id as ClOrdID lets us ask about any order. A REST API with webhooks is the alternative when the venue offers nothing else, like many crypto exchanges; then I'd add an idempotency key per order and a status poll for every order without a final state.

**In the interview:** "The order is written before anything leaves. POST /orders inserts it as pending_new with the idempotency key and the hold, so a retry returns the same order. An Exchange gateway owns each FIX session through a lease with an epoch, and stores both sequence numbers, so a standby resumes the session. It marks an order sent, then sends it with our order_id as the ClOrdID. No ack in 5 seconds, or a crash after marking, means a status request; the session is ordered, so 'unknown' means safe to resend with the same ID, or to cancel if the user asked. Reports are applied in sequence order, with the fill, order state and balances in one transaction; after a crash the exchange resends from the saved number, and a unique exec_id drops duplicates. I chose FIX over REST plus webhooks because the exchange resends anything we missed, in order; REST only where a venue offers nothing else. Here I'd do the math: 1k orders a second over 8 sessions is 125 each, about 375 reports a second each, and about 13k row writes a second fit one primary."

### Step 3 · DD3 Buying power and positions: reserve in the order's transaction

![Step 3 · DD3 Buying power and positions: reserve in the order's transaction](diagrams/step-3.png)

#### DD3 · Never spend cash or shares twice

**Problem:** two phones can place orders at the same moment; a market order's price isn't known until it fills; fills, cancels and expiries all change what is free, and none may double-count

**Changed:** Order service reserves cash or shares with a conditional update in the order's transaction and collars market orders; the Exchange gateway moves cash and shares in the same transaction that records each fill

- **Buy:** in the insert transaction (DD2), UPDATE account SET held = held + r WHERE account_id = a AND cash − held ≥ r, with r = qty × send_price; 0 rows → roll back, 422 "not enough buying power". The database picks the winner, so two phones can't both spend the last dollar
- **Market orders get a collar:** send_price = the latest ask from Price service × 1.05 (a sell: bid × 0.95); if Price service has no quote for the symbol or marks the feed delayed (DD1), the market order is rejected with 422 "price unavailable, use a limit order". The order goes to the exchange as a limit at that price, immediate-or-cancel. A fill can never cost more than the hold; if the price jumps past the collar, the rest is canceled and released
- **Sell:** UPDATE position SET held_qty = held_qty + q WHERE (account_id, symbol) AND qty − held_qty ≥ q, so the same shares can't be sold twice
- **Fill (buy):** cash −= price × q, held −= send_price × q, reserve_left −= send_price × q, position qty += q. The fill price is ≤ send_price, so buying power after a fill is never lower than before. **Fill (sell):** qty −= q, held_qty −= q, cash += price × q
- **Final state:** filled, canceled, rejected or expired releases what's left: held −= reserve_left (or held_qty −= unfilled shares), in the transaction that sets the final status; final states never change, so a release happens once
- **One database per account:** all of an account's rows sit in one database (and in one shard if we ever shard by account_id), so placing, filling and releasing are single local transactions; an account's orders all use one FIX session, so two gateways never lock the same account
- **Portfolio:** GET /portfolio returns cash − held and positions; the app multiplies shares by the live prices it already streams

**Size:** 1k placements/s at peak, each one conditional update plus an insert; a transaction holds the account row \~5 ms, so one account could place \~200 orders/s, far above any person. Storage: 20M accounts × \~200 B ≈ 4 GB; \~200M positions × \~100 B ≈ 20 GB; orders 5M/day × \~500 B ≈ 2.5 GB/day ≈ 630 GB a year (252 trading days); a nightly job moves orders closed more than a year ago to archive storage, kept for the years regulators require

**When things fail:** Price service is down or the feed is delayed → market orders get 422 "use a limit order", limit orders still work; an order stuck without a final state keeps its hold → DD2's status check resolves it, and day orders expire at the close; a fill the gateway hasn't applied yet → the hold already covers it, so the user can't spend that cash meanwhile; the nightly clearing-firm check finds a share difference → alert and an adjusting entry

**Trade-off:** I chose holds in the same Postgres transaction as the order because 1k orders/s fits one primary and the order, hold and fill commit together with no saga. A separate balance service with its own ledger is better when cash is shared across many products (crypto, cards, margin); I'd split it out then, with idempotent reserve and release calls keyed by order_id.

**In the interview:** "Buying power is cash minus held. Placing a buy runs a conditional update in the same transaction that inserts the order: add the reserve to held only if cash minus held covers it; zero rows means not enough buying power, so two phones can't spend the same dollar. Sells reserve shares the same way. A market order has no price yet, so I collar it: I send it as an immediate-or-cancel limit at the latest ask plus 5%, and reserve that amount; a fill can never exceed the hold. Each fill, in the transaction that records it, takes cash at the real price and releases the reserve at the collar price, so buying power only goes up. The final state releases whatever is left, once, because final states never change. All of an account's rows are in one database, so there's no saga. I'd split out a balance service once cash spans many products. Here I'd do the math: 1k placements a second at peak, each holding the account row about 5 ms; storage is about 4 GB of accounts and 2.5 GB of orders a day."
