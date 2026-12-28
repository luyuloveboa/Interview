# Strava (fitness tracking) · system design, step by step

PDF: [strava.pdf](strava.pdf)

> Part 2 · Design: the phone records offline into SQLite and computes live stats itself; when you stop it uploads one compressed track file to S3 through an idempotent create, presigned PUT and complete; the server keeps the raw file and a small summary row with a simplified route; live sharing sends a batch every 15 s to Redis, which friends poll; the feed is fan-out on write into Redis lists, with athletes over 10k followers merged in at read time

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. Athletes should be able to start, pause, resume and stop recording a run or ride, and see live stats (time, distance, pace, route on a map) while recording, even with no signal
2. Athletes should be able to save the activity when done and view its details (map, splits, pace and elevation charts)
3. Athletes should be able to share their live location during an activity with chosen friends
4. Athletes should see a feed of the activities of people they follow, newest first

Below the line: leaderboards and segments, kudos and comments, watch and sensor imports (a watch file takes the same upload path), training analytics, search

### Non-functional requirements

- **Offline-first:** recording and live stats never depend on the network; a recorded point is never lost once the phone has stored it, and the activity uploads when signal returns
- **Durable:** once the server acknowledges an upload, the activity is never lost; a retried upload never creates a second activity
- **Low latency:** live stats refresh every 1 s on the device; activity details < 500 ms; feed < 300 ms; a friend sees a shared location ≤ \~30 s old (15 s batch + 15 s poll)
- **Availability over consistency:** 99.9%+; the feed may be a few seconds stale, a lost live-location batch is fine
- **Scale (assumed):** 100M daily active users; 50M activities/day (\~580/s average, \~3k/s peak uploads), \~1 h each → \~2M recording at once on average, \~10M at the weekend-morning peak; GPS every 1 s → 3,600 points per activity; 10% of recordings share live; \~100 followers on average; 5 feed loads per user per day → 500M/day (\~6k/s average, \~30k/s peak)

### API

**Core**

- Start, pause, resume and stop are local to the phone: no API call
- POST /activities {client_activity_id, type, start_time, sha256, bytes} → {activity_id, upload_url} (same client_activity_id → same activity)
- PUT upload_url (straight to S3) → the compressed track file
- POST /activities/{id}/complete → {status, summary} · GET /activities/{id} → summary, splits, polyline, streams_url
- POST /live {client_activity_id, viewer_ids, share_token?} → share_token (re-posting with the existing token re-creates the share) · POST /live/{client_activity_id}/points {points [{seq, ts, lat, lng}], end?} · GET /live/{client_activity_id}?since_seq= → points, last_ts (keyed by the UUID made at start: activity_id exists only after stop)
- GET /feed?cursor= → activity cards (athlete, totals, polyline) · POST /follows/{athlete_id} · DELETE /follows/{athlete_id} (both idempotent)

**Below the line**

- DELETE /activities/{id} · visibility settings (every activity goes to followers) · kudos and comments

Auth: OAuth tokens; a live viewer must be on the viewer list or hold the share token

### Entities

**Core**

- **recording** (on the phone, SQLite): activity (client_activity_id, type, state; if shared live: viewer_ids, share_token, last acknowledged seq), point (seq, ts, lat, lng, alt, accuracy), event (pause / resume, ts), upload_queue (client_activity_id, step, attempts)
- **activity** (Activity DB): activity_id PK, athlete_id, client_activity_id (unique per athlete), type, start_time, elapsed, moving_time, distance, elev_gain, splits, polyline, athlete_name and avatar (copied at complete; a rename isn't back-filled), status, fanout_status, created_at
- **athlete** (Activity DB): athlete_id, name, avatar, follower_count
- **follow** (Activity DB): (follower_id, followee_id), stored twice: once on each athlete's shard

**Used by the deep dives**

- **track files** (DD1–DD2, S3): tracks/{activity_id}/raw (immutable) and tracks/{activity_id}/streams (derived, for charts)
- **live trail** (DD3, Redis): live:{client_activity_id} sorted set, seq → point; live_meta:{client_activity_id} → owner (the athlete from the token), viewers, share_token, last_ts
- **feed** (DD4, Redis): feed:{athlete_id} sorted set, score start_time, member activity_id|author_id (latest 100, 7-day TTL renewed on each read); recent:{athlete_id} (latest 20 activity ids of an athlete over 10k followers); big_follows:{athlete_id} (the big accounts this athlete follows)

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · record:** start, pause and stop are API calls; the app sends each GPS point every second; Activity service inserts it into a points table and returns the running totals the app shows

**Core 2 · details:** at stop Activity service sums the points into the activity row; the details page reads the row and all its points

**Core 3 · live:** a friend polls Activity service for the newest points of the activity

**Core 4 · feed:** Feed service queries the latest activities WHERE athlete_id IN (the people I follow) ORDER BY start_time

**Why start here:** the shortest path that covers all four; make it clear first, then fix problems one at a time

**Problems:**

1. No signal on a trail: no stats and lost points; 10M phones × 1 point/s = 10M writes/s; a retried stop can create a second activity
2. One row per point: 50M × 3,600 = 180B rows a day; a details page reads 3,600 rows
3. Live viewers poll the same table the recorders write every second, and anyone with the id can watch
4. Each feed load scans \~100 followees spread over every shard, 30k times a second at peak

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Offline-first recording, reliable upload

![Step 1 · DD1 Offline-first recording, reliable upload](diagrams/step-1.png)

#### DD1 · Record with no signal, upload exactly once

**Problem:** runs and rides go where there is no signal; the phone may be killed or run out of battery mid-run; an upload can fail halfway and be retried many times

**Changed:** the phone is the system of record while recording; it uploads one file when you stop, through an idempotent create, a direct PUT to S3 and a complete

- **Record locally:** GPS needs no cell signal. A foreground service (Android) or background location mode (iOS) samples every 1 s and commits each point to SQLite with a seq; pause and resume are rows too, so an app kill loses at most the current second and the app reopens on the open recording
- **Stats on the device:** drop points with accuracy worse than \~20 m and impossible jumps; distance = sum of distances between kept points; pace over the last 30 s; moving time skips paused spans and auto-pause (speed < 0.5 m/s for 5 s). The route is a line drawn from local points over map tiles the app cached for the area (blank tiles if none)
- **Upload queue:** at stop the app compresses the points (delta + varint + gzip, \~30 KB) into a file, computes sha256 and adds a job to upload_queue; a background job (WorkManager / BGTaskScheduler) runs it whenever there is network, with backoff
- **Create:** POST /activities with client_activity_id (a UUID made at start); INSERT … ON CONFLICT (athlete_id, client_activity_id) DO NOTHING returns the same activity_id and a fresh presigned PUT URL (15 min) for tracks/{activity_id}/raw, signed with the file's sha256 so S3 rejects any other bytes
- **PUT, then complete:** the app PUTs the file straight to S3, so file bytes never pass our servers; a repeat PUT writes the same bytes to the same key. complete reads the file, computes the totals with the same library the app uses, writes the row and returns the summary; status already processed → returns it
- **Delete locally last:** the app keeps its copy until complete returns processed, so a crash at any step only repeats steps. Only an activity shared live still sends points while recording (DD3 moves that off the database)

**Size:** server traffic drops from 10M point writes/s to \~3k uploads/s at peak × 30 KB ≈ 90 MB/s into S3, and \~3k create plus \~3k complete calls/s; a 24 h ultra is 86k points ≈ 700 KB, still one PUT

**When things fail:** no network → the job waits, the activity shows "waiting to upload"; the PUT URL expired → create again, same activity, new URL; corrupt bytes → S3 rejects the PUT on the signed sha256 and the job retries; the phone dies before upload → the points are in SQLite, the job runs on next launch; a create never completed → a weekly sweep deletes pending rows older than 7 days

**Trade-off:** I chose device-first recording with one upload at the end because it works with no signal, saves battery and turns 10M writes/s into 3k uploads/s. Streaming every point is better when the server must act during the activity (race tracking, live coaching); I'd stream only those, as DD3 does.

**In the interview:** "Recording never touches the network. GPS works without signal, so the app samples every second and commits each point and each pause to SQLite; if the app is killed, it reopens on the open recording. Stats are computed on the phone and the route is drawn over cached tiles. At stop the app compresses the points into one file of about 30 KB and queues an upload job that runs whenever there's network. The job creates the activity with a client-made UUID, so a retry gets the same activity_id, PUTs the file straight to S3 on a URL signed with its sha256, so S3 rejects bad bytes, then calls complete, which computes totals with the same library and is idempotent. The phone deletes its copy only after the server says processed, so a crash only repeats steps. Streaming every point is better for race tracking, so I stream only live shares. Here I'd do the math: 10M recording at peak would be 10M writes a second if streamed; instead it's about 3k uploads a second of 30 KB, about 90 MB a second."

### Step 2 · DD2 GPS volume: raw file in S3, summary row

![Step 2 · DD2 GPS volume: raw file in S3, summary row](diagrams/step-2.png)

#### DD2 · Store 180B points a day cheaply, show details fast

**Problem:** 50M activities × 3,600 points is 180B points a day; the details page, the feed card and future reprocessing need different shapes of the same data

**Changed:** each activity is three things: the raw file (immutable), a small summary row with a simplified route, and a derived streams file; Activity DB is sharded by athlete_id

- **Raw file in S3:** the uploaded file as-is, the source of truth; a new algorithm (better elevation, new splits) is a batch job that rereads it. After 30 days it moves to infrequent-access storage by a lifecycle rule
- **Summary row:** totals, splits per km (\~50 B each) and a polyline simplified with Douglas–Peucker to \~200 points (\~600 B encoded), plus the athlete's name and avatar copied in; \~1 KB per row; the feed card and the map on the details page need only this
- **Streams file:** pace and elevation resampled to \~1,000 points (\~12 KB) for the charts, written by complete next to the raw file; GET /activities/{id} returns the row plus a presigned GET URL for it
- **Sharding:** activity_id embeds the athlete's shard, so GET /activities/{id} goes to one shard; "my activities" is one index range (athlete_id, start_time) on that shard. A follow is two rows, one on each athlete's shard, so "who I follow" and "who follows me" are both one-shard reads; they can't commit together, so POST /follows writes the followee's side first (with follower_count + 1 in the same transaction) and the app retries until both exist
- **Inline derivation:** complete does the work in \~20 ms (read 30 KB, decode, simplify, resample), so the athlete sees their summary right after saving

**Size:** raw 50M × 30 KB ≈ 1.5 TB/day plus streams 50M × 12 KB ≈ 0.6 TB/day → \~2 TB/day, \~750 TB/year in S3 (a row per point would be \~100 B × 180B ≈ 18 TB/day in a database). Rows 50M × 1 KB = 50 GB/day ≈ 18 TB/year → 32 shards ≈ 0.6 TB per shard per year. Derivation 3k/s × 20 ms ≈ 60 cores at peak

**When things fail:** a shard primary dies → its standby is promoted in \~30 s; uploads for its athletes get 503 and the phone's job retries. Derivation fails on a corrupt file → status failed, the phone keeps its copy and offers "retry"; the raw file is kept for support

**Trade-off:** I chose one file per activity plus a summary row because a track is always read whole, S3 stores it at a fraction of database cost, and every view needs the row or the small streams file only. A time-series store with a row per point is better when queries cut across activities by place and time interactively; I'd add one if segment matching had to run online at that scale.

**In the interview:** "A track is always written once and read whole, so I store it as a file, not rows. Each activity becomes three things: the raw compressed file in S3, immutable, so new algorithms can reprocess it; a summary row of about 1 KB with totals, splits and a route simplified to about 200 points, which is all the feed card and the map need; and a streams file of about 1,000 points for the charts, served by a presigned URL. Activity DB is sharded by athlete_id, and the id embeds the shard, so a details page is one row read and one small file. Complete derives all of this in about 20 ms, so the summary shows right away. A per-point time-series store suits interactive queries across activities by place; I'd add one for online segment matching. Here I'd do the math: 180B points a day as rows is about 18 TB a day; as files it's 1.5 TB raw plus 0.6 TB streams, and the rows are 50 GB a day, about 0.6 TB per shard per year on 32 shards."

### Step 3 · DD3 Live location: batches to Redis, friends poll

![Step 3 · DD3 Live location: batches to Redis, friends poll](diagrams/step-3.png)

#### DD3 · Share where I am now, only with chosen friends

**Problem:** a shared activity should show friends the current position and the route so far within seconds, only to people the athlete chose, without draining the battery and while signal comes and goes

**Changed:** a shared activity sends a small batch every 15 s; Activity service keeps the trail in Redis with a TTL; viewers poll with since_seq

- **Start:** POST /live {client_activity_id, viewer_ids} writes live_meta:{client_activity_id} (owner = the athlete from the token, viewers, a random share_token; the app keeps the token), only if it is absent or already this athlete's, else 403; the athlete sends the link from the phone's share sheet (SMS or any chat): it opens the app for friends on the viewer list and carries the token for contacts who are not on the list. Started with no signal → the start goes with the first batch
- **Send:** every 15 s the app posts the points since the last acknowledged seq, one per 5 s. Activity service checks the owner in live_meta, then runs ZADD live:{client_activity_id} seq point (the whole trail is kept: a 4 h ride is \~2,900 points, \~58 KB), sets last_ts and EXPIRE 30 min on both keys, pipelined (\~5 commands). A send that finds no live_meta (expired during a long gap, or lost in a failover) gets 404; the app re-posts /live with the same viewer_ids and its share_token, then resends the whole trail from its first point, so the share and the route survive. The member is the encoded point, so a retried batch changes nothing
- **Offline gaps:** batches wait on the phone; when signal returns the app sends the whole backlog in one post, in seq order; viewers see "last seen 6 min ago" from last_ts meanwhile
- **Watch:** GET /live/{client_activity_id}?since_seq=n checks the caller is in viewers or holds the token, then ZRANGEBYSCORE (n, +inf); the first call (n = 0) returns the whole trail. Polling every 15 s matches the send rate
- **End:** stop is local, so the app's last batch carries end = true, which deletes both keys; a phone that dies just stops sending, and the keys expire after 30 min, so the viewer keeps the last known position for that time. The full route appears in the feed after upload (DD1)

**Size:** 10% of 10M at peak = 1M sharing; 1M / 15 s ≈ 67k batches/s × \~5 commands ≈ 335k; \~1 viewer each polling every 15 s ≈ 67k reads/s plus 67k viewer checks → \~470k commands/s at \~100k per shard → \~6 primaries; 1M × \~360 points on average (half of a \~1 h activity) × \~20 B ≈ 7 GB

**When things fail:** a Redis primary dies → its replica is promoted; the next batches (the phone resends from its last acknowledged seq) rebuild the newest points, and a lost live_meta is re-created by the 404 → re-post /live path; only points acknowledged in the last second before the failover may be missing until upload. Activity service down → the phone keeps batching, nothing is lost for the final activity

**Trade-off:** I chose 15 s batches and polling because batching lets the radio sleep and polling is stateless, so any Activity service host answers. WebSocket push is better when updates must arrive in under 2 s; for a race with thousands of watchers I'd put the GET behind a CDN with a 5 s TTL instead.

**In the interview:** "Live sharing is the one case where the phone sends points while recording. At start the athlete picks viewers; I store them with a random share token in Redis. Every 15 seconds the app posts the points since the last acknowledged seq, one per 5 seconds, so the radio sleeps between batches. Activity service adds them to a sorted set scored by seq, keeps the whole trail and refreshes a 30-minute TTL; a retried batch is the same members, so it changes nothing. Offline, batches queue and go as one backlog; if the keys expired meanwhile, the send gets 404 and the app re-creates the share with its token. Viewers poll with since_seq after a viewer check. I chose polling over WebSockets because 15-second updates don't need push and any host can answer; for big races I'd cache the GET at a CDN. Here I'd do the math: 10% of 10M is 1M sharing, a batch every 15 seconds is about 67k batches a second at about 5 commands each plus 67k polls with viewer checks, about 470k Redis commands, so 6 primaries and about 7 GB."

### Step 4 · DD4 Feed: fan-out on write, big accounts at read

![Step 4 · DD4 Feed: fan-out on write, big accounts at read](diagrams/step-4.png)

#### DD4 · A feed of friends' activities in < 300 ms

**Problem:** reading 100 followees' latest activities across 32 shards for 30k feed loads/s is millions of index reads a second; a pro with millions of followers can't be copied to every follower

**Changed:** after an activity is processed, fan-out workers in Feed service poll Activity DB for pending rows and add each to its followers' feed lists in the existing Redis cluster; athletes over 10k followers are merged in at read

- **Publish reliably:** complete writes the row with fanout_status = pending, in the same write, so there is no second system to keep in step. Fan-out workers poll each shard every second for pending rows (an index on fanout_status), claiming them with FOR UPDATE SKIP LOCKED; a worker that dies releases its lock and another picks the row up
- **Fan-out:** a worker reads the author's followers (one range read on their shard), and for each runs one Lua call: if feed:{follower} exists (only users who read their feed in 7 days have one), ZADD start_time activity_id|author_id and trim to 100, pipelined; then sets fanout_status = done. ZADD of the same member is a no-op, so a repeat after a crash is harmless
- **Big accounts:** authors with > 10k followers are not fanned out; their ids go in recent:{athlete} (latest 20, hot keys read from replicas). big_follows:{athlete} lists the big accounts each user follows (updated on follow and when an author crosses 10k), so a read merges the feed list with those few recent lists
- **Read:** ZREVRANGEBYSCORE from the cursor (start_time, activity_id), take 20, hydrate the rows (name and avatar are on the row) in one batched primary-key read per shard from replicas; renew the list's 7-day TTL
- **Edges:** an activity uploaded days late lands at its start time, lower in the feed; unfollow removes that author's entries from my 100 (a Lua scan of ≤ 100 members by author_id); a read that finds no list rebuilds it once from followees' recent activities

**Size:** peak 3k activities/s × 100 followers × \~half with a list ≈ 150k ZADDs/s (300k commands with the trim). Lists: assume 150M users read their feed in 7 days × 100 entries × \~40 B ≈ 600 GB → \~24 more primaries of 25 GB next to DD3's 6. Outbox polling: 3k rows/s over 32 shards ≈ 100 rows/s per shard, plus 32 polls/s. Reads: 30k/s × 20 = 600k row reads/s over 32 shards × 3 nodes ≈ 6k per node

**When things fail:** a fan-out worker dies → its row lock is released and another worker claims the row, ZADD makes the repeat safe; workers fall behind → feeds lag, uploads still succeed, alert when the oldest pending row is over 1 min; a Redis primary dies → its replica is promoted, fan-outs in the last \~1 s of replication lag may be missing, which we accept (the feed may be a few seconds stale)

**Trade-off:** I chose fan-out on write with a 10k-follower cutoff because feed loads outnumber uploads 10 to 1 and most athletes have about 100 followers, so a read is one list read. Fan-out on read is better when users follow few people and open the feed rarely; I'd lower the cutoff if fan-out lag at peak passed \~1 min. I poll the pending rows instead of adding a queue; a queue is better if fan-out sources multiply.

**In the interview:** "Feed loads outnumber uploads 10 to 1, so I do the work at write time. Complete writes the activity with fanout_status pending, and workers poll each shard every second for pending rows with SKIP LOCKED, so there's no queue and no dual write. A worker reads the author's followers from their shard and adds the activity id to each follower's Redis sorted set, scored by start time and trimmed to 100, only if that list exists: lists live 7 days after the last read. Re-adding the same id is a no-op, so redelivery is safe. Authors with over 10k followers aren't fanned out; followers merge those authors' recent lists at read. A read takes 20 ids from the cursor and hydrates the rows from replicas. Fan-out on read suits users who follow few people; I'd lower the cutoff if fan-out lag passed a minute. Here I'd do the math: 3k activities a second at peak times 100 followers, about half active, is 150k ZADDs a second; 150M lists of 100 entries is about 600 GB, so about 24 more Redis primaries."
