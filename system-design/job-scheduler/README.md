# Job Scheduler · system design, step by step

Whiteboard (Claude artifact): https://claude.ai/artifact/3gz85PKJ61WifpCm3JxCYT · PDF: [job-scheduler.pdf](job-scheduler.pdf)

> Part 2 · Design: executions in a time-bucketed table, handed to a delayed queue, run at least once

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. Users should be able to schedule jobs to be executed immediately, at a future date, or on a recurring schedule (i.e. "every day at 10:00 AM")
2. Users should be able to monitor the status of their jobs

Terms: a task is reusable work ("send an email"); a job is one scheduled instance of a task, with its parameters

Out of scope: cancelling or rescheduling jobs

### Non-functional requirements

- **On time:** a job starts within \~2 s of its scheduled time
- **At least once:** every job runs even if a worker or the scheduler dies; tasks are written to be idempotent
- **Highly available:** scheduling and execution keep working through node and zone failures
- **Scale:** up to 10k job executions/s sustained, \~40k/s for the first \~3 s of an hour and \~23k/s for the next \~30 s (cron bursts); most run for seconds, some for minutes

### API

**Core**

- POST /jobs {task_id, schedule: {type: now | at | cron, value, timezone}, params} + Idempotency-Key → job_id
- GET /jobs/{id} → the job, its next run and recent executions (status, attempts, last error)
- GET /jobs?status=&from=&to=&cursor= → the user's executions (the cursor holds the last key read in each of the 10 GSI shards; a page merges the 10 queries by scheduled_time)

**Below the line**

- DELETE / PATCH /jobs/{id} (cancel, reschedule)

Auth: user session; tasks are registered ahead of time by developers

### Entities

**Core** (in DynamoDB from DD1, each a separate table)

- **task**: task_id PK, name, handler (code loaded by a worker pool), timeout, max_attempts
- **job**: job_id PK, user_id, task_id, schedule (a time or a cron expression + time zone), params, created_at
- **idempotency**: (user_id, Idempotency-Key) PK → job_id, expires after \~24 h
- **execution** (one run of a job): key (hour bucket, scheduled_time#execution_id), the hour becoming hour#shard in DD4; execution_id = hash(job_id, scheduled_time), job_id, user_id, scheduled_time, status (pending / queued / running / succeeded / failed), attempt, next_attempt_at, lease_expires_at, last_error, started_at, finished_at

**Used by the deep dives**

- **execution key** (DD1): PK = hour bucket (DD4: hour#shard), SK = scheduled_time#execution_id; GSIs (user_id#n, scheduled_time) and (job_id, scheduled_time) with status; sparse GSI of unfinished runs

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · schedule:** client → API gateway → Job service, which stores the job with its next_run_time in Jobs DB

**Core 2 · run:** a Scheduler polls every second for jobs whose next_run_time has passed, hands each to a worker, and sets the next run time for recurring jobs

**Core 3 · status:** Job service reads the job's status from Jobs DB

**Why start here:** the shortest path that covers both core requirements; make it clear first, then fix problems one at a time

**Problems:**

1. Polling "next_run_time <= now" over millions of jobs every second is slow, and one row per job keeps no history of its runs
2. A 1-second poll plus dispatch time can't promise a start within 2 s at 10k jobs/s
3. A worker that dies mid-job loses it, nothing retries a failure, and the single Scheduler is a single point of failure
4. 10k executions/s needs many workers ready at the right moment, and writes the database must absorb

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Find due jobs fast: executions by time bucket

![Step 1 · DD1 Find due jobs fast: executions by time bucket](diagrams/step-1.png)

#### DD1 · Data model: jobs and executions

**Problem:** find what's due in the next few minutes without scanning every job, and keep a record of every run for monitoring

**Changed:** jobs and executions are separate; executions are stored by time bucket (DynamoDB)

- A job is the definition; an execution is one run, with id = hash(job_id, scheduled_time), so the same run can never be inserted twice (attribute_not_exists)
- Creating a job writes, in one TransactWriteItems, an idempotency item (PK = user_id#Idempotency-Key, put only if absent) pointing to the job, the job, and its first execution (plus, for a recurring job, the second). A retry fails that condition, reads the item and returns the same job_id, so it never creates a second job. For a recurring job, the next execution (cron evaluated in the job's time zone, DST included) is inserted with its own idempotent put (attribute_not_exists) before the current one is sent, separate from the status mark, so a worker that already claimed the run can't block it
- Executions are keyed by time: PK = hour bucket, SK = scheduled_time#execution_id, so "due in the next 5 minutes" is a range read on one or two partitions
- GSIs: (user_id#n, scheduled_time) for "my jobs" (write-sharded n = 0–9 so a big tenant's burst at :00 spreads out; queried in parallel) and (job_id, scheduled_time) for one job's runs; both project status, so status filters work on the index (each status change also writes the GSIs, costed in DD4). A sparse GSI keyed by the DD4 shard (0–199) holds only unfinished executions (pending / queued / running), for overdue and stuck-run checks without scanning old buckets
- An execution's key never changes; every SQS message carries the full key (bucket, scheduled_time, execution_id) and the attempt, so workers update it directly. Status changes are conditional writes (only from the expected status). An execution's TTL (\~30 days) is set when it finishes, so future runs never expire

**Why DynamoDB:** key-value access by bucket, user and job, high write throughput, TTL built in; Postgres with an index on scheduled_time works at smaller scale

**When things fail:** a crash at any point leaves the next run already inserted, so the chain never breaks; a run not yet sent stays pending for the next pass

### Step 2 · DD2 Start on time: a delayed queue

![Step 2 · DD2 Start on time: a delayed queue](diagrams/step-2.png)

#### DD2 · Start within 2 seconds

**Problem:** jobs must start within \~2 s of their time; polling the table every second doesn't scale to 10k jobs/s

**Added:** a job queue (SQS) with per-message delay; the Scheduler loads work a few minutes ahead

- Each minute, the Scheduler reads only the new slice [last horizon, now + 5 min) plus any overdue pending executions (from the sparse unfinished index), and sends each to SQS with DelaySeconds = scheduled_time − now (up to 15 min), 10 per SendMessageBatch call (\~1–2k calls/s). The message becomes visible at the right second
- Order: send first, then mark queued (pending → queued, conditional). A crash in between leaves it pending, so it's sent again; a duplicate is harmless because a worker only runs an execution it can move from pending or queued to running (a delay-0 message can arrive before the mark)
- Whoever inserts an execution due before the horizon + a margin (now + \~6 min) sends it right away with the right delay (a duplicate is harmless): Job service for new jobs, and the Scheduler pass that inserts a recurring job's next run inside the window. The horizon is stored with the Scheduler's shard lease, so a failover resumes from it
- Workers long-poll the queue and start a job the moment it appears: typically < 1 s late
- Alternative: a Redis sorted set scored by run time, claimed with ZRANGEBYSCORE + ZREM in one Lua script; precise, but its durability and failover are ours to run

**Why two tiers:** the database holds the long-term schedule; the queue handles the last few minutes with second precision

**When things fail:** a Scheduler pass missed → the next pass picks up everything still pending, overdue runs with no delay

### Step 3 · DD3 Run at least once: leases, retries, failover

![Step 3 · DD3 Run at least once: leases, retries, failover](diagrams/step-3.png)

#### DD3 · At-least-once execution

**Problem:** workers crash, tasks fail and the Scheduler itself can die; every execution must still run at least once

**Changed:** visibility-timeout leases with heartbeats, retries the worker controls, a leased Scheduler leader, a sweeper

- A worker takes a message (carrying attempt m) and moves the execution from pending or queued → running, setting lease_expires_at, conditional on the row's attempt ≤ m; it sets attempt = m, and a message older than the row's attempt is dropped. Heartbeats every \~10 s extend the lease \~25 s and the message's visibility \~30 s ahead, so the lease expires first. A second copy of the message finds it running with a live lease and is dropped
- Worker dies → heartbeats stop → the message reappears; a worker may take over a running row only once its lease has expired, setting attempt = row's attempt + 1 (conditional on the old value); a sweeper takeover instead sends a message first, then marks running → queued with attempt + 1, the same send-then-mark order as a task failure; if the row is already at max_attempts, the takeover (worker or sweeper) sends it to the DLQ, then marks it failed, instead, so a task that kills its worker still ends there
- Task fails → the worker records last_error, re-sends with attempt + 1 and a backoff delay (10 s, 1 min, 5 min; all within SQS's 15-min limit, so a retry never moves the row), then marks it running → queued, setting attempt = a + 1 and next_attempt_at, conditional on attempt = a (the same send-then-mark order as DD2; a first run's next_attempt_at is its scheduled_time). After max_attempts the worker sends it to a dead-letter queue, then marks it failed
- A job may run twice, so tasks must be idempotent (by execution_id)
- Scheduler: 2+ instances, one leader by DynamoDB lease
- A sweeper, every \~30 s (attempt starts at 1; pending and queued rows are re-sent with their current attempt; only a running row with an expired lease counts as a used attempt, via the takeover above) reads the sparse unfinished index and re-sends executions running with an expired lease, pending ones past their time, and queued ones > \~2 min past their next_attempt_at (when the message becomes visible), since a queued row always already has a message

**Why at least once:** exactly once isn't possible across crashes without the task's help

**When things fail:** SQS unavailable → executions stay pending in the table and are sent (overdue) when it's back

### Step 4 · DD4 Scale to 10k executions/s

![Step 4 · DD4 Scale to 10k executions/s](diagrams/step-4.png)

#### DD4 · Scale to 10k executions/s

**Problem:** 10k executions/s at peak: \~40k writes/s, \~3M executions per 5-minute window, and enough warm workers at the top of each minute and hour

**Changed:** buckets split into shards, one Scheduler lease per shard range; worker pools pre-scaled from the schedule

- One hour bucket would be a hot partition, so the key becomes hour#shard (0–199): each execution's shard = hash(execution_id) mod 200, so a retried insert hits the same key, and each Scheduler instance holds the lease for a range of shards. A pass reads its shards in parallel
- Writes: \~4 per execution (insert, queued, running, done) ≈ 40k/s across \~200 hot partitions (\~200/s each, \~800/s during the \~3 s top-of-hour burst); each also hits up to three GSIs (\~160k), plus heartbeats: provision \~200k+ write units/s
- Workers are long-lived processes with many slots and the task code already loaded, grouped in pools per task family: 10k/s × \~5 s average ≈ 50k busy slots across a few hundred hosts
- Pre-scaling: the Scheduler knows how many executions are due in the next 5 minutes. Cron jobs bunch at :00 (and hh:00): recurring jobs created with jitter_ok get their scheduled_time offset by a fixed 0–30 s (the 2 s start target applies to that time). Assumed: \~10M cron jobs, mostly hourly or daily (sub-hourly ones get the same jitter within their period), \~5% due at a given hh:00 → \~500k executions, on top of the \~8k/s of one-off and immediate jobs that make up most of the sustained 10k/s. \~90% are jitter_ok (the default), spread over 30 s → \~15k/s; the \~50k strict ones all land at hh:00:00 on top of that, so the first \~3 s carry \~95k ≈ 32k/s of cron + \~8k/s baseline ≈ 40k/s (sent ahead with DelaySeconds, so SendMessageBatch stays smooth) and strict starts can run up to \~1 s past the 2 s target. The Scheduler sends the due counts per pool to the autoscaler (not drawn), which pre-scales pools to \~45k/s (\~225k slots) just before the hour; SQS absorbs the rest, and table capacity is provisioned for \~4× (\~800k write units/s) during the burst, scheduled just before the hour; other starts stay within \~2 s; the age of the oldest message is only a backstop alarm
- Long jobs (minutes) get their own queue and pool (not drawn), so they don't hold slots short jobs need

**Why shard the time bucket:** time-ordered keys put all current writes on one partition; shards spread the load while keeping each read a cheap range

**When things fail:** a pool runs short anyway → messages wait in the queue; the backstop alarm adds capacity and the delay shows in each execution's start time
