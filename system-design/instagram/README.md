# Instagram · system design, step by step

**Company tags:** `Amazon` `DoorDash` `Mark43`

PDF: [instagram.pdf](instagram.pdf)

> Part 2 · Design: push post ids into each active follower's Redis feed, but pull celebrities' posts at read time; phones upload in presigned parts straight to S3, workers make photo sizes and HLS video, and a post is published only when its media is ready; media is served from a CDN by immutable URLs

Fan-out and celebrities are covered in more depth in [News Feed](../news-feed/README.md), and resumable uploads with dedup in [Image Sharing with Deduplication](../image-sharing-dedup/README.md). This design stands alone and focuses on what Instagram adds: large photos and videos, and a post that can only go out once its media is viewable.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. Users can create a post with one or more photos or videos and a caption
2. Users can follow and unfollow other users (one-way, no approval)
3. Users see a feed of posts from the accounts they follow, newest first, and can scroll it

Below the line: likes and comments, stories, reels ranking, search, DMs, private accounts, ads

### Non-functional requirements

- **Low latency:** a feed page in < 500 ms (p99); an image on screen as soon as its post scrolls into view; a video starts in < 1 s
- **Available over consistent:** a new photo post reaches followers' feeds within \~1 min (a video once it is processed, a few minutes); feeds load even when fan-out is behind
- **Durable media:** once the app shows "posted", the photo or video is never lost
- **Large, flaky uploads:** photos up to 8 MB, videos up to 4 GB, resumable on mobile networks
- **Scale (assumed):** 500M daily users; 100M posts/day ≈ 1.2k/s (\~3.5k/s peak), 90% photos (\~2 MB) and 10% videos (\~30 s, \~30 MB) → 90M × 2 MB + 10M × 30 MB = 480 TB/day uploaded ≈ 5.6 GB/s; 10 feed loads per user per day = 5B/day ≈ 58k/s (\~150k/s peak); \~200 followees each; \~100 media views per user per day = 50B/day ≈ 580k/s

### API

**Core**

- POST /media {type, size_bytes} → media_id, part_size, part_urls (first 100) · POST /media/{id}/parts?from= → more part URLs and the parts already uploaded · POST /media/{id}/complete {parts [{n, etag}]} → status
- POST /posts {caption, media_ids} + Idempotency-Key → post_id, status (pending or published)
- PUT /users/{id}/followers (follow) · DELETE /users/{id}/followers (unfollow): both idempotent
- GET /feed?cursor=&limit=20 → [{post_id, author {id, name, avatar}, caption, media [{type, w, h, blurhash, variant URLs or HLS URL}], published_at}], next_cursor

**Below the line**

- DELETE /posts/{id} · likes · comments

Auth: the user's session; user_id always comes from the session, never from the request

### Entities

**Core**

- **post** (Main DB): post_id (Snowflake, time-ordered), author_id, caption, media_ids, status (pending / published / failed), created_at, published_at; index (author_id, published_at), only published posts appear in it; sparse index (hash(post_id) mod 20, created_at) set only while pending, so a sweep reads only stuck posts and no key is hot
- **media** (Main DB): media_id (random 128-bit), owner_id, post_id, type, status (uploading / processing / ready / failed), upload_id, size, variants, w, h, blurhash, heartbeat_at; sparse index (hash(media_id) mod 20, heartbeat_at) set only while processing, so a sweep reads only stuck media
- **follow** (Main DB): (follower_id, followee_id) PK, created_at; GSI on followee_id answers "who follows X"
- **user** (Main DB): user_id, name, avatar, follower_count

**Used by the deep dives**

- **feed** (DD1, Redis): feed:{user_id} sorted set, score = published_at (ms), member = post_id|author_id, newest 200
- **post body** (DD1, Redis): post:{id}, user:{id} → cached post and author (TTL 3 days / 1 h)
- **celebrity recent posts** (DD2, Redis): celeb:{author_id} → newest 50 post ids
- **idempotency** (DD3, Main DB): (user_id, Idempotency-Key) → post_id, TTL 24 h
- **media job** (DD3, SQS): media_id, type, attempt

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · post:** the app sends the photo or video and caption in one request; Post service writes the bytes to S3 and the post and media rows to Main DB (DynamoDB: one table each for posts, media, follows and users), published at once

**Core 2 · follow:** Post service also handles follows: it writes (follower_id, followee_id) to the follows table in Main DB; a GSI on followee_id answers "who follows X"

**Core 3 · feed (pull):** Feed service reads my followees, queries each one's newest posts on the author index, merges them by (published_at, post_id) and returns 20 older than the cursor; the app loads media straight from S3

**Why start here:** the shortest path that covers the core flows, with one write service, one read service and one database; make it clear first, then fix problems one at a time

**Problems:**

1. A feed load runs \~200 queries and a merge; at 150k loads/s that is \~30M queries/s and too slow for 500 ms
2. Precomputing feeds instead breaks on celebrities: one post to 100M followers is 100M writes, and millions of loads read the same posts
3. 5.6 GB/s of uploads pass through our servers; a 4 GB video on a phone fails halfway and starts over; raw originals are too heavy to show, and a post can go out before its video plays
4. 580k media views/s, worldwide, from one S3 region: slow for far users and costly

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Precompute feeds (fan-out on write)

![Step 1 · DD1 Precompute feeds (fan-out on write)](diagrams/step-1.png)

#### DD1 · Feed load = one read

**Problem:** pulling \~200 followees per load is \~30M queries/s at peak, and heavy followers wait seconds

**Added:** Fan-out workers; one Redis cluster (Cache) holding each active user's feed and the post bodies

- **Push on publish:** when a post becomes published, the posts table's change stream (DynamoDB Streams) hands it to a Fan-out worker; posting never waits. The worker pages the author's followers from the GSI (1 MB pages, \~25k ids each) and pipelines one Lua call per follower: if feed:{u} exists, ZADD (score = published_at ms, member = post_id|author_id) and trim to 200. Re-running it changes nothing, so stream retries are safe
- **Feed load:** ZREVRANGEBYSCORE feed:{me} from the cursor, LIMIT 20 (\~1 ms), then one pipelined batch of GETs for the 20 post bodies and authors (keys sit on different shards, so not one MGET; \~2 ms); misses read Main DB in one BatchGetItem and are written back. Media URLs are built from media ids (DD4), so there is no extra lookup
- **Only active users:** a feed exists for users active in 7 days (its TTL is renewed on each load). A load that finds none first creates the key with a sentinel (score 0, skipped on read), so fan-outs during the rebuild land, then runs the Step 0 pull over the first 500 followees and ZADDs the result (a few hundred ms). The sentinel says "building since t" until the rebuild finishes and marks it built; a load that finds one building for over \~10 s runs the rebuild again, so a crash can't leave the feed half empty
- **Follows:** the same workers read the follows table's change stream: follow adds the followee's newest 20 posts to my feed; unfollow removes members with that author_id (a Lua scan of ≤ 200 entries)
- **Paging:** cursor = (published_at, post_id) of the last post; the next page is strictly older, so new posts at the top never shift it; past 200 entries Feed falls back to the pull with the same cursor.

**Size:** 700M users active in 7 days (assumed) × 200 entries × \~35 B (zset-max-listpack-entries = 256, so each 200-entry feed stays in the compact encoding) ≈ 4.9 TB, plus ≤ 150 GB of post bodies (300M posts in 3 days × \~0.5 KB) → \~110 shards of 64 GB at 70% fill (+ replicas). Fan-out at peak: 3.5k posts/s × \~200 followers × \~70% with a feed ≈ 500k ZADDs/s, \~5k per shard. Hydration: 150k loads/s × 20 = 3M body reads/s, 95% hit → \~150k/s to Main DB

**When things fail:** workers fall behind → feeds are stale but load; alert at 1 min of stream lag (Streams keep 24 h). A Redis primary dies → its replica is promoted; fan-outs in the last \~1 s of replication lag may be missing from those feeds, which we accept (available over consistent); both copies lost → those users rebuild by pull on their next load, rate-limited

**Trade-off:** I chose Redis sorted sets because a load is one 1 ms read, trimming is one command, and a lost feed rebuilds by pull. A feed table in DynamoDB also works and is better when feeds must be long or durable; I'd switch if 4.9 TB of RAM cost more than the latency is worth.

**In the interview:** "Pulling 200 followees per load won't hold at 150k loads a second, so I precompute each active user's feed as a Redis sorted set of the newest 200 post ids, scored by publish time. Posting stays one write: the posts change stream hands each published post to fan-out workers, which page the author's followers and ZADD and trim each feed. That is idempotent, so stream retries are safe. A feed load is one ZREVRANGEBYSCORE from the cursor plus one pipelined batch of GETs for the post bodies from the same Redis, a few milliseconds. Only users active in 7 days have a feed; a returning user's first load creates the key, then rebuilds it with the old pull over 500 followees. Unfollow removes that author's entries. I chose Redis over a DynamoDB feed table for 1 ms reads; I'd switch if RAM cost mattered more. Here I'd do the math: 3.5k posts a second times 200 followers, 70% with a feed, is about 500k ZADDs a second; 700M feeds of 200 entries at 35 bytes is about 4.9 TB, about 110 shards."

### Step 2 · DD2 Celebrities: pull, don't push

![Step 2 · DD2 Celebrities: pull, don't push](diagrams/step-2.png)

#### DD2 · 100M followers, one post

**Problem:** a post by an account with 100M followers is 100M ZADDs, minutes of lag on every shard; and millions of feed loads read that account's posts at the same moment

**Changed:** hybrid fan-out: Fan-out workers skip accounts over 100k followers and keep their newest posts in a short list; Feed service merges those lists at read time, behind a 5 s in-process cache

- **Who is a celebrity:** Fan-out workers apply ±1 to user.follower_count from the follows change stream, summed per account per batch, so a viral account is one write per batch, not a hot item. A daily job publishes accounts that have reached 100k followers (\~500k ids, \~4 MB) as a file every worker and Feed instance loads. An id never leaves the file once added, so there is no demotion case; a smaller account in it is still cheap to pull
- **Push stops at the threshold:** for a celebrity's post the worker does one ZADD to celeb:{author} (newest 50) instead of the fan-out; a missing list is rebuilt from the author index
- **Read:** Feed runs one keys-only Query for my followee ids (\~200, \~5 ms), keeps the celebrities (assume \~10), reads their lists, merges them with my feed by (published_at, post_id) and returns the 20 newest older than the cursor; if the page goes past a list's oldest post, that author's older posts come from the author index. The same followee list drops entries of an author I just unfollowed that a fan-out in flight re-added
- **Hot keys:** each Feed instance keeps celebrity lists and post bodies in process for 5 s, with single-flight on a miss; a celebrity read by 10% of loads (15k/s) costs each of \~1,000 instances one Redis read per 5 s, \~200/s in all

**Size:** lists: 500k × 50 × \~30 B ≈ 750 MB. 150k loads/s × \~10 lists = 1.5M list reads/s before the in-process cache. The followee Query is \~150k reads/s, spread over follower_id partitions; a 100k-follower post is \~100k ZADDs, under a second of worker time

**When things fail:** a celebrity list is lost → rebuilt from the author index on the next read, once thanks to single-flight; the daily file fails to build → instances keep yesterday's; a post in flight during a promotion is either pushed or in the list, and the merge dedups

**Trade-off:** I chose a fixed 100k threshold, recomputed daily, because 100k ZADDs take under a second and ids never leave the file, so only promotion needs the dedup. Pulling everyone is simpler but costs \~200 reads per load; I'd flip live on follower_count with hysteresis if accounts went viral within hours and their followers saw minutes of lag.

**In the interview:** "Accounts with more than 100k followers aren't fanned out. Workers keep follower counts from the follows change stream, summed per batch, and a daily job publishes the celebrity ids as a 4 MB file; an id never leaves it. For a celebrity's post the worker does one ZADD into that account's list of its newest 50 posts. At read time Feed queries my followee ids, picks out the celebrities, reads their lists and merges them with my feed by publish time; the same list drops an author I just unfollowed. I picked 100k because one post is then at most 100k ZADDs, under a second of worker time; pulling everyone would cost about 200 reads per load. Hot lists and posts sit in each Feed instance's memory for 5 seconds with single-flight, so a celebrity costs each instance one Redis read per 5 seconds. Here I'd do the math: one post to 100M followers would be 100M ZADDs; instead 150k loads a second times about 10 celebrities is 1.5M list reads, mostly served in process, and the lists are about 750 MB."

### Step 3 · DD3 Large uploads: presigned parts, then processing

![Step 3 · DD3 Large uploads: presigned parts, then processing](diagrams/step-3.png)

#### DD3 · 4 GB from a phone, and no post before its media plays

**Problem:** 480 TB/day (\~5.6 GB/s) of originals pass through Post service; a 4 GB video on a flaky network fails and restarts; 12 MP photos and 4K video are too heavy for a feed; a post must not reach feeds before its media is viewable

**Changed:** phones upload parts straight to S3 with presigned URLs; Post service only signs and tracks; a job queue (SQS) feeds Media workers that make the variants; a post is published only when all its media is ready

- **Create:** POST /media checks type and declared size (≤ 8 MB photo, ≤ 4 GB video), writes media (uploading), starts a multipart upload at staging/{media_id}, and returns part URLs: 8 MB parts, 1 h expiry, each signed for that key and part number; the app sends each part's checksum header and S3 rejects a corrupt part. A 4 GB video is 512 parts; the app sends 4 at a time and retries only failed parts; after a crash it calls /parts, which lists what S3 already has, and resumes
- **Complete:** Post service calls CompleteMultipartUpload (if a retry gets NoSuchUpload, a HEAD that finds the object counts as done). If the object exceeds the limit, it deletes it and marks the media failed; else it sets media uploading → processing with heartbeat_at = now (conditional) and sends a job to the photo or video queue. A repeat /complete that finds the media already processing re-sends the job (fixed output keys make a duplicate harmless). Abandoned uploads: an S3 lifecycle rule aborts them after 24 h and the row expires by TTL
- **Process:** a Media worker decodes the original in a sandbox (anything that isn't really an image or video fails), strips EXIF location, and writes photos as 640 and 1080 px wide WebP plus a blurhash; videos as HLS, 4 renditions 360p–1080p in 2 s segments, plus a poster frame. Outputs go to fixed keys m/{media_id}/…, so a retry overwrites; then media → ready with its variant list. While it works, the worker extends the message's visibility and updates heartbeat_at
- **Publish:** POST /posts first puts (user_id, Idempotency-Key) → a new post_id conditionally, so a retry gets the same post and redoes the steps with that id: put the post if absent, attach media not attached yet, run the ready check; it writes the post (pending), attaches each media (conditional: owner = me, post_id unset), then reads their status: all ready → pending → published. A Media worker that marks media ready, or finds it already ready on a redelivery, reads media.post_id and runs the same check. Both use strongly consistent reads, so at least one of them sees everything ready; the conditional update publishes once, and that pending → published change is what DD1 fans out. Photos publish in \~1–2 s; the author sees "processing" meanwhile. A sweeper loop in Post service re-runs the publish check on pending posts each minute, re-queues media in processing whose heartbeat_at is over 10 min old (setting it to now), and fails a post only after 1 h

**Size:** 5.6 GB/s (\~45 Gbps) no longer crosses our servers; Post service handles \~1.2k creates and completes/s. Video: 10M/day × 30 s × \~5 core-s per video-second (assumed, 4 renditions) = 1.5B core-s/day ≈ 17k cores on average; photos: 90M × \~0.3 core-s ≈ 310 cores. Storage: 480 TB originals + 40 TB photo variants (90M × \~0.45 MB) + \~300 TB video ladders ≈ 820 TB/day ≈ 300 PB/year; originals move to a cold tier after 30 days

**When things fail:** the phone drops → it resumes from the last part; a worker dies → SQS redelivers after the visibility timeout and the same keys are overwritten; 3 failures → dead-letter queue, media and post failed, the author notified; a video backlog never delays photos, which have their own queue

**Trade-off:** I chose presigned multipart to S3 because our servers never carry the bytes and S3 gives resume per part. I added SQS rather than reuse the change stream because jobs run seconds to minutes and need retry per message; a stream shard would wait behind one long video. A custom upload service (tus) is better when bytes must be inspected mid-stream; I'd add one then.

**In the interview:** "Uploads never pass through our servers. POST /media checks the type and size and returns presigned URLs for 8 MB parts, with the app sending a checksum per part, so a 4 GB video is 512 parts and a dropped connection resumes from the last part. On complete, Post service finishes the multipart upload, checks the total, and queues a job. A media worker decodes the file in a sandbox, strips location data, and writes two photo widths, or HLS video in 2-second segments at four bitrates, to fixed keys, so a retry just overwrites. The post is published only when all its media is ready: post creation and the worker both check after writing, so one of them always sees it, a conditional update publishes once, and a sweeper re-runs the check and re-queues stuck jobs. I use SQS, not the change stream, because a long video would block a stream shard. Here I'd do the math: 480 TB a day is 5.6 GB a second we don't proxy, and 10M videos of 30 seconds at about 5 core-seconds each is about 17k cores."

### Step 4 · DD4 Media delivery: CDN, right-sized variants, prefetch

![Step 4 · DD4 Media delivery: CDN, right-sized variants, prefetch](diagrams/step-4.png)

#### DD4 · Images that appear as you scroll

**Problem:** 580k media views/s on average (\~1.5M at peak), worldwide; from one S3 region a far user waits 200+ ms per image, and S3 GETs at that rate cost a lot

**Changed:** a CDN with an origin shield in front of S3; immutable media URLs; Feed returns each item's variant list and blurhash; the app picks a size and prefetches

- **Immutable URLs:** cdn/m/{media_id}/{variant}; the bytes at a key never change (an edit is a new media_id), so Cache-Control is public, 1 year, immutable, and nothing needs invalidating (delete is below the line). media_id is random 128-bit, so URLs can't be guessed
- **Right size:** each feed item carries w, h, blurhash and the variants; the app picks 640 or 1080 by screen and network. The blurhash paints at once and the layout doesn't jump when the image arrives
- **Video:** HLS with 2 s segments; the player starts at 360p for a fast first frame and steps up; the poster image shows first
- **Prefetch:** while scrolling, the app fetches the images of the next \~5 posts and the first segment of upcoming videos, and requests the next feed page when 5 posts remain
- **Origin shield:** one regional cache tier between the edge PoPs and S3, so a new celebrity post missed by hundreds of PoPs is one S3 GET per region; S3 replicates to a second region, set as the failover origin

**Size:** 580k views/s × \~520 KB (80% photos at 150 KB, 20% videos at \~2 MB watched) ≈ 300 GB/s ≈ 2.4 Tbps on average; at a 95% hit rate (assumed) the origin sees \~29k requests/s and \~15 GB/s, less with the shield

**When things fail:** a PoP fails → DNS or anycast sends users to the next PoP; the S3 region fails → the CDN fails over to the replica; a variant is missing → the app falls back to the next size

**Trade-off:** I chose a CDN with two precomputed sizes because cost is predictable and few sizes cache well. Resizing on the fly at the edge is better when there are many sizes or format tests (AVIF for some devices); I'd switch if we needed more than \~10 variants.

**In the interview:** "Media never comes from our servers. Every variant lives at an immutable URL keyed by a random media id, so the CDN caches it for a year and nothing needs an invalidation. Each feed item carries width, height, a blurhash and the variant list; the app paints the blurhash at once and picks 640 or 1080 pixels for its screen and network. Video is HLS with 2-second segments, starting at 360p so the first frame shows fast. While you scroll, the app prefetches the next five posts' images and the first segment of upcoming videos. An origin shield sits between the edges and S3, so a new celebrity post becomes one S3 read per region, and S3 replicates to a second region as the failover origin. I chose two precomputed sizes over resizing at the edge because they cache well; I'd switch past about ten variants. Here I'd do the math: 580k views a second at about 520 KB is 300 GB a second, 2.4 terabits; at 95% hits the origin still sees about 29k requests a second."
