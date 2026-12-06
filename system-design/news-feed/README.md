# News Feed · system design, step by step

Whiteboard (Claude artifact): https://claude.ai/artifact/HGY5ggbbZ77mz73U9aqP6W · PDF: [news-feed.pdf](news-feed.pdf)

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

- POST /posts {content, media_urls} + Idempotency-Key → post_id (the Post service picks a Snowflake id, conditionally puts (user_id, key) → that id, then writes the post; a retry finds the key and writes the post if it's still missing)
- PATCH /posts/{id}, DELETE /posts/{id} (author only): bump the post's version (DD3)
- PUT /users/{id}/followers (follow), DELETE /users/{id}/followers (unfollow): both idempotent
- GET /feed?cursor=&limit=20 → [{post_id, author {id, name, avatar}, content, media_urls, created_at}], next_cursor
- cursor = an opaque (created_at, post_id) of the last post returned (or the last candidate examined, if fewer survived filtering); the next page is the posts strictly older than it, so new posts arriving at the top never shift it

**Below the line**

- POST /posts/{id}/likes, GET /posts/{id}/comments

Auth: the user's session; user_id always comes from the session, never from the request

### Entities

**Core**

- **user**: user_id, name, avatar, follower_count, is_celebrity (DD2)
- **post**: post_id (Snowflake: time-ordered 64-bit id), author_id, content, media_urls, created_at, deleted
- **follow**: (follower_id, followee_id) PK, created_at; a GSI on followee_id (kept by DynamoDB, eventually consistent) answers "who follows X"

**Used by the deep dives**

- **feed** (DD1): user_id → the newest \~200 posts pushed to that user, a sorted set: score = created_at (ms), member = post_id + author_id packed as 16 big-endian bytes (so ties at the same ms sort by post_id)
- **recent posts** (DD2): author_id → the author's newest \~50 post ids, for celebrities
- **post cache entry** (DD3): post_id → the post body, cached

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · post:** Post service writes the post to Posts DB (DynamoDB, key post_id, index (author_id, created_at)) and returns its id

**Core 2 · follow:** Follow service writes (follower_id, followee_id) to Follows DB (DynamoDB); a GSI on followee_id answers "who follows X"

**Core 3 + 4 · feed (fan-out on read):** Feed service reads who I follow, asks the Post service for each followee's newest posts (author index), merges them by (created_at, post_id) and returns the 20 newest older than the cursor. The Post service owns every read of posts

**Why start here:** the shortest path that meets the core requirements; make it clear first, then fix problems one at a time

**Problems:**

1. A feed load runs one query per followee (\~200 on average, thousands for some users) and merges them: hard to keep under 500 ms at \~300k loads/s
2. Precomputing feeds instead breaks on celebrities: one post to 100M followers is 100M writes
3. A viral post is read by every feed load at once: one hot partition and one hot cache key
4. Pages must not skip or repeat posts as new ones arrive, and unfollows and deletes must leave feeds; a cache that is lost must not lose feeds

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Precompute feeds (fan-out on write)

![Step 1 · DD1 Precompute feeds (fan-out on write)](diagrams/step-1.png)

#### DD1 · Feed load = one read

**Problem:** fan-out on read costs \~200 queries per feed load, at \~300k loads/s at peak (\~60M queries/s)

**Added:** Fan-out queue (Kafka), Fan-out workers, Feed cache (Redis)

- Posting stays a single write: the post lands in Posts DB, and its change stream (DynamoDB Streams → Kafka, keyed by author_id; only INSERT events are fanned out) carries it to the fan-out workers; posting never waits on fan-out
- A splitter pages through the author's followers on the GSI (keys only) and puts each page of 1,000 follower ids into its own task on a topic keyed by page, so a big author fans out over many workers. Each task, in one pipeline, adds the post to each feed: a sorted set, score = created_at (ms), member = packed (post_id, author_id). A Lua call adds and trims to the newest \~200, only if the user's marker feedmeta:{u} (same slot as feed:{u}) says ready or building, copying the marker's remaining TTL onto the feed
- Idempotent and order-free: a repeated add is a no-op and a late one lands in place by score
- Feed load = one ZRANGE … BYSCORE REV from the cursor's score (inclusive, dropping members at or above the cursor, so same-ms ties aren't skipped or repeated) for \~30 entries (\~1 ms), then hydrate them through the Post service (one BatchGetItem; author names from a profile cache, not drawn): \~10–30 ms
- Only users active in the last 30 days have a feed: feed and marker expire after 30 days without a load (each load refreshes the TTL), and fan-out skips users with no marker, so it never looks up who is active. A returning user's first load sets the marker to building (so pushes start landing at once), runs a capped Step 0 pull (newest posts of ≤ \~500 followees, a few hundred ms), adds them into the feed (never replacing it), then sets it to ready. A load that finds a marker stuck at building (a crashed rebuild) reruns the pull
- Size: \~1.5B active feeds × 200 × \~30 B (16 B member + score, kept as compact listpacks by raising zset-max-listpack-entries to 256) ≈ 9 TB → \~200 Redis shards of 64 GB at \~70% (+ replicas). Fan-out at peak: \~20k posts/s × \~150 active followers ≈ 3M adds/s, \~15k per shard

**Why Redis, not a feed table:** every load reads it, in \~1 ms; it can be rebuilt (DD4), so losing it loses no data

**Alternative rejected:** fan-out on write for everyone: a celebrity post becomes 100M+ adds and minutes of lag (DD2)

**When things fail:** workers fall behind → feeds are stale but load; Kafka consumer lag is alerted at \~1 min, the freshness target

### Step 2 · DD2 Celebrities: pull, don't push

![Step 2 · DD2 Celebrities: pull, don't push](diagrams/step-2.png)

#### DD2 · 100M followers, one post

**Problem:** a post by an account with 100M followers would mean 100M adds (minutes of lag, a flood on every Redis shard), and celebrities post often

**Added:** hybrid fan-out: celebrities are pulled at read time, from a Post cache (Redis) owned by the Post service

- An account with more than \~100k followers is a celebrity. follower_count is updated in batches by the fan-out workers from the Follows DB change stream (DynamoDB Streams, read directly), and the flag flips with a \~10% band so it doesn't flap. Fan-out workers skip celebrity posts
- Each celebrity's newest \~50 posts are kept in a recent-posts sorted set in the Post cache, which the Post service adds to right after it writes the post, in every replica copy (DD3), adding only if the set exists (Lua), so a missing set never comes back holding one post. A missing set is rebuilt from the author index with a \~1 min TTL, so a post the index lagged on reappears soon. One write per post, not 100M; members are packed like the feed's
- The set of celebrity ids (\~500k, \~4 MB) is held in memory by every Feed service instance, refreshed every \~30 s from a Redis set the fan-out workers update when they flip a flag. Each active user also has a followee set follows:{u} in the Feed cache (same slot and TTL as the feed; \~8 B per id, \~2.4 TB more → \~280 shards). While the marker says building, the follow-change worker (DD4) appends changes to pending:{u} instead; the rebuild's Lua replaces the set from its strongly consistent read, then replays pending:{u} in order (a change already in the read replays harmlessly). Otherwise the worker edits the set directly, only while the marker exists. A load never queries Follows DB. Feed load = my feed + the recent-posts sets of my followees that are in the celebrity set (returned by the Post service, mostly from its in-process cache, DD3), merged by score; a cursor older than a full set's oldest post reads that celebrity's older posts from the author index, so none are skipped. \~2 ms for 50 celebrities
- Becoming a celebrity needs no per-follower work: the next load sees the id in the set; posts already pushed stay in feeds and duplicates merge away. Dropping below the band: the worker that flips the flag hands the splitter (DD1) a job that pushes the author's last \~20 posts into followers' feeds, then new posts fan out again
- Size: \~500k celebrities × 50 × \~30 B ≈ 750 MB: small, so it is replicated widely (DD3)

**Why \~100k:** 100k adds ≈ 100 pipelines, < 1 s of worker time; above it the pull wins, and the few celebrities' sets stay hot in cache

**When things fail:** the Post cache loses a recent-posts set → the Post service rebuilds it from Posts DB (one query) on the next read

### Step 3 · DD3 Viral posts and hot keys

![Step 3 · DD3 Viral posts and hot keys](diagrams/step-3.png)

#### DD3 · Millions reading one post

**Problem:** a viral post, and every celebrity's recent-posts set, is read by a large share of all feed loads (up to \~300k reads/s at peak), but one Redis shard serves \~100k/s and one Posts DB partition far less

**Changed:** the Post cache (sharded by post_id) also holds post bodies in front of Posts DB; the Post service gets hot-key handling

- Hydration reads the Post cache first (one MGET of \~30 ids, keys grouped by shard); misses go to Posts DB in one BatchGetItem and are written back (TTL \~3 days). \~95%+ hit rate, because feeds keep showing the same recent posts
- Hot keys: each Post service instance keeps a small in-process cache (a few seconds TTL, \~100k entries) of what it reads most, and very hot keys (viral posts, celebrity sets) are copied to N replica keys (post:<id>#0 … #N-1, with no shared hash tag so they land on different shards), each read picking one at random. Celebrity sets are also kept in-process for 2–5 s, well within the 1-min freshness target. A per-instance counter spots the hot set
- Request coalescing: concurrent misses for the same post wait for one fetch from Posts DB (single-flight), so a post that just went viral doesn't stampede the database
- Edits and deletes bump the post's version in Posts DB and overwrite the key and all N replica keys with a {version} tombstone (TTL \~1 min) instead of deleting them. A write-back stores {version, body} and is skipped if the cache already holds a newer version (Lua compare), so a slow miss can't put back the old body; in-process copies expire within seconds, so a deleted post is gone within \~10 s
- Size: \~3 days of posts ≈ 1.5B × \~1 KB ≈ 1.5 TB, but sized by load, not memory: \~300k loads/s × \~30 ids ≈ 9M key reads/s → \~150 shards (+ replicas)

**Why in-process + replicated keys:** they spread one key's reads over hundreds of servers; Posts DB stays the source of truth

**When things fail:** a Post cache shard dies → its replica takes over; meanwhile misses fall to Posts DB, and single-flight plus the in-process cache keep that load bounded

### Step 4 · DD4 Paging, unfollows, deletes, lost caches

![Step 4 · DD4 Paging, unfollows, deletes, lost caches](diagrams/step-4.png)

#### DD4 · Feeds that stay correct

**Problem:** pages must not skip or repeat posts as new ones arrive, unfollows and deletes must leave feeds, and the Feed cache is a cache: a shard can be lost

**Changed:** cursor paging with filtering, follow-change events, rebuild by pull

- Cursor = (created_at, post_id) of the last post examined; a page reads \~30 candidates older than it, drops deleted posts and authors I no longer follow, and returns up to 20. next_cursor is the 20th returned post (or the last candidate if fewer survive), so nothing is skipped and filtering never ends the feed early: only an exhausted feed is the end. Past the \~200 cached entries, the Feed service falls back to the Step 0 pull for older posts (few users scroll that far)
- Follow changes come from the Follows DB change stream the workers already read for follower counts (DD2). DynamoDB Streams keeps changes to one item in order, so a follow, unfollow and re-follow of the same pair apply in order. The worker keeps my followee set in step. Unfollow: it removes that author's members from my feed. New follow: it adds the followee's newest \~20 posts
- Every page is still checked: its authors are checked against my followee set (DD2), because a fan-out already in flight can re-add an unfollowed author's post; the worker's removal just keeps the feed tidy
- Delete: the post is marked deleted in Posts DB; hydration drops it, and feeds are not touched (the entry ages out of the \~200)
- Lost Feed cache shard: its replica is promoted first; replication is asynchronous, so the fan-out consumers then rewind a few seconds of Kafka (adds are idempotent) to restore any acknowledged adds the failover lost. If both are lost, its users' feeds are rebuilt on their next load by a capped pull (the newest posts of \~500 followees, in parallel), rate-limited so returning users don't stampede Posts DB; over the limit they briefly get a pull of fewer followees, with the marker left at partial (treated like building for pushes) so the next load reruns the pull

**Why not exact consistency:** the requirement allows \~1 min; a feed that loads is worth more than one that is perfectly current

**When things fail:** Kafka is down → posts are still saved and readable; fan-out catches up from the change stream when it returns (DynamoDB Streams keeps 24 h)
