# DAG Workflow Scheduler · system design, step by step

**Company tags:** `Mercor`

PDF: [dag-workflow-scheduler.pdf](dag-workflow-scheduler.pdf)

> Part 2 · Design: one Postgres as the source of truth and the work queue; a unique key per occurrence, attempt-numbered leases, and two counters for DAG readiness and run completion

Leases, heartbeats and a sweeper for silent workers follow the same idea as [Job Scheduler](../job-scheduler/README.md) (DD3), and a run that is a DAG of jobs created once per trigger is also in [CI/CD Workflow System](../ci-cd-workflows/README.md); this design focuses on what differs: one occurrence becomes exactly one run, attempt numbers fence late workers in Postgres, two counters decide DAG readiness and run completion, and policies for overlapping runs and backfill.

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

- **Exactly-once runs:** a run is created at most once per occurrence
- **At-least-once tasks:** a task runs **at least once**, so tasks must be idempotent (we hand them a stable key, `run_id:task_id`)
- **Start-time precision:** a few seconds normally, up to about 10 seconds in the top-of-hour burst
- **Calendar-correct:** cron runs in the workflow's time zone; a skipped DST hour fires once at the next valid time, a repeated hour fires once
- **Scale:** 200k workflow definitions, 2M runs a day, about 10 tasks per run: 20M tasks a day (plus retries), about 230 a second on average; about 20k runs fall due at :00; up to 50k tasks running at once, 1 second to 10 hours long

### API

**Core**

- POST /workflows {tasks (task_type, params, max_attempts, lease_secs), edges, overlap_policy, max_active_runs, catchup, max_queued} → {workflow_id, version}; every save is a new immutable version
- POST /workflows/{id}/schedules {spec: cron, fixed interval or one-off; tz} → {schedule_id}
- POST /runs/{id}/cancel · POST /runs/{id}/retry (a finished run only) · POST /workflows/{id}/backfill {from, to} (DD3)
- Workers (SQL against Postgres, DD2): claim(task_type, free_slots) → tasks with attempt_no; heartbeat(tasks, attempt_no) → which leases still count; complete / fail(task, attempt_no, permanent?)

**Below the line**

- Run history and status pages; metrics: schedule lag (`now - next_fire_at` of the oldest due schedule), claim latency and ready-queue depth per task type, lease expiries a minute (a rise means stuck or overloaded workers), retries and final failures per workflow, runs stuck with zero unfinished tasks (should be none), and dead tuples on `task_runs`

Every run and task id carries `run_day` (the run's scheduled UTC day), so each lookup hits one partition (DD2)

### Entities

All in one Postgres; the SQL in the deep dives leaves `run_day` out for readability.

**Core**

- **workflow**: `workflows(id, tenant, current_version, overlap_policy, max_active_runs, catchup, max_queued)`
- **task definition**: `task_defs(workflow_id, version, task_id, task_type, params, max_attempts, lease_secs)` and `task_edges(workflow_id, version, parent, child)`: immutable once a version is saved
- **schedule**: `schedules(id, workflow_id, spec, tz, next_fire_at)`, indexed on `next_fire_at`
- **run**: `runs(run_day, id, workflow_id, scheduled_for, version, state, priority, is_backfill, unfinished_tasks)` with key `(run_day, id)` and a unique key on the occurrence (DD1)
- **task run**: `task_runs(run_day, run_id, task_id, task_type, priority, state, remaining_deps, attempt_no, max_attempts, lease_secs, lease_owner, lease_until, ready_at)`; `task_type`, `priority` and `lease_secs` are copied in so the claim query reads one table

**Used by the deep dives**

- **lease** (on task_runs, DD2): `attempt_no`, `lease_owner`, `lease_until`; partial index `(task_type, priority, ready_at) WHERE state = 'READY'` for claims and `(lease_until) WHERE state IN ('LEASED', 'CANCEL_REQUESTED')` for the reaper
- **queued runs** (on runs, DD3): partial index `(workflow_id, is_backfill, scheduled_for) WHERE state = 'QUEUED'` for promotion and the sweeper
- **counters** (DD3): `task_runs.remaining_deps` (unfinished parents) and `runs.unfinished_tasks` (unfinished tasks)

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · define:** the API saves each workflow version (tasks and edges) and its schedules in Postgres

**Core 2 · trigger:** one scheduler process wakes every second, finds schedules with `next_fire_at <= now()`, inserts a run and its task rows (roots `READY`), and advances `next_fire_at`

**Core 3 · execute and retry:** workers poll for `READY` tasks, mark one `RUNNING`, run it and write the result; a failed task goes back to `READY` until `max_attempts`

**Core 4 · DAG order and overlap:** after each result the scheduler reloads the run's tasks and edges, marks tasks whose parents all succeeded `READY`, and closes the run when every task is final; a run that falls due while the last one is active is skipped

**Why one Postgres:** at this size one strong Postgres primary on NVMe is enough for both state and the work queue, so there is no separate queue or coordination service (DD2 says what breaks first and when to add a broker)

**Problems:**

1. One scheduler is a single point of failure; a second instance for availability creates duplicate runs, and after downtime missed occurrences are either lost or all fire at once
2. A read-then-mark claim lets two workers take the same task; a worker that dies holds its task forever; a worker that paused and came back late overwrites a newer attempt's result; and the one Postgres primary has no standby, so losing its host stops everything and can lose acknowledged claims
3. Rescanning the DAG after every result costs O(tasks) per completion and races: two parents finishing together can both miss (or both wake) their child, and two last tasks can both or neither close the run; only "skip" exists for overlap, with no cancel and no backfill

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Trigger each occurrence exactly once

![Step 1 · DD1 Trigger each occurrence exactly once](diagrams/step-1.png)

#### DD1 · Trigger each occurrence exactly once

**Problem:** a run must start when it is due and never twice, across several scheduler instances, restarts, replays and downtime

**Options:** a single leader with an in-memory timer wheel (needs election and failover); scheduler instances polling Postgres with SKIP LOCKED (chosen)

**Changed:** three scheduler instances run the trigger loop with no leader; `runs` gets **unique (workflow_id, scheduled_for, run_day)** (`run_day` is the UTC date of `scheduled_for`, so this is the same rule; a `CHECK (run_day = (scheduled_for AT TIME ZONE 'UTC')::date)` keeps every writer computing it the same way, whatever its session time zone)

The loop: each instance runs this every second, as a set (not row by row):

```sql
BEGIN;
WITH due AS (
  SELECT id, workflow_id, spec, tz, next_fire_at FROM schedules
   WHERE next_fire_at <= now()
   ORDER BY next_fire_at LIMIT 2000
   FOR UPDATE SKIP LOCKED),
adv AS (                                   -- advance exactly the rows this statement locked
  UPDATE schedules s SET next_fire_at = next_after(d.spec, d.tz, now())
    FROM due d WHERE s.id = d.id)
INSERT INTO runs (workflow_id, scheduled_for, run_day, version, state)
SELECT d.workflow_id, f.t, (f.t AT TIME ZONE 'UTC')::date, w.current_version, 'NEW'
  FROM due d JOIN workflows w ON w.id = d.workflow_id
  CROSS JOIN LATERAL (SELECT fire_time(d.spec, d.tz, d.next_fire_at, w.catchup) AS t) f  -- see "missed occurrences"
ON CONFLICT (workflow_id, scheduled_for, run_day) DO NOTHING
RETURNING id, run_day, workflow_id;
-- then "start runs" below for the returned ids
COMMIT;
```

- **Starting a run:** for each returned run, in the same transaction, lock the workflow row (`SELECT ... FROM workflows WHERE id = ? FOR UPDATE`, in id order) and apply the overlap policy (DD3). Only a run that actually starts gets its `task_runs` rows: one per task of its version, `remaining_deps` = number of parents, roots `READY` with `ready_at = now()`, and `runs.unfinished_tasks` = number of tasks. A queued run gets its task rows when it is promoted
- **Pinned version:** a run pins the version it started with, so editing a workflow never changes a run in flight
- **Why it is exactly once:** the occurrence is the identity. The unique key `(workflow_id, scheduled_for)` makes a second insert a no-op, from two schedulers, a restart or a replay. The row lock on the schedule keeps `next_fire_at` moving forward only, so a slow instance cannot create a run for an occurrence another instance chose to skip; SKIP LOCKED lets three instances share the work with no leader
- **Missed occurrences after downtime:** normally `fire_time(...)` is just `next_fire_at`, and `next_after` is the first occurrence after now. When it is more than one interval behind, the `catchup` setting decides. `latest` (default) computes the newest missed occurrence, creates the run for it, and jumps `next_fire_at` past now. `all` also creates the live run for the newest occurrence, and hands the older missed occurrences to the backfill path (DD3) so they are not skipped by the overlap policy and run under the backfill limit
- **Time zones:** `next_after` and `fire_time` evaluate cron in the schedule's `tz`; a skipped DST hour fires once at the next valid time, a repeated hour fires once

**Size:** about 20k runs fall due at :00. Polling is not the limit (three instances × 2,000 schedules per tick could pick up 6k a second); the primary's insert rate is. Budgeting about 2k runs and 20k task rows a second (about 22k inserted rows a second), the burst is created within about 10 seconds

**Trade-off:** I chose scheduler instances polling Postgres with SKIP LOCKED over a single leader with an in-memory timer wheel, because there is no election or failover to get right and the unique key already makes duplicates harmless; the cost is a once-a-second poll and up to about 10 seconds of lag in the :00 burst. A timer wheel is better when start times need sub-second precision; I'd switch if that became a requirement.

**When things fail:** an instance dies mid-batch → its transaction rolls back, the row locks are released and another instance takes those schedules on its next tick; a restart or replay → the insert hits the unique key and does nothing; all schedulers down for a while → `catchup` decides what runs when they come back

**In the interview:** "I make the occurrence the identity: a run's key is the workflow plus its scheduled time, so any number of schedulers can race, restart or replay and only one run is created. Three scheduler instances poll Postgres every second with FOR UPDATE SKIP LOCKED: each locks a batch of due schedules, advances next_fire_at and inserts the runs in one transaction, so there's no leader to elect, and a crashed instance just rolls back. I picked that over a leader with a timer wheel because the unique key already makes duplicates harmless; the cost is a one-second poll. Here I'd do the math: about 20k runs fall due at :00; at roughly 2k runs and 20k task rows a second on the primary they're created within about 10 seconds, which fits the 10-second precision we agreed. After downtime, catchup decides: latest creates only the newest missed run, all sends the older ones to backfill. Cron runs in the workflow's time zone, so a skipped DST hour fires once."

### Step 2 · DD2 Workers, leases and retries

![Step 2 · DD2 Workers, leases and retries](diagrams/step-2.png)

#### DD2 · Workers, leases and retries

**Problem:** two workers must never own the same attempt, a dead worker's task must come back, and a worker that comes back late must not overwrite a newer try; tasks last from 1 second to 10 hours

**Options:** a separate broker (SQS or Kafka) with state kept elsewhere; Postgres as the queue (chosen)

**Changed:** workers claim with a conditional UPDATE that bumps `attempt_no`; every heartbeat and result is fenced by that number; a reaper inside each scheduler instance handles expired leases; pools are per task type; Postgres gets two synchronous-quorum standbys

Claiming: a worker asks only for as many tasks as it has free slots, so it never holds a lease on work it has not started. Pools are per task type, so one claim reads one type, and the partial index returns rows already in `(priority, ready_at)` order:

```sql
UPDATE task_runs t SET state = 'LEASED', lease_owner = :worker,
       lease_until = now() + t.lease_secs * interval '1 second', attempt_no = attempt_no + 1
 WHERE (run_id, task_id) IN (
   SELECT run_id, task_id FROM task_runs              -- also selects run_day
    WHERE state = 'READY' AND ready_at <= now() AND task_type = :type
    ORDER BY priority, ready_at LIMIT :free_slots FOR UPDATE SKIP LOCKED)
RETURNING run_id, task_id, attempt_no;
```

- **Leases and heartbeats:** every task heartbeats: short tasks have a 30-second lease and beat every 10 s; long tasks have a 5-minute lease and beat every 60 s. A heartbeat extends `lease_until` only `WHERE attempt_no = :mine AND state = 'LEASED'`; zero rows means stop. Heartbeats are batched into one UPDATE per worker process every 10 s; the batch first locks its rows with `SELECT ... ORDER BY run_id, task_id FOR UPDATE` (Postgres has no ORDER BY on UPDATE), so it takes task rows in the same order as everyone else. All lease times use the database clock (`now()`); a worker never compares `lease_until` with its own clock
- **A worker that comes back late:** completion is conditional: `UPDATE ... SET state = 'SUCCEEDED' WHERE run_id = ? AND task_id = ? AND attempt_no = :mine AND state = 'LEASED'`. If the worker paused and attempt 4 now owns the task, attempt 3 updates zero rows and its result is dropped. If the completion committed but the reply was lost, the retry sees "already SUCCEEDED with my attempt" and treats it as success
- **Self-fencing:** a paused worker can still act before it learns it lost the lease, so it also fences itself: if no heartbeat has succeeded for `lease - margin`, measured on its monotonic clock from when it *sent* the last heartbeat that succeeded (the server set `lease_until` after that), it stops starting side effects and aborts. The attempt number goes to stores that support conditional writes; for the rest, overlap of two attempts is possible and the task's idempotency key `run_id:task_id` must absorb it
- **Retries:** a worker reports failure with one conditional update: back to `READY` with `ready_at = now() + min(base x 2^attempt, cap)` plus jitter, or `FAILED` after `max_attempts` or on a permanent error; a final failure marks descendants `UPSTREAM_FAILED` (DD3)
- **Reaper:** inside each scheduler instance, it handles silent workers. It reads expired leases without locking, through the `lease_until` partial index (`state = 'LEASED' AND lease_until < now() - :grace`), then for each run takes the run lock first (the lock order in DD3) and applies the same rule as a reported failure (retry with backoff while `attempt_no < max_attempts`, otherwise `FAILED`) with `WHERE state = 'LEASED' AND attempt_no = :seen AND lease_until < now() - :grace`. A completion that lands first wins, and two reapers never act twice, because the WHERE fences
- **Seconds and hours together:** separate worker pools by task type with their own lease length and concurrency, so 10-hour jobs never take the slots of quick tasks. Long tasks write checkpoints so a retry resumes instead of starting over
- **Partitions:** `runs` and `task_runs` are partitioned by `run_day`, the run's scheduled day. Workers and the API carry `run_day` with every run and task id, and every lookup includes it, so every lookup by id touches one partition; the claim and the reaper's scan read the small per-partition partial indexes and merge them. A partition is dropped after the retention window, and only once all its runs are final; backfill is limited to that window
- **What breaks first:** not lock contention but dead rows. Every state change is a new row version, autovacuum falls behind, and claims scan dead tuples. Aggressive autovacuum on `task_runs`, daily partitions and no long transactions on the primary keep it healthy. I would load-test the ceiling; around 10k claims a second I would add a dispatcher that pushes READY rows to a broker (SQS or Kafka), with Postgres still the truth for state and fencing

**Size:** up to 50k tasks running at once. The :00 burst adds 20k runs × 10 = 200k tasks; if they finish over about a minute, claims and completions peak at about 3k a second (vs about 230 on average). Peak write load at :00: about 22k inserted rows a second (runs and task rows), 3k claims, 3k completions, about 3k child decrements, 3k run-counter decrements and up to 5k heartbeat rows: roughly 35–40k row writes a second for those ten seconds; about 5–10k the rest of the time. Claims, heartbeats and run creation are batched, so transactions are far fewer. That fits one strong Postgres primary on NVMe with two synchronous-quorum standbys

**Trade-off:** I chose Postgres as the queue over a separate broker, because at 3k claims a second the database we already run gives atomic claim, fencing and state in one place; the cost is vacuum tuning and a ceiling we must load-test. A broker is better past about 10k claims a second; I'd add a dispatcher in front then, keeping Postgres as the truth.

**When things fail:** Postgres failover → commits are acknowledged only after a quorum standby has them (`synchronous_standby_names = 'ANY 1 (s1, s2)'`), so an acknowledged claim is never lost and an attempt number is never handed out twice. A failover takes 30–60 s. Short tasks still running fence themselves and are retried, which is cheap and correct. Long tasks (5-minute leases) keep working and retry heartbeats, and after a failover the reaper (in the scheduler instances) first extends every live lease once, so it does not re-queue them all. Completions buffered during the outage are re-sent and still count, because they check `attempt_no` and `state`, not `lease_until`

**In the interview:** "Postgres is the queue. A worker claims only as many tasks as it has free slots, with an UPDATE over SELECT FOR UPDATE SKIP LOCKED on a partial index of ready rows, and every claim bumps the attempt number. Heartbeats and results only count if that number and the state still match, so a worker that paused and came back late updates zero rows; it also fences itself before its lease runs out. The reaper retries expired leases with backoff under the same check, and tasks get a stable idempotency key because they run at least once. Here I'd do the math: at :00 that's about 22k inserted rows, 3k claims, 3k completions, 6k counter decrements and up to 5k batched heartbeat rows a second, about 35 to 40k row writes for ten seconds, which one Postgres primary handles. I chose this over a broker because claim, fencing and state sit in one transaction; vacuum breaks first, and near 10k claims a second I'd add a broker."

### Step 3 · DD3 DAG readiness, run completion and overlapping runs

![Step 3 · DD3 DAG readiness, run completion and overlapping runs](diagrams/step-3.png)

#### DD3 · DAG readiness, run completion and overlapping runs

**Problem:** a task must start exactly when its last parent succeeds, a run must close exactly once, and a run that falls due while another is active needs a policy; plus cancel, retry and backfill

**Options:** re-check the DAG or the run on every completion (O(tasks), racy); two counters updated with each result (chosen)

**Added:** `remaining_deps` per task and `unfinished_tasks` per run, changed in the same transaction as each result; one lock order everywhere; a per-workflow overlap policy; a sweeper inside each scheduler instance

- **One lock order everywhere:** schedule row, then workflow row, then run row, then task rows (in `run_id, task_id` order; a statement that touches several rows locks them first with `SELECT ... ORDER BY run_id, task_id FOR UPDATE`). Every transaction that changes a run's tasks (completion, failure, reaper, cancel, retry) first takes `SELECT 1 FROM runs WHERE id = ? FOR UPDATE`. With about 10 tasks per run, serialising per run costs little, and it removes deadlocks between completions, cancel and fan-in

Readiness without rescanning: only when the conditional success update changed exactly one row, the same transaction (already holding the run lock) runs:

```sql
UPDATE task_runs SET remaining_deps = remaining_deps - 1,
       state    = CASE WHEN remaining_deps = 1 AND state = 'PENDING' THEN 'READY' ELSE state END,
       ready_at = CASE WHEN remaining_deps = 1 AND state = 'PENDING' THEN now() ELSE ready_at END
 WHERE run_id = ? AND task_id IN (:children);
```

- **Exact fan-in:** each success is recorded once and the decrement is atomic, so fan-in is exact. The `state = 'PENDING'` check keeps a child that is already `UPSTREAM_FAILED` or `CANCELLED` from waking up. Work per success is the number of children
- **Failures downstream:** when a task ends `FAILED`, the same transaction runs `UPDATE task_runs SET state = 'UPSTREAM_FAILED' WHERE run_id = ? AND task_id IN (:descendants) AND state = 'PENDING'`. The `state = 'PENDING'` guard matters in a diamond (A→C, B→C): when B fails after A, C is already `UPSTREAM_FAILED` and is not counted again
- **Run completion:** every move to a final task state (`SUCCEEDED`, `FAILED`, `UPSTREAM_FAILED`, `CANCELLED`) also runs `UPDATE runs SET unfinished_tasks = unfinished_tasks - :n WHERE id = ? RETURNING unfinished_tasks`, where `:n` is always the number of task rows the transaction's updates actually changed, never the size of a descendant or task list. The row lock on the run orders two last tasks finishing together, so exactly one transaction sees zero and sets the run `SUCCEEDED`, `FAILED` or `CANCELLED`
- **Promotion:** a separate short transaction right after it, taking the workflow lock first (the lock order): it starts the oldest queued run of the same class, live or backfill, if that class is under its limit, and creates its task rows
- **Overlapping runs:** a per-workflow policy for live runs, applied under the workflow lock when a run is created. Backfill runs have their own queue and limit and do not count here:
  - **skip** (default): if an active run exists, the new run is recorded `SKIPPED`
  - **queue:** created `QUEUED`, at most `max_queued` (default 1; a newer one replaces the queued one), so a slow workflow cannot pile up runs
  - **parallel:** up to `max_active_runs` at once; beyond that the run is queued as above
  - **replace:** request cancel of the active run; the new run waits as queued until the old one is `CANCELLED`, so the two never overlap
- **Cancel:** a `QUEUED` run has no task rows, so cancel is `UPDATE runs SET state = 'CANCELLED' WHERE id = ? AND state = 'QUEUED'`; promotion locks the run it picked and re-checks `state = 'QUEUED'` before creating task rows, moving to the next queued run if the check fails. For a running run, one transaction sets it `CANCELLING` and runs `UPDATE task_runs SET state = CASE WHEN state = 'LEASED' THEN 'CANCEL_REQUESTED' ELSE 'CANCELLED' END WHERE run_id = ? AND state IN ('PENDING','READY','LEASED')` (decrementing `unfinished_tasks` by the number of rows it set `CANCELLED`). Claims skip those rows, and heartbeats and completions match nothing, which is the stop signal. The worker then acknowledges with `UPDATE ... SET state = 'CANCELLED' WHERE ... AND attempt_no = :mine AND state = 'CANCEL_REQUESTED'`, so a run is cancelled within one heartbeat; the reaper moves expired `CANCEL_REQUESTED` rows to `CANCELLED` as the fallback, never back to ready
- **Retry a failed run:** allowed only on a finished run, under the workflow lock and the same overlap check. `FAILED`, `UPSTREAM_FAILED` and `CANCELLED` tasks go back to `PENDING` (or `READY`), `remaining_deps` counts only parents that have not succeeded, `max_attempts = attempt_no + retries` (the attempt number never goes down, because fencing depends on it), and `unfinished_tasks` is reset. Successful tasks are not run again
- **Backfill 30 days:** the API generates the occurrences of the workflow's schedules in the range (30 for a daily workflow, 720 for an hourly one), skips dates that already have a run (the unique key), and creates them `QUEUED` with `is_backfill` at low priority. It locks those schedule rows first, in id order (the trigger's SKIP LOCKED then just skips them for one tick), and covers, for each schedule, only times before its `next_fire_at`, so it never races the trigger for an occurrence. Under the workflow lock it starts the first 3 at once; each finished backfill run promotes the next backfill run, so at most 3 are active per workflow, plus a per-tenant cap. `max_queued` applies to live runs only. The limit is what protects workers; priority only puts live work first

**Size:** each completion touches its children (about 10 tasks per run, so a few rows) and one run row; at the :00 peak that is about 3k child decrements and 3k run-counter decrements a second

**Trade-off:** I chose two counters (unfinished parents per task, unfinished tasks per run) updated with each result over re-checking the DAG or the run on every completion, because each completion is then O(children) and races are settled by row locks we already take; the cost is that retrying a subtree must recompute the counters. Re-checking is better when the DAG can change while a run is in flight; I'd switch only if runs stopped pinning their version.

**When things fail:** a crash between the completion transaction and the promotion transaction → the run is already closed (same transaction as its last task), and the sweeper starts the oldest queued run of any workflow with a queued run and a free slot, so it is harmless; it also alerts on any run with zero unfinished tasks still marked running (should never happen); a worker that never acknowledges a cancel → the reaper moves its expired `CANCEL_REQUESTED` row to `CANCELLED`

**In the interview:** "Each task counts its unfinished parents and each run counts its unfinished tasks. A success decrements its children in the same transaction, and a child that reaches zero while still PENDING becomes READY; every final task state also decrements the run, and whoever sees zero closes it and promotes the next queued run. I chose counters over rescanning the DAG because a completion costs O(children) and races are settled by the run row lock every transaction already takes, in one lock order, so no deadlocks. Here I'd do the math: with about 10 tasks per run, the :00 peak adds about 3k child and 3k run decrements a second, small next to the claims. A failure marks PENDING descendants UPSTREAM_FAILED, so a diamond isn't counted twice. Overlap is per workflow: skip by default, queue, parallel or replace. Cancel flips leased tasks to CANCEL_REQUESTED, so the next heartbeat stops the worker. A 30-day backfill queues runs at low priority, at most 3 active per workflow."
