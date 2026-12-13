# DAG Workflow Scheduler · system design

**Company tags:** `Mercor`

Source: Mercor onsite, reported Dec 4, 2026

> Summary: one Postgres database holds schedules, runs and task attempts, and is the only source of truth and the work queue. Each scheduled occurrence becomes exactly one run because the run's key is (workflow, scheduled time). Workers claim tasks with leases; every claim gets a new attempt number, and a heartbeat or result counts only if its attempt number is still current. Two counters, updated in the same transaction as each task's result, decide the rest: unfinished parents per task (zero means ready) and unfinished tasks per run (zero means the run is over and the next queued run can start).

Diagrams are Mermaid. Leases, heartbeats and a sweeper for silent workers follow the same idea as [Job Scheduler](../job-scheduler/README.md) (DD3), and a run that is a DAG of jobs created once per trigger is also in [CI/CD Workflow System](../ci-cd-workflows/README.md); this design focuses on what differs: one occurrence becomes exactly one run, attempt numbers fence late workers in Postgres, two counters decide DAG readiness and run completion, and policies for overlapping runs and backfill.

## The prompt

Users define workflows as DAGs of tasks and attach schedules (cron, fixed interval or one-off). The system starts each run when it is due and never twice, hands tasks to workers, retries failures, runs a task only after its parents succeed, and applies a policy when a run is still going when the next one is due. Follow-ups: backfill 30 days, cancel a running workflow, tasks that take seconds next to tasks that take ten hours.

Agreed guarantees: a run is created at most once per occurrence; a task runs **at least once**, so tasks must be idempotent (we hand them a stable key). Start-time precision: a few seconds normally, up to about 10 seconds in the top-of-hour burst. Cron runs in the workflow's time zone; a skipped DST hour fires once at the next valid time, a repeated hour fires once.

## Scale

- 200k workflow definitions, 2M runs a day, about 10 tasks per run: 20M tasks a day (plus retries), about 230 a second on average
- Cron alignment: about 20k runs fall due at :00. They are created within about 10 seconds (about 2k runs and 20k task rows a second), and claims peak at about 3k tasks a second
- Up to 50k tasks running at once, 1 second to 10 hours long. Heartbeats: short tasks every 10 s, long tasks every 60 s, batched into one UPDATE per worker process every 10 s
- Peak write load at :00: about 22k inserted rows a second (runs and task rows), 3k claims, 3k completions, about 3k child decrements, 3k run-counter decrements and up to 5k heartbeat rows: roughly 35–40k row writes a second for those ten seconds; about 5–10k the rest of the time. Claims, heartbeats and run creation are batched, so transactions are far fewer

That fits one strong Postgres primary on NVMe with two synchronous-quorum standbys, so there is no separate queue or coordination service at this size. Deep dive 2 says what breaks first and when to add a broker.

```mermaid
flowchart LR
  U[User / API] --> API[API servers]
  API --> DB[(Postgres: workflows, schedules, runs, task_runs)]
  S[Scheduler instances x3: trigger loop + reaper] --> DB
  W[Worker pools by task type] -->|claim / heartbeat / complete| DB
  W --> Ext[Task code and external systems]
```

## Data model

- `workflows(id, tenant, current_version, overlap_policy, max_active_runs, catchup, max_queued)`
- `task_defs(workflow_id, version, task_id, task_type, params, max_attempts, lease_secs)` and `task_edges(workflow_id, version, parent, child)`: immutable once a version is saved
- `schedules(id, workflow_id, spec, tz, next_fire_at)`, indexed on `next_fire_at`
- `runs(run_day, id, workflow_id, scheduled_for, version, state, priority, is_backfill, unfinished_tasks)` with key `(run_day, id)` and **unique (workflow_id, scheduled_for, run_day)** (`run_day` is the UTC date of `scheduled_for`, so this is the same rule; a `CHECK (run_day = (scheduled_for AT TIME ZONE 'UTC')::date)` keeps every writer computing it the same way, whatever its session time zone)
- `task_runs(run_day, run_id, task_id, task_type, priority, state, remaining_deps, attempt_no, max_attempts, lease_secs, lease_owner, lease_until, ready_at)`; `task_type`, `priority` and `lease_secs` are copied in so the claim query reads one table
- Partial index `(task_type, priority, ready_at) WHERE state = 'READY'`

A run pins the version it started with, so editing a workflow never changes a run in flight. `runs` and `task_runs` are partitioned by `run_day`, the run's scheduled day. Workers and the API carry `run_day` with every run and task id, and every lookup includes it, so every query except the claim touches one partition; the claim reads the small per-partition partial indexes and merges them. (The SQL below leaves `run_day` out for readability.) A partition is dropped after the retention window, and only once all its runs are final; backfill is limited to that window.

## Deep dive 1 · Trigger each occurrence exactly once

**The loop:** three scheduler instances run this every second, as a set (not row by row):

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
  CROSS JOIN LATERAL (SELECT fire_time(d.spec, d.tz, d.next_fire_at) AS t) f  -- see "missed occurrences"
ON CONFLICT (workflow_id, scheduled_for, run_day) DO NOTHING
RETURNING id, run_day, workflow_id;
-- then "start runs" below for the returned ids
COMMIT;
```

**Starting a run:** for each returned run, in the same transaction, lock the workflow row (`SELECT ... FROM workflows WHERE id = ? FOR UPDATE`, in id order) and apply the overlap policy (deep dive 3). Only a run that actually starts gets its `task_runs` rows: one per task of its version, `remaining_deps` = number of parents, roots `READY` with `ready_at = now()`, and `runs.unfinished_tasks` = number of tasks. A queued run gets its task rows when it is promoted.

**Why it is exactly once:** the occurrence is the identity. The unique key `(workflow_id, scheduled_for)` makes a second insert a no-op, from two schedulers, a restart or a replay. The row lock on the schedule keeps `next_fire_at` moving forward only, so a slow instance cannot create a run for an occurrence another instance chose to skip; SKIP LOCKED lets three instances share the work with no leader.

**Missed occurrences after downtime:** normally `fire_time(...)` is just `next_fire_at`, and `next_after` is the first occurrence after now. When it is more than one interval behind, the `catchup` setting decides. `latest` (default) computes the newest missed occurrence, creates the run for it, and jumps `next_fire_at` past now. `all` also creates the live run for the newest occurrence, and hands the older missed occurrences to the backfill path (deep dive 3) so they are not skipped by the overlap policy and run under the backfill limit.

**Trade-off:** I chose scheduler instances polling Postgres with SKIP LOCKED over a single leader with an in-memory timer wheel, because there is no election or failover to get right and the unique key already makes duplicates harmless; the cost is a once-a-second poll and up to about 10 seconds of lag in the :00 burst.

**In the interview:** "A run's key is the workflow plus its scheduled time, so any number of schedulers can race and only one run is created."

## Deep dive 2 · Workers, leases and retries

**Claiming:** a worker asks only for as many tasks as it has free slots, so it never holds a lease on work it has not started. Pools are per task type, so one claim reads one type, and the partial index returns rows already in `(priority, ready_at)` order:

```sql
UPDATE task_runs t SET state = 'LEASED', lease_owner = :worker,
       lease_until = now() + t.lease_secs * interval '1 second', attempt_no = attempt_no + 1
 WHERE (run_id, task_id) IN (
   SELECT run_id, task_id FROM task_runs              -- also selects run_day
    WHERE state = 'READY' AND ready_at <= now() AND task_type = :type
    ORDER BY priority, ready_at LIMIT :free_slots FOR UPDATE SKIP LOCKED)
RETURNING run_id, task_id, attempt_no;
```

**Leases and heartbeats:** every task heartbeats: short tasks have a 30-second lease and beat every 10 s; long tasks have a 5-minute lease and beat every 60 s. A heartbeat extends `lease_until` only `WHERE attempt_no = :mine AND state = 'LEASED'`; zero rows means stop. The batched heartbeat first locks its rows with `SELECT ... ORDER BY run_id, task_id FOR UPDATE` (Postgres has no ORDER BY on UPDATE), so it takes task rows in the same order as everyone else. All lease times use the database clock (`now()`); a worker never compares `lease_until` with its own clock.

**A worker that comes back late:** completion is conditional: `UPDATE ... SET state = 'SUCCEEDED' WHERE run_id = ? AND task_id = ? AND attempt_no = :mine AND state = 'LEASED'`. If the worker paused and attempt 4 now owns the task, attempt 3 updates zero rows and its result is dropped. If the completion committed but the reply was lost, the retry sees "already SUCCEEDED with my attempt" and treats it as success. A paused worker can still act before it learns it lost the lease, so it also fences itself: if no heartbeat has succeeded for `lease - margin`, measured on its monotonic clock from when it *sent* the last heartbeat that succeeded (the server set `lease_until` after that), it stops starting side effects and aborts. The attempt number goes to stores that support conditional writes; for the rest, overlap of two attempts is possible and the task's idempotency key `run_id:task_id` must absorb it.

**Retries:** a worker reports failure with one conditional update: back to `READY` with `ready_at = now() + min(base x 2^attempt, cap)` plus jitter, or `FAILED` after `max_attempts` or on a permanent error; a final failure marks descendants `UPSTREAM_FAILED` (deep dive 3). The reaper (inside each scheduler instance) handles silent workers. It reads expired leases without locking (`state = 'LEASED' AND lease_until < now() - :grace`), then for each run takes the run lock first (the lock order in deep dive 3) and applies the same rule as a reported failure (retry with backoff while `attempt_no < max_attempts`, otherwise `FAILED`) with `WHERE state = 'LEASED' AND attempt_no = :seen AND lease_until < now() - :grace`. A completion that lands first wins, and two reapers never act twice, because the WHERE fences.

**Postgres failover:** commits are acknowledged only after a quorum standby has them (`synchronous_standby_names = 'ANY 1 (s1, s2)'`), so an acknowledged claim is never lost and an attempt number is never handed out twice. A failover takes 30–60 s. Short tasks still running fence themselves and are retried, which is cheap and correct. Long tasks (5-minute leases) keep working and retry heartbeats, and the new primary's reaper first extends every live lease once, so it does not re-queue them all. Completions buffered during the outage are re-sent and still count, because they check `attempt_no` and `state`, not `lease_until`.

**Seconds and hours together:** separate worker pools by task type with their own lease length and concurrency, so 10-hour jobs never take the slots of quick tasks. Long tasks write checkpoints so a retry resumes instead of starting over.

**What breaks first:** not lock contention but dead rows. Every state change is a new row version, autovacuum falls behind, and claims scan dead tuples. Aggressive autovacuum on `task_runs`, daily partitions and no long transactions on the primary keep it healthy. I would load-test the ceiling; around 10k claims a second I would add a dispatcher that pushes READY rows to a broker (SQS or Kafka), with Postgres still the truth for state and fencing.

**Trade-off:** I chose Postgres as the queue over a separate broker, because at 3k claims a second the database we already run gives atomic claim, fencing and state in one place; the cost is vacuum tuning and a ceiling we must load-test.

**In the interview:** "Each claim bumps an attempt number; heartbeats and results only count if it still matches, so a late worker can't overwrite a newer try."

## Deep dive 3 · DAG readiness, run completion and overlapping runs

**One lock order everywhere:** schedule row, then workflow row, then run row, then task rows (in `run_id, task_id` order; a statement that touches several rows locks them first with `SELECT ... ORDER BY run_id, task_id FOR UPDATE`). Every transaction that changes a run's tasks (completion, failure, reaper, cancel, retry) first takes `SELECT 1 FROM runs WHERE id = ? FOR UPDATE`. With about 10 tasks per run, serialising per run costs little, and it removes deadlocks between completions, cancel and fan-in.

**Readiness without rescanning:** only when the conditional success update changed exactly one row, the same transaction (already holding the run lock) runs:

```sql
UPDATE task_runs SET remaining_deps = remaining_deps - 1,
       state    = CASE WHEN remaining_deps = 1 AND state = 'PENDING' THEN 'READY' ELSE state END,
       ready_at = CASE WHEN remaining_deps = 1 AND state = 'PENDING' THEN now() ELSE ready_at END
 WHERE run_id = ? AND task_id IN (:children);
```

Each success is recorded once and the decrement is atomic, so fan-in is exact. The `state = 'PENDING'` check keeps a child that is already `UPSTREAM_FAILED` or `CANCELLED` from waking up. Work per success is the number of children.

**Failures downstream:** when a task ends `FAILED`, the same transaction runs `UPDATE task_runs SET state = 'UPSTREAM_FAILED' WHERE run_id = ? AND task_id IN (:descendants) AND state = 'PENDING'`. The `state = 'PENDING'` guard matters in a diamond (A→C, B→C): when B fails after A, C is already `UPSTREAM_FAILED` and is not counted again.

**Run completion:** every move to a final task state (`SUCCEEDED`, `FAILED`, `UPSTREAM_FAILED`, `CANCELLED`) also runs `UPDATE runs SET unfinished_tasks = unfinished_tasks - :n WHERE id = ? RETURNING unfinished_tasks`, where `:n` is always the number of task rows the transaction's updates actually changed, never the size of a descendant or task list. The row lock on the run orders two last tasks finishing together, so exactly one transaction sees zero and sets the run `SUCCEEDED`, `FAILED` or `CANCELLED`. Promotion is a separate short transaction right after it, taking the workflow lock first (the lock order): it starts the oldest queued run of the same class, live or backfill, if that class is under its limit, and creates its task rows. A sweeper repairs any run with zero unfinished tasks still marked running, and any workflow with a queued run and a free slot, so a crash between the two transactions is harmless.

**Overlapping runs:** a per-workflow policy for live runs, applied under the workflow lock when a run is created. Backfill runs have their own queue and limit and do not count here:

- **skip** (default): if an active run exists, the new run is recorded `SKIPPED`
- **queue:** created `QUEUED`, at most `max_queued` (default 1; a newer one replaces the queued one), so a slow workflow cannot pile up runs
- **parallel:** up to `max_active_runs`
- **replace:** request cancel of the active run; the new run waits as queued until the old one is `CANCELLED`, so the two never overlap

**Cancel:** a `QUEUED` run has no task rows, so cancel is `UPDATE runs SET state = 'CANCELLED' WHERE id = ? AND state = 'QUEUED'`; promotion locks the run it picked and re-checks `state = 'QUEUED'` before creating task rows, moving to the next queued run if the check fails. For a running run, one transaction sets it `CANCELLING` and runs `UPDATE task_runs SET state = CASE WHEN state = 'LEASED' THEN 'CANCEL_REQUESTED' ELSE 'CANCELLED' END WHERE run_id = ? AND state IN ('PENDING','READY','LEASED')` (decrementing `unfinished_tasks` by the number of rows it set `CANCELLED`). Claims skip those rows, and heartbeats and completions match nothing, which is the stop signal. The worker then acknowledges with `UPDATE ... SET state = 'CANCELLED' WHERE ... AND attempt_no = :mine AND state = 'CANCEL_REQUESTED'`, so a run is cancelled within one heartbeat; the reaper moves expired `CANCEL_REQUESTED` rows to `CANCELLED` as the fallback, never back to ready.

**Retry a failed run:** allowed only on a finished run, under the workflow lock and the same overlap check. Failed and `UPSTREAM_FAILED` tasks go back to `PENDING` (or `READY`), `remaining_deps` counts only parents that have not succeeded, `max_attempts = attempt_no + retries` (the attempt number never goes down, because fencing depends on it), and `unfinished_tasks` is reset. Successful tasks are not run again.

**Backfill 30 days:** the API generates the schedule's own occurrences in the range (30 for a daily workflow, 720 for an hourly one), skips dates that already have a run (the unique key), and creates them `QUEUED` with `is_backfill` at low priority. It locks the schedule row first (the trigger's SKIP LOCKED then just skips that schedule for one tick) and covers only times before its `next_fire_at`, so it never races the trigger for an occurrence. Under the workflow lock it starts the first 3 at once; each finished backfill run promotes the next backfill run, so at most 3 are active per workflow, plus a per-tenant cap. `max_queued` applies to live runs only. The limit is what protects workers; priority only puts live work first.

**Trade-off:** I chose two counters (unfinished parents per task, unfinished tasks per run) updated with each result over re-checking the DAG or the run on every completion, because each completion is then O(children) and races are settled by row locks we already take; the cost is that retrying a subtree must recompute the counters.

**In the interview:** "Each task counts unfinished parents and each run counts unfinished tasks; both drop in the same transaction as a result, so zero means ready, or run done."

## What I would watch

Schedule lag (`now - next_fire_at` of the oldest due schedule), claim latency and ready-queue depth per task type, lease expiries a minute (a rise means stuck or overloaded workers), retries and final failures per workflow, runs stuck with zero unfinished tasks (should be none), and dead tuples on `task_runs`.
