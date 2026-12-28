# FB Live Comments · system design, step by step

**Company tags:** `ByteDance` `Microsoft`

PDF: [fb-live-comments.pdf](fb-live-comments.pdf)

> Part 2 · Design: each viewer holds one SSE connection to a Realtime server picked by hashing the video id; a comment is stored in Cassandra, then appended to a per-video Redis stream, and a pub/sub doorbell tells the servers of that video to read it after their cursor; a very busy video broadcasts a readable \~10 comments/s; a reconnect resumes from the stream by Last-Event-ID

Push over long-lived connections works as in [Chat / Instant Messaging](../chat-messaging/README.md). This design focuses on what differs: one comment goes to millions of viewers, nobody is addressed by name, and a missed comment matters less than staying live.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. Viewers can post a comment on a live video
2. All viewers of the video see new comments in near real time
3. Viewers who join late see the recent comments, and can scroll back to older ones

Below the line: replies, likes and reactions, editing and deleting, moderation and spam scoring, ranking which comments to show, comments synced to a replay of the video after it ends

### Non-functional requirements

- **Low latency:** a comment shows for other viewers < 2 s at p99 (\~1 s typical)
- **Availability over consistency:** keep posting and streaming during failures; a live viewer may miss a comment in a rare failure, but every acknowledged comment is stored, and all viewers see live comments in the same order
- **Readable:** on a very busy video, viewers see a sample of \~10 comments/s plus their own; every comment stays in the history
- **Scale (assumed):** 50M concurrent viewers at peak on 1M live videos (average 50, the hottest 5M); each viewer comments about once per 1,000 s (\~17 min) → 50k comments/s at peak, 5k/s on the hottest video; average \~10k/s → 10k × 86,400 ≈ 860M comments/day × 300 B ≈ 260 GB/day

### API

**Core**

- POST /videos/{id}/comments {text, client_nonce} → {comment_id, created_at} (201)
- GET /videos/{id}/comments?before={cursor}&limit=50 → comments, next cursor (history, scroll back)
- GET /videos/{id}/comments/stream (SSE, DD1; header Last-Event-ID on reconnect, DD4) → events {id: entry ID, data: [comments]}

**Below the line**

- DELETE /comments/{id} · reactions · reports

Auth: OAuth token; the stream checks the viewer may watch the video when it connects

### Entities

**Core**

- **comment** (Comment DB, Cassandra): partition video_id (video_id + minute from DD3), clustering comment_id (time-ordered, Snowflake-style) descending; user_id, author name and avatar (copied at write), text, created_at

**Used by the deep dives**

- **live stream** (DD2, Redis): live:{video_id} stream, entry ID → comment; trimmed to the last 10 min; ch:{video_id} pub/sub channel on the same shard
- **post nonce** (DD2, Redis): nonce:{user_id}:{client_nonce} → comment_id, appended flag (TTL 10 min)
- **broadcast counter** (DD3, Redis): cap:{video_id}:{second} → count (TTL 5 s)

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · post:** Viewer app → Comment service, which gives the comment a time-ordered comment_id and inserts it into Comment DB under its video_id

**Core 2 · see new comments:** the app polls GET comments?after={last comment_id} every 2 s; Comment service reads the newest rows of the video's partition

**Core 3 · join late:** on open, the app reads the latest 50; scrolling up pages back with before={cursor}

**Why start here:** the shortest path that covers all three; Cassandra fits because writes are heavy, reads are "newest rows of one video", and it scales by adding nodes

**Problems:**

1. Polling: 50M viewers every 2 s is 25M requests/s, almost all empty, and each comment waits up to 2 s more
2. With push, 50M connections need \~1,000 servers; a video's viewers land on many of them, and every new comment must reach exactly those servers without a database read per server
3. A hot video: 5M viewers × 5k comments/s = 25B deliveries/s; nobody can read 5k/s; one partition takes all the writes
4. Phones drop off and servers restart: a viewer must get what they missed, in order, without a reload, and 50k viewers reconnecting at once must not overload anything

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Delivery: SSE to Realtime servers

![Step 1 · DD1 Delivery: SSE to Realtime servers](diagrams/step-1.png)

#### DD1 · Push instead of poll

**Problem:** polling costs 25M requests/s and adds up to 2 s; the server must push each comment as it arrives

**Added:** Realtime servers hold one Server-Sent Events (SSE) connection per viewer; posting stays a normal POST to Comment service

- **Why SSE:** traffic is one-way: a viewer posts about once per 17 min but receives comments all the time. SSE is plain HTTP, so it passes proxies and load balancers, shares one HTTP/2 connection with the app's other calls, and the browser's EventSource reconnects by itself and sends Last-Event-ID (DD4)
- **Why not the others:** a WebSocket gives a two-way channel we don't need, its own upgrade path through proxies, and hand-written reconnects; long polling re-sends headers and reconnects after every batch
- **On connect:** check the token and that the viewer may watch, send the latest 50 comments, then new ones as they come; every event carries an id
- **Keep alive:** a comment line every 15 s so idle proxies don't close the stream; proxy buffering off for this path
- **New comments, for now:** each Realtime server reads the newest rows from Comment DB once a second for each video it serves, one read per video, not per viewer. That is fine for a few servers; DD2 replaces it

**Size:** 50M connections ÷ 50k per server = 1,000 servers; \~10 KB per idle connection (TLS, buffers) → \~500 MB memory per server. Polling's 25M requests/s go away

**When things fail:** a Realtime server dies → its 50k viewers' EventSource reconnects to another server, which sends the latest comments (DD4 makes this gap-free); a viewer's network drops → the same reconnect

**Trade-off:** I chose SSE because comments flow one way and SSE is plain HTTP with reconnect and Last-Event-ID built in. A WebSocket is better when viewers also send a lot (live polls, game moves, typing); I'd switch if most traffic went up, not down.

**In the interview:** "Comments are read far more than written: a viewer posts about once every 17 minutes but receives all the time. So I push with Server-Sent Events, a long-lived HTTP response, and keep posting as a normal POST. SSE passes proxies like any HTTP request, multiplexes over HTTP/2, and EventSource reconnects by itself, sending the last event id, which I'll use for catch-up. A WebSocket would give a two-way channel we don't need and hand-written reconnects; polling wastes requests and adds delay. On connect the server checks the viewer may watch, sends the latest 50, then streams new ones, with a heartbeat every 15 seconds so idle proxies don't cut it. For now each server reads the database once a second per video it serves; the next deep dive fixes that. If a server dies, its viewers reconnect elsewhere. I'd switch to WebSockets if most traffic went up. Here I'd do the math: polling every 2 seconds is 25M requests a second; 50M connections at 50k per server is 1,000 servers."

### Step 2 · DD2 Fan-out: per-video Redis stream, viewers grouped by video

![Step 2 · DD2 Fan-out: per-video Redis stream, viewers grouped by video](diagrams/step-2.png)

#### DD2 · Get each comment to the servers that hold its viewers

**Problem:** a comment lands on one Comment service instance; its video's viewers sit on many Realtime servers. With random placement, a 50-viewer video sits on \~50 of 1,000 servers, so one read per server per video is \~50M database reads/s

**Changed:** Comment service appends every comment to a per-video Redis stream and rings a pub/sub doorbell; each Realtime server reads only the streams of its videos; the load balancer puts a video's viewers on as few servers as possible

- **Write:** dedup first: SET nonce:{user}:{client_nonce} NX gives a retry the same comment_id. Insert into Comment DB at LOCAL_QUORUM with 3 replicas (the durable copy). Then one Lua call on the video's shard runs XADD live:{vid} MINID \~ (now − 10 min) and SPUBLISH ch:{vid}, called with live:{vid}, ch:{vid} and the cap key (DD3) in KEYS, all with the same {vid} hash tag so they share a slot (SPUBLISH needs Redis 7.0+), so a crash can't append without ringing; mark the nonce appended; return 201. The entry ID is the order every viewer sees and the SSE event id
- **Read:** a server's first viewer of a video makes it SSUBSCRIBE ch:{vid} and load the latest entries; each doorbell makes it XREAD live:{vid} after its cursor for that video (one key, no cross-slot command) and push to that video's viewers; doorbells that arrive during a read are merged into the next read. Last viewer gone → unsubscribe after 30 s
- **Why a stream plus a doorbell:** the stream is the truth, so a lost doorbell only delays; a doorbell is only lost when a server's subscription drops, and a server that resubscribes after a blip reads after its cursor and misses nothing; append and doorbell go in one Lua call, so a Comment service crash can't split them
- **Group viewers by video:** the load balancer hashes video_id from the SSE path onto a ring of Realtime servers with bounded load: a server above 1.25× the average takes no new viewers, they go to the next server on the ring (HAProxy hash-balance-factor). A small video sits on one server; a 5M-viewer video spills over \~100
- **Retries:** a timed-out POST is retried with the same client_nonce → same comment_id, so the Cassandra insert is an upsert and the append is skipped if already done; a server also drops a comment_id it has just sent
- **Ended videos:** each append also sets EXPIRE 1 h, so streams of ended videos disappear

**Size:** 50k comments/s → 100k nonce ops (SET NX, mark appended) + 50k XADD + 50k SPUBLISH + \~50k XREAD (most videos sit on one server) ≈ 250k ops/s, \~300k with DD3's cap INCR; 10 shards (for memory and headroom) ≈ 30k ops/s each. Load balancer: hashing on the path needs an L7 proxy, so 50M connections ÷ \~250k per proxy node ≈ 200 nodes; each applies the 1.25× bound to its own connections, close enough since all hash the same way. Without grouping, a 50-viewer video on \~50 servers is 50 reads per comment → 2.5M reads/s. Memory: 10 min × 50k/s = 30M entries × 300 B ≈ 9 GB, \~1 GB per shard. Each server holds \~1k videos (1M ÷ 1,000) as channels on 10 shard connections

**When things fail:** a Redis primary dies → its replica is promoted in seconds; the last few entries may be lost from the stream, but those comments are in Comment DB (history), so only the live view misses them. XADD fails after the insert → retry 3×, then still return 201: the comment is stored. A Realtime server dies → its viewers rehash to the next servers on the ring (DD4)

**Trade-off:** I chose a Redis stream with a pub/sub doorbell over plain Redis Pub/Sub because the stream gives an ordered cursor for catch-up and replay (DD4), at \~9 GB of memory. Plain Pub/Sub is simpler and fine when a missed comment never matters; Kafka is better when readers need days of history, but it can't hold a topic per video.

**In the interview:** "Comment service stores the comment in Cassandra, then, in one Lua call, appends it to that video's Redis stream and publishes a doorbell on the same shard. A Realtime server subscribes to the channels of the videos its viewers watch; on a doorbell it reads the stream after its own cursor and pushes to those viewers. The stream is the truth, so a lost doorbell only delays, and a server back from a blip reads after its cursor and misses nothing. The entry ID gives every viewer the same order. To keep fan-out small, the load balancer hashes the video id onto the server ring with bounded load: a small video lives on one server, a huge one spills across about 100. Retries reuse a client nonce, so a retry isn't stored twice while Redis is up. I chose a stream over plain Pub/Sub because it gives a cursor for catch-up. Here I'd do the math: 50k comments a second is about 300k Redis operations a second with the nonce and the cap, so 10 shards at 30k each; 50M connections need about 200 L7 proxy nodes."

### Step 3 · DD3 Hot videos: a readable sample, batches, minute buckets

![Step 3 · DD3 Hot videos: a readable sample, batches, minute buckets](diagrams/step-3.png)

#### DD3 · One video with 5M viewers

**Problem:** a 5M-viewer video gets 5k comments/s. Sending all of them is 25B deliveries/s, nobody can read 5k/s, and one Cassandra partition takes 5k writes/s that would grow past any sane size

**Changed:** Comment service broadcasts at most \~10 comments/s per video and stores the rest; Realtime servers batch; Comment DB partitions by video and minute

- **Broadcast cap:** the DD2 Lua call first runs INCR cap:{vid}:{second} (TTL 5 s) on the video's shard; the first 10 each second are appended and rung; the rest are only stored (the insert comes first) and appear in history. The broadcaster and moderators skip the cap
- **Your own comment:** the app shows it right away on 201, so a poster always sees it, sampled or not
- **Batch:** each Realtime server sends each connection one SSE event every 500 ms with all new entries (event id = the last entry's ID); \~1 s typical latency still fits < 2 s at p99
- **Spread:** bounded-load hashing (DD2) already puts the video on \~100 servers; each reads the one stream at ≤ 10 entries/s, so the shard serves \~1k entries/s for it
- **Join storm:** each server keeps the last 100 entries of each of its videos in memory, so a joining viewer gets the latest 50 with no Redis or Cassandra read
- **Partition by minute:** key (video_id, minute), so one partition holds at most 5k × 60 = 300k rows × 300 B ≈ 90 MB. Scrolling back reads the minute before the cursor, and if the page isn't full the next 2, then 4, … minutes as parallel queries merged by comment_id, stopping at the video's start; an empty partition is answered from Cassandra's Bloom filters without a disk read

**Size:** per viewer ≤ 10 comments/s → 5M × 10 = 50M deliveries/s on \~100 servers = 500k/s each, sent as 2 events per connection per second = 100k writes/s per server; 50k × 10 × 300 B = 150 MB/s ≈ 1.2 Gbps per server, which a 10–25 Gbps NIC carries. Comment DB: 50k writes/s × 3 replicas ÷ \~10k per node ≈ 15 nodes; the hot video's current minute takes 5k writes/s on its 3 replicas, about half a node, fine. A history page is one partition on a hot video, \~5 rounds (\~31 minutes, a few ms each) on an average one at \~3 comments a minute

**When things fail:** one of the video's servers dies → its 50k viewers reconnect (DD4); the cap counter is lost in a Redis failover → at most one second over the cap; a burst above the cap → the extra comments are still stored, never dropped

**Trade-off:** I chose to cap at write time because no one reads 5k comments/s and sending everything costs 500× the bandwidth. A CDN snapshot (each second's batch per video cached at the edge, polled by apps) is better at tens of millions of viewers on one video; I'd switch when one video needed more than \~500 servers.

**In the interview:** "Nobody can read 5,000 comments a second, so I cap what a video broadcasts. Comment service increments a per-second counter for the video in Redis; the first 10 each second go into the stream, the rest are stored and appear in history. The broadcaster and moderators skip the cap, and the poster's app shows their own comment at once, so nobody thinks theirs vanished. Realtime servers batch: one event per connection every 500 ms. The bounded-load hashing already spreads the video over about 100 servers, each reading one stream at 10 entries a second. Each server keeps the last 100 entries per video in memory, so a join storm never touches Redis or Cassandra. Cassandra's partition becomes video plus minute, so a hot video's partition stays under about 90 MB; scrolling back reads 1, then 2, then 4 minutes in parallel until a page fills. I'd switch to CDN snapshots if one video needed more than 500 servers. Here I'd do the math: 5M viewers times 10 a second is 50M deliveries a second, 500k per server, about 1.2 gigabits a second each."

### Step 4 · DD4 Join and reconnect without gaps

![Step 4 · DD4 Join and reconnect without gaps](diagrams/step-4.png)

#### DD4 · Catch up after a drop, in order, without a storm

**Problem:** phones switch networks and servers restart for deploys; a viewer must get what they missed, in order, with no duplicates and no reload; a dead server sends 50k viewers back at once

**Changed:** SSE event ids are stream entry IDs; a reconnect sends Last-Event-ID, and any Realtime server replays after it from memory or the Redis stream; servers spread reconnects

- **Reconnect:** EventSource sends Last-Event-ID = the last entry ID it got. The server (maybe a different one) attaches the connection to the video's live feed but holds its events, sends entries after that ID from its last-100 memory, or with XRANGE on live:{vid} from just after that ID if older, then releases the held events. It sends only entries with an ID above the last it sent on that connection, so replay and live overlap is dropped. Entry IDs only grow within a stream, so "after this ID" is exact
- **Too old:** an ID older than the stream's 10 min → send the latest 50 and a gap marker; the app shows "load earlier", which pages through history in Comment DB
- **Join:** no Last-Event-ID → the latest 50 from memory; a quiet video with under 50 entries in its stream reads the rest from Comment DB once per server, with the same widening minute reads as history
- **Sampled comments:** replay covers what was broadcast; comments past the cap (DD3) are in history
- **No storm:** each server sets the SSE retry field to a random 1–10 s per connection, so a dead server's viewers come back spread out; a deploy drains a server by closing its connections over 5 min, 50 servers at a time
- **Order across the two sources:** history is ordered by comment_id and live by entry ID; they can differ by milliseconds, which viewers don't notice

**Size:** a server dies → 50k reconnects over \~10 s = 5k/s across the ring, most served from memory, at worst 5k XRANGE/s over 10 shards. Deploy: 50 servers × 50k ÷ 300 s ≈ 8k reconnects/s; 1,000 servers ÷ 50 = 20 rounds × 5 min ≈ 100 min. The last-100 memory covers \~10 s on the busiest video and minutes on most

**When things fail:** a Redis shard is down for longer → servers keep streams open and resume from cursors once the replica is promoted; joins fall back to Comment DB; posts are still stored. Comment DB is slow → history and "load earlier" slow down; live comments keep flowing; the nonce's shard is unreachable → Comment service skips the dedup and just stores the comment, so a retry then can leave a rare duplicate

**Trade-off:** I chose replay from a 10-minute Redis stream because one cursor gives exact order in \~1 ms and covers almost every drop. Replaying from Comment DB is better for long gaps, and the app already does it through "load earlier"; I'd lengthen the window only if many reconnects came after more than 10 minutes.

**In the interview:** "Every SSE event id is the Redis stream entry ID, so when EventSource reconnects it tells us exactly where it stopped. The new server, which may be a different one, first attaches the connection to the video's live feed and holds its events, then replays entries after that ID from its in-memory last 100 or from the stream, and never sends an ID at or below the last one it sent, so there are no gaps and no duplicates. Entry IDs only grow, so the cursor is exact. If the ID is older than the 10-minute window, the viewer gets the latest 50 and a 'load earlier' link that reads Cassandra. A new viewer gets the latest 50 from memory, or Cassandra for a quiet video. To avoid a storm, each connection gets a random 1-to-10-second retry, and deploys drain servers over 5 minutes. I'd only lengthen the window if many reconnects came after 10 minutes. Here I'd do the math: a dead server is 50k viewers over about 10 seconds, so 5k reconnects a second, mostly served from memory."
