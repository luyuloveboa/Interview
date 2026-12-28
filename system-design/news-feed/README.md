# News Feed · system design, step by step

**Company tags:** `DoorDash`

Whiteboard (Claude artifact): https://claude.ai/artifact/4YswAFXmqB7zgHazyxrdaL · PDF: [news-feed.pdf](news-feed.pdf)

> Part 2 · Design: fan out each post to followers' precomputed feeds in Redis, but pull celebrities' posts at read time; hydrate posts from a cache that survives viral posts

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. Users can create posts (text + media links)
2. Users can follow and unfollow other users (one-way, no approval)
3. Users can view their feed: posts from the accounts they follow, newest first
4. Users can page through the feed (infinite scroll)

Below the line: likes and comments, ranking by relevance (ML), ads, privacy settings and groups, media upload itself

### Non-functional requirements

- **Available over consistent:** a new post may take up to \~1 min to show up in followers' feeds; the feed must load even when parts of the system are behind
- **Fast:** a feed page loads in < 500 ms (p99); posting returns in < 500 ms
- **Any follow graph:** a user can follow unlimited accounts, and an account can have unlimited followers (a celebrity with 100M+)
- **Scale:** 2B users, \~1B daily active (assumed); \~500M posts/day ≈ 6k/s (\~20k/s peak); \~10 feed loads per user per day ≈ 115k/s (\~300k/s peak); \~200 accounts followed on average

### API

**Core**

- POST /posts {content, media_urls} + Idempotency-Key → post_id (a retry returns the same post, DD1)
- DELETE /posts/{id} (author only): mark the post deleted in Posts DB, then overwrite the cached post with a deleted marker (DD3)
- PUT /users/{id}/followers (follow), DELETE /users/{id}/followers (unfollow): both idempotent
- GET /feed?cursor=&limit=20 → [{post_id, author {id, name, avatar}, content, media_urls, created_at}], next_cursor
- cursor = an opaque (created_at, post_id) of the last post returned (or the last candidate examined, if fewer survived filtering); the next page is the posts strictly older than it, so new posts arriving at the top never shift it

**Below the line**

- POST /posts/{id}/likes, GET /posts/{id}/comments

Auth: the user's session; user_id always comes from the session, never from the request

### Entities

**Core**

- **user** (a row in Follows DB): user_id, name, avatar, follower_count
- **post**: post_id (Snowflake: time-ordered 64-bit id), author_id, content, media_urls, created_at, deleted
- **follow**: (follower_id, followee_id) PK, created_at; a GSI on followee_id (kept by DynamoDB, eventually consistent) answers "who follows X"

**Used by the deep dives**

- **idempotency key** (DD1, Posts DB table): (user_id, key) PK → post_id, TTL 24 h; a retry with the same key finds the post id
- **feed** (DD1): user_id → the newest \~200 posts pushed to that user, a sorted set: score = created_at (ms), member = post_id + author_id packed as 16 big-endian bytes (so ties at the same ms sort by post_id)
- **recent posts** (DD2): author_id → the author's newest \~50 post ids, for celebrities
- **post cache entry** (DD3): post_id → the post body, cached; user:{id} → author name and avatar (TTL \~1 h)

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · post:** Post service writes the post to Posts DB (DynamoDB, key post_id, index (author_id, created_at)) and returns its id

**Core 2 · follow:** Follow service writes (follower_id, followee_id) to Follows DB (DynamoDB); a GSI on followee_id answers "who follows X"

**Core 3 + 4 · feed (fan-out on read):** Feed service reads who I follow, asks the Post service for each followee's newest posts (author index), merges them by (created_at, post_id), adds author names from the user rows in Follows DB and returns the 20 newest older than the cursor. The Post service owns every read of posts

**Why start here:** the shortest path that covers the core flows; make it clear first, then fix problems one at a time

**Problems:**

1. A feed load runs one query per followee (\~200 on average, thousands for some users) and merges them: hard to keep under 500 ms at \~300k loads/s
2. Precomputing feeds instead breaks on celebrities: one post to 100M followers is 100M writes
3. A viral post is read by every feed load at once: one hot partition and one hot cache key
4. Pages must not skip or repeat posts as new ones arrive, and unfollows and deletes must leave feeds; a cache that is lost must not lose feeds

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Precompute feeds (fan-out on write)

![Step 1 · DD1 Precompute feeds (fan-out on write)](diagrams/step-1.png)

#### DD1 · Feed load = one read

**Problem:** fan-out on read costs \~200 queries per feed load, \~60M queries/s at peak

**Added:** Fan-out queue (Kafka), Fan-out workers, Feed cache (Redis)

- Posting stays one write: Posts DB's change stream (DynamoDB Streams → Kafka, keyed by author_id) carries new posts to the fan-out workers; posting never waits on fan-out. For the Idempotency-Key, the Post service picks a Snowflake id, conditionally puts (user_id, key) → that id in the idempotency key table, then writes the post; a retry finds the key and writes the post if it's still missing
- A splitter pages the author's followers (GSI, keys only) into tasks of 1,000 ids across workers. Each task pipelines one Lua call per follower: if feed:{u} exists, ZADD (score = created_at ms, member = packed post_id + author_id) and trim to \~200 (idempotent, order-free)
- Feed load = one ZRANGE … BYSCORE REV from the cursor (\~1 ms), then hydrate \~30 posts through the Post service (one BatchGetItem): \~10–30 ms
- Only users active in 30 days have a feed (TTL). A load that finds none rebuilds it: it first creates the key (a sentinel member at score +inf, so a trim never drops it; skipped on read) so fan-outs during the pull land too, then runs a capped Step 0 pull over the first 500 followees the Query returns (a few hundred ms) and ZADDs; if I follow more, a background task pages the rest in within \~1 min. Two concurrent cold loads may both pull (idempotent ZADDs; a user has \~1–2 at once). The sentinel's name says whether the rebuild finished (building:{start time}, swapped for done at the end); a load that finds one unfinished for over \~2 min pulls again, so a crash half-way can't leave holes
- Size: zset-max-listpack-entries 256 keeps 200-entry feeds compact (\~35 B/entry): \~1.5B × 200 × 35 B ≈ 10.5 TB → \~235 Redis shards of 64 GB at 70% fill (+ replicas). Peak fan-out ≈ 20k posts/s × \~150 active followers ≈ 3M adds/s

**When things fail:** workers fall behind → feeds are stale but load; Kafka lag alerts at \~1 min

**Trade-off:** I chose Redis sorted sets because every load reads them in \~1 ms, trimming to \~200 is one command, and a lost feed is rebuilt by pull. A feed table (DynamoDB/Cassandra) also works and is better when feeds must be long or durable; I'd switch if the \~10.5 TB of RAM cost more than the latency is worth.

**In the interview:** "I precompute each feed as a Redis sorted set of the newest 200 post ids, so a feed load is one ZRANGE from the cursor plus one batch hydrate. Posting stays one write: the Posts DB change stream goes to Kafka keyed by author, and workers page the followers and ZADD and trim each feed, which is idempotent. Only users active in 30 days have a feed; a load that finds none first creates the key with a sentinel, so fan-outs during the rebuild still land, then runs the old pull over my first 500 followees. If workers fall behind, feeds are stale but still load. I chose Redis over a feed table in DynamoDB or Cassandra because loads read it in a millisecond; I'd switch if the RAM cost more than the latency is worth. Here I'd do the math: 1.5B feeds times 200 entries at 35 bytes is about 10.5 TB, about 235 shards; peak fan-out is 20k posts times 150 active followers, about 3M adds a second."

### Step 2 · DD2 Celebrities: pull, don't push

![Step 2 · DD2 Celebrities: pull, don't push](diagrams/step-2.png)

#### DD2 · 100M followers, one post

**Problem:** a post by an account with 100M followers means 100M adds: minutes of lag and a flood on every Redis shard

**Added:** hybrid fan-out: celebrities are pulled at read time, from a Post cache (Redis) owned by the Post service

- Celebrity = more than \~100k followers. Fan-out workers read the Follows DB change stream (Streams → Kafka) and apply ±1 to user.follower_count, summed per account per batch (one plain ADD, so a viral account's follows don't conflict; replays may miscount slightly). A daily job scans follower_count on the 2B user rows and publishes the \~500k celebrity ids (\~4 MB) as a file every Feed instance and worker loads. Workers skip celebrity posts
- On demotion an id stays in the file \~3 days: workers push its new posts and Feed still pulls it (merge dedups), so older posts don't drop out
- The Post service keeps each celebrity's newest \~50 post ids in a recent-posts sorted set, added right after the post is written (retried 3×; only if the set exists). Sets expire after \~10 min and are rebuilt from the author index. Rare misses (a crash between write and ZADD, or a post landing mid-rebuild) are accepted: ≤ \~10 min over the 1-min target
- Feed load also reads my followee ids: one keys-only Query on Follows DB (\~200 keys, \~5 ms). Celebrity followees' recent-posts sets are merged with my feed by score. If the page goes past a set's oldest post, that author's older posts come from the author index
- Size: \~500k × 50 × \~30 B ≈ 750 MB. Set reads: assume \~20 celebrity followees per user → up to 300k × 20 = 6M set reads/s at peak, minus in-process hits on the biggest accounts (DD3). The followee Query: \~200 keys × \~40 B ≈ 8 KB, one eventually consistent read unit, so \~300k loads/s at peak ≈ 300k read units/s, spread over follower_id partitions (one per user, no hot key). A user following 5,000 reads \~200 KB, still one Query page (DynamoDB pages at 1 MB) but \~25 read units; such users are rare

**When things fail:** a recent-posts set is lost → rebuilt on the next read

**Trade-off:** I chose a fixed \~100k threshold recomputed daily because 100k adds is < 1 s of worker time and with the \~3-day overlap a flip only shifts where posts come from. Flipping live off follower_count with hysteresis also works; I'd switch if accounts went viral within hours and their followers saw minutes of fan-out lag.

**In the interview:** "Accounts with more than about 100k followers aren't fanned out. Follower counts come from the follows change stream, and a daily job scans them and publishes the celebrity ids as a file every Feed instance and worker loads. The Post service keeps each celebrity's newest 50 post ids in a recent-posts set. At read time I query my followee ids and merge my celebrities' sets into my feed by score. On demotion an id stays in the file about 3 days, so workers push and Feed still pulls, and the merge dedups, so no posts drop out. I chose a fixed threshold recomputed daily over flipping live with hysteresis because a flip only shifts where posts come from; I'd switch if accounts went viral within hours. Here I'd do the math: 100M adds per post is minutes of lag, while 500k celebrities times 50 ids at 30 bytes is only about 750 MB, and the 8 KB followee Query is 300k read units a second at peak."

### Step 3 · DD3 Viral posts and hot keys

![Step 3 · DD3 Viral posts and hot keys](diagrams/step-3.png)

#### DD3 · Millions reading one post

**Problem:** a viral post, and every celebrity's recent-posts set, is read by a large share of feed loads (up to \~300k reads/s), but one Redis shard serves \~100k/s and one Posts DB partition far less

**Changed:** the Post cache also holds post bodies; the Post service gets an in-process cache and single-flight

- Hydration reads the Post cache first (one parallel batch of \~30 GETs, since the keys sit on different shards); misses go to Posts DB in one BatchGetItem and are written back (TTL \~3 days). \~95%+ hit rate: feeds keep showing the same recent posts. Author name and avatar come from user:{id} entries in the same batch (TTL \~1 h; on a miss the Post service reads the user row in Follows DB); the in-process cache covers hot authors
- Hot keys: each Post service instance keeps an in-process cache (a few seconds TTL, \~100k entries) of post bodies and celebrity sets, so a viral key costs each instance one Redis read every few seconds
- Single-flight: concurrent misses for the same post wait for one fetch, so a post that just went viral doesn't stampede Posts DB
- Deletes mark the post in Posts DB, then overwrite the cache entry with a deleted marker; misses write back with SET NX, so one in flight can't bring the old body back; in-process copies expire within seconds. Hydration drops posts marked deleted
- Size: \~3 days ≈ 1.5B posts × \~1 KB ≈ 1.5 TB, but sized by load: up to \~18M body and author reads/s (300k loads × 30 posts and their authors) + up to \~6M set reads/s (DD2) at \~60k/s per shard (headroom under the \~100k/s one serves) → \~300 to 400 shards (+ replicas)

**When things fail:** a Post cache shard dies → its replica takes over; misses meanwhile go to Posts DB, bounded by single-flight and the in-process cache

**Trade-off:** I chose a few-second in-process cache because it spreads one key over hundreds of servers, adds no Redis machinery, and seconds of staleness fit the 1-min target. Replicating hot keys to N Redis keys also works and is better when servers are few or memory-tight; I'd switch if per-instance hit rates dropped and one shard still ran hot.

**In the interview:** "Hydration reads the Post cache first with one parallel batch of about 30 GETs; misses go to Posts DB in one batch and are written back with a 3 day TTL; the hit rate is over 95%. For hot keys, each Post service instance keeps an in-process cache of post bodies and celebrity sets for a few seconds, and single-flight makes concurrent misses wait for one fetch, so a viral post costs each server one Redis read every few seconds. A delete marks the post in Posts DB, then overwrites the cache entry with a deleted marker; misses write back only if the key is absent, so one in flight can't bring the old body back. I chose the in-process cache over replicating hot keys to N Redis keys because it spreads one key over hundreds of servers with no new machinery; I'd switch if servers were few. Here I'd do the math: 300k loads a second times 30 posts and their authors is up to 18M reads, plus up to 6M celebrity set reads, so about 300 to 400 shards."

### Step 4 · DD4 Paging, unfollows, deletes, lost caches

![Step 4 · DD4 Paging, unfollows, deletes, lost caches](diagrams/step-4.png)

#### DD4 · Feeds that stay correct

**Problem:** pages must not skip or repeat posts as new ones arrive, unfollows and deletes must leave feeds, and a Feed cache shard can be lost

**Changed:** cursor paging with filtering, follow changes update feeds, rebuild by pull

- Cursor = (created_at, post_id) of the last post returned, or the last candidate examined if fewer than 20 survived; a page reads \~30 candidates older than it, drops deleted posts and authors not in my followee list (the per-load Query, DD2; a fan-out in flight can re-add an unfollowed author), and returns up to 20. Only an exhausted feed ends paging. A page stops at the oldest of the \~200 cached entries (celebrity sets can reach further back); from there the Feed service falls back to the Step 0 pull with the same cursor (posts strictly older than it)
- Follow changes: the same Follows change-stream consumer (DD2) also updates feeds. Unfollow removes that author's entries from my feed; follow adds the followee's newest \~20 posts, via the Post service (author index, or a celebrity's recent-posts set), repeated 10 s later to catch posts made before the GSI showed the follow; both only if my feed exists
- Delete: the post is marked deleted in Posts DB; hydration drops it, feeds aren't touched (the entry ages out)
- Lost Feed cache shard: its replica is promoted and the fan-out consumers rewind a few seconds of Kafka (adds are idempotent). If both are lost, users' feeds are rebuilt on their next load by the capped pull, rate-limited so Posts DB isn't stampeded

**When things fail:** Kafka is down → posts are still saved and readable; fan-out catches up from the change stream (DynamoDB Streams keeps 24 h)

**Trade-off:** I chose filtering at read time plus rebuild-by-pull because it is always correct whatever the cache holds, and keeps no second copy of the follow list. Keeping followee sets and feed states in Redis also works and saves the \~5 ms Query; I'd switch if Follows DB reads became a real cost at peak.

**In the interview:** "Paging uses a created_at and post_id cursor, so new posts at the top never shift a page. A page reads about 30 candidates older than the cursor, drops deleted posts and authors not in my followee list, and returns up to 20. Past the cached entries, Feed falls back to the old pull with the same cursor. The follows change stream also updates feeds: unfollow removes that author's entries, follow adds their newest 20 posts. Deletes only mark the post, and hydration drops it. If a feed shard is lost, the replica is promoted and fan-out rewinds a few seconds of Kafka; if both are lost, feeds rebuild by pull on the next load, rate-limited. I chose read-time filtering plus rebuild over keeping followee sets in Redis because it's correct whatever the cache holds; I'd switch if the Query became a real cost. Here I'd do the math: 200 cached entries at 20 a page is about 10 pages, so only deep scrolls pay for the pull."
