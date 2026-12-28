# YouTube Top K · system design, step by step

**Company tags:** `Netflix` `Perplexity`

Whiteboard (Claude artifact): https://claude.ai/artifact/AR7KDfXas7Ff279ytkiiwC · PDF: [youtube-top-k.pdf](youtube-top-k.pdf)

> Part 2 · Design: an exactly-once Flink job counts views per video and window; per-task top-1000 heaps merge into precomputed lists served from Redis

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (input: a firehose of view events, one video_id per view):

1. Clients can query the top K most-viewed videos of all time (K up to 1,000)
2. Clients can query the top K for the last full (tumbling) 1 hour, 1 day and 1 month (K up to 1,000)

Below the line: arbitrary time periods (e.g. June 2024 queried in October 2025), arbitrary start or end points (every query looks back from now), sliding windows

### Non-functional requirements

- **Precise:** exact counts, no sampling or sketches; every view in the stream counted exactly once, even across crashes (duplicates created upstream of the stream are out of scope). A window's list is final once its grace period ends (hour: 24 h; day and month: 3 days); later views count in all-time only
- **Fresh:** the all-time list lags views by ≤ \~1 min; a window's list is published \~1–2 min after the window closes
- **Fast reads:** a query returns in < 50 ms p99
- **Scale:** 70B views/day (Shorts alone) ≈ 0.8M/s on average, \~2M/s at peak; \~4B videos in total (assumed; an hour of video is uploaded every second)

### API

**Core**

- GET /views/top?window=hour|day|month|all&k=100 → [{video_id, views}] (k ≤ 1,000), window_start, window_end (null for all), as_of, final (false until the grace period ends)
- "hour" = the last full clock hour (UTC), "day" = the last full UTC day, "month" = the last full calendar month

**Input**

- The view firehose: a Kafka topic of {video_id, viewed_at}, produced upstream with an idempotent producer, so it holds each view once (deciding what counts as a view is out of scope)

**Below the line**

- GET /views/top?from=&to= (arbitrary ranges)

Auth: internal service credentials

### Entities

**Core**

- **view event**: video_id, viewed_at (event time)
- **video count**: video_id → all-time views
- **window count**: (window, video_id) → views; window = hour:2026-12-01T09, day:2026-12-01 or month:2026-11
- **top-K list**: window key → [(video_id, views)] × 1,000, as_of, final

**Used by the deep dives**

- **task heap** (DD2): per task and window, its 1,000 highest-count videos + a video → position map, both in checkpointed state

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · all time:** the Counter service reads the view firehose and runs UPDATE counts SET views = views + 1 WHERE video_id = ? in Postgres; the Top-K service answers with SELECT … ORDER BY views DESC LIMIT k

**Core 2 · windows:** a second table counts per (hour, video_id); day and month queries sum the last full day's or month's hour rows at query time

**Why start here:** the shortest path that covers the core flows; make it clear first, then fix problems one at a time

**Problems:**

1. \~2M increments/s is \~100× what one Postgres primary takes, and a viral video's row becomes a hot lock
2. A crash between reading the stream and the UPDATE loses or double-counts views
3. ORDER BY over \~4B rows, or summing \~720 hours of rows for a month, takes minutes per query, not milliseconds
4. Views arrive late (offline devices, upstream lag), so a closed hour's numbers keep changing

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Count ~2M views/s exactly once

![Step 1 · DD1 Count ~2M views/s exactly once](diagrams/step-1.png)

#### DD1 · 2M views/s, each counted once

**Problem:** \~2M views/s at peak must each be counted exactly once, and a viral video can get 100k+ views/s

**Changed:** a Flink job replaces the Counter service; the counts live in its state (RocksDB on local SSD, incremental checkpoints to S3)

- Stage 1 reads the firehose partitions in parallel and pre-aggregates per (video_id, hour) for \~1 s per task, so a viral video arrives downstream as one (video_id, hour, +n) per task per second. The buffer flushes before each checkpoint barrier, so nothing is lost or counted twice
- Stage 2 is keyed by video_id over \~128 tasks: each video's count lives in exactly one task, so no locks and no shared row
- Exactly once: every \~30 s Flink checkpoints all state together with the firehose offsets; after a crash it restores and replays from those offsets
- Until DD2 counts go to Postgres via a two-phase-commit sink: exact, but \~1M upserts/s is still too many and queries still sort (fixed in DD2)
- Size: 2M events/s × \~50 B ≈ 100 MB/s; pre-aggregation merges repeat views (assumed \~50% per task-second) → stage 2 gets \~1M updates/s ÷ 128 ≈ 8k/s per task; all-time state \~4B × \~16 B ≈ 64 GB, \~0.5 GB per task. Checkpoints are incremental: each uploads only the RocksDB files written since the last one (assumed a few GB, tens of MB per task), never the whole state, which is what makes a 30 s interval work

**When things fail:** a worker dies → the job restores the last checkpoint (a few minutes, ≤ 30 s of views replayed); as_of shows the delay

**Trade-off:** I chose Flink keyed state with checkpoints because offsets and counts are snapshotted together, giving exactly-once without a transactional store, and pre-aggregation absorbs hot videos. Sharded Postgres or Cassandra counters also work and are better when counts must be queried ad hoc; I'd switch below \~5k views/s (\~20k count updates/s), where one database plus DD2's CDC feed keeps up.

**In the interview:** "A Flink job does the counting, with counts in its keyed state. Stage 1 pre-aggregates per video and hour for about a second, so a viral video with 100k views a second arrives downstream as one plus-n per task per second. Stage 2 is keyed by video id over about 128 tasks, so each video's count lives in exactly one task: no locks, no shared row. Every 30 seconds Flink takes an incremental checkpoint of all state with the Kafka offsets, and the pre-aggregation buffer flushes before each barrier, so after a crash it restores and replays from those offsets and each view counts once. I chose this over sharded Postgres or Cassandra counters because offsets and counts snapshot together; I'd switch below about 5k views a second, where one database keeps up. Here I'd do the math: 2M events a second at 50 bytes is 100 MB a second, and all-time state is 4B videos at 16 bytes, 64 GB, about half a GB per task."

### Step 2 · DD2 Top K without sorting billions of counts

![Step 2 · DD2 Top K without sorting billions of counts](diagrams/step-2.png)

#### DD2 · Top 1,000 out of ~4B videos

**Problem:** a query must not sort \~4B counts, and K is at most 1,000

**Added:** a top-1,000 heap in every stage-2 task, a Top-K merger (the Flink job's last operator, parallelism 1, so it sees checkpoint completion and has checkpointed state), a Top-K store (Redis)

- Each task keeps a min-heap of its 1,000 highest-count videos plus a video → heap-position map. Counts only grow, so per update: a video already in the heap is re-sifted; otherwise it replaces the minimum if it beats it. Exact, O(log K)
- The global top 1,000 is inside the union of the task heaps (each video lives in one task). At each checkpoint barrier a task emits its heap (\~16 KB); the single merger waits for all 128 and picks the top 1,000 of 128k candidates in milliseconds (ties: lower video_id). It keeps each task's latest heap per window in its checkpointed state, so when any one task re-emits it replaces that heap and re-merges
- A list is published only when its checkpoint completes: the merger SETs it with as_of to topk:all. It is the only writer and publishes in checkpoint order, so a newer list never loses to an older one. A heap from a checkpoint that never completes is discarded. The completion notice can be lost if the job dies right after a checkpoint is durable, so after a restore the merger re-SETs every list it holds in state (all from completed checkpoints, with final where all 128 markers are in, DD4), and tasks re-emit open windows at the next barrier
- The Top-K service reads that one key and returns the first k (< 5 ms); a few Redis replicas serve tens of thousands of reads/s

**When things fail:** the merger or job is down → Redis keeps serving the last list, and as_of shows its age

**Trade-off:** I chose per-task heaps and one merger because at \~1M count changes/s the source of truth is Flink checkpointed state, not Postgres; a publish is one \~16 KB SET, a read one GET. Lower-rate alternative, the settled shape below \~5k views/s (\~20k count updates/s, DD1's switch point): Postgres holds counts as SoT, CDC streams each change into a per-window ZSET with version-guarded ZADD, a query is one ZREVRANGE.

**In the interview:** "Each stage-2 task keeps a min-heap of its top 1,000 videos plus a position map; counts only grow, so updates are exact in log K. Each video lives in one task, so the global top 1,000 is inside the union of the heaps. At each checkpoint barrier every task emits its heap, and one merger, the job's last operator, picks the top 1,000. It publishes only on checkpoint completion, in order, so a newer list never loses to an older one; after a restore it re-SETs every list in its state, since a completion notice can be lost. If the merger is down, Redis serves the last list and as_of shows its age. I chose this over Postgres with CDC into a Redis sorted set because Flink state is the source of truth; I'd use that below 5k views a second. Here I'd do the math: each heap is about 16 KB, and 128 of them is 128k candidates, merged in milliseconds; a query is one GET."

### Step 3 · DD3 Tumbling windows: hour, day, month

![Step 3 · DD3 Tumbling windows: hour, day, month](diagrams/step-3.png)

#### DD3 · Last full hour, day and month

**Problem:** clients ask for the last full hour, day (UTC) and month, not only all time; summing a month's raw views (\~2T) per query is impossible

**Changed:** stage 2 also counts per window by event time, keeps a heap per window, and the merger publishes each window when it closes

- Each view lands in its hour, day and month window by viewed_at (not arrival time), as well as all-time: four counts per video. Each open window has its own top-1,000 heap per task
- A watermark (per partition, \~30 s behind, ignoring idle partitions; viewed_at clamped to Kafka arrival time) says when a window is complete
- When the watermark passes window end (+1 min slack), tasks emit their heaps at the next barrier; on checkpoint completion the merger SETs topk:hour:2026-12-01T09 and, in the same MULTI, topk:hour:latest (likewise day and month). A query is one GET of the latest key
- State: \~300M / \~1B / \~3B distinct videos per hour / day / month × \~16 B ≈ 5 / 16 / 48 GB, plus all-time 64 GB → \~130 GB for open windows

**When things fail:** the job is down across a boundary → it publishes the window once it catches up; until then queries get the previous window, and as_of says so

**Trade-off:** I chose tumbling windows because each result is computed once and then is just a cached value. Sliding windows also work and are better when "the last 60 minutes from now" is required; I'd switch if asked, at the cost of per-minute buckets and a fresh top-K every minute, since a heap can't subtract expired views.

**In the interview:** "Each view counts into its hour, day and month window by viewed_at, not arrival time, plus all-time, and every open window has its own heap per task. A watermark about 30 seconds behind says when a window is complete. When it passes the window end plus a minute of slack, tasks emit their heaps, and on checkpoint completion the merger SETs the window's key and the latest key in one MULTI, so a query is still one GET. If the job is down across a boundary, it publishes once it catches up; until then queries get the previous window and as_of says so. I chose tumbling windows because each result is computed once and then cached; I'd switch to sliding if asked for 'the last 60 minutes', at the cost of per-minute buckets. Here I'd do the math: summing a month's 2T raw views per query is impossible, while open-window state is 5, 16 and 48 GB plus 64 GB all-time, about 130 GB."

### Step 4 · DD4 Late views and repairs

![Step 4 · DD4 Late views and repairs](diagrams/step-4.png)

#### DD4 · Late views and repairs

**Problem:** views arrive after their window closed (offline devices, upstream backlog) and "precise" means the hour must include them; a counting bug must also be repairable

**Changed:** closed windows stay in state through a grace period; repair is restore and replay from Kafka

- Allowed lateness: a closed window's counts and heaps stay in state for 24 h (hours) or 3 days (days and months). A late view updates them, its task re-emits that window's heap at the next barrier, the merger replaces that task's heap and re-merges with the other 127 it holds, and SETs the window's key again (and the latest copy if it's the current one)
- When the grace timers fire, each task sends a final marker with its last heap and drops the window. When the checkpoint holding all 128 markers completes, the merger SETs final = true (same MULTI: :latest if it holds this window) and ignores later emits for it. A missing marker means the job is restoring and will resend. Later views count in all-time only (late share assumed ≪ 0.1%)
- Extra state: 24 × \~5 GB + 3 × \~16 GB + last month's \~48 GB ≈ 220 GB; \~350 GB in RocksDB in all (\~3 GB per task). Merger state: \~32 windows (all-time, 25 hours, 4 days, 2 months) × 128 heaps × 16 KB ≈ 65 MB
- Repair: a counting bug → fix it, restart from a savepoint taken before the bug (daily, kept 7 days), replay Kafka (7-day retention); lists are republished from state, never patched by hand

**When things fail:** Redis fails → its replica (AOF on) takes over; async replication can lose a final SET, so the merger keeps each window type's last final list in state and rewrites them all after a failover. The job restores → the merger does the same rewrite, so a list whose checkpoint completed just before a crash is still published

**Trade-off:** I chose keeping closed windows in state because a day of extra state is far cheaper than recounting per late view, and Kafka's 7 days cover repair. An S3 archive of raw views with a Spark recount also works and is better when history beyond 7 days or arbitrary ranges are needed; I'd add it if asked.

**In the interview:** "Closed windows stay in state through a grace period: a day for hours, 3 days otherwise. A late view updates it and its task re-emits its heap; the merger keeps every task's latest heap, so it swaps that one in and re-merges. When the grace timers fire, each task sends a final marker and drops the window; once the checkpoint holding all 128 markers completes, the merger marks it final, and later views count only in all-time. A counting bug is repaired by restoring a savepoint from before it and replaying Kafka. If Redis fails over and loses a final SET, or the job restores, the merger rewrites the final lists from its state. I chose state over an S3 archive with a Spark recount because extra state is far cheaper; I'd add the archive for history past 7 days. Here I'd do the math: 24 hours at 5 GB, 3 days at 16 and last month's 48 is about 220 GB extra, 350 in all, about 3 GB per task."
