# Job Scheduler · system design, step by step

**Company tags:** `Salesforce` `DoorDash` `Databricks` `NVIDIA` `Snowflake` `Scale AI`

Whiteboard (Claude artifact): https://claude.ai/artifact/N5ri8vUsAdBND7ms5H96MK · PDF: [job-scheduler.pdf](job-scheduler.pdf)

> Part 2 · Design: executions in a time-bucketed table, handed to a delayed queue, run at least once

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. Users should be able to schedule jobs to be executed immediately, at a future date, or on a recurring schedule (i.e. "every day at 10:00 AM")
2. Users should be able to monitor the status of their jobs

Terms: a task is reusable work ("send an email"); a job is one scheduled instance of a task, with its parameters

Out of scope: cancelling or rescheduling jobs

### Non-functional requirements

- **On time:** a job starts within \~2 s of its scheduled time; for jittered cron jobs the scheduled time includes the jitter
- **At least once:** every job runs even if a worker or the scheduler dies; tasks are written to be idempotent
- **Highly available:** scheduling and execution keep working through node and zone failures
- **Scale:** up to 10k job executions/s sustained, \~73k starts in the first second of an hour and \~23k/s for the next \~30 s (cron bursts, with jitter); most run for seconds, some for minutes

### API

**Core**

- POST /jobs {task_id, schedule: {type: now | at | cron, value, timezone, jitter_ok (default true)}, params} + Idempotency-Key → job_id
- GET /jobs/{id} → the job, its next run and recent executions (status, attempts, last error)
- GET /jobs?status=&from=&to=&cursor= → the user's executions

**Below the line**

- DELETE / PATCH /jobs/{id} (cancel, reschedule)

Auth: user session; tasks are registered ahead of time by developers

### Entities

**Core** (in DynamoDB from DD1, each a separate table)

- **task**: task_id PK, handler (code loaded by a worker pool), pool (its SQS queue, DD4), timeout, max_attempts
- **job**: job_id PK, user_id, task_id, schedule (a time or a cron expression + time zone, jitter_ok), params, created_at
- **idempotency**: (user_id, Idempotency-Key) PK → job_id, expires after \~24 h
- **execution** (one run of a job): execution_id = hash(job_id, scheduled_time), job_id, user_id, scheduled_time, status (pending / queued / running / succeeded / failed), attempt, msg_id (the SQS message that moved it to running), next_attempt_at, last_error, started_at, finished_at

**Used by the deep dives**

- **execution key** (DD1): PK = hour bucket (DD4: hour#shard), SK = scheduled_time#execution_id; GSIs (user_id#n, scheduled_time), n = hash(execution_id) mod 50, and (job_id, scheduled_time) with status; sparse GSI of unfinished runs keyed (s, scheduled_time), s = hash(execution_id) mod 200 (the same as DD4's shard)
- **scheduler lease** (DD2, DD4): shard range PK, owner, expires_at, horizon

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
- Creating a job is one TransactWriteItems: idempotency item (put if absent), job, first execution; a retry returns the same job_id
- Recurring: the next execution (cron in the job's time zone, DST included, plus the job's fixed jitter, DD4) is inserted with an idempotent put before the current one is sent
- Executions are keyed PK = hour bucket, SK = scheduled_time#execution_id, so "due in the next 5 minutes" is a range read on one or two partitions
- GSIs (project status): (user_id#n, scheduled_time) for "my jobs", n = hash(execution_id) mod 50, so an assumed 100k-run tenant at :00 (\~100k inserts + \~300k status writes ≈ 400k over the \~30 s jitter window ≈ 13k/s) spans 50 keys at \~270 writes/s each, under the \~1k WCU/s per-key cap; the API reads all 50 in parallel and merges by scheduled_time, with a cursor that holds the last key per shard. (job_id, scheduled_time) for one job's runs; a sparse GSI of unfinished runs keyed (s, scheduled_time), s = hash(execution_id) mod 200, with s set only until the run finishes, so "overdue" is a range read on each s and no key is hot (\~100k writes/s in the burst ÷ 200 ≈ 500/s per key)
- Status changes are conditional writes (only from the expected status and only if the row's attempt equals the message's, DD3); SQS messages carry the full key and the attempt. TTL \~30 days after a run finishes

**When things fail:** a crash at any point leaves the next run already inserted; a run not yet sent stays pending for the next pass

**Trade-off:** I chose DynamoDB keyed by hour bucket because "what's due" is a cheap range read, on-demand capacity absorbs the :00 burst and TTL is built in. Postgres with an index on scheduled_time also works and is better below \~1k executions/s or when ad-hoc status queries matter; I'd switch if the scale target were 10× lower.

**In the interview:** "I split the job from executions, one row per run, in DynamoDB. An execution's id is a hash of job id and scheduled time, so the same run can never be created twice. Executions are keyed by hour bucket with scheduled time in the sort key, so 'due in the next 5 minutes' is a range read on one or two partitions. Creating a job is one transaction with an idempotency item, so a retried POST returns the same job id. For recurring jobs I insert the next execution before sending the current one, so a crash anywhere leaves the next run already there. I chose DynamoDB over Postgres because on-demand capacity absorbs the :00 burst; below about 1k executions a second, Postgres is simpler. Here I'd do the math: assume a 100k-run tenant at :00, about 400k writes over the 30 second jitter window, about 13k a second, so the user GSI is split 50 ways, about 270 writes a second per key, under the 1k per-key cap."

### Step 2 · DD2 Start on time: a delayed queue

![Step 2 · DD2 Start on time: a delayed queue](diagrams/step-2.png)

#### DD2 · Start within 2 seconds

**Problem:** jobs must start within \~2 s of their time; polling the table every second doesn't scale to 10k jobs/s

**Added:** a job queue (SQS; one per worker pool from DD4) with per-message delay; the Scheduler loads work a few minutes ahead

- Each minute, the Scheduler reads the new slice [last horizon, now + 5 min) plus overdue pending executions (sparse index, scheduled_time < now on each s) and sends each to SQS with DelaySeconds = scheduled_time − now (≤ 15 min), 10 per SendMessageBatch
- Send first, then mark pending → queued (conditional). A crash in between leaves it pending, so it's re-sent; the duplicate is harmless because tasks are idempotent (by execution_id)
- Whoever inserts an execution due before the horizon sends it right away: Job service for new jobs, the Scheduler pass for a recurring job's next run. The horizon is stored with the Scheduler's lease; the Scheduler stores the new horizon before it reads the slice, and Job service inserts first, then reads the horizon, so a run is never missed by both (one sent by both is a harmless duplicate). A new lease holder first re-reads [now, horizon) and sends what is still pending, since the old one may have died after saving the horizon
- Workers long-poll the queue and start a job the moment it appears: typically < 1 s late

**Size:** 10k/s ÷ 10 per batch ≈ 1k send calls/s; 10k/s × 300 s ≈ 3M delayed messages waiting in SQS

**When things fail:** a Scheduler dies mid-pass → the new lease holder sends what is still pending up to the horizon, overdue runs with no delay

**Trade-off:** I chose two tiers, DynamoDB for the long-term schedule and SQS delay for the last few minutes, because SQS is managed, durable and accurate to the second. A Redis sorted set scored by run time (ZRANGEBYSCORE + ZREM in Lua) also works and is better for sub-second precision or delays over 15 min; I'd switch if SQS weren't available.

**In the interview:** "I use two tiers: DynamoDB holds the long-term schedule and an SQS delay queue holds the next few minutes. Each minute the Scheduler reads the new slice up to now plus 5 minutes, plus overdue pending runs, and sends each with DelaySeconds equal to scheduled time minus now, 10 per batch. Workers long-poll, so a job starts typically under a second late. I send first, then mark pending to queued with a conditional write; a crash in between just re-sends, and tasks are idempotent by execution id. A job created inside the horizon is sent right away by whoever inserts it; the Scheduler saves the new horizon before reading, so none slips through. I chose SQS because it's managed and accurate to the second; a Redis sorted set is better for sub-second precision or delays over 15 minutes. Here I'd do the math: 10k executions a second at 10 per batch is about 1k send calls a second, and 5 minutes ahead is about 3M messages waiting."

### Step 3 · DD3 Run at least once: visibility lease, retries

![Step 3 · DD3 Run at least once: visibility lease, retries](diagrams/step-3.png)

#### DD3 · At-least-once execution

**Problem:** workers crash, tasks fail and the Scheduler itself can die; every execution must still run at least once

**Changed:** the SQS visibility timeout is the lease; retries the worker controls; a leased Scheduler leader; a sweeper

- A worker takes a message (carrying attempt m) and moves the execution pending / queued → running, conditional on attempt = m. The same write stores the message's msg_id. While running it calls ChangeMessageVisibility every \~10 s to keep the message hidden \~30 s ahead: that is the lease. After task.timeout the worker stops the handler and treats it as a failed attempt
- Worker dies → heartbeats stop → the message reappears within \~30 s. A worker takes over a running row only if ApproximateReceiveCount > 1 (lease expired) and the message's msg_id and attempt both equal the row's; any other message at the row's attempt, with the row running or finished, is a duplicate (DD2's send-then-mark crash) and is deleted. Takeover is one conditional write that sets running → queued with attempt + 1 and next_attempt_at = now, then it sends a fresh message carrying the new attempt and deletes the old one, so a second crash is handled the same way (a crash before the send leaves the row queued for the sweeper). At max_attempts it goes to a dead-letter queue and is marked failed
- Task fails → the worker marks running → queued with attempt + 1, last_error and next_attempt_at, re-sends with the new attempt and backoff (10 s, 1 min, 5 min), then deletes the old message; after max_attempts → DLQ, failed
- Every status write is also conditional on the row's attempt equalling the message's. A slow worker that was taken over fails that check, so it stops and writes nothing; a message whose attempt is behind the row's is stale and deleted
- Scheduler: 2+ instances, one leader by DynamoDB lease (DD4 splits it into one lease per shard range). Every write that marks a row queued sets next_attempt_at (now for a first send or takeover, the end of the backoff for a retry; for a run sent early, its scheduled_time). A sweeper every \~30 s re-sends queued rows > \~2 min past next_attempt_at, first moving next_attempt_at to now with a conditional write, so a row is re-sent at most once per 2 min. It skips a pool with a real backlog (ApproximateNumberOfMessagesVisible, which leaves out delayed and in-flight messages, above what the pool drains in a minute): those rows are waiting in the queue, not lost; overdue pending rows are left to the Scheduler pass (DD2), running rows to SQS

**Size:** 10k/s × \~5 s ≈ 50k running ÷ one heartbeat per 10 s ≈ 5k ChangeMessageVisibility calls/s sustained; \~165k running at the :00 peak (DD4) ≈ 16.5k/s

**When things fail:** SQS unavailable → executions stay pending in the table and are sent (overdue) when it's back

**Trade-off:** I chose SQS visibility as the lease because SQS already redelivers an unacknowledged message: no lease column, one heartbeat. A lease_expires_at column with sweeper takeover also works and is better when jobs can outrun SQS's 12 h visibility cap or the queue isn't SQS; I'd switch for very long jobs.

**In the interview:** "I use the SQS visibility timeout as the lease. A worker moves the execution to running only if its attempt equals the message's, stores the message id on the row, and calls ChangeMessageVisibility every 10 seconds to stay hidden 30 seconds ahead. If it dies, that same message reappears within 30 seconds and another worker takes over by bumping the attempt and sending a fresh message. Any other message at the same attempt is a duplicate and is deleted, so it never steals a healthy run. If the task fails or times out, it re-sends with the next attempt and backoff of 10 seconds, 1 minute, 5 minutes; after max attempts, a dead-letter queue. Every status write checks the attempt, so a slow, replaced worker can't write. I chose visibility over a lease column because SQS already redelivers; for jobs past its 12-hour cap I'd switch. Here I'd do the math: 50k busy slots heartbeating every 10 seconds is 5k calls a second, about 16k at the :00 peak."

### Step 4 · DD4 Scale to 10k executions/s

![Step 4 · DD4 Scale to 10k executions/s](diagrams/step-4.png)

#### DD4 · Scale to 10k executions/s

**Problem:** 10k executions/s sustained, a cron burst at every hh:00, and enough warm workers at the top of each minute and hour

**Changed:** cron jitter; buckets split into shards, one Scheduler lease per shard range; one SQS queue per worker pool; an autoscaler pre-scales pools from the schedule

- One hour bucket would be a hot partition, so the key becomes hour#shard (0–199), shard = hash(execution_id) mod 200 (a retried insert hits the same key); each Scheduler instance leases a range of shards and reads them in parallel (table and sparse index). Each range's lease item holds that range's horizon (DD2), and Job service reads the horizon for its execution's shard, so the "never missed by both" rule holds per shard
- Workers are long-lived processes with many slots and the task code loaded, in pools per task family, each polling its own SQS queue (the Scheduler sends to the task's pool): 10k/s × \~5 s average ≈ 50k busy slots across a few hundred hosts
- Jitter: cron jobs created with jitter_ok (the default, \~90%) get a fixed offset of hash(job_id) mod 31 s on scheduled_time (derived, so not stored). Assumed \~10M cron jobs, \~5% due at hh:00 → \~500k runs: \~450k over 30 s ≈ 15k/s, \~50k strict at :00:00, + \~8k/s baseline → second 0 wants \~73k starts, seconds 1–30 \~23k/s
- Burst: the Scheduler sends due counts per pool (next 5 min) to the autoscaler, which pre-scales to \~73k + 4 × \~23k ≈ 165k slots before :00 (seconds 0 to 4 at \~5 s per job). That covers second 0's \~73k, and pollers take 10 per receive (\~7.3k calls/s), so strict jobs also start within \~2 s. In flight peaks near second 4 at the same \~165k messages, over one standard queue's \~120k in-flight cap, which is why each pool has its own queue; a pool that alone would pass \~120k gets a second queue

**Size:** \~4 writes per execution ≈ 40k/s sustained, \~100k/s through the burst (\~500/s per shard); with GSIs ≈ 400k WCU, so the table is on-demand

**When things fail:** a pool runs short anyway → messages wait in the queue; an alarm on the visible backlog adds capacity and the delay shows in each execution's start time

**Trade-off:** I chose jitter plus pre-scaling from the known due count because jitter flattens \~500k runs to \~23k/s and the schedule says how many slots to warm. A fixed pool sized for the peak also works and is better for unscheduled bursts; I'd switch if pre-scaling kept missing.

**In the interview:** "An hour bucket would be hot, so the key becomes hour plus a shard from 0 to 199, and each Scheduler instance leases a range of shards, each with its own horizon. Cron jobs that allow it, about 90%, get a fixed 0 to 30 second jitter. The Scheduler sends due counts per pool for the next 5 minutes to the autoscaler, which warms workers before :00. I chose jitter plus pre-scaling over a fixed peak-sized pool because the schedule tells me what to warm. If a pool runs short, messages wait and an alarm adds capacity. Here I'd do the math: assume 10M cron jobs with 5% due at the hour, 500k runs; 450k over 30 seconds is 15k a second, plus 50k strict at second zero and 8k baseline, so second 0 wants 73k starts and then 23k a second. At 5 seconds a run that is about 165k slots and in-flight messages, over one queue's 120k cap, hence a queue per pool."
