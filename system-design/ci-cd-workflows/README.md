# CI/CD Workflow System · system design, step by step

**Company tags:** `OpenAI`

PDF: [ci-cd-workflows.pdf](ci-cd-workflows.pdf)

> Part 2 · Design: the code host's events land in a durable log; a trigger service records each event once, writes the run and its whole job DAG in one transaction under a unique key and moves the DAG with conditional updates, so redelivery never starts a second run; a dispatcher per runner pool hands queued jobs to hosts by weighted fair share within each tenant's quota and grows the fleet only for runnable work; every job runs in its own throwaway microVM, and everything that crosses the VM wall goes through the host agent or a job service that checks a short-lived job token

Leases and the sweeper work as in [Job Scheduler](../job-scheduler/README.md) (DD3), microVMs started from snapshots as in [Code Execution Sandbox](../code-execution-sandbox/README.md) (DD1, DD2); this design focuses on what differs: turning an event into a DAG exactly once, sharing one fleet fairly between a million tenants, and running hostile code next to secrets.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. A push or pull request starts every workflow whose trigger matches, as defined in the repo's YAML files at that commit; a workflow run is a DAG of jobs (needs, matrix)
2. Each job runs its steps on a fresh, isolated runner of the size it asks for; the result is shown on the commit or pull request
3. Logs stream live while a job runs and are kept afterwards; jobs upload artifacts and save and restore caches
4. Secrets reach the jobs allowed to use them; tenants share the fleet fairly within their plan's quota

Below the line: self-hosted runners, concurrency groups, the YAML language itself (expressions, reusable workflows), scheduled and manual triggers, billing, a marketplace of shared steps

### Non-functional requirements

- **Exactly once:** each matching event starts exactly one run; a job's result is recorded once, and a job that may have deployed is never silently run twice
- **Start fast:** queued → running p95 < 30 s while the tenant is under its quota
- **Fair:** one tenant's burst never delays another tenant that is under its quota
- **Secure:** all code is hostile, pull requests from forks most of all; no job sees another job's files, secrets or network
- **Scale (assumed):** 1M tenants; 20M push and pull request events/day (\~230/s average, \~700/s peak); 2M runs/day × 5 jobs = 10M jobs/day (\~120/s average, \~350 starts/s peak); average job 6 min on 2 vCPU / 8 GB → \~42k jobs running on average, \~126k at peak; logs \~5 MB per job

### API

- Code host → event log: push and pull_request events (event_id, repo, ref, sha, from_fork)
- GET /runs/{run_id} → jobs and their states · POST /runs/{run_id}:cancel · POST /runs/{run_id}:rerun (reruns the jobs that didn't succeed)
- GET /jobs/{job_id}/logs?follow=true → server-sent events, resumable from a sequence number
- PUT /repos/{repo}/secrets/{name} {value} (write-only, never read back)
- From inside a job, with its job token: POST /artifacts {name} → upload URLs · GET /caches?key= → download URL · POST /caches {key} → upload URL

Below the line: GET /repos/{repo}/runs?ref= (list runs)

### Entities

- **tenant**: tenant_id, plan, concurrency quota and weight per runner pool
- **event** (Postgres): event_id PK (from the code host), repo_id, kind, ref, sha, from_fork, state (new / planned)
- **run** (Postgres): run_id, repo_id, event_id, workflow_path, sha, state (running / completed), conclusion (success / failure / cancelled), attempt (a rerun adds 1 and, in one transaction, sets the run back to running, clears the conclusion and sets every job that didn't succeed back to blocked or queued with needs_remaining = its needs not yet succeeded; succeeded jobs keep their results); unique (repo_id, event_id, workflow_path)
- **job** (Postgres): job_id, run_id, tenant_id, pool (e.g. linux-2cpu), needs, needs_remaining, state (blocked / queued / assigned / running / succeeded / failed / skipped / cancelled), attempt (fencing token), host_id
- **host** (Postgres): host_id, pool, free VMs, lease_until
- **secret**: (repo or environment, name) → ciphertext + the tenant's wrapped data key
- **log block, artifact, cache blob** (object store): logs by (job, step, block); artifacts by (run, name), kept 30 days; caches by (repo, ref scope, key)

DD1 adds received_day (set when the event is first recorded) to event, run and job: runs and jobs are partitioned by it, so it joins the run's unique key.

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · trigger:** the code host calls a webhook; the API reads the workflow files at that commit, inserts a run and its jobs, and queues the jobs with no needs

**Core 2 · DAG:** when a job finishes, the API queues the jobs whose needs are now all done

**Core 3 · run:** runner machines pop jobs and run each in a container; secrets are passed in as environment variables

**Core 4 · logs and files:** the runner uploads the log and any artifacts when the job ends

**Why start here:** the simplest thing that meets every functional requirement; then fix the problems one by one

**Problems:**

1. A lost webhook starts no run, a redelivered one starts two, a crash halfway leaves half a run, and two jobs finishing at once can both miss a shared dependent
2. One FIFO queue: a tenant that pushes 5,000 jobs blocks everyone behind it; a fixed fleet idles at night and queues at peak
3. Containers on long-lived machines share a kernel and a disk, so a hostile pull request can read the next job's secrets; logs appear only at the end and leak secrets

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 From event to job DAG, exactly once

![Step 1 · DD1 From event to job DAG, exactly once](diagrams/step-1.png)

#### DD1 · One run per matching event, and a DAG that moves forward once

**Problem:** delivery is at least once and workers crash; we need exactly one run per event and per workflow, and each dependent job queued exactly once

**Changed:** consume a durable event log instead of webhooks; the trigger service records events, then plans each into a run and all its jobs in one transaction under a unique key, moves the DAG under a lock on the run, and posts status from an outbox

- **Record:** the code host already writes every ref update and pull request event to a durable log (kept 7 days). The trigger service inserts each event with event_id as primary key (ON CONFLICT DO NOTHING), then commits its offset, so a redelivered event is a no-op
- **Plan:** planner threads claim new events (SKIP LOCKED), read the workflow files at the event's sha, match triggers and expand matrices (cap 256 jobs). One transaction inserts each run with unique (repo_id, event_id, workflow_path, received_day), all its jobs (blocked, or queued if they have no needs) and marks the event planned. Runs and jobs are partitioned by the event's received day, so that day is also part of the unique key. A crash before commit just replans the same immutable sha.
- **Move the DAG:** a host reports "job done" with (job_id, attempt). The trigger service locks the run row and sets the job to succeeded or failed only if it is assigned or running with that attempt (0 rows → a duplicate or stale report, ignored); it decrements needs_remaining of each dependent and queues those that reach 0 (or skips them if a need failed). The run lock means two jobs finishing at once can't both miss a dependent
- **Report:** when every job is terminal, the run is set to completed with its conclusion, and an outbox row (run_id, run attempt, conclusion) is written in the same transaction; an outbox poller in the trigger service posts each run's rows in order and drops a row older than the run's current attempt, so a retried old "failed" can't overwrite a rerun's "success"

**Size:** writes at peak: 700 event inserts/s + 70 runs/s × (1 run + 5 jobs) = 420 inserts/s + 350 job starts/s × \~4 state changes = 1,400/s, plus 350 host lease renewals/s (DD2) ≈ 2.9k writes/s; one Postgres primary with a synchronous standby, runs and jobs partitioned by received day. Locks are per run (5 jobs), so they never contend across tenants

**When things fail:** the trigger service crashes after the insert but before the offset commit → the event is redelivered and ignored; the code host can't serve the YAML → the event stays new and is retried with backoff; Postgres fails over → writes pause \~30 s, the log keeps the events, nothing is lost

**Trade-off:** I chose a unique key plus one transaction per run because the DAG is small (5 jobs, 256 at most) and lives in one database we already have. A durable workflow engine is better when runs wait for days on approvals and timers.

**In the interview:** "Webhooks are at least once and workers crash, so I consume the code host's durable event log instead. The trigger service inserts each event with event_id as the primary key, then commits the offset, so a redelivery is a no-op. Planner threads claim new events, read the YAML at that sha, and in one transaction insert the run under a unique key with all its jobs and mark the event planned; a crash before commit just replans the same immutable sha. A job's done report carries its attempt, and the trigger service locks the run and changes the job only if that attempt still holds, so stale reports are ignored and two jobs finishing together can't both miss a dependent. A DAG is about 5 jobs, so one database is enough; a durable workflow engine is better when runs wait days on approvals. Here I'd do the math: about 2.9k writes a second at peak, which one Postgres primary with a synchronous standby carries."

### Step 2 · DD2 Fair scheduling and autoscaling

![Step 2 · DD2 Fair scheduling and autoscaling](diagrams/step-2.png)

#### DD2 · No tenant waits behind another tenant's burst, and the fleet follows demand

**Problem:** one FIFO lets the biggest pusher take the fleet, and a fixed fleet is either idle or short

**Changed:** one dispatcher per runner pool picks by weighted fair share within each tenant's quota; host leases replace per-job heartbeats; a 30 s loop in the dispatcher sizes the fleet to work allowed to run

- **Quota and fair share:** each plan has a concurrency quota per pool (free 20 jobs, paid 500). When a host agent asks for work, the dispatcher picks the tenant with the lowest running / weight among those with queued jobs and below quota, then that tenant's oldest job, and assigns it with a conditional update (queued → assigned, attempt + 1, host_id). A tenant at its quota waits in its own queue and blocks nobody
- **Dispatcher:** leader per pool by a lease in Postgres; queued jobs and running counts live in memory per tenant and are rebuilt from the queued, assigned and running rows on takeover. It polls the jobs table by an indexed updated_at column every second, re-reading the last 30 s because a transaction can commit late, and applies each change once per (job_id, attempt, state). Pools are by runner size (2, 8, 32 vCPU)
- **Leases per host, not per job:** each agent renews its lease_until (120 s) every 10 s through the dispatcher and lists the jobs it holds, so an assignment whose reply was lost is re-sent; the reply lists its jobs cancelled since, whose VMs the agent destroys. Before step 1 the agent moves its job assigned → running with the same attempt and waits for the ack; the sweeper re-queues only rows still assigned, so exactly one wins, and a started job on a lost host fails as "runner lost". An agent that can't renew for 90 s kills its VMs before the 120 s lease ends, so a partitioned host stops before anything is re-queued
- **Autoscaling loop:** every 30 s, desired VMs = running + queued jobs that are runnable under their tenant's quota + 10% headroom; desired hosts = ceiling(desired / VM slots per host). It adds hosts at once (\~3 min to boot) and drains them slowly. Jobs over quota don't count, so one tenant's backlog can't grow the fleet

**Size:** taking every job as the 2-vCPU average shape, peak 126k jobs / 40 per host ≈ 3,150 hosts, plus 10% headroom ≈ 3,500; average 42k / 40 ≈ 1,050 hosts. The daily ramp is \~350 VMs/min, so one 3-min boot is \~27 hosts, far inside the 10% headroom (\~315 hosts). Dispatch: 350 assignments/s at peak; host heartbeats 3,500 / 10 s = 350 writes/s

**When things fail:** a host dies or is cut off → it has killed its own VMs by 90 s, its lease expires at 120 s; unstarted jobs go back to the front of their tenant's queue, started ones fail and the user reruns them, so a deploy step never runs twice unseen. The dispatcher dies → the standby takes the lease in \~15 s and rebuilds; conditional assignment means no job goes to two hosts. Postgres fails over → renewals pause up to \~55 s, under the 90 s self-kill. A host agent restarts → it destroys every VM on the host before its first heartbeat, so no orphan keeps running with secrets, and its started jobs, now missing from the list, fail as runner lost

**Trade-off:** I chose one in-memory dispatcher per pool with fair share computed at pick time because 350 decisions/s is small and one process sees every tenant. A message broker or cluster scheduler is better past \~10k dispatches/s or for many resource types.

**In the interview:** "Each runner pool has one dispatcher with a queue per tenant. It picks the tenant with the lowest running count over weight, below quota, and assigns its oldest job with a conditional update that bumps the attempt. A tenant at its quota waits in its own queue and blocks nobody. Hosts don't heartbeat per job: each renews a 120-second host lease every 10 seconds. An agent that can't renew for 90 seconds kills its VMs before the sweeper re-queues anything; unstarted jobs go back to the front of the queue, and started ones fail as runner lost, so a deploy never runs twice unseen. A 30-second loop in the dispatcher counts only jobs allowed under quota, so one burst can't grow the fleet. An in-memory dispatcher is enough for 350 decisions a second; past about 10k a second I'd use a broker or cluster scheduler. Here I'd do the math: 126k jobs at peak over 40 VMs per host is about 3,150 hosts, 3,500 with headroom."

### Step 3 · DD3 Hostile code, secrets, logs and files

![Step 3 · DD3 Hostile code, secrets, logs and files](diagrams/step-3.png)

#### DD3 · A fresh VM per job, and a guarded wall around it

**Problem:** jobs run strangers' code and need root; secrets must reach only the right jobs, logs must stream live without leaking them, and large files must bypass our services

**Changed:** one microVM per job, thrown away after; the host agent outside the VM injects secrets and masks logs; one job service handles secrets, live logs and signed file URLs behind a job token

- **VM per job:** each job gets its own microVM with its own kernel, restored from a snapshot in \~150 ms (as in Code Execution Sandbox): root inside, a shared read-only base image plus a copy-on-write disk deleted with the VM, never reused. Network goes out only through the egress gateway: internet yes, of our own addresses only the job service and the object store. Hosts hold only an identity scoped to their own jobs, no database or key credentials, so a VM escape reaches at most that host's jobs
- **Job token and secrets:** the token is signed, scoped to (tenant, repo, run, job, attempt) and expires at the job's timeout; the job service also checks that the job is still assigned or running with that attempt. Secrets are stored encrypted with the tenant's data key. Before step 1 the agent asks the job service with the token; it returns only the secrets the workflow names, and only for trusted triggers: fork pull requests get none, even after a maintainer approves the run, and environment secrets come only on protected branches after the required approval. The agent passes them over vsock into the step's environment in memory, never to disk
- **Live logs:** the agent masks every secret value (and its base64 and URL-encoded forms) outside the VM, where the job can't turn it off, numbers lines by (job, step, seq) and sends batches every 1 s to the job service node that owns the job (hash of job_id). That node pushes lines to viewers over server-sent events and writes a block to the object store every 30 s before it acks; the agent keeps lines until acked
- **Artifacts and caches:** the job service gives a job signed object store URLs, so bytes skip our services, and a job writes caches only to its own ref scope (reads its own and the default branch), so a pull request can't poison the default branch's cache

**Size:** logs: 5 MB / 360 s ≈ 14 KB/s per job × 126k jobs ≈ 1.8 GB/s (\~14 Gbps) at peak over \~30 job service nodes; one PUT per job every 30 s ≈ 4.2k PUTs/s at peak; 50 TB/day, \~5 TB compressed. Cache restores: 30% of jobs × 300 MB = 900 TB/day ≈ 10 GB/s, straight from the object store

**When things fail:** a job service node dies → the agent resends unacked lines to the new owner (duplicates dropped by seq) and viewers reconnect from their last seq; secrets can't be fetched → the agent retries for \~2 min, then fails the job before any step ran and frees the slot

**Trade-off:** I chose a throwaway microVM per job because jobs need root and run strangers' code, and a container shares the host kernel. Hardened containers start faster and pack denser; I'd use them only for a single company's trusted repos, never for fork pull requests.

**In the interview:** "Jobs run strangers' code and need root, so each job gets its own microVM restored from a snapshot, never reused. A container shares the host kernel, so hardened containers are only for trusted internal repos. Egress reaches only the internet, our job service and the object store, and hosts hold no database credentials, so an escape reaches only that host's jobs. The host agent, outside the VM, fetches only the secrets the workflow names, with a job token tied to the attempt; fork pull requests get none, even after approval. It masks secret values in the logs outside the VM, where the job can't turn it off, and streams lines to the job service node that owns the job. If secrets can't be fetched, the job fails before any step runs. Files move on signed URLs, and a pull request writes only its own cache scope. Here I'd do the math: 14 KB a second per job times 126k jobs is about 1.8 GB a second of logs at peak."

**If there's time:** short-lived signed identity tokens for cloud deploys, so tenants store no long-lived cloud keys.
