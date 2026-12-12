# Dish Reviews with Votes · system design, step by step

**Company tags:** `DoorDash`

> Part 2 · Design: each vote is a row in Postgres, unique per user and review, written with a small delta row in the same transaction; an aggregator folds the deltas into the review's counts once a second, so counts are exact, a hot review's row is written once a second per vote shard (at most 16/s), and Redis is only a cache that can be lost; "top" lists are served from a ranked snapshot so pages don't repeat or skip while scores move; votes are sharded by voter and first pages are cached in memory for a second, so a viral restaurant spreads over every shard; month-end rewards are counted from the vote rows

Diagrams are Mermaid. Orange = new or changed in that step. Payouts go through the flow in [Payment](../payment/README.md) and the hot-key ideas come from [Distributed Cache](../distributed-cache/README.md); writing a review is a plain insert, so this design focuses on what differs: votes that change, counts you can trust, and sorting by a score that keeps moving.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. A user writes a review of a dish at a restaurant (rating and text)
2. Any user can upvote or downvote a review, one vote per user per review, and can change or remove it
3. Reviews are listed per dish and per restaurant, sorted by top score or newest, with pagination, each showing its up and down counts and my own vote
4. Variant: reviewers whose reviews get many upvotes in a month get a reward, paid after month end

Below the line: photos, moderation and spam beyond vote filtering, search, editing review text, the restaurant's average rating

### Non-functional requirements

- **Correct votes:** one vote per user per review, never lost or counted twice; rewards are paid from exact counts, once
- **Fast reads:** a list page < 200 ms at p95; a vote shows in everyone's counts within a few seconds
- **Available:** losing Redis makes reads slower, never loses or changes a count
- **Scale (assumed):** 50M daily users; 1M restaurants, 20M dishes, 2B reviews (+2M/day ≈ 23/s); 100M votes/day ≈ 1.2k/s, peak \~6k/s; a viral review alone up to 5k votes/s for minutes; 500M list pages/day ≈ 5.8k/s, peak \~30k/s, a viral restaurant alone up to 50k/s

### API

- POST /dishes/{dish_id}/reviews {rating, text, idempotency_key} → review
- PUT /reviews/{review_id}/vote {value: up | down} · DELETE /reviews/{review_id}/vote → {up, down, my_vote}
- GET /dishes/{dish_id}/reviews?sort=top|new&cursor= → 20 reviews with up, down, my_vote, next_cursor (same for /restaurants/{id}/reviews)

### Entities

- **review** (Postgres, sharded by restaurant_id): review_id (embeds the shard), restaurant_id, dish_id, author_id, rating, text, created_at, up, down, score (= up − down), version (bumped on each count update)
- **vote** (Postgres): (review_id, user_id) PK, value (+1 / −1, 0 once removed), author_id, eligible, created_at, updated_at; on the restaurant's shard, moved to the voter's shard in DD3
- **vote_delta** (same shard as the vote): id, review_id, d_up, d_down, batch_seq (DD3); consumed by the aggregator
- **applied_seq** (review shard, DD3): vote_shard PK, last_applied_seq, so a cross-shard count batch applies once
- **reward_payout**: (author_id, month) PK, upvotes, amount, state
- **Redis**: review rows with counts; ranked snapshots per list (DD2)

## Part 2 · Design, step by step

### Step 0 · Baseline (high-level design)

```mermaid
flowchart LR
  CL[Client app] -- "write review, vote, list" --> API[API servers]
  API -- "vote: upsert vote row, update review counts" --> PG[(Postgres: reviews with counts, votes)]
  API -- "ORDER BY score or created_at, OFFSET" --> PG
  JOB[Month-end SQL] --> PG
```

#### Step 0: works, but has problems

**Core 1 · write:** insert the review row with up = down = 0

**Core 2 · vote:** one transaction upserts the vote row on (review_id, user_id) and adds the change to the review's up and down

**Core 3 · list:** SELECT ... ORDER BY score DESC (or created_at DESC) LIMIT 20 OFFSET n

**Core 4 · reward:** a SQL query at month end sums upvotes per author

**Why start here:** the simplest thing that meets every functional requirement, and already exact; then fix the problems one by one

**Problems:**

1. A viral review's 5k votes/s all update one row, queue on its lock and time out; the quick fix, INCR in Redis, is fast but loses counts on eviction or failover
2. OFFSET gets slow on deep pages, and when scores move between two requests a review shows twice or never
3. A viral restaurant sends 50k page reads/s to one cache key and all its votes to one database shard

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Count votes in the database, cache them in Redis

```mermaid
flowchart LR
  CL[Client app] -- "PUT or DELETE vote" --> API[API servers]
  API -- "one txn: vote row + delta row" --> PG[(Postgres shards by restaurant: reviews, votes, vote_delta)]:::new
  AGG[Count aggregator per shard, every 1 s]:::new -- "sum deltas, update counts, delete deltas" --> PG
  AGG -- "write new counts" --> RC[(Redis: review cache)]:::new
  API -- "reviews with counts" --> RC
  RWD[Month-end reward job]:::new -- "count upvotes on replicas" --> PG
  RWD -- "payout, key author + month" --> PAY[Payment service]
  classDef new stroke:#f60,stroke-width:3px
  class PG,AGG,RC,RWD new
```

#### DD1 · Exact counts, one row write per second for a hot review, Redis can be lost

**Problem:** every vote locks the review's row, which tops out far below 5k/s for one review; counting in Redis instead is fast but its counts can vanish

**Changed:** the vote transaction writes the vote row and a delta row only; an aggregator folds deltas into the counts once a second in one transaction; Redis caches the counts and is never the only copy

- **Vote:** one transaction on the restaurant's shard: SELECT value ... FOR UPDATE on (review_id, user_id) and update it; with no row, INSERT ... ON CONFLICT DO NOTHING, and if another device won that race, redo the locked update; then a vote_delta row with new − old. Up to down gives (−1, +1); remove sets value to 0 (keeping the row and created_at) and writes −old; the same vote again gives (0, 0) and writes nothing, so a retry is harmless. The row lock on (review, user) serializes two devices. Voting on your own review is rejected; a vote from an account under 30 days or with no delivered order is stored with eligible = false (the API already has the user's profile). Every shard commits to a synchronous standby before acking, so a failover never drops an acknowledged vote
- **Aggregator:** per shard, every second, one transaction reads up to 10k deltas (FOR UPDATE SKIP LOCKED), sums them per review, updates up, down and score, and deletes those deltas. Deltas and counts commit together, so each vote is counted exactly once, and a review getting 5k votes/s has its row written once a second
- **Cache:** Redis holds review rows with counts (TTL 10 min). Each count update bumps a version on the row, and every Redis write of counts is a set-if-newer on it (small Lua script). After each commit the aggregator writes the new counts this way even if the key is missing, so a miss that read an older row from a replica (at most \~1 s behind) can never leave an old count behind; a key with counts but no text fills the text from a replica (text never changes)
- **Why not count in Redis:** INCR is fast, but Redis replicates asynchronously, so a failover drops the last increments, and an evicted counter is simply gone. Rebuilding it needs a recount over the vote rows, which we keep anyway to enforce one vote per user, so the rows are the truth and the cache is disposable
- **Drift check:** nightly, recount reviews voted on that day from the vote rows (after DD3, summed over all vote shards), skip any with deltas or batches in flight, and alert on a mismatch; it should be zero and catches bugs
- **Reward (variant):** vote rows carry the review's author_id. Three days after month end, a job on each shard's replica counts, per author, eligible upvotes created in that month and still standing (a removed vote keeps its row, so toggling it off and on never counts it again next month), and adds the per-shard sums per author (an author's reviews span restaurants, so shards). Authors over the threshold (say 100) get a reward_payout row, unique on (author_id, month), paid through the payment service with that pair as the idempotency key, so a rerun never pays twice

**Size:** peak 6k votes/s → 6k upserts + up to 6k delta inserts + batched updates and deletes ≈ 15–20k writes/s across 16 shards ≈ 1k/s each. Votes: 100M/day × 3 years ≈ 110B rows (an upper bound; a changed vote reuses its row) × \~100 B with tuple header and PK index ≈ 11 TB ≈ 700 GB per shard; reviews 2B × 1 KB ≈ 2 TB. Review cache: 10M active reviews × 1 KB ≈ 10 GB. Reward job: \~3B votes a month ≈ 190M rows per shard, minutes on a replica

**When things fail:** Redis loses a node or evicts → reads miss and go to replicas, counts stay exact; the aggregator dies → deltas pile up and counts pause, a new one picks them up, nothing lost; the vote transaction fails → neither row is written and the client retries

**Trade-off:** I chose vote rows in Postgres as the truth with counts folded in once a second, because the one-vote rule already needs a row per vote and a recount is always possible. INCR in Redis is faster and fine for likes nobody pays for, but failover or eviction loses counts; I'd switch only past \~100k votes/s.

**In the interview:** "A vote is a unique row plus a delta row in one transaction; an aggregator folds deltas into the counts once a second, so counts are exact, a hot row is written once a second and Redis is only a cache."

### Step 2 · DD2 Sort by top or newest while scores move

```mermaid
flowchart LR
  CL[Client app] -- "GET reviews?sort=top&cursor" --> API[API servers]
  API -- "slice of ranked ids by snapshot and position" --> RK[(Redis: ranked snapshots per dish and restaurant)]:::new
  API -- "miss or older than 5 min: top 1,000 by score" --> REP[(Postgres replicas: indexes on score and created_at)]:::new
  API -- "sort=new: keyset on created_at" --> REP
  API -- "review rows with live counts" --> RC[(Redis: review cache)]
  classDef new stroke:#f60,stroke-width:3px
  class RK,REP new
```

#### DD2 · Stable pages for "top", cheap pages for "newest"

**Problem:** OFFSET scans every skipped row, and a keyset cursor on (score, review_id) still breaks: a review that climbs past the cursor is never shown, one that drops is shown twice

**Changed:** newest uses a keyset cursor; top serves every page of one scroll from the same ranked snapshot, rebuilt every 5 minutes

- **Newest:** cursor (created_at, review_id) on an index (dish_id, created_at DESC, review_id DESC), and the same on restaurant_id. New reviews only arrive at the top, so pages never repeat or skip
- **Score:** up − down, kept on the review row by DD1, with an index (dish_id, score DESC, review_id DESC), and the same on restaurant_id. A Wilson lower bound can replace it in the same column if a 3-vote review shouldn't beat one with 300
- **Snapshot:** the first top request reads the top 1,000 review_ids from a replica and stores them as a Redis list under rank:{list}:{snapshot_id}, with rank:{list}:current pointing to it. When the current one is older than 5 min the next request rebuilds it; each snapshot lives 15 min
- **Cursor:** (snapshot_id, position); a page is one LRANGE plus one MGET of 20 review rows. All pages of a scroll come from one order, so nothing repeats or is skipped. The counts on each card are live, so a lower card can briefly show a higher score; that is fine
- **Fallback:** past 15 min or position 1,000, the cursor switches to keyset on (score, review_id) and the client drops ids it already showed; almost nobody scrolls that far
- **New review:** in Newest at once, in Top at the next rebuild (≤ 5 min); its author sees it from the POST response

**Size:** say 200k lists viewed in any 5 min → ≈ 670 rebuilds/s ≈ 40/s per shard's replicas, each one index range scan. Dish lists mostly hold under 100 ids (\~800 B); restaurant lists average 2,000 reviews (2B ÷ 1M), so they hold the full 1,000 (\~8 KB): say 150k dish × 3 live versions × 800 B ≈ 360 MB + 50k restaurant × 3 × 8 KB ≈ 1.2 GB ≈ 1.6 GB in Redis. Peak 30k pages/s ≈ 60k Redis reads/s spread over a few nodes

**When things fail:** a snapshot is evicted mid-scroll → that scroll falls back to keyset with dedupe; replica lag → the snapshot is a few seconds older, no harm; Redis down → pages go to replicas with keyset, slower and a rare repeat

**Trade-off:** I chose a ranked snapshot per list because it gives stable pages for one query per list per 5 minutes. A Redis sorted set updated on every vote reacts within seconds, but it still reshuffles between pages and must be rebuilt after eviction; I'd add it only for a "trending now" tab where order must change within seconds.

**In the interview:** "Newest uses a (created_at, id) cursor; top reads from a ranked snapshot of the top 1,000 ids rebuilt every 5 minutes, and the cursor holds snapshot id and position, so a scroll never repeats or skips."

### Step 3 · DD3 Hot restaurants and hot reviews

```mermaid
flowchart LR
  CL[Client app] --> API[API servers with 1 s in-memory cache]:::new
  API -- "vote row + delta" --> VS[(Postgres vote shards by voter user_id)]:::new
  AGG[Count aggregator per vote shard]:::new -- "one batch per review shard per second, batch id" --> RS[(Postgres review shards by restaurant)]
  API -- "my votes on this page" --> VS
  API -- "first pages on local miss, one rebuild lock per key" --> RK[(Redis: snapshots and review cache)]
  classDef new stroke:#f60,stroke-width:3px
  class API,VS,AGG new
```

#### DD3 · A viral restaurant spreads over every shard and server

**Problem:** a viral restaurant sends 50k first-page reads/s to one Redis key (a node does \~100k simple ops/s and a page is 2 ops), and its 5k votes/s × \~3 row writes (vote, delta insert, delta delete) = 15k writes/s land on its one shard

**Changed:** votes move to shards by voter; each vote shard's aggregator sends per-second batches to the review shards; API servers keep first pages in memory for 1 s

- **Votes by voter:** (review_id, user_id) is unique within the voter's shard, so the one-vote rule stays a local constraint, and one viral review's votes spread over all 16 shards. My votes on a page are one lookup on my shard; the client keeps the votes it made this session so replica lag never flips an arrow back. The reward job now runs on the vote shards, still adding the 16 partial sums per author
- **Cross-shard counts:** every second each vote shard, in one local transaction, stamps the deltas it takes with a batch_seq and stores the per-review sums, one batch per review shard tagged (vote_shard, batch_seq). It sends each review shard its batches in order, resending exactly the stored batch until acked; the review shard's transaction applies a batch only if batch_seq > last_applied_seq for that vote shard, then updates the counts, bumps each review's version and sets last_applied_seq, so a retried batch is skipped (one row per vote shard, nothing to prune). The ack carries the new counts and versions, and the aggregator writes them to Redis set-if-newer as in DD1. Then the vote shard deletes only the deltas with that batch_seq, so a crash never re-sums new deltas into an old batch. Exactly once, no distributed transaction
- **Hot row:** a review's row now takes at most 16 updates/s, one per vote shard, whatever the vote rate
- **Local cache:** the shared part of a first page (snapshot slice and review rows, no per-user data) lives 1 s in each API server's memory, so a key gets at most one Redis read per server per second
- **Rebuilds:** one SET NX lock per key; other requests keep serving the old snapshot, or, if it was evicted, wait \~50 ms and re-read Redis, and each server sends one miss per key at a time, so an evicted hot key costs one database query, never 50k/s
- **Not needed:** splitting a Redis counter into N sub-keys summed on read is the usual hot-counter fix; here Redis holds no counters, and the per-second batch does the same job in the database. The restaurant's review shard stays: it sees few writes and its reads are cached

**Size:** 5k votes/s ÷ 16 shards ≈ 310 votes/s ≈ 940 writes/s extra per shard, instead of 15k on one. Reads: 200 API servers → at most 200 page reads/s to Redis for the hot key instead of 50k. My-votes lookups: 50k/s over 16 vote shards' replicas ≈ 3.1k primary-key lookups/s each. Counts are at most \~2 s behind: 1 s aggregation + 1 s local cache

**When things fail:** a vote shard fails over → its users can't vote for under a minute, everyone else can, and its pending deltas apply afterwards; a review shard is down → pages come from caches and deltas wait on the vote shards; an API server restarts → its local cache is empty for a second

**Trade-off:** I chose sharding votes by voter because it spreads every hot review evenly with no hot-key detection, at the cost of cross-shard batches. Moving a hot restaurant to its own shard is simpler, but one viral review still lands on one primary; I'd do that only if spikes stayed under \~2k votes/s per restaurant.

**In the interview:** "Votes are sharded by voter so a viral review spreads over every shard, each shard sends one deduplicated batch per second, and API servers cache first pages for a second."
