# Stock Exchange (matching engine) · system design, step by step

**Company tags:** `Coinbase`

PDF: [stock-exchange.pdf](stock-exchange.pdf)

> Part 2 · Design: symbols are split over 8 shards; each shard has one sequencer that numbers every order and cancel and commits it to a Raft log on 3 hosts, and a single-threaded matching engine on every host applies the log in order to an in-memory book, so price-time priority is the log order and a replica or a replay produces the exact same fills; the leader's engine sends fills back through the order gateways, which do the risk and credit checks in memory before sequencing; market data goes out as sequenced UDP multicast on two networks, with snapshots and a retransmit server for gaps

The broker side (live prices to apps, routing orders over FIX, buying power) is [Robinhood](../robinhood/README.md). This design is the exchange those brokers connect to: it owns the order book and decides every fill.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. Brokers should be able to place limit and market orders and cancel open orders, and get an acknowledgment or rejection for each
2. Orders are matched by price-time priority (best price first, then first in); both sides get each fill
3. Brokers and data vendors should get market data in real time: order book changes and trades
4. Every order passes risk checks before matching: size and price sanity, and the broker session's credit limit

Below the line: opening and closing auctions, trading halts and circuit breakers, stop and iceberg orders, cancel/replace, self-trade prevention, clearing and settlement (an end-of-day trade file goes to the clearing house)

### Non-functional requirements

- **Low latency:** order in → ack or fill out in \~30 µs median and < 100 µs p99 inside our network; jitter matters as much as the median
- **Fair and deterministic:** strict price-time priority, with time = the order the exchange received it in; the same input sequence always gives the same fills, so a replica or a replay rebuilds the exact book
- **Durable and available:** no accepted order or fill is ever lost (survives losing any one host); a failed host stops trading on its symbols for < 1 s; market hours are 6.5 h, so upgrades wait for the night
- **Equal market data:** every subscriber gets each update at the same moment, in order, and can detect and repair a gap
- **Scale (assumed):** 10k symbols; 1B order messages/day (new + cancel) in a 6.5 h session (23.4k s) → \~43k/s average; \~10× at the open and close → \~400k/s peak; the busiest symbol \~5% → \~20k/s; \~1 trade per 10 messages → \~40k trades/s peak; \~20M open orders resting at any time; \~100 brokers on \~1k sessions

### API

**Core** (FIX, or a binary protocol like it, over one TCP session per broker connection; every message carries the session's msg_seq)

- NewOrder {cl_ord_id, symbol, side, type (limit / market), price (limit only), qty, tif (day / IOC)} → ExecReport new {order_id} or Reject {reason}
- Cancel {cl_ord_id, orig_cl_ord_id, symbol} → ExecReport canceled or CancelReject (too late: already filled)
- ExecReport fill (pushed to both sides) {order_id, trade_id, last_px, last_qty, leaves_qty}
- Reconnect: Logon {last msg_seq received} → the exchange resends what the broker missed (after a gateway change, from the engines' output ring, DD3); the broker resends what was not acknowledged
- Market data (one-way UDP multicast): AddOrder, Execute, Delete, Trade, each with (channel, seq); a snapshot channel; retransmit request {channel, from_seq, to_seq} over TCP

**Below the line**

- Cancel/replace, order status request, drop copy to the broker's risk desk

Auth: each session logs on with credentials and a fixed source IP issued to the broker; a session can trade only symbols and limits set for it

### Entities

**Core**

- **order** (engine memory): order_id, symbol, side, price (integer ticks, never floats), qty, leaves_qty, session_id, cl_ord_id, seq (its time priority)
- **price level** (engine memory): (symbol, side, price) → FIFO list of orders, total qty
- **trade**: trade_id, symbol, price, qty, buy and sell order_id and session_id, seq
- **session** (Reference DB, loaded into the gateway): session_id, broker, symbols allowed, max order size, credit limit

**Used by the deep dives**

- **log entry** (DD2, Event log): (shard, seq) → session_id, msg_seq, message (new / cancel), sequencer timestamp
- **engine output** (DD2): (shard, out_seq) → session_id (for acks, fills, rejects), ack, fill, reject, book delta, trade (deltas and trades also carry channel and channel seq, DD4)
- **market data packet** (DD4): (channel, seq of its first message) → a batch of book deltas and trades

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · place and cancel:** the broker sends an order over its FIX session; the Order gateway checks size, price and the session's credit (read from Order DB) and passes it to the Matching service, which acks it

**Core 2 · match:** in one transaction the Matching service locks the symbol's row, selects the best opposite orders ORDER BY price, created_at, writes the fills and the remainder, and commits; the gateway sends fills to both sessions

**Core 3 · market data:** a Market data service polls new trades and the top of each book every 100 ms and pushes them to subscribers

**Core 4 · risk:** the gateway's checks run before the order reaches matching; filled and open notional per session are summed from Order DB

**Why start here:** it is correct for a small exchange and uses one database for everything; now fix what breaks at 400k messages/s and microseconds

**Problems:**

1. Each match holds the symbol's lock for \~2 ms of SQL, so one symbol tops out near 500 orders/s against 20k/s needed; with many concurrent transactions, who gets the lock first is not who arrived first, so priority isn't fair
2. One database is the single point of failure and every order waits on a disk commit; once the book moves into memory, a crash must lose no order or fill, and trading must resume in under a second
3. Every order crosses several network hops, database reads for risk, and a disk commit: milliseconds with jitter, while brokers expect tens of microseconds
4. Polled market data is 100 ms late, arrives at different moments for different subscribers, and isn't enough to keep a full book; 400k book changes/s won't fit polling

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Matching: one thread per shard, in-memory order book

![Step 1 · DD1 Matching: one thread per shard, in-memory order book](diagrams/step-1.png)

#### DD1 · Price-time priority at 20k orders/s on one symbol

**Problem:** matching must be fast on the hottest symbol, and fair: the order that arrived first at a price must fill first, every time

**Changed:** the Matching engine keeps each symbol's book in memory and runs one thread per shard; the gateway routes each message by symbol to its shard's single input queue

- **One thread, one queue:** symbols are split over 8 shards (by hash of symbol, hot symbols placed by hand). A shard's thread takes messages one at a time from its queue, so the queue order is the time priority. No locks, no races, and the result depends only on the input order
- **Book:** per symbol, bids and asks as a sorted map price → level (best first); a level is a FIFO list of orders plus its total qty; a hash map (session_id, cl_ord_id) → list node makes cancel O(1); a new order that reuses the cl_ord_id of an open one is rejected. DD3 replaces the sorted map with an array indexed by tick
- **Limit buy at P:** while the best ask ≤ P and qty remains, fill against the oldest order at that level, at the resting order's price; empty levels are removed. What remains rests at the tail of level P. Sells mirror this
- **Market order:** sweeps the opposite side but only within a collar (±5% of the last trade); the rest is canceled, never rests, so an empty book can't fill at a crazy price. IOC limit orders also cancel their remainder
- **Cancel:** look up (session_id, orig_cl_ord_id), unlink, adjust the level total. If the order already filled, CancelReject "too late"; if a cancel and an aggressive order race, the one earlier in the queue wins, the same way every time
- **Outputs per message:** ack or reject, two fills per trade (buyer and seller), a book delta, a trade print
- **Durability for now:** the engine group-commits its orders and trades to Order DB every \~1 ms and acks after the commit; DD2 replaces this with a log

**Size:** \~1 µs per message in memory; the busiest symbol at 20k/s is 2% of a core; a shard at 400k/s ÷ 8 = 50k/s peak is \~5% busy, so bursts don't queue. Open orders: \~20M × \~100 B ≈ 2 GB, \~250 MB per shard

**When things fail:** the engine crashes → its symbols stop until it reloads open orders from Order DB (seconds to minutes), the problem DD2 fixes; a symbol gets too hot → move it to its own shard at night

**Trade-off:** I chose a single thread per shard over many threads with locks because the queue then defines fairness and the engine is deterministic, which DD2's replay needs; one core does a million messages a second, far beyond one symbol. Locking per symbol across threads only helps if one symbol needs more than a core, which no stock does.

**In the interview:** "Each shard of symbols has one input queue and one thread, and the book lives in memory. The queue order is the time priority, so there are no locks and the outcome depends only on input order. A book is bids and asks as sorted price levels, each a FIFO list, plus a map from client order ID to its node so cancel is O(1). A buy at P fills against the oldest order at the best ask while the ask is at or below P, at the resting price, and the rest joins the tail of level P. A market order sweeps only within a 5% collar and the rest is canceled, so an empty book can't fill at a silly price. If a cancel and a fill race, whichever is first in the queue wins, every time. I picked one thread over locks because it makes fairness and determinism free. Here I'd do the math: 400k messages a second over 8 shards is 50k each, at a microsecond each that's 5% of a core; the hottest symbol at 20k a second is 2%."

### Step 2 · DD2 Sequencer and event log: replay, hot standbys, failover

![Step 2 · DD2 Sequencer and event log: replay, hot standbys, failover](diagrams/step-2.png)

#### DD2 · Lose nothing, resume in under a second

**Problem:** the book is now in memory; a crash must lose no acknowledged order or fill, failover must be under a second, and a database commit per batch costs milliseconds

**Added:** a Sequencer per shard that numbers every inbound message and commits it to a replicated Event log before the engine sees it; engines on all 3 hosts apply the same log. Order DB becomes a Reference DB (symbols, limits, a copy of trades for reports)

- **Log first, then match:** the sequencer is just the shard's Raft leader appending: it gives each new or cancel the next seq (its log index) and a timestamp and appends it. Raft replicates it to the shard's 3 hosts; once 2 hold it, it is committed and handed to the engine. The engine never reads a clock or a random number, so the log alone determines every fill
- **Hot standbys:** each of the 3 hosts runs an engine applying the committed log, so all 3 hold the same book. Only the Raft leader's engine sends acks and fills; followers compute them and keep the last 60 s in a ring
- **Output numbering:** the engine numbers its outputs with out_seq, identical on every replica. Gateways remember the last out_seq per shard; after a failover they ask the new leader to resend from there and drop duplicates
- **Dedup of inputs:** the engine keeps the highest msg_seq it has applied per session. A broker or gateway that resends after a timeout gets the stored result from the output ring, not a second order
- **Failover:** the leader sends heartbeats every 50 ms; followers elect a new leader after \~200 ms of silence. Raft's term numbers fence the old leader: its appends can't commit, so it can't send a fill the new leader doesn't have. Uncommitted messages were never acked; after a failover the gateway resends that shard's unacked messages in msg_seq order before it sends anything new, so the dedup's high-water mark never skips one
- **Snapshots and replay:** every 5 min one follower at a time writes its engine state (book, dedup state, session totals, last trade prices, output and channel seqs) with the seq it reflects. Only its engine thread pauses, \~0.1 s, to copy them; its Raft thread keeps acking, so commits never wait, even with the other follower down. The leader never snapshots, so matching never stalls. A new or repaired host loads the latest snapshot and replays the log after it, then joins as a non-voting follower until it has caught up from the leader (it acked from memory, so it may have lost entries it acked and must not help elect a leader missing them)
- **Trades to the Reference DB:** the log holds only inputs, so a reader replays it through the same engine and writes the trades it produces (and, until DD4, the top of each book) to Postgres with the seq it reached, so after a restart it replays from a snapshot at or before that seq and skips what it already wrote. It feeds broker queries and the end-of-day clearing file, and is not on the order path

**Size:** journal \~100 B/message → 1B × 100 B = 100 GB/day, \~12.5 GB per shard, \~5 MB/s per shard at peak. 8 shards × 3 hosts = 24 engine hosts. Snapshot \~250 MB per shard; a cold rebuild replays ≤ 5 min: 50k/s × 300 s = 15M messages at \~1M/s (DD1's \~1 µs each) ≈ 15 s, off the failover path since standbys are hot. Output ring: 50k × \~3 outputs × 60 s = 9M × \~64 B ≈ 600 MB

**When things fail:** the leader host dies → a follower is leader in < 0.5 s with the same book, gateways reconnect and resend; a follower dies → the other two still commit, it rebuilds from a snapshot; two hosts die → that shard halts rather than guess (the log on disk survives); a bug in the engine → it fails the same way on every replica, so we halt the symbol, fix, and replay

**Trade-off:** I chose a Raft-replicated log with engines on every replica over a primary that writes a database, because the log is the only thing that must be durable, the book is a pure function of it, and Raft elects and fences a leader without an extra coordinator. A primary plus one backup with an external arbiter needs one host fewer per shard; I'd use it if hardware per shard mattered more than tail latency, since Raft waits only for the faster of two followers.

**In the interview:** "The log is the source of truth and the book is just a function of it. A sequencer per shard gives every order and cancel a sequence number and a timestamp and commits it with Raft to 2 of 3 hosts before any engine sees it. Every host runs an engine on the same log, so all three hold the identical book; only the leader's engine sends acks and fills. The engine never reads a clock, so replay is exact. Outputs carry an out_seq, so after a failover gateways ask the new leader to resend from their last one; inputs are deduplicated by the session's message number. Heartbeats are every 50 ms, so a new leader takes over in under half a second, and Raft terms fence the old one. Snapshots every 5 minutes bound replay, taken on one follower at a time so the leader never pauses. I chose Raft over primary-backup because it fences without an extra arbiter. Here I'd do the math: 1B messages at 100 bytes is 100 GB a day; rebuilding replays at most 5 minutes, 15M messages, about 15 seconds at a microsecond each."

### Step 3 · DD3 Microsecond latency: in-memory risk, pinned threads, kernel bypass

![Step 3 · DD3 Microsecond latency: in-memory risk, pinned threads, kernel bypass](diagrams/step-3.png)

#### DD3 · From milliseconds to \~30 µs

**Problem:** brokers expect an ack in tens of microseconds with little jitter; the path still reads risk data from a database, crosses general-purpose network stacks, and runs on threads the OS can pause

**Changed:** the gateway checks risk in memory; the sequencer and engine run as busy-spinning threads on pinned cores linked by ring buffers; network I/O bypasses the kernel

- **Risk in the gateway, in memory:** limits load from the Reference DB at the start of day. Per order: symbol allowed, qty ≤ max, price within ±10% of the last trade (from the market data feed), and open notional + today's filled notional + this order ≤ the session's credit limit. A market order reserves qty × its collar price. Fills, cancels and rejects coming back through the same gateway release or convert the reservation. Credit is per session, as real exchanges do it, so no state is shared across gateways
- **Gateway failover:** a session lives on one gateway; if that gateway dies, the broker reconnects to another, which loads the session's open orders and filled notional from the engines (they keep per-session totals, so it is in every snapshot). The old gateway's record of what the broker received is gone, so the new one also asks each shard leader for the session's outputs in its 60 s output ring and sends them marked possible-duplicate; brokers dedup by order_id and trade_id. A broker back after more than 60 s gets its open orders from the engines and its fills from the Reference DB's copy of trades. FIX seq resend is used only when the same gateway is still up
- **One host per shard path:** sequencer, journal writer and engine are threads on the same host, each pinned to an isolated core, busy-spinning instead of sleeping. They hand messages through single-writer ring buffers in shared memory, so there are no locks and no system calls on the path
- **No pauses:** objects come from pools sized at the start of day; nothing is allocated or garbage-collected while trading. Messages are fixed-size binary, prices are integer ticks
- **Tick-array book:** each side is an array of levels indexed by (price − base) / tick over the day's price band, with a pointer to the best level, so finding a level is one array read instead of a tree walk
- **Network:** kernel-bypass NICs between gateway and sequencer and to the Raft followers in other racks of the same hall (a hop is \~5 µs instead of 20+); brokers co-locate in our data center on equal-length cables, so no one is closer than anyone else
- **Durability without fsync on the path:** a message is committed when it is in the memory of 2 hosts on separate power; each host writes the journal to NVMe within \~1 ms, off the path
- **Measure:** hardware timestamps at every hop, alert on p99, and keep every core < \~30% busy so a burst doesn't queue

**Size:** budget: gateway in (parse + risk) \~5 µs + hop \~5 + Raft commit (one round trip) \~10 + match \~1 + hop back \~5 + gateway out \~4 ≈ 30 µs median. Gateways: 1k sessions ÷ \~100 per host ≈ 10 hosts plus spares, \~40k messages/s each at peak

**When things fail:** a gateway dies → its sessions reconnect elsewhere, rebuild credit from the engines and get the last 60 s of their outputs again as possible-duplicates; nothing in flight is lost because unacked messages are resent and deduplicated (DD2). A burst at the open → rings absorb it and the engine at 5% busy drains it in microseconds; if a ring fills, the gateway rejects new orders with "busy" rather than queue without limit

**Trade-off:** I chose to tune the same components (in-memory risk, pinned threads, rings, kernel bypass) over adding hardware like FPGAs, because \~30 µs meets the requirement with ordinary servers. FPGA gateways and matching are better when the target is single-digit microseconds; I'd move parsing and risk there first, since they are the biggest compute slice (the larger \~10 µs Raft commit is a network round trip).

**In the interview:** "Latency comes from removing work from the path, not adding boxes. Risk runs in the gateway in memory: size, a 10% price band and credit per session, which is how real exchanges scope it, so nothing is shared between gateways; fills flowing back through the same gateway release the reservation. If a gateway dies, the session reconnects elsewhere, reloads its open orders from the engines, and gets its last minute of outputs resent as possible duplicates. On each shard host the sequencer, journal writer and engine are threads pinned to isolated cores, busy-spinning, handing off through lock-free ring buffers. Nothing allocates during trading, prices are integer ticks, and the book is an array indexed by tick. The NICs bypass the kernel, and commit means in memory on 2 hosts, with disk written a millisecond later. I'd move to FPGAs only for single-digit microseconds. Here I'd do the math: 5 microseconds in the gateway, 5 for the hop in, 10 for the Raft round trip, 1 to match, 5 back and 4 out is about 30 microseconds median."

### Step 4 · DD4 Market data: sequenced multicast, snapshots, retransmit

![Step 4 · DD4 Market data: sequenced multicast, snapshots, retransmit](diagrams/step-4.png)

#### DD4 · Every subscriber sees every change, at the same moment

**Problem:** 400k book changes/s must reach hundreds of subscribers at the same instant, in order, so each can rebuild the full book; a lost packet must be detectable and repairable, though the feed is one-way

**Changed:** the Market data service becomes a publisher fed straight from the engine's outputs; it sends UDP multicast on two networks with a sequence number per channel, plus a snapshot channel and a retransmit server

- **Feed from the engine:** the leader's engine streams book deltas and trades (with out_seq) to two publishers, A and B. A channel is a group of symbols inside one shard; the engine stamps each delta and trade with its channel and the next channel seq (deterministic, like out_seq, so identical on every replica). Each publisher turns them into order-level messages (AddOrder, Execute, Delete, Trade), each packet stamped (channel, seq of its first message). The seqs come from the engine and packet boundaries only from out_seq, so A, B and a restarted publisher all produce the same packets, before and after a failover
- **Multicast:** one packet goes once to the switch and reaches every subscriber at the same time; no per-subscriber fan-out, so no one is served first. A and B carry identical packets on separate networks; subscribers keep the first copy of each seq and drop the other, so one lost packet on one network costs nothing
- **Gap on both feeds:** the subscriber sees seq jump from 100 to 104. Multicast is one-way, so it asks a retransmit server over a separate TCP connection for 101–103; the server keeps the last 60 s of packets in memory
- **Late join or big gap:** the publisher keeps every book (all open orders) from the deltas it already sees, and the snapshot channel loops through them, each symbol stamped with the seq it reflects. A restarted publisher has seen only the ring's last 60 s, so it first copies the books and each channel's current seq from a follower engine at an out_seq (only its engine thread pauses, \~0.1 s; its Raft thread keeps acking), then follows the leader's outputs from there. A joiner buffers live deltas until its symbols come round. A subscriber takes the snapshot, then applies only deltas with seq above it
- **Only committed data:** the engine processes only committed log entries (DD2), so nothing published can be undone by a failover; A and B keep their books and continue from the new leader's next out_seq
- **Retail apps:** not on this feed; brokers conflate it to the latest quote per symbol for their apps, as in [Robinhood](../robinhood/README.md)

**Size:** 400k deltas/s + 40k trades/s ≈ 440k messages × \~40 B ≈ 18 MB/s ≈ 140 Mbit/s per feed, easy on 10 GbE. Snapshot cycle: 20M open orders × \~40 B ≈ 800 MB, looped every 60 s ≈ 13 MB/s ≈ 107 Mbit/s, so a late joiner waits ≤ 60 s. Retransmit buffer: 18 MB/s × 60 s ≈ 1 GB

**When things fail:** publisher A dies → B carries everyone, A restarts by copying the books and each channel's seq from a follower engine at an out_seq and following the leader's output ring from there; a subscriber falls far behind → it re-syncs from the snapshot channel instead of asking for millions of packets; retransmit requests are rate-limited per subscriber, so one slow client can't flood the server

**Trade-off:** I chose UDP multicast with A/B feeds, snapshots and retransmit over TCP streams per subscriber because it is equal for everyone and costs the same for 10 or 1,000 subscribers. TCP per subscriber is simpler and fine for a few remote clients outside the data center; I'd offer it for them on a separate, slightly delayed gateway.

**In the interview:** "The engine streams book changes and trades to two publishers, A and B. Each turns them into order-level messages and sends UDP multicast, every packet stamped with a channel and a sequence number. Multicast reaches every co-located subscriber at the same instant, which is the fairness requirement. A and B run on separate networks; each channel is symbols of one shard, and the engine itself stamps every change with its channel sequence, so their packets are identical and a packet lost on one is usually on the other; a restarted publisher copies the books and those sequences from a follower engine. If both miss it, the subscriber sees the sequence jump; the feed is one-way, so it asks a retransmit server over TCP for the missing range. A late joiner takes the snapshot channel, which loops every open order each minute with the sequence it reflects, then applies deltas above it. Only committed log entries are published, so a failover can't take back a trade. Here I'd do the math: 440k messages a second at 40 bytes is about 18 MB a second, 140 megabits, easy on 10-gigabit links."
