# DAG Workflow Scheduler · system design, step by step

**Company tags:** `Mercor`

PDF: [dag-workflow-scheduler.pdf](dag-workflow-scheduler.pdf)

> Part 2 · Design: one Postgres as the source of truth and the work queue; a unique key per occurrence, attempt-numbered leases, and two counters for DAG readiness and run completion

Leases and a sweeper for silent workers follow [Job Scheduler](../job-scheduler/README.md) (DD3), and a DAG of jobs per trigger is also in [CI/CD Workflow System](../ci-cd-workflows/README.md); this design focuses on what differs: exactly one run per occurrence, attempt numbers that fence late workers, two counters, overlap and backfill.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (Mercor onsite, reported Dec 4, 2026; confirm with the interviewer):

1. Users define workflows as DAGs of tasks and attach schedules (cron, fixed interval or one-off)
2. The system starts each run when it is due, and never twice
3. It hands tasks to workers, retries failures, and runs a task only after its parents succeed
4. It applies a policy when a run is still going when the next one is due
5. Follow-ups: backfill 30 days, cancel a running workflow, tasks that take seconds next to tasks that take ten hours

Out of scope: what task code does in external systems (we hand each task a stable idempotency key), a separate queue or broker at this size (DD2 says when to add one)

### Non-functional requirements

- **One run per occurrence:** a run is created at most once per occurrence; occurrences missed during downtime follow `catchup` (DD1)
- **At-least-once tasks:** a task runs **at least once**, so tasks must be idempotent (we hand them a stable key, `run_id:task_id`)
- **Start-time precision:** a few seconds normally, up to about 10 seconds in the top-of-hour burst
- **Calendar-correct:** cron runs in the workflow's time zone; a skipped DST hour fires once at the next valid time, a repeated hour fires once
- **Scale:** 200k workflow definitions, 2M runs a day, about 10 tasks per run: 20M tasks a day (plus retries), about 230 a second on average; about 20k runs fall due at :00; up to 50k tasks running at once, 1 second to 10 hours long

### API

**Core**

- POST /workflows {tasks (task_type, params, max_attempts, lease_secs), edges, overlap_policy (skip, or queue up to max_queued), catchup} → {workflow_id, version}; every save is a new immutable version
- POST /workflows/{id}/schedules {spec: cron, fixed interval or one-off; tz} → {schedule_id}
- POST /runs/{id}/cancel · POST /workflows/{id}/backfill {from, to} (DD3)
- Workers (SQL against Postgres, DD2): claim(task_type, free_slots) → tasks with attempt_no; heartbeat(tasks, attempt_no) → which leases still count; complete / fail(task, attempt_no, permanent?)

**Below the line**

- Run history, status pages and metrics

Every run and task id carries `run_day` (the run's scheduled UTC day), so each lookup hits one partition (DD2)

### Entities

All in one Postgres; the SQL in the deep dives leaves `run_day` out for readability.

**Core**

- **workflow**: `workflows(id, current_version, overlap_policy, max_queued, catchup)`, where `max_queued` only applies to the queue policy
- **task definition**: `task_defs(workflow_id, version, task_id, task_type, params, max_attempts, lease_secs)` and `task_edges(workflow_id, version, parent, child)`: immutable once a version is saved
- **schedule**: `schedules(id, workflow_id, spec, tz, next_fire_at)`, indexed on `next_fire_at`
- **run**: `runs(run_day, id, workflow_id, scheduled_for, version, state, priority, is_backfill, unfinished_tasks)` with key `(run_day, id)` and a unique key on the occurrence (DD1); state is `QUEUED`, `RUNNING`, `SUCCEEDED`, `FAILED`, `SKIPPED` or `CANCELLED`
- **task run**: `task_runs(run_day, run_id, task_id, task_type, state, remaining_deps, attempt_no, max_attempts, lease_until, ready_at)`; state is `PENDING`, `READY`, `LEASED`, `SUCCEEDED`, `FAILED`, `UPSTREAM_FAILED` or `CANCELLED`

**Used by the deep dives**

- **lease** (DD2): `priority` and `lease_secs` copied onto `task_runs` so a claim reads one table; partial indexes `(task_type, priority, ready_at) WHERE state = 'READY'` for claims and `(lease_until) WHERE state = 'LEASED'` for the reaper
- **queued runs** (DD3): partial index on `runs WHERE state = 'QUEUED'` for promotion and the sweeper
- **counters** (DD3): `remaining_deps` (unfinished parents) and `unfinished_tasks` (unfinished tasks)

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · define:** the API saves each workflow version (tasks and edges) and its schedules in Postgres

**Core 2 · trigger:** one scheduler wakes every second, inserts a run and its task rows for each due schedule, and advances `next_fire_at`

**Core 3 · execute and retry:** workers poll for `READY` tasks, mark one `LEASED` and write the result; a failure goes back to `READY` until `max_attempts`

**Core 4 · DAG order and overlap:** after each result the scheduler reloads the run, marks tasks whose parents all succeeded `READY`, and closes the run when every task is final; a run due while the last is active is skipped

**Why one Postgres:** at this size one strong primary on NVMe holds both state and the work queue, so there is no separate queue or coordination service (DD2 says when to add a broker)

**Problems:**

1. One scheduler is a single point of failure; a second instance creates duplicate runs; after downtime missed occurrences are lost or all fire at once
2. A read-then-mark claim lets two workers take one task; a dead worker holds its task forever; a late worker overwrites a newer attempt; and the primary has no standby
3. Rescanning the DAG costs O(tasks) per result and races: two parents finishing together can both miss (or both wake) their child, and two last tasks can both or neither close the run; there is no cancel or backfill

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Trigger each occurrence exactly once

![Step 1 · DD1 Trigger each occurrence exactly once](diagrams/step-1.png)

#### DD1 · Trigger each occurrence exactly once

**Problem:** a run must start when it is due and never twice, across several scheduler instances, restarts, replays and downtime

**Options:** a single leader with an in-memory timer wheel (needs election and failover); scheduler instances polling Postgres with SKIP LOCKED (chosen)

**Changed:** three scheduler instances run the trigger loop with no leader; `runs` gets **unique (workflow_id, scheduled_for, run_day)** (`run_day` is the UTC date of `scheduled_for`, so this is the same rule; two schedules of one workflow firing at the same instant give one run, on purpose, and backfill uses all of the workflow's schedules)

- **The loop:** every second, each instance, in one transaction, locks up to 2,000 due schedules (`WHERE next_fire_at <= now() FOR UPDATE SKIP LOCKED`), advances their `next_fire_at`, and inserts their runs with `ON CONFLICT (workflow_id, scheduled_for, run_day) DO NOTHING`
- **Starting a run:** in the same transaction, lock the batch's workflow rows in workflow_id order (so two instances can't deadlock) and apply the overlap policy (DD3). A run that starts gets one `task_runs` row per task of its pinned version (`remaining_deps` = number of parents, roots `READY`) and `unfinished_tasks` = number of tasks; a queued run gets them when promoted
- **Why it is exactly once:** the occurrence is the identity, so a second insert from another scheduler, a restart or a replay is a no-op
- **Missed occurrences after downtime:** when `next_fire_at` is more than one interval behind, the `catchup` setting decides. `latest` (default) creates the run for the newest missed occurrence and jumps `next_fire_at` past now. `all` does the same and hands the older missed occurrences to the backfill path (DD3), so they run under the backfill limit
- **Time zones:** `next_after` evaluates cron in the schedule's `tz`; a skipped DST hour fires once at the next valid time, a repeated hour fires once

**Size:** about 20k runs fall due at :00. Polling is not the limit (3 instances × 2,000 a tick = 6k a second); the primary's insert rate is. At about 2k runs and 20k task rows a second (22k rows), the burst is created within about 10 seconds

**Trade-off:** I chose scheduler instances polling Postgres with SKIP LOCKED over a single leader with an in-memory timer wheel, because there is no election or failover to get right and the unique key already makes duplicates harmless; the cost is a once-a-second poll and up to about 10 seconds of lag in the :00 burst. A timer wheel is better when start times need sub-second precision; I'd switch if that became a requirement.

**When things fail:** an instance dies mid-batch → its transaction rolls back and another instance takes those schedules next tick; a restart or replay → the insert hits the unique key; all schedulers down → `catchup` decides

**In the interview:** "I make the occurrence the identity: a run's key is the workflow plus its scheduled time, so any number of schedulers can race, restart or replay and only one run is created. Three scheduler instances poll Postgres every second with FOR UPDATE SKIP LOCKED: each locks a batch of due schedules, advances next_fire_at and inserts the runs in one transaction, so there's no leader to elect, and a crashed instance just rolls back. I picked that over a leader with a timer wheel because the unique key already makes duplicates harmless; the cost is a one-second poll. Here I'd do the math: about 20k runs fall due at :00; at roughly 2k runs and 20k task rows a second on the primary they're created within about 10 seconds, which fits the 10-second precision we agreed. After downtime, catchup decides: latest creates only the newest missed run, all sends the older ones to backfill. Cron runs in the workflow's time zone, so a skipped DST hour fires once."

### Step 2 · DD2 Workers, leases and retries

![Step 2 · DD2 Workers, leases and retries](diagrams/step-2.png)

#### DD2 · Workers, leases and retries

**Problem:** two workers must never own the same attempt, a dead worker's task must come back, and a worker that comes back late must not overwrite a newer try; tasks last from 1 second to 10 hours

**Options:** a separate broker (SQS or Kafka) with state kept elsewhere; Postgres as the queue (chosen)

**Changed:** claims bump `attempt_no` and every heartbeat and result is fenced by it; a reaper in each scheduler instance; pools per task type; two synchronous-quorum standbys

- **Claiming:** a worker asks only for as many tasks as it has free slots: one `UPDATE ... SET state = 'LEASED', lease_until = now() + lease_secs, attempt_no = attempt_no + 1` over `SELECT ... WHERE state = 'READY' AND ready_at <= now() AND task_type = :type ORDER BY priority, ready_at LIMIT :free_slots FOR UPDATE SKIP LOCKED`
- **Leases and heartbeats:** short tasks have a 30-second lease and beat every 10 s; long tasks have a 5-minute lease and beat every 60 s. A heartbeat extends `lease_until` only `WHERE attempt_no = :mine AND state = 'LEASED'`; zero rows means stop. Heartbeats are batched per worker process, and lease times use the database clock
- **A worker that comes back late:** completion is `UPDATE ... SET state = 'SUCCEEDED' WHERE ... AND attempt_no = :mine AND state = 'LEASED'`, so attempt 3 updates zero rows once attempt 4 owns the task. A lost reply is retried and sees "already SUCCEEDED with my attempt". A worker also stops itself when no heartbeat has succeeded for two-thirds of its lease, counted from when it sent the last one that succeeded, so it stops before the reaper can re-queue the task, and the key `run_id:task_id` absorbs any overlap in external systems
- **Retries:** a failure is one conditional update: back to `READY` with `ready_at = now() + min(base x 2^attempt, cap)` plus jitter, or `FAILED` after `max_attempts` or on a permanent error (DD3 handles descendants)
- **Reaper:** inside each scheduler instance. It finds expired leases through the `lease_until` partial index and applies the failure rule `WHERE state = 'LEASED' AND attempt_no = :seen AND lease_until < now()`, so a completion or heartbeat that lands first wins and two reapers never act twice
- **Seconds and hours together:** worker pools per task type, each with its own lease length and concurrency, so 10-hour jobs never take quick tasks' slots; long tasks checkpoint so a retry resumes
- **What breaks first:** dead rows, not locks: every state change is a new row version. Aggressive autovacuum, daily partitions by `run_day` and no long transactions keep it healthy; we alert on dead tuples on `task_runs`

**Size:** the :00 burst adds 20k runs × 10 = 200k tasks; finishing over about a minute, claims and completions peak at about 3k a second (vs 230 average). Peak at :00: about 22k inserted rows, 3k claims, 3k completions, 6k counter decrements and up to 5k heartbeat rows a second, roughly 35–40k row writes a second for ten seconds (5–10k otherwise). Batching keeps transactions far fewer; one strong primary on NVMe handles it. Connections: each worker process uses one, through a transaction-mode pooler (PgBouncer), and batches its claims and heartbeats

**Trade-off:** I chose Postgres as the queue over a separate broker, because at 3k claims a second the database we already run gives atomic claim, fencing and state in one place; the cost is vacuum tuning and a ceiling we must load-test. A broker is better past about 10k claims a second; I'd add a dispatcher in front then, keeping Postgres as the truth.

**When things fail:** Postgres failover (30–60 s) → commits are acknowledged only after a quorum standby has them, so an acknowledged claim is never lost and an attempt number is never handed out twice. Short tasks fence themselves and are retried; after a failover the reaper first extends every live lease once, so long tasks are not all re-queued. Buffered completions are re-sent and still count, because they check `attempt_no` and `state`, not `lease_until`

**In the interview:** "Postgres is the queue. A worker claims only as many tasks as it has free slots, with an UPDATE over SELECT FOR UPDATE SKIP LOCKED on a partial index of ready rows, and every claim bumps the attempt number. Heartbeats and results only count if that number and the state still match, so a worker that paused and came back late updates zero rows; it also fences itself before its lease runs out. The reaper retries expired leases with backoff under the same check, and tasks get a stable idempotency key because they run at least once. Here I'd do the math: at :00 that's about 22k inserted rows, 3k claims, 3k completions, 6k counter decrements and up to 5k batched heartbeat rows a second, about 35 to 40k row writes for ten seconds, which one Postgres primary handles. I chose this over a broker because claim, fencing and state sit in one transaction; vacuum breaks first, and near 10k claims a second I'd add a broker."

### Step 3 · DD3 DAG readiness, run completion and overlapping runs

![Step 3 · DD3 DAG readiness, run completion and overlapping runs](diagrams/step-3.png)

#### DD3 · DAG readiness, run completion and overlapping runs

**Problem:** a task must start exactly when its last parent succeeds, a run must close exactly once, and a run that falls due while another is active needs a policy; plus cancel and backfill

**Options:** re-check the DAG or the run on every completion (O(tasks), racy); two counters updated with each result (chosen)

**Added:** two counters changed in the same transaction as each result; one lock order; a per-workflow overlap policy; a sweeper in each scheduler instance

- **One lock order:** schedule, workflow, run, then task rows in key order; within a batch, workflows in id order. Every transaction that changes a run's counters or final state (result, failure, cancel, reaper, promotion) first locks the run row; with about 10 tasks per run that is cheap and removes deadlocks. Claims and heartbeats lock only their own task rows
- **Readiness:** only when the success update changed exactly one row, the same transaction runs `UPDATE task_runs SET remaining_deps = remaining_deps - 1 WHERE run_id = :run AND task_id IN (:children)`, and a child that reaches 0 while `PENDING` becomes `READY` with `ready_at = now()`. Each success is recorded once and the decrement is atomic, so fan-in is exact; the `PENDING` check keeps a failed or cancelled child asleep
- **Failures and run completion:** a final failure marks `PENDING` descendants `UPSTREAM_FAILED` (the guard stops a diamond counting a child twice). Every move to a final state also runs `UPDATE runs SET unfinished_tasks = unfinished_tasks - :n WHERE id = :run RETURNING unfinished_tasks`, where `:n` is the rows actually changed. The run lock orders two last tasks, so exactly one sees zero and closes the run; still under the lock, it writes FAILED if any of the run's tasks is FAILED or UPSTREAM_FAILED, else SUCCEEDED (a cancelled run is already CANCELLED)
- **Overlap and promotion:** the policy is applied under the workflow lock when a live run is created. **skip** (default) records the new run `SKIPPED` if a live run is active (backfill runs have their own limit and don't count); **queue** creates it `QUEUED`, at most `max_queued` (default 1, a newer one replaces it). Right after a run closes, a short transaction takes the workflow lock and starts the oldest queued run of that class (live or backfill) if it is under its limit
- **Cancel:** one transaction sets the run and its unfinished tasks `CANCELLED` and decrements `unfinished_tasks`, so a worker's next heartbeat matches zero rows and it stops (promotion re-checks `QUEUED` under the run lock, so a cancelled queued run never starts)
- **Backfill 30 days:** the API creates the range's occurrences before `next_fire_at` as low-priority `QUEUED` runs with `is_backfill` (the unique key skips existing ones, except that a `SKIPPED` one becomes such a backfill run); under the workflow lock it starts the first 3, and promotion keeps at most 3 active per workflow

**If there's time:** a **parallel** policy (up to N active runs) and **replace** (cancel the active run, then start); retrying a failed run that keeps its successful tasks

**Size:** each completion touches its children (about 10 tasks per run, so a few rows) and one run row; at the :00 peak that is about 3k child decrements and 3k run-counter decrements a second

**Trade-off:** I chose two counters updated with each result over re-checking the DAG or the run on every completion, because each completion is then O(children) and races are settled by row locks we already take; the cost is that every change to a run's tasks must keep the counters right. Re-checking is better when the DAG can change while a run is in flight; I'd switch only if runs stopped pinning their version.

**When things fail:** a crash between closing a run and promoting the next → the run is already closed, and the sweeper starts the oldest queued run of any workflow with a free slot; it also alerts on a running run with zero unfinished tasks; a cancelled worker that was paused → its late completion matches zero rows

**In the interview:** "Each task counts unfinished parents and each run counts unfinished tasks. A success decrements its children in its transaction, and a child that reaches zero while still PENDING becomes READY; every final task state also decrements the run, and whoever sees zero closes it. I chose counters over rescanning the DAG because a completion costs O(children) and races are settled by the run row lock every result transaction already takes, in one lock order, so no deadlocks. A failure marks PENDING descendants UPSTREAM_FAILED, so a diamond isn't counted twice. Here I'd do the math: with 10 tasks per run, the :00 peak adds about 3k child and 3k run decrements a second, small next to claims. Overlap is skip by default or queue with a cap; a short transaction after close promotes the next queued run, and the sweeper covers a crash in between. Cancel marks the run and its tasks CANCELLED, so the next heartbeat stops the worker. Backfill queues low priority runs, at most 3 active per workflow."
