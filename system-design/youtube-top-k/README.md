# YouTube Top K · system design, step by step

Whiteboard (Claude artifact): https://claude.ai/artifact/C2sLrVAcEkSq8nd7vhcGzn · PDF: [youtube-top-k.pdf](youtube-top-k.pdf)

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

- GET /views/top?window=hour|day|month|all&k=100 → [{video_id, views}] (k ≤ 1,000), window_start, window_end (null for all), as_of, version, final (false until the grace period ends)
- "hour" = the last full clock hour (UTC), "day" = the last full UTC day, "month" = the last full calendar month

**Input**

- The view firehose: a Kafka topic of {video_id, viewed_at}, produced upstream with an idempotent producer, so it holds each view once (deciding what counts as a view is out of scope)

**Below the line**

- GET /views/top?from=&to= (arbitrary ranges)

Auth: internal service credentials

### Entities

**Core**

- **view event**: video_id, viewed_at (event time), its firehose partition and offset
- **video count**: video_id → all-time views
- **window count**: (window, video_id) → views; window = hour:2026-12-01T09, day:2026-12-01 or month:2026-11
- **top-K list**: window key → [(video_id, views)] × 1,000, as_of, version (epoch, checkpoint id), final

**Used by the deep dives**

- **checkpoint** (DD1): all job state + the firehose offsets it reflects, in S3
- **task heap** (DD2): per task and window, its 1,000 highest-count videos + a video → position map, both in checkpointed state
- **watermark** (DD3): the job's event-time clock; a window closes when it passes the window's end

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · all time:** the Counter service reads the view firehose and runs UPDATE counts SET views = views + 1 WHERE video_id = ? in Postgres; the Top-K service answers with SELECT … ORDER BY views DESC LIMIT k

**Core 2 · windows:** a second table counts per (hour, video_id); day and month queries sum the last full day's or month's hour rows at query time

**Why start here:** the shortest path that meets the core requirements; make it clear first, then fix problems one at a time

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

**Changed:** a Flink job replaces the Counter service; the counts live in its state (RocksDB on local SSD, checkpointed to S3)

- Stage 1 reads the firehose's partitions in parallel and sums views per (video_id, hour of viewed_at) for \~1 s inside each task (local pre-aggregation), so a viral video arrives downstream as one (video_id, hour, +n) per task per second instead of thousands of events. The buffer is flushed before each checkpoint barrier and watermark passes on, so nothing in it is lost or counted twice
- Stage 2 is keyed by video_id over \~128 parallel tasks: each video's count lives in exactly one task, so there are no locks and no shared row
- Exactly once: every \~30 s Flink checkpoints all state together with the firehose offsets (aligned barriers). After a crash it restores the last checkpoint and replays from those offsets, so each view counts once
- Until DD2, the job upserts its summed counts to Postgres through a two-phase-commit sink tied to the checkpoint: exact, but at peak still \~1M upserts/s (30 s × 2M views over \~30M distinct videos), and queries still sort; DD2 replaces both
- Size: 2M events/s × \~50 B ≈ 100 MB/s read. Pre-aggregation only collapses the popular videos (each of \~128 source tasks sees \~15k events/s over a long tail), so stage 2 gets \~1M updates/s, each touching up to 4 counts (DD3): \~4M RocksDB updates/s, \~30k per task. All-time state: \~4B videos × \~16 B (id + count) ≈ 64 GB, \~0.5 GB per task (\~1 GB in RocksDB); checkpoints are incremental (only changed RocksDB files go to S3)

**Why Flink:** keyed state plus checkpoints that include the input offsets gives exactly-once counting out of the box (Kafka Streams would also work)

**Alternative rejected:** a count-min sketch would fit in memory, but it is approximate and the requirement is precise

**When things fail:** a worker dies → the job restarts from the last checkpoint (local recovery reuses state already on the surviving disks; a few minutes in all, ≤ 30 s of views replayed); nothing is lost or counted twice, and as_of shows the delay

### Step 2 · DD2 Top K without sorting billions of counts

![Step 2 · DD2 Top K without sorting billions of counts](diagrams/step-2.png)

#### DD2 · Top 1,000 out of ~4B videos

**Problem:** a query must not sort \~4B counts, and K is at most 1,000

**Added:** a top-1,000 heap in every stage-2 task, a Top-K merger, a Top-K store (Redis)

- Each task keeps a min-heap of its 1,000 highest-count videos (ordered by views, then lower video_id, as the merger orders them) plus a video → heap-position map. All-time counts only grow, so on each update: a video already in the heap is re-sifted; otherwise, if its count beats the heap's minimum, it replaces the minimum. Exact, O(log K) per update
- The global top 1,000 is always inside the union of the task heaps, because each video lives in exactly one task. When a checkpoint barrier reaches a task, it emits its heap (1,000 × \~16 B ≈ 16 KB) downstream, tagged with the checkpoint id; the merger (the job's final operator, one instance) waits for all 128, then picks the top 1,000 of 128k candidates in milliseconds (ties: more views first, then lower video_id, so the list is deterministic)
- The merger holds that list until the checkpoint completes, then writes it to Redis under topk:all with as_of and version = (epoch, checkpoint id), through a Lua compare-and-set (an older version never overwrites a newer one). The epoch goes up whenever the job restarts from a rebuilt savepoint (DD4), whose checkpoint ids can start lower, so a fresh list is never rejected as old. So a list never shows counts that a replay could undo; lists still waiting when the job restarts are kept in merger state and published after the restore
- The heaps and position maps are part of the task state, so a restore brings them back with the counts
- The Top-K service reads that one key and returns the first k entries (< 5 ms). Lists are tiny (\~16 KB) and change every \~30 s, so a few Redis replicas serve tens of thousands of reads/s

**Alternative: Postgres + CDC + sorted sets.** Postgres holds the counts as the source of truth; CDC streams each change into a Redis sorted set per window (ZADD with the new count, guarded by a version so replays never go backwards), and a query is one ZREVRANGE. It is simpler and fine at moderate rates; here \~1M count changes/s would flow through Postgres and the CDC pipeline, and each window's sorted set (\~4B members for all-time) sits on one Redis shard that takes every update. Heaps in the job keep the hot path inside Flink, at the cost of making Flink state the source of truth (DD4 covers its repair)

**When things fail:** the merger or job is down → Redis keeps serving the last list, and as_of shows its age

### Step 3 · DD3 Tumbling windows: hour, day, month

![Step 3 · DD3 Tumbling windows: hour, day, month](diagrams/step-3.png)

#### DD3 · Last full hour, day and month

**Problem:** clients ask for the last full hour, day (UTC) and month, not only all time; summing a month's raw views (\~2T) per query is impossible

**Changed:** stage 2 also counts per window by event time, keeps a heap per window, and the merger publishes each window when it closes

- Each view lands in its hour, day and month window by viewed_at (when it was watched, not when it arrived), as well as in all-time: four counts per video instead of one
- Each open window has its own top-1,000 heap per task, built the same way (counts only grow inside a window)
- viewed_at is clamped to no later than the time the event reached Kafka, so a device clock set in the future can't push time ahead. A watermark (the job's event-time clock, built per partition, \~30 s behind its newest views, ignoring idle partitions) says when a window is complete. At the window's end + 1 min, tasks emit its heaps with the next checkpoint barrier, and the merger publishes when that checkpoint completes, as in DD2: it writes the list under topk:hour:2026-12-01T09 and, in the same Redis transaction, a copy under topk:hour:latest (likewise topk:day:latest and topk:month:latest). Queries read the latest key in one GET, so the latest hour moves to a new hour once an hour, \~1–2 min after the hour ends
- Day and month come from their own windows, not from summing hours (they wait longer for late views, so a day can hold a view its hour missed), so publishing a month merges 128 heaps, not 720 hours of counts
- State: distinct videos per window ≈ \~300M an hour, \~1B a day, \~3B a month × \~16 B ≈ 5 / 16 / 48 GB, plus all-time 64 GB → \~130 GB for the open windows (DD4 adds closed ones)

**Why tumbling:** a window's result is computed once and then is just a cached value. A sliding hour would need per-minute counts and a fresh top-K every minute (a heap can't subtract expired views): the variant to discuss if the interviewer asks

**When things fail:** the job is down across a boundary → it publishes the window once it catches up; until then queries get the previous window, and as_of says so

### Step 4 · DD4 Late views, replays and history

![Step 4 · DD4 Late views, replays and history](diagrams/step-4.png)

#### DD4 · Late views and repairs

**Problem:** some views arrive after their window closed (an offline device syncs, an upstream backlog), and "precise" means the published hour must include them; a counting bug or lost state must also be repairable

**Added:** late updates to closed windows, a raw view archive in S3, rebuild by replay

- Allowed lateness: a closed window's counts and heaps stay in state for 24 h (hours) or 3 days (days and months); when those timers fire in the tasks, each sends a final marker at the next barrier and drops the state; once all 128 have, the merger rewrites the window's key with final = true and a higher version. A late view updates them, and its task re-emits that window's heap at the next barrier; when the merged top 1,000 changes (often: the top videos keep getting late views), the merger republishes its key with a higher version on that checkpoint, a cheap \~16 KB write; if it's the window the latest key holds, the same Lua call updates that copy too. Later views count in all-time only; the late share per window is a dashboard metric (assumed ≪ 0.1%)
- Extra state for the grace period: \~24 closed hours × \~5 GB + \~3 days × \~16 GB + the last month's \~48 GB ≈ 220 GB, so \~350 GB raw in all, \~700 GB in RocksDB (\~5 GB per task), fine on local SSD
- Kafka Connect copies the firehose into S3 (Parquet by hour, kept \~13 months), and the job writes a daily snapshot of all-time counts there (that line isn't drawn). Repair (lost state, a counting bug): a Rebuild job (Spark) recounts from the last good snapshot plus the raw views since, writes it as a savepoint (Flink State Processor API), and the job restarts from it; lists are then republished from state, never patched in Redis by hand
- Restarting from a checkpoint replays ≤ 30 s; an older savepoint replays from Kafka within its 7-day retention
- Every published list is also copied to S3 by the merger (not drawn), so "the top 100 for 09:00 yesterday" stays answerable after Redis moves on

**Why keep closed windows open:** recounting from S3 for every late view would cost far more than a day of extra state

**When things fail:** Redis loses data → the merger republishes every current list from job state on the next checkpoint (\~30 s); older keys are restored from the S3 history
