# Online Auction (eBay) · system design, step by step

**Company tags:** `ByteDance`

PDF: [online-auction.pdf](online-auction.pdf)

> Part 2 · Design: every bid is one conditional UPDATE on the auction row in Postgres, judged by the database's clock; after commit the price goes to a Redis cache and a per-auction channel that SSE gateways fan out, coalesced for hot auctions; a closer loop ends each auction once, with an outbox for the winner's notices

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. Sellers post an item for auction with a starting price and an end time
2. Users bid on an item; a bid is accepted only if it beats the current highest bid (by at least the increment)
3. Users watching an auction see the current highest bid in real time
4. At its end time the auction closes and the highest bidder wins; winner and seller are told once

Below the line: search and browse, proxy (automatic) bidding, buy-it-now, reserve prices, watchlists, payment and shipping internals (handed to an Orders service), fraud, shill bidding and bot rate limits

### Non-functional requirements

- **Correct bids:** strong consistency per auction; an accepted bid is never lost; the winner is the highest bid accepted before the end time; no bid is accepted after it
- **Low latency:** bid answer < 200 ms at p99; watchers see a new highest bid < 1 s after it is accepted
- **Availability vs consistency:** viewing stays up and may be a second stale; bidding chooses consistency (a bid fails rather than being judged on stale data)
- **Scale (assumed):** 10M live auctions lasting \~7 days → \~1.4M new and \~1.4M ending a day (\~17/s); \~20 bids each → \~28M bids/day (\~330/s, peak \~3k/s); 10M auction pages open at peak; a hot auction has up to 100k watchers and \~1k bid attempts/s in its last seconds

### API

- POST /auctions {title, description, image_urls, start_price, increment, end_time} → auction_id
- GET /auctions/{id} → item, high_bid, version, end_time, status, server_time
- POST /auctions/{id}/bids {amount} + Idempotency-Key → accepted {high_bid, version} or rejected {reason: too_low / ended / not_allowed, high_bid}
- GET /auctions/{id}/stream (SSE) → {high_bid, version} on each new high bid · {ended, winner, final_price}

**Below the line:** search, watchlist, cancel a listing, image upload (presigned URLs to object storage)

Auth: OAuth tokens; a seller can't bid on their own item

### Entities

**Core**

- **auction** (Postgres): auction_id PK, seller_id, title, description, image_urls, start_price, increment, end_time, status (open / ended), high_bid, high_bidder_id, min_next (start_price at creation), version (accepted bid count); once ended, high_bidder_id and high_bid are the winner and final price
- **bid** (Postgres): bid_id PK, auction_id, bidder_id, amount, created_at, idempotency_key; unique (bidder_id, idempotency_key); index (auction_id, created_at)

**Used by the deep dives**

- **price cache** (DD2, Redis): auc:{id} → high_bid, high_bidder_id, min_next, version, end_time, status
- **outbox** (DD4, Postgres): id PK, auction_id, event (ended), payload, attempts

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · post:** Auction service inserts the auction row (status open) in one Postgres database

**Core 2 · bid:** Auction service reads the auction's high bid; if the new amount is higher, it inserts the bid and updates the high bid

**Core 3 · watch:** the auction page polls GET /auctions/{id} every 2 s

**Core 4 · end:** a cron job each minute finds auctions past their end time, sets the winner and calls Notification service

**Why start here:** the shortest path that covers all four; make it clear first, then fix problems one at a time

**Problems:**

1. Check, then write: two bids both read 100 and both are accepted, or a slower 110 overwrites a 120 that just won, so the wrong bidder wins
2. 10M open pages polling every 2 s is 5M reads/s, and the price is up to 2 s stale
3. A hot auction in its last seconds: \~1k bid attempts/s on one row and 100k watchers to update
4. A bid can slip in after the end time (the cron runs each minute); a crash in the cron loses or repeats an ending; losing the database loses accepted bids

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Bid consistency: one conditional UPDATE

![Step 1 · DD1 Bid consistency: one conditional UPDATE](diagrams/step-1.png)

#### DD1 · No lost bid, no wrong winner

**Problem:** concurrent bids on one auction must be judged one at a time against the true highest bid; a retry must not count twice; a bid at the last moment needs one clock to decide

**Changed:** the high bid lives on the auction row; a bid is one transaction: insert the bid row, then a conditional UPDATE that only succeeds if the amount still wins

- **The bid:** INSERT bid ON CONFLICT (bidder_id, idempotency_key) DO NOTHING; a conflict returns the stored bid as accepted. Then UPDATE auction SET high_bid = a, high_bidder_id = u, min_next = a + increment, version = version + 1 WHERE auction_id = id AND status = open AND end_time > clock_timestamp() AND a ≥ min_next AND seller_id <> u. One row → commit, accepted. Zero rows → roll back (the bid row goes too) and answer too_low, ended or not_allowed with the current high bid
- **Why it is safe:** the UPDATE takes the row lock; a second bid waits, then Postgres re-checks its WHERE against the new row, so 110 fails after 120 commits. Equal amounts: the first to commit wins
- **One clock:** end_time > clock_timestamp() is the database's clock at the moment the UPDATE runs (now() would be the transaction's start, so a bid that waited on the row lock could pass the end), not an app server's, so skew between servers can't let a late bid in or reject an early one
- **Retries:** a retry of an accepted bid hits the unique key and gets "accepted" again; only accepted bids are stored, and a retry of a rejected bid is rejected again, because the price never goes down
- **Why no sharding yet:** at peak 3k bids/s × 2 row writes = 6k writes/s, which one primary handles; I'd shard by auction_id past \~10k/s

**Size:** 3k bids/s × (1 INSERT + 1 UPDATE) = 6k row writes/s at peak; 28M bids/day × \~200 B ≈ 5.6 GB/day, \~2 TB a year; a nightly job moves bids of ended auctions to object storage

**When things fail:** a client times out → it retries with the same Idempotency-Key and gets the same answer; two bids race → the row lock orders them and the loser is told the new price

**Trade-off:** I chose a conditional UPDATE because the database orders bids and stores them in one step, with no extra parts. Optimistic version checks (compare-and-set on version) are similar but retry more under contention; a single-writer queue per auction is better when one auction takes many thousands of bids/s; I'd switch only then.

**In the interview:** "The highest bid lives on the auction row, with a min_next column. A bid is one transaction: insert the bid row, keyed by bidder and idempotency key, then update the auction only where status is open, end_time is after the database's clock at the moment the update runs, the amount is at least min_next, and the bidder isn't the seller. One row updated means accepted; zero rows means roll back and return the current price. The update takes the row lock, so a second bid waits and is re-checked against the new price: a 110 can't overwrite a 120. The end time is judged by the database's clock, so app server skew doesn't matter. A retried bid hits the unique key and gets the same answer. I chose this over a queue per auction because one row handles far more than any normal auction gets; I'd add the queue only at many thousands of bids a second. Here I'd do the math: 28M bids a day is about 330 a second, peak 3k, so 6k row writes a second, one Postgres primary."

### Step 2 · DD2 Real-time price: SSE gateways and Redis channels

![Step 2 · DD2 Real-time price: SSE gateways and Redis channels](diagrams/step-2.png)

#### DD2 · Push each new high bid to every watcher in < 1 s

**Problem:** polling 10M open pages every 2 s is 5M reads/s and still 2 s stale; watchers only need one small message when the price changes

**Added:** a Live gateway that holds SSE streams, and Redis as a price cache plus one channel per auction. The gateway is its own service because 10M long-lived connections scale apart from the bid API

- **Stream:** the page opens GET /auctions/{id}/stream; the gateway subscribes to channel auc:{id} once for all its watchers of that auction, sends the snapshot from the cache (on a miss it asks Auction service, which refills the cache), then forwards each message. SSE is enough: updates only flow to the client, and bids are normal POSTs
- **After commit:** Auction service runs one Lua script on Redis: if version > the cached version, set the cache and SPUBLISH {high_bid, version}; else do nothing. Sharded pub/sub keeps the channel on the cache key's shard (hash tag {id}), so a message goes only to gateways that watch it
- **Order:** two bids can publish out of order; the script drops the older one, and the gateway and page keep the highest version they have seen
- **Lost update:** a crash between commit and the script leaves the cache one bid behind; that cache value is only ever lower than the truth. The next accepted bid fixes it, and so does any rejection: on a database rejection Auction service writes the row's current values back through the same script; cache keys also get a 60 s TTL, so on a quiet auction a missed write heals on the next miss. The end of the auction always publishes the final result (DD4)
- **Reconnect:** a dropped stream reconnects (to any gateway) and gets a fresh snapshot, so nothing needs replaying: only the latest price matters
- **Cache misses:** GET /auctions/{id} takes the price from the cache (on a miss from Postgres, refilled through the same script) and the item, which never changes, from the API instance's memory (Postgres by primary key on a miss). If the primary is failing over, these reads go to the standby, so pages stay up and at most a second stale

**Size:** 10M streams ÷ \~50k per host = 200 gateway hosts; cache 10M × \~150 B ≈ 1.5 GB; at peak 3k accepted bids/s × \~30 watchers ≈ 100k events/s out, \~500 per gateway; page opens replace the 5M polls/s

**When things fail:** a gateway dies → its pages reconnect to others and get a snapshot; a Redis primary dies → the replica takes over; lost cache keys reload from Postgres; a watcher may lag until the next bid, and a bid is never judged by the cache

**Trade-off:** I chose SSE with Redis pub/sub because updates go one way, Redis already holds the price, and only the latest value matters, so no replay log is needed. WebSockets are better if bidding moves onto the same connection; Kafka is better if consumers need every bid in order; I'd add it then.

**In the interview:** "Watchers open an SSE stream to a Live gateway. The gateway subscribes once per auction to a Redis channel, sends a snapshot from the Redis price cache, then forwards each new high bid. After a bid commits, Auction service runs one Lua script that updates the cache and publishes, only if the version is newer, so out-of-order publishes can't move the price backward; pages also keep the highest version seen. If the service crashes between commit and publish, the cache is one bid behind, but only ever lower, and the next bid, any rejection, or a 60-second TTL puts the true price back. Reconnects just get a fresh snapshot, since only the latest price matters. I chose SSE plus Redis pub/sub over Kafka because there's nothing to replay; Kafka wins if consumers need every bid in order. Here I'd do the math: 10M open pages polling every 2 seconds would be 5M reads a second; instead 10M streams at 50k per host is 200 gateways, about 100k events a second at peak."

### Step 3 · DD3 Hot auctions in the last seconds

![Step 3 · DD3 Hot auctions in the last seconds](diagrams/step-3.png)

#### DD3 · 1k bids/s on one row and 100k watchers

**Problem:** a popular item gets \~1k bid attempts/s in its last seconds, all on one auction row, and every accepted bid would go to 100k watchers: 100 bids/s × 100k = 10M events/s

**Changed:** Auction service rejects bids below the cached price without touching the hot row; the gateway sends each watcher at most one update per auction every 250 ms

- **Pre-filter:** if amount < the cached min_next (high bid + increment, or the start price), it can't win, so reject with the cached price without taking the row lock. The cache is never higher than the database (DD2), so this never rejects a bid that would have won; a stale cache only lets more bids through to the real check
- **Retry of an accepted bid:** once a bid of 110 is accepted, min_next is above 110, so its own retry would fail the pre-filter. So before rejecting, look up (bidder_id, idempotency_key) on the primary: found → answer accepted (DD1). The cache moves only after the commit, so whenever the bid itself raised the price, its row is already visible. If the lookup fails (primary failing over), answer 503, never too_low
- **The row:** each bid that passes holds the row lock until its commit is acknowledged by the synchronous standby (DD4), \~3 ms, so one auction takes \~300 bids/s; the pre-filter cuts the \~1k attempts to the \~100/s that beat the latest price
- **Coalescing:** a gateway keeps the latest message per auction and flushes it every 250 ms, so a watcher gets at most 4 updates/s and always the newest price; the bidder's own answer comes from the POST, not the stream
- **Last second:** the page counts down using server_time from the snapshot, not the phone's clock; a bid arriving at or after end_time gets "ended" from the database, however close it was

**Size:** Redis: 100 SPUBLISH/s × up to 200 subscribed gateways = 20k messages/s on one shard; out: 100k watchers × 4/s = 400k events/s, 2k per gateway; database: \~100 bids/s on the hot row, under \~300/s, plus \~900 retry lookups/s, each one unique-index read with no lock

**When things fail:** the hot row is the limit → beyond \~300 passing bids/s, bids wait on the lock and some time out; the client retries with the same key and the answer stays correct. A Redis shard with a hot channel dies → its replica takes over in seconds and pages reconnect

**Trade-off:** I chose a cache pre-filter and coalescing because they reuse Redis and the gateway, and keep one source of truth. A single in-memory owner per hot auction (a sequencer that batches bids) is better past \~300 passing bids/s on one item; I'd add it if we ran live auctions at that rate.

**In the interview:** "The hot case is one item in its last seconds: about 1k bid attempts a second on one row, and 100k watchers. First, Auction service rejects any bid below the cached minimum next bid, without touching the hot row. The cache is only ever behind, so it never rejects a winner. Before rejecting, it looks up the idempotency key, so the retry of an accepted bid still hears accepted. That cuts 1k attempts to about 100 real ones a second, and the row lock, held about 3 milliseconds, handles about 300. Second, each gateway keeps only the latest price per auction and flushes every 250 milliseconds, so a watcher gets at most 4 updates a second and always the newest. The countdown uses server time, and a bid at the end time is rejected by the database. I chose this over a per-auction sequencer because it reuses what's there; I'd add one past 300 passing bids a second on one item. Here I'd do the math: 100 bids a second to 100k watchers is 10M events a second; coalesced to 4 a second it's 400k, about 2k per gateway."

### Step 4 · DD4 Durable bids and exactly-once ending

![Step 4 · DD4 Durable bids and exactly-once ending](diagrams/step-4.png)

#### DD4 · End each auction once, on time, and never lose a bid

**Problem:** the cron runs each minute, a crash in the middle loses or repeats an ending, and the winner must be told and charged exactly once; a lost database loses accepted bids

**Changed:** a closer loop in every Auction service instance ends auctions each second with a conditional update and an outbox row in one transaction; Postgres gets a synchronous standby

- **Winner is fixed at end_time:** bids already fail once end_time ≤ the database's clock (DD1), so the closer only records the result; running late delays the notice, never changes the winner
- **Closer, every 1 s:** in one transaction, SELECT up to 500 auctions WHERE status = open AND end_time ≤ now() ORDER BY end_time FOR UPDATE SKIP LOCKED (partial index on end_time WHERE status = open); set status = ended (the winner and final price are high_bidder_id and high_bid); insert an outbox row per auction; commit. If the batch was full it repeats at once, else it sleeps 1 s. A row locked by an in-flight bid is skipped and taken next pass, after that bid commits or fails
- **Exactly once:** the state change happens once, because it is conditional on status = open under the row lock; side effects go through the outbox
- **Outbox relay:** a loop in Auction service sends each row to Notification service (winner, seller) and to Orders (checkout) with idempotency key auction_id, writes status = ended and the winner to the cache (the script accepts a status change at the same version) and publishes the final result to watchers (DD2), and deletes the row after both ack; it retries with backoff; several relay instances take outbox rows with SKIP LOCKED. No bids → ended with no winner, seller told
- **Durable bids:** each commit waits for the synchronous standby in another zone before the bid is acknowledged, so a primary loss loses no accepted bid

**Size:** 1.4M endings/day; if 20% fall in the busiest hour, \~80/s; sellers pick round times, so \~5k may end in the same second: 10 back-to-back batches of 500, done within about a second. Writes: 3k bid inserts + 3k auction updates/s + \~80 endings/s, still one primary

**When things fail:** a closer dies mid-batch → its transaction rolls back and another instance takes those rows; the relay dies after sending → it resends, deduped by auction_id; Notification or Orders is down → outbox rows wait; the primary dies → the standby takes over in \~30 s with nothing lost, bids fail meanwhile and clients retry with the same key

**Trade-off:** I chose a polling closer with SKIP LOCKED plus an outbox because Postgres already holds the auctions, \~80 endings/s is tiny, and nothing new is added. Delayed queue messages or a workflow engine (Temporal) are better when an ending starts long multi-step work (disputes, second-chance offers); I'd switch then.

**In the interview:** "The winner is decided by the bids themselves: after end_time the database rejects every bid, so the closer only records the result. Every Auction service instance runs a closer each second: in one transaction it locks up to 500 open auctions past their end time with SKIP LOCKED, sets them ended, so the high bidder and high bid become the winner and final price, and writes an outbox row. Because the change is conditional on status open under the row lock, each auction ends exactly once, and a crash just rolls back for another instance. A relay sends the outbox rows to Notification and Orders with auction_id as the idempotency key, so retries never double-notify or double-charge. An auction with no bids ends with no winner. Bids are acknowledged only after the synchronous standby has them. I chose this over a workflow engine because Postgres already has the data and the rate is tiny. Here I'd do the math: 1.4M endings a day, about 80 a second in the busiest hour, and maybe 5k at one round second, which is 10 back-to-back batches of 500."
