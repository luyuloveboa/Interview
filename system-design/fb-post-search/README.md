# FB Post Search · system design, step by step

**Company tags:** `LinkedIn` `Amazon`

PDF: [fb-post-search.pdf](fb-post-search.pdf)

> Part 2 · Design: an inverted index sharded by post_id, fed from the Post DB's change stream through Kafka; time-ordered segments so recent search stops early; like counts kept on the post's own shard, with tier lists so like-sort reads only popular posts; AND queries intersect locally, rarest term first

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. Users should be able to create posts
2. Users should be able to like and unlike posts (one like per user per post)
3. Users should be able to search posts by one or more keywords (a post must contain every keyword)
4. Results come sorted by recency or by like count, 25 per page, with a cursor for the next page

Below the line: ML ranking, fuzzy matching and stemming, personalization, privacy and friend-only posts (all posts public), phrase and OR queries, search by author or hashtag, editing posts

### Non-functional requirements

- **Fast:** search < 500 ms at p99; create post and like < 200 ms
- **Fresh:** a new post shows in search within \~1 min (we aim for seconds); like-count order reflects new likes within \~1 min
- **Availability over consistency:** search stays up when a node or the Post DB is down; a result may be seconds stale, or briefly miss one shard; a like is counted exactly once
- **Durable:** posts and likes are never lost; the Post DB is the source of truth; the index is rebuilt from S3 checkpoints plus Kafka replay
- **Scale (assumed):** 1B posts/day (\~12k/s, peak \~30k/s); 10B likes/day (\~115k/s, peak \~300k/s); 500M searches/day (\~6k/s, peak \~15k/s); all posts kept 10 years → 1B × 3,650 ≈ 3.65T posts; \~20 distinct words per post → \~73T index entries (postings); 30k × 20 = 600k postings written/s at peak

### API

**Core**

- POST /posts {text} → post_id
- PUT /posts/{id}/like · DELETE /posts/{id}/like → 204 (a repeat does nothing)
- GET /search?q=&sort=recent|likes&cursor=&limit=25 → [{post_id, author, snippet, created_at, like_count}], next_cursor

**Below the line**

- DELETE /posts/{id} · PATCH /posts/{id} · GET /posts/{id}

Auth: OAuth token; the user_id for a like comes from the token

### Entities

**Core**

- **post** (Post DB, DynamoDB): post_id PK (Snowflake id, so ids sort by creation time), author_id, text, created_at
- **like** (Post DB, DynamoDB): partition key = "post_id#user_id" (one string, no sort key, so a viral post's likes spread over partitions), created_at; the row itself is the dedup

**Used by the deep dives**

- **segment** (DD1–DD2, index node): term → post_ids in that time range, newest first, delta-encoded
- **like count** (DD3, index node): post_id → count, in a local RocksDB on the post's shard
- **tier list** (DD3, index node): (tier, term, post_id), tiers ≥ 10, 100, 1k, 10k likes; each post sits only in its highest tier
- **cursor** (DD2–DD3): sort, last post_id, or last (like_count, post_id)

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · create:** Post service writes the post to Post DB, splits the text into lowercase words, and inserts one row per word into Index DB: (keyword, post_id, created_at, like_count = 0)

**Core 2 · like:** Post service inserts the like row, then adds 1 to like_count on every index row of that post

**Core 3 · search:** Search service tokenizes the query the same way; Index DB returns post_ids for the keyword ORDER BY created_at or like_count (an index on each), intersecting when there are several keywords; then it reads text and author from Post DB

**Why start here:** the shortest path that covers all four requirements; then fix the problems one at a time

**Problems:**

1. 73T postings and 600k posting writes/s at peak don't fit one table; sharding by keyword makes "birthday" a hot shard
2. Most searches want the newest posts, and a new post must show within a minute; reading years of a keyword's postings from disk to find this hour's posts is slow
3. Each like rewrites \~20 index rows: 300k likes/s × 20 = 6M row updates/s, and a viral post's rows are hot
4. "seattle coffee" intersects a short list with a huge one; with keyword shards that means shipping millions of post_ids across the network

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Index sharded by post_id, fed by Kafka

![Step 1 · DD1 Index sharded by post_id, fed by Kafka](diagrams/step-1.png)

#### DD1 · Shard the index by post, not by keyword

**Problem:** 73T postings (\~290 TB) and 600k posting writes/s at peak; whatever we shard by also decides where likes go and where intersections run

**Changed:** Post service writes only to Post DB; its change stream goes to Kafka; index nodes, sharded by post_id, consume Kafka and answer queries; Search service fans out to every node

- **Shard by post (document), not by keyword (term):** a post, all its postings and all its likes land on one shard, so writes spread evenly, a like touches one shard (DD3) and an AND query intersects locally (DD4). The cost: every query goes to every node. Keyword shards would send one query to one shard, but one post would write to \~20 shards, "birthday" would be a hot shard, and AND would ship lists between shards
- **Logical shards:** 1,000 logical shards = 1,000 Kafka partitions, shard = hash(post_id) mod 1,000; 100 nodes own 10 each, so growing moves whole logical shards and never re-hashes
- **Feed:** a small bridge (a Lambda on the Post DB's DynamoDB Stream) produces each post and like insert or delete to Kafka, keyed by post_id. The bridge is at least once, so each message carries its stream sequence number; a node keeps the highest sequence applied per (stream shard, Kafka partition) and skips anything at or below it (only within one partition does a resend always arrive after the original), so a re-sent like is not counted twice. No separate indexer: each node reads its own partitions, tokenizes (lowercase, split on non-letters and digits, Unicode-normalize, no stemming) and appends to its index
- **Replicas and recovery:** 3 replicas per node, each consuming the same partitions on its own. A node's state changes only by applying Kafka events in offset order, so a checkpoint, taken at each hourly seal, is (segments, tier lists, like counts, pending tier moves, last stream sequence per (stream shard, partition), offsets). Sealed segments and checkpoints go to S3; a new replica downloads the latest checkpoint and replays Kafka from its offsets, so nothing is applied twice

**Size:** 290 TB ÷ 100 nodes ≈ 2.9 TB of postings per node on NVMe (3.65T × 20 × \~4 B delta-encoded); writes 600k ÷ 100 = 6k postings/s per node; Kafka at peak 30k posts × \~1 KB + 300k likes × \~100 B ≈ 60 MB/s in; 300 nodes in all

**When things fail:** a node dies → the other 2 replicas serve; a new one loads \~3 TB from S3 (\~1 h at \~1 GB/s) and replays Kafka (7-day retention). The change stream or Kafka lags → search is staler, nothing is lost, alert on lag > 30 s. Post DB is down → creates and likes fail, search still finds matches from the index (snippets are missing until it's back, DD4)

**Trade-off:** I chose sharding by post_id because writes and likes stay on one shard and intersections are local; the price is a fan-out to 100 nodes, which 15k queries/s can afford. Sharding by keyword is better when queries are single words and writes are rare; I'd switch only if fan-out cost dominated.

**In the interview:** "The big choice is how to shard the inverted index. Keyword shards mean a post writes to about 20 shards, 'birthday' is a hot shard, and AND ships lists between machines. So I shard by post_id: a post, its postings and its likes all land on one shard, and AND runs locally. The cost is that every query fans out to every node. Post service only writes Post DB; its change stream goes to Kafka keyed by post_id, with 1,000 partitions as logical shards, 10 per node, so I can grow by moving whole shards. Each node consumes its own partitions, so there's no separate indexer. A node changes only by applying events in offset order, so a checkpoint plus Kafka replay rebuilds it exactly; the stream-to-Kafka bridge can resend, so nodes skip stream sequence numbers they've already applied. Here I'd do the math: 3.65T posts times 20 words at about 4 bytes is 290 TB, 2.9 TB on each of 100 nodes, and 600k postings a second is 6k per node."

### Step 2 · DD2 Fast recent search: time segments, early stop

![Step 2 · DD2 Fast recent search: time segments, early stop](diagrams/step-2.png)

#### DD2 · Newest matches first, searchable in seconds

**Problem:** most searches sort by recency and only read the first page; each shard holds 10 years, but the answer is almost always in the last few hours; and a post must show within a minute

**Changed:** each logical shard keeps its index as time segments, newest first; the newest is in RAM and takes appends; Search service pages with the last post_id

- **Segments:** a writable in-memory segment for the current hour takes appends as events arrive, so a post is searchable as soon as its node applies it. Each hour it is sealed: compressed, sorted newest first, written to local NVMe and S3. Hourly segments merge into daily after a day and daily into monthly after 30 days, so a shard has \~174 segments (24 + 30 + 120)
- **Hot data in RAM:** the last 7 days of segments stay pinned in memory; older ones are on NVMe with only a Bloom filter per segment in RAM, so a word missing from a segment costs no disk read; on a hit, its dictionary block and postings are read from NVMe
- **Early stop:** a recency query walks segments newest to oldest and stops at 25 matches below the cursor. A common word finishes in the current segment; a rare one walks further back, each step one in-RAM Bloom check. Post ids are time-ordered, so "newest" is just "largest id"
- **Merge:** each node returns its 25 newest; Search service merges 100 × 25 and keeps the top 25
- **Cursor:** the last post_id; the next page asks every node for ids below it, so new posts arriving meanwhile can't shift pages

**Size:** a week is 7B posts × 20 × 4 B = 560 GB, 5.6 GB of RAM per node; the writable hour per node \~420k posts (1B ÷ 24 ÷ 100) × 20 × \~16 B uncompressed ≈ 135 MB; older segments' Bloom filters: assume \~5M distinct words per monthly segment × 10 bits ≈ 6 MB, × \~1,200 monthly segments per node (10 shards × 120) ≈ 7 GB of RAM; freshness ≈ change stream \~1 s + Kafka < 1 s + append, a few seconds in all

**When things fail:** a node restarts → it restores its last checkpoint from local disk (taken at the hourly seal) and replays Kafka from that checkpoint's offsets, so the open hour is rebuilt and no like is applied twice; a merge fails → the smaller segments stay and are searched, just more slowly

**Trade-off:** I chose time segments with an in-memory writable head because recency search stops in the newest data and new posts need no refresh step. A general search engine (Elasticsearch) is fine at smaller scale with a 1 s refresh; I'd use it if the corpus fit a few dozen nodes.

**In the interview:** "Most searches want the newest posts and read only page one, so each shard keeps its index as time segments, newest first. The current hour is a writable in-memory segment: a post is searchable the moment its node applies it from Kafka, a few seconds after the write. Each hour it's sealed, compressed and copied to S3; hours merge into days and days into months, about 174 segments per shard. The last 7 days stay in RAM. A recency query walks segments newest to oldest and stops at 25 matches; a common word finishes in the first segment, a rare one walks back, one in-RAM Bloom check per segment. Search service merges each node's 25 and pages by the last post_id, so new posts don't shift pages. I chose our own segments over Elasticsearch because 290 TB on 300 machines with a 7-day RAM tier is easier to control; Elasticsearch fits a few dozen nodes. Here I'd do the math: a week is 7B posts times 20 words times 4 bytes, 560 GB, so 5.6 GB of RAM per node."

### Step 3 · DD3 Like-count sort: counts on the shard, tier lists

![Step 3 · DD3 Like-count sort: counts on the shard, tier lists](diagrams/step-3.png)

#### DD3 · Keep like order fresh at 300k likes/s

**Problem:** sorting by likes must reflect likes within a minute; a keyword's matches can be millions, too many to sort per query; re-sorting postings on every like is 6M updates/s; a viral post gets 10k likes/s

**Changed:** a like is a conditional insert; each index node keeps its posts' like counts and moves a post into a tier list when it crosses 10, 100, 1k or 10k likes

- **Count once:** PUT like = insert (post_id, user_id) only if it doesn't exist; a repeat writes nothing and emits no change event. DELETE emits one only if the row existed. Like events go to Kafka keyed by post_id, so they reach the post's own shard
- **Count:** the shard adds 1 or subtracts 1 in its local RocksDB, post_id → count. A viral post at 10k likes/s is 10k in-memory increments per second on one shard, easy
- **Tiers:** when a count crosses 10, 100, 1k or 10k, the shard reads the post's text from Post DB, tokenizes it, and moves the post into that tier: (tier, term, post_id) keys, deleted from the lower tier. Each post sits in its highest tier only. Unlikes never demote (tier = highest ever reached); the exact count is used for the final order
- **Query:** walk tiers from 10k down; in each tier AND the query's terms (DD4) and collect; stop once ≥ 25 matches below the cursor. Sort the collected by exact count. That top 25 is exact, except after heavy unlikes (tiers never demote), which we accept: everything not collected is in a lower tier, so it has fewer likes than the tier we stopped at
- **Tail:** if all tiers give fewer than 25, fill from the newest matches with < 10 likes found in the 100 ms budget (DD4), sorted by count; below 10 likes the order is approximate. The cursor is the last (like_count, post_id); a post whose count moved between pages may repeat (the app drops it) or be skipped, which is fine for this sort

**Size:** assume 10% of posts reach 10 likes, 1% 100, 0.1% 1k, 0.01% 10k → 1B × 0.111 ≈ 111M crossings/day ≈ 1.3k/s, × 20 terms ≈ 26k tier writes/s in all, per replica (each of the 3 does its own moves, \~78k/s cluster-wide), vs 6M/s for re-sorting on every like; Post DB reads 1.3k/s × 3 replicas ≈ 4k/s. Tier ≥ 10 is \~10% of 290 TB ≈ 290 GB per node on NVMe; tiers ≥ 100 \~1.1% ≈ 32 GB per node in RAM. Counts: at most 3.65T × 12 B (8 B key + 4 B count) ≈ 44 TB, ≤ 440 GB per node on NVMe (only posts with a like get an entry); 300k likes/s ÷ 100 = 3k increments/s per node

**When things fail:** Post DB read fails on a crossing → the tier move retries in the background while the partition keeps applying events, and the post stays in its lower tier meanwhile; a node rebuilds → counts, tier lists and pending moves come from the checkpoint plus Kafka replay in offset order, skipping per (stream shard, partition) any sequence already applied, so no like is counted twice; Kafka lag → like order is stale by the lag, alert at 30 s

**Trade-off:** I chose counts on the post's own shard with log-spaced tiers because a like is one local increment and a tier move happens only \~4 times in a post's life. A periodic batch re-rank (every 10 min) is simpler and fine if like order may be minutes stale; I'd switch if the freshness target were relaxed.

**In the interview:** "Because I shard by post_id, every like for a post reaches that post's shard. A like is a conditional insert of the post and user pair, so a double tap writes nothing and emits no event; the change event goes through Kafka and the shard adds 1 to a local count. I never re-sort postings per like. Instead, when a count crosses 10, 100, 1k or 10k, the shard moves the post into that tier's lists, fetching its text from Post DB. A like-sort query walks tiers from the top, ANDs the terms within each tier, and stops once it has 25; sorting those by exact count is exact, because everything left has fewer likes than that tier, except after heavy unlikes since tiers never demote, which I accept. A viral post at 10k likes a second is just in-memory increments. I'd use a 10-minute batch re-rank if stale order were fine. Here I'd do the math: about 111M tier crossings a day, 1.3k a second, times 20 words is 26k writes a second, versus 6M if every like re-sorted the index."

### Step 4 · DD4 Multi-keyword AND and the fan-out

![Step 4 · DD4 Multi-keyword AND and the fan-out](diagrams/step-4.png)

#### DD4 · Fast AND queries across 100 nodes

**Problem:** "seattle coffee" pairs a short list with a huge one; every query hits 100 nodes, so the slowest node sets the latency; trending queries spike

**Changed:** nodes intersect rarest term first with skip pointers under a time budget; Search service sets a deadline, hedges slow calls and caches page 1 briefly

- **Rarest first:** postings are sorted by post_id (newest first) with a skip pointer every 128 entries. For each segment or tier, start from the term with the shortest list and jump ahead in the others to each candidate, so the cost follows the rarest list, not the sum. Matches come out newest first, so DD2's early stop still works
- **Common pairs:** "happy birthday" has two huge lists, but matches are dense, so 25 come quickly. The bad case is two common words that rarely co-occur; each node stops at a 100 ms budget and returns what it has, marked partial
- **Fan-out:** Search service calls one replica of each of the 100 nodes with a 300 ms deadline; if a node hasn't answered by its p95 (\~30 ms), it sends the same call to a second replica and takes the first answer. A node still missing at the deadline is left out and the page is marked partial
- **Hydrate:** one batch read of 25 posts from Post DB for author and text; like_count comes from the shard
- **Cache:** page 1 per (normalized query, sort) is kept 30 s in each Search service instance, so a trending query hits the nodes a few times a minute per instance, well inside the 1-minute freshness

**Size:** 15k queries/s × 100 nodes = 1.5M node calls/s ÷ 300 replicas = 5k/s per replica, at \~0.5 ms CPU ≈ 2.5 cores; hydration 15k × 25 = 375k post reads/s on Post DB (15k batch calls). Why hedge: if each node is slow 1% of the time, 1 − 0.99^100 ≈ 63% of queries would wait on a slow node

**When things fail:** a node is slow or down → hedged to another replica, else left out and marked partial; Post DB is slow → return results without snippets after 50 ms and let the app fetch them; a query too broad for the budget → partial results, never a timeout

**Trade-off:** I chose local AND with skips and hedged fan-out because sharding by post keeps intersection on one machine and hedging cuts the tail for \~5% extra calls. A precomputed index of common word pairs is better when the same pairs dominate; I'd add it for the top pairs if their partial rate stayed high.

**In the interview:** "Since a post's postings all sit on one node, AND is local. Postings are sorted by post_id with skip pointers every 128 entries; I start from the rarest term and jump ahead in the others, so 'seattle coffee' costs about the size of the seattle list. Matches come out newest first, so recency still stops at 25. The hard case is two common words that rarely appear together, so each node has a 100 ms budget and returns partial results rather than timing out. The fan-out to 100 nodes means the slowest one sets latency: Search service hedges any node slower than its p95, about 30 ms, to a second replica, and drops a node still missing at 300 ms, marking the page partial. Page 1 of each query is cached 30 seconds, which absorbs trending spikes and stays inside freshness. A pair index helps if a few pairs dominate. Here I'd do the math: 15k queries times 100 nodes is 1.5M calls a second, 5k per replica; and with 1% slow nodes, 1 − 0.99^100 is about 63%, which is why I hedge."
