# Dish Reviews with Votes · system design, step by step

**Company tags:** `DoorDash`

PDF: [dish-reviews.pdf](dish-reviews.pdf)

> Part 2 · Design: each vote is a row in Postgres, unique per user and review, written with a small delta row in the same transaction; an aggregator folds the deltas into the review's counts once a second, so counts are exact, a hot review's row is written once a second per vote shard (at most 16/s), and Redis is only a cache that can be lost; "top" lists are served from a ranked snapshot so pages don't repeat or skip while scores move; votes are sharded by voter and first pages are cached in memory for a second, so a viral restaurant spreads over every shard

The hot-key ideas come from [Distributed Cache](../distributed-cache/README.md); writing a review is a plain insert, so this design focuses on what differs: votes that change, counts you can trust, and sorting by a score that keeps moving.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. A user writes a review of a dish at a restaurant (rating and text)
2. Any user can upvote or downvote a review, one vote per user per review, and can change or remove it
3. Reviews are listed per dish and per restaurant, sorted by top score or newest, with pagination, each showing its up and down counts and my own vote

Below the line: rewards for top reviewers, photos, moderation and spam, search, editing review text, the restaurant's average rating

### Non-functional requirements

- **Correct votes:** one vote per user per review, never lost or counted twice
- **Fast reads:** a list page < 200 ms at p95; a vote shows in everyone's counts within a few seconds
- **Available:** losing Redis makes reads slower, never loses or changes a count
- **Scale (assumed):** 50M daily users; 1M restaurants, 20M dishes, 2B reviews (+2M/day ≈ 23/s); 100M votes/day ≈ 1.2k/s, peak \~6k/s; a viral review alone up to 5k votes/s for minutes; 500M list pages/day ≈ 5.8k/s, peak \~30k/s, a viral restaurant can add up to 50k/s on top

### API

- POST /dishes/{dish_id}/reviews {rating, text, idempotency_key} → review
- PUT /reviews/{review_id}/vote {value: up | down} · DELETE /reviews/{review_id}/vote → {my_vote} (counts catch up within seconds; the client adds its own change to the shown counts meanwhile)
- GET /dishes/{dish_id}/reviews?sort=top|new&cursor= → 20 reviews with up, down, my_vote, next_cursor (same for /restaurants/{id}/reviews)

### Entities

- **review** (Postgres, sharded by restaurant_id): review_id (embeds the shard), restaurant_id, dish_id (embeds restaurant_id, so a dish's endpoints find the shard), author_id, rating, text, idempotency_key (unique with author_id, so a retried POST returns the same review), created_at, up, down, score (= up − down), version (bumped on each count update)
- **vote** (Postgres): (review_id, user_id) PK, value (+1 / −1, 0 once removed); on the restaurant's shard, moved to the voter's shard in DD3

Internal, in the deep dives: vote_delta rows (DD1) and a last_applied_seq per vote shard (DD3)

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · write:** insert the review row with up = down = 0

**Core 2 · vote:** one transaction upserts the vote row on (review_id, user_id) and adds the change to the review's up and down

**Core 3 · list:** SELECT ... ORDER BY score DESC (or created_at DESC) LIMIT 20 OFFSET n

**Why start here:** the simplest design that covers the core flows, and already exact; then fix the problems one by one

**Problems:**

1. A viral review's 5k votes/s all update one row, queue on its lock and time out; the quick fix, INCR in Redis, is fast but loses counts on eviction or failover
2. OFFSET gets slow on deep pages, and when scores move between two requests a review shows twice or never
3. A viral restaurant sends 50k page reads/s to one cache key and all its votes to one database shard

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Count votes in the database, cache them in Redis

![Step 1 · DD1 Count votes in the database, cache them in Redis](diagrams/step-1.png)

#### DD1 · Exact counts, one row write per second for a hot review, Redis can be lost

**Problem:** every vote locks the review's row, which tops out far below 5k/s for one review; counting in Redis instead is fast but its counts can vanish

**Changed:** the vote transaction writes the vote row and a delta row only; an aggregator folds deltas into the counts once a second in one transaction; Redis caches the counts and is never the only copy

- **Vote:** one transaction on the restaurant's shard: SELECT value ... FOR UPDATE on (review_id, user_id) and update it; with no row, INSERT ... ON CONFLICT DO NOTHING, and if another device won that race, redo the locked update; then a vote_delta row (review_id, d_up, d_down) with new − old. Up to down gives (−1, +1); remove sets value to 0 (keeping the row) and writes −old; the same vote again gives (0, 0) and writes nothing, so a retry is harmless. The row lock on (review, user) serializes two devices. Voting on your own review is rejected. Every shard commits to a synchronous standby before acking, so a failover never drops an acknowledged vote
- **Aggregator:** per shard, every second, one transaction reads up to 10k deltas (FOR UPDATE SKIP LOCKED), sums them per review, updates up, down and score, and deletes those deltas. Deltas and counts commit together, so each vote is counted exactly once, and a review getting 5k votes/s has its row written once a second
- **Cache:** Redis holds review rows with counts (TTL 10 min). Each count update bumps a version on the row, and every Redis write of counts is a set-if-newer on it (small Lua script). After each commit the aggregator writes the new counts this way even if the key is missing, so a miss that read an older row from a replica (at most \~1 s behind) can never leave an old count behind; a key with counts but no text fills the text from a replica (text never changes)

**Size:** peak 6k votes/s → 6k upserts + up to 6k delta inserts + batched updates and deletes ≈ 15–20k writes/s across 16 shards ≈ 1k/s each. Votes: 100M/day × 3 years ≈ 110B rows (an upper bound; a changed vote reuses its row) × \~100 B with tuple header and PK index ≈ 11 TB ≈ 700 GB per shard; reviews 2B × 1 KB ≈ 2 TB. Review cache: 10M active reviews × 1 KB ≈ 10 GB

**When things fail:** Redis loses a node or evicts → reads miss and go to replicas, counts stay exact; the aggregator dies → deltas pile up and counts pause, a new one picks them up, nothing lost; the vote transaction fails → neither row is written and the client retries

**Trade-off:** I chose vote rows in Postgres as the truth with counts folded in once a second, because the one-vote rule already needs a row per vote and a recount is always possible. INCR in Redis is faster and fine for rough like counts, but Redis replicates asynchronously, so failover or eviction loses counts; I'd switch only past \~100k votes/s.

**In the interview:** "A vote is one transaction: lock or insert the vote row on review and user, update it, and add a delta row with new minus old. The same vote again writes nothing, so a retry is harmless, and the row lock serializes two devices. Once a second per shard, an aggregator reads up to 10k deltas, sums them per review, updates up, down and score, and deletes those deltas in the same transaction, so each vote counts exactly once and a hot review's row is written once a second. Redis only caches counts, written set-if-newer on a version, so a stale read can't overwrite a newer count. I chose this over INCR in Redis because failover or eviction loses counts, and we need the vote rows anyway; I'd switch only past 100k votes a second. Here I'd do the math: peak 6k votes a second is about 15 to 20k writes a second over 16 shards, about 1k each."

### Step 2 · DD2 Sort by top or newest while scores move

![Step 2 · DD2 Sort by top or newest while scores move](diagrams/step-2.png)

#### DD2 · Stable pages for "top", cheap pages for "newest"

**Problem:** OFFSET scans every skipped row, and a keyset cursor on (score, review_id) still breaks: a review that climbs past the cursor is never shown, one that drops is shown twice

**Changed:** newest uses a keyset cursor; top serves every page of one scroll from the same ranked snapshot, rebuilt every 5 minutes

- **Newest:** cursor (created_at, review_id) on an index (dish_id, created_at DESC, review_id DESC), and the same on restaurant_id. New reviews only arrive at the top, so pages never repeat or skip
- **Snapshot:** score is up − down, kept on the review row by DD1, with an index (dish_id, score DESC, review_id DESC), and the same on restaurant_id. The first top request reads the top 1,000 review_ids from a replica and stores them as a Redis list under rank:{list}:{snapshot_id}, with rank:{list}:current pointing to it. When the current one is older than 5 min the next request rebuilds it; each snapshot lives 15 min
- **Cursor:** (snapshot_id, position, last_score, last_review_id), the last two from the last card shown; a page is one LRANGE plus one MGET of 20 review rows. All pages of a scroll come from one order, so nothing repeats or is skipped. The counts on each card are live, so a lower card can briefly show a higher score; that is fine
- **Fallback and new reviews:** past 15 min or position 1,000, or if the snapshot is gone, the server continues by keyset from the cursor's last_score and last_review_id, and the client drops ids it already showed. A new review is in Newest at once, in Top at the next rebuild (≤ 5 min)

**Size:** say 200k lists viewed in any 5 min → ≈ 670 rebuilds/s ≈ 40/s per shard's replicas, each one index range scan. Dish lists mostly hold under 100 ids (\~800 B); restaurant lists average 2,000 reviews (2B ÷ 1M), so they hold the full 1,000 (\~8 KB): say 150k dish × 3 live versions × 800 B ≈ 360 MB + 50k restaurant × 3 × 8 KB ≈ 1.2 GB ≈ 1.6 GB in Redis. Peak 30k pages/s ≈ 60k Redis reads/s spread over a few nodes. A viral restaurant's extra 50k/s is absorbed by DD3's 1 s local cache, at most \~200 Redis reads/s

**When things fail:** a snapshot is evicted mid-scroll → that scroll falls back to keyset with dedupe; replica lag → the snapshot is a few seconds older, no harm; Redis down → pages go to replicas with keyset, slower and a rare repeat

**Trade-off:** I chose a ranked snapshot per list because it gives stable pages for one query per list per 5 minutes. A Redis sorted set updated on every vote reacts within seconds, but it still reshuffles between pages and must be rebuilt after eviction; I'd add it only for a "trending now" tab where order must change within seconds.

**In the interview:** "Newest uses a keyset cursor on created_at and review_id; new reviews only arrive at the top, so pages never repeat or skip. Top is harder: a keyset on score skips a review that climbs past the cursor. So the first top request reads the top 1,000 ids from a replica into a Redis list, a snapshot rebuilt every 5 minutes and kept 15. The cursor is snapshot id plus position, and carries the last score and review id, so a whole scroll comes from one order, with live counts on each card. If the snapshot is evicted, or the scroll passes 15 minutes or position 1,000, it continues by keyset from that score and id, and the client drops ids it already showed. I chose this over a sorted set updated on every vote because that still reshuffles between pages; I'd add one only for a trending tab. Here I'd do the math: about 200k lists viewed per 5 minutes is about 670 rebuilds a second and about 1.6 GB in Redis."

### Step 3 · DD3 Hot restaurants and hot reviews

![Step 3 · DD3 Hot restaurants and hot reviews](diagrams/step-3.png)

#### DD3 · A viral restaurant spreads over every shard and server

**Problem:** a viral restaurant sends 50k first-page reads/s to one Redis key (a node does \~100k simple ops/s and a page is 2 ops), and its 5k votes/s × \~3 row writes (vote, delta insert, delta delete) = 15k writes/s land on its one shard, while a shard is sized for \~3k writes/s (assumed budget: its \~1k/s peak share from DD1 plus headroom), so 5× over

**Changed:** votes move to shards by voter; each vote shard's aggregator sends per-second batches to the review shards; API servers keep first pages in memory for 1 s

- **Votes by voter:** on the same 16 Postgres instances, the vote table is now sharded by user_id and the review table stays sharded by restaurant_id. (review_id, user_id) is unique within the voter's shard, so the one-vote rule stays a local constraint, and one viral review's votes spread over all 16 shards. The own-review check reads author_id from the cached review row (Redis, else a replica; it never changes) before the vote transaction. My votes on a page are one lookup on my shard; the client keeps the votes it made this session so replica lag never flips an arrow back
- **Cross-shard counts, exactly once:** every second each vote shard, in one local transaction, stamps the deltas it takes with a batch_seq, one batch per review shard; the stamped rows are the stored batch, so a resend sums the same rows. Each vote shard has one aggregator at a time (it holds a Postgres advisory lock on that shard). It sends each review shard its lowest unacked batch first, in order, resending the stored batch until acked. The review shard applies a batch only if batch_seq > last_applied_seq for that vote shard, updating counts, versions and last_applied_seq in one transaction, so a retried batch is skipped; the ack's new counts go to Redis set-if-newer as in DD1. Only then does the vote shard delete the deltas with that batch_seq. No distributed transaction, and a review's row takes at most 16 updates/s, whatever the vote rate
- **Local cache, one rebuild:** the shared part of a first page (the snapshot slice for Top or the first 20 ids for Newest, plus the review rows, no per-user data) lives 1 s in each API server's memory, so a key gets at most one Redis read per server per second. A rebuild takes one SET NX lock per key; others keep serving the old snapshot, or wait \~50 ms and re-read, so an evicted hot key costs one database query, never 50k/s

**Size:** 5k votes/s ÷ 16 shards ≈ 310 votes/s × 4 writes (vote, delta, stamp, delete) ≈ 1.25k writes/s extra per shard (\~2.8k per shard with the normal 6k/s peak, which is stamped too, plus up to \~0.4k of batched count updates: right at the \~3k budget), instead of 15k on one. Reads: 200 API servers → at most 200 page reads/s to Redis for the hot key instead of 50k. My-votes lookups: 50k/s over 16 vote shards' replicas ≈ 3.1k primary-key lookups/s each. Counts are at most \~2 s behind: 1 s aggregation + 1 s local cache

**When things fail:** a vote shard fails over → its users can't vote for under a minute, everyone else can, and its pending deltas apply afterwards; a review shard is down → pages come from caches and deltas wait on the vote shards; an API server restarts → its local cache is empty for a second

**Trade-off:** I chose sharding votes by voter because it spreads every hot review evenly with no hot-key detection, at the cost of cross-shard batches. Moving a hot restaurant to its own shard is simpler, but one viral review still lands on one primary; I'd do that only if spikes stayed under \~1k votes/s per restaurant (\~3k writes/s, one shard's budget).

**In the interview:** "I shard votes by voter, so the one-vote rule stays a local unique key and a viral review's votes spread over 16 shards. Every second each vote shard sends each review shard one stored batch with a batch_seq, resending it until acked; the review shard applies it only if batch_seq is above last_applied_seq for that vote shard. That's exactly once with no distributed transaction. API servers cache first pages for one second, and a rebuild takes a SET NX lock, so an evicted hot key costs one query. Giving a hot restaurant its own shard is simpler, but one viral review would still hit one primary; I'd do that only below about 1k votes a second, one shard's budget. Here I'd do the math: 5k votes a second over 16 shards is about 310 votes, 1.25k extra writes, per shard, about 3k with normal traffic, right at budget, not 15k on one, and 200 API servers send at most 200 Redis reads a second for the hot key, not 50k."
