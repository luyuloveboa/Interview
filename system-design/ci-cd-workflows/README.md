# CI/CD Workflow System · system design, step by step

**Company tags:** `OpenAI`

PDF: [ci-cd-workflows.pdf](ci-cd-workflows.pdf)

> Part 2 · Design: a trigger service turns each event from the code host's log into exactly one run and its jobs in one transaction; a dispatcher per runner pool assigns jobs by fair share within each tenant's quota and grows the fleet only for runnable work; every job runs in a throwaway microVM, and everything crossing the VM wall goes through the host agent or a token-checked job service

Leases and the sweeper work as in [Job Scheduler](../job-scheduler/README.md) (DD3), snapshot microVMs as in [Code Execution Sandbox](../code-execution-sandbox/README.md) (DD1, DD2); the focus here is an exactly-once DAG, one fleet shared fairly by a million tenants, and hostile code next to secrets.

Time plan (45 min): clarify 4 · scale math 3 · API/entities 3 · baseline 4 · DD1 8 · DD2 10 · DD3 8 · wrap 3 · buffer 2 (in a 60-min slot, spend the extra on follow-ups, not on the If asked items).

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. A push or pull request starts every workflow whose trigger matches, as defined in the repo's YAML files at that commit; a workflow run is a DAG of jobs (needs, matrix)
2. Each job runs its steps on a fresh, isolated runner of the size it asks for; the result is shown on the commit or pull request
3. Logs stream live while a job runs and are kept afterwards; jobs upload artifacts and save and restore caches
4. Secrets reach the jobs allowed to use them; tenants share the fleet fairly within their plan's quota

Below the line: self-hosted runners, concurrency groups, the YAML language itself, scheduled and manual triggers, billing, a marketplace of shared steps

### Non-functional requirements

- **Exactly once:** each matching event starts exactly one run; a job's result is recorded once, and a job that may have deployed is never silently run twice
- **Start fast:** queued → running p95 < 30 s while the tenant is under its quota and the fleet has spare capacity
- **Fair:** one tenant's burst never delays another tenant that is under its quota, while the fleet can grow
- **Secure:** all code is hostile, pull requests from forks most of all; no job sees another job's files, secrets or network
- **Scale (assumed):** 1M tenants; 20M push and pull request events/day (\~230/s average, \~700/s peak); 2M runs/day × 5 jobs = 10M jobs/day (\~120/s average, \~350 starts/s peak); average job 6 min on 2 vCPU / 8 GB → \~42k jobs running on average, \~126k at peak; logs \~5 MB per job

### API

- Code host → event log: push and pull_request events (event_id, repo, ref, sha, from_fork)
- GET /runs/{run_id} → jobs and their states · POST /runs/{run_id}:cancel · POST /runs/{run_id}:rerun (reruns the jobs that didn't succeed)
- GET /jobs/{job_id}/logs?follow=true → server-sent events, resumable from a sequence number
- Host agent (internal): to the dispatcher, ask for work, start {job_id, attempt} → ok or stale, and renew {held jobs}; to the job service with the job token, POST /job/secrets, POST /job/logs {step, seq, lines}, POST /job/files {kind: artifact | cache, key, op: read | write} → signed URL; to the trigger service, done {job_id, attempt, result}

Below the line: GET /repos/{repo}/runs?ref= (list runs) · PUT /repos/{repo}/secrets/{name} {value, environment?} (write-only, DD3)

### Entities

- **tenant**: tenant_id, plan, concurrency quota per runner pool
- **event** (Postgres): event_id PK (from the code host), repo_id, kind, ref, sha, from_fork, state (new / planned)
- **outbox** (Postgres, DD1): run_id, run attempt, status, posted_at
- **run** (Postgres): run_id, repo_id, event_id, workflow_path, sha, state (running / completed), conclusion, attempt (a rerun adds 1 and, in one transaction, resets each job that didn't succeed, recounting needs_remaining); unique (repo_id, event_id, workflow_path)
- **job** (Postgres): job_id, run_id, tenant_id, pool (e.g. linux-2cpu), needs, needs_remaining, state (blocked / queued / assigned / running / succeeded / failed / skipped / cancelled), attempt (fencing token), host_id, updated_at (indexed)

Secrets and hosts come up in DD3 and DD2. Artifacts and caches need no table: the object path is tenant/repo/scope/key (for caches, scope = ref, DD3).

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · trigger:** the code host calls a webhook; the API reads the YAML at that commit, inserts the run and its jobs, and queues those with no needs

**Core 2 · DAG:** when a job finishes, the API queues dependents whose needs are all done

**Core 3 · run:** runners pop jobs and run each in a container, secrets in environment variables

**Core 4 · logs and files:** the runner uploads them when the job ends

**Why start here:** the simplest design that covers the core flows

**Problems:**

1. A lost webhook starts no run, a redelivered one starts two, and two jobs finishing at once can both miss a dependent
2. One FIFO queue: a tenant that pushes 5,000 jobs blocks everyone; a fixed fleet idles at night and queues at peak
3. Containers on long-lived machines share a kernel and disk, so a hostile pull request can read the next job's secrets; logs arrive only at the end

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 From event to job DAG, exactly once

![Step 1 · DD1 From event to job DAG, exactly once](diagrams/step-1.png)

#### DD1 · One run per matching event, and a DAG that moves forward once

**Problem:** delivery is at least once and workers crash; we need one run per event and workflow, and each dependent job queued once

**Changed:** read the event log, not webhooks; record each event once, plan each run with its jobs in one transaction, move the DAG with attempt checks

- **Record:** the code host already logs every ref update and pull request event durably (kept 7 days). The trigger service inserts each event with event_id as primary key (ON CONFLICT DO NOTHING), then commits its offset, so a redelivery is a no-op
- **Plan:** it reads the YAML at the event's sha and, in one transaction, inserts each run under unique (repo_id, event_id, workflow_path) with all its jobs (queued if they have no needs, else blocked) and marks the event planned. A crash before commit replans the same immutable sha
- **Move the DAG:** a host reports done with (job_id, attempt); a job failed as runner lost (DD2) moves the DAG the same way. Under a lock on the run row, the job changes only if still assigned or running with that attempt (else a stale report, ignored); each dependent's needs_remaining drops by 1 and at 0 it is queued (skipped if a need failed or was skipped; a skip moves its own dependents the same way), so no dependent is missed
- **Report:** when all jobs are terminal, the same transaction sets the run's conclusion and writes an outbox row, posted as the commit status

**Size:** 70 runs/s at peak (2M ÷ 86,400 ≈ 23/s × 3, as for events). Writes: 700 event inserts + 420 run and job inserts (70 × 6) + 1,400 job state changes (350 starts × \~4) + 350 lease renewals (DD2) ≈ 2.9k/s: one Postgres primary with a synchronous standby

**When things fail:** a crash before the offset commit → the event is redelivered and ignored; Postgres fails over → writes pause \~30 s while the log holds the events

**Trade-off:** I chose a unique key plus one transaction per run because the DAG is small (\~5 jobs) and fits in the database we already have; a durable workflow engine is better when runs wait days on approvals and timers.

**If asked:**

- Webhooks only: insert the event, deduped by delivery ID, before returning 200; the code host retries the rest
- Planners claim events with SKIP LOCKED; matrices cap at 256 jobs
- The outbox posts in order per run and drops an older run attempt's rows

**In the interview:** "Webhooks are at least once and workers crash, so I read the code host's durable event log. The trigger service inserts each event with event_id as the primary key before committing the offset, so a redelivery is a no-op. In one transaction it inserts the run under a unique key with all its jobs; a crash before commit just replans the same sha. A done report carries the job's attempt, and under a lock on the run the job changes only if that attempt still holds, so stale reports are ignored and no dependent is missed. A DAG is about 5 jobs, so one database is enough; a durable workflow engine is better when runs wait days on approvals. Here I'd do the math: 70 runs a second at peak plus their job changes is about 2.9k writes a second, fine for one Postgres primary."

### Step 2 · DD2 Fair scheduling and autoscaling

![Step 2 · DD2 Fair scheduling and autoscaling](diagrams/step-2.png)

#### DD2 · No tenant waits behind another tenant's burst, and the fleet follows demand

**Problem:** one FIFO lets the biggest pusher take the fleet, and a fixed fleet is either idle or short

**Changed:** a dispatcher per runner pool with a queue and hard quota per tenant, fair share at pick time, host leases, and a 30 s autoscaling loop

- **Quota and fair share:** each plan has a hard concurrency quota per pool (free 20 jobs, paid 500). When an agent asks for work, the dispatcher picks the below-quota tenant with queued jobs and the lowest running ÷ quota (weight = quota) and assigns its oldest job with a conditional update (queued → assigned, attempt + 1, host_id). A tenant at quota waits in its own queue
- **Dispatcher:** leader per pool by a Postgres lease; queues and counts live in memory, fed by job changes from Postgres and rebuilt from queued, assigned and running rows on takeover; pools by runner size (2, 8, 32 vCPU)
- **Host leases:** a host row is (host_id, pool, lease_until); agents renew a 120 s lease every 10 s through the dispatcher. Before step 1 the agent calls start {job_id, attempt} on the dispatcher, which moves the job assigned → running if the attempt still matches (a repeat for a job already running with that attempt on this host is also ok); it starts only on ok; the sweeper re-queues only rows still assigned, so exactly one wins. An agent that can't renew for 90 s kills its VMs, so a cut-off host stops before anything is re-queued
- **Autoscaling:** every 30 s, desired hosts = ceiling((running + queued jobs runnable under quota) × 1.1 ÷ 40), floor \~1,050 (the daily average); add at once (\~3 min boot), drain slowly. Over-quota jobs don't count, so one backlog can't grow the fleet

**Size:** host = 40 slots × 2 vCPU / 8 GB = 80 vCPU / 320 GB (assumed). Peak 126k ÷ 40 ≈ 3,150 hosts, +10% ≈ 3,500; average 42k ÷ 40 ≈ 1,050. Assuming \~4 h from average to peak: (126k − 42k) ÷ 240 min ≈ 350 VMs/min net growth, so one boot needs \~1,050 VMs ≈ 27 hosts, far under the 10% headroom (\~315). Assumed hourly-billed cloud bare metal, so the swing is rented. renewals 3,500 ÷ 10 s = 350/s

**When things fail:** a host is lost → its VMs are dead by 90 s, its lease expires at 120 s; unstarted jobs go to the front of their queue, started ones fail as runner lost for the user to rerun, so a deploy never runs twice unseen. The dispatcher dies → the standby takes over in \~15 s. A burst past the headroom → up to one boot (\~3 min) of waiting; at the fleet's maximum, backlogged tenants share in proportion to quota

**Trade-off:** I chose one in-memory dispatcher per pool with fair share at pick time because 350 decisions/s is small and one process sees every tenant; a broker or cluster scheduler is better past \~10k dispatches/s or for many resource types.

**If asked:**

- Change feed: poll jobs by indexed updated_at each second, re-reading 30 s for late commits: (350 inserts + 1,400 changes)/s × 30 ≈ 52k rows/s, fine for one primary; past that, tail the WAL
- Renewals list held jobs (a finished job stays listed until its done report is acked): a lost assignment is re-sent, and a running job missing from two renewals in a row fails as runner lost (its agent restarted); replies carry cancels
- A failover (\~30 s) plus a 10 s renewal gap stays under the 90 s self-kill; a restarted agent kills its VMs first

**In the interview:** "Each runner pool has one dispatcher with a queue and a hard quota per tenant. It picks the below-quota tenant using the smallest share of its quota and assigns its oldest job with a conditional update that bumps the attempt, so no job goes to two hosts and a tenant at quota blocks nobody. Hosts renew a 120-second lease every 10 seconds; an agent that can't renew for 90 seconds kills its VMs before the sweeper re-queues anything. Started jobs fail as runner lost, so a deploy never runs twice unseen. The autoscaler counts only jobs allowed under quota, so one burst can't grow the fleet; a burst past the headroom waits one 3-minute boot. One in-memory dispatcher handles 350 decisions a second; past about 10k I'd use a broker. Here I'd do the math: 126k peak jobs over 40 per host is about 3,150 hosts, 3,500 with headroom, with a floor of 1,050."

### Step 3 · DD3 Hostile code, secrets, logs and files

![Step 3 · DD3 Hostile code, secrets, logs and files](diagrams/step-3.png)

#### DD3 · A fresh VM per job, and a guarded wall around it

**Problem:** jobs run strangers' code as root; secrets must reach only the right jobs, logs must stream live without leaking them, and big files must skip our services

**Changed:** a throwaway microVM per job; the host agent firewalls it, injects secrets and masks logs; a job service serves secrets, live logs and signed URLs behind a job token

- **VM per job:** its own kernel, restored from a snapshot in \~150 ms (as in Code Execution Sandbox), root inside, a copy-on-write disk deleted with the VM. The agent firewalls each VM's network: internet allowed, internal ranges blocked except the job service and the object store. Hosts hold no database or key credentials, so an escape reaches only that host's jobs
- **Secrets:** a secret is (repo or environment, name) → ciphertext under the tenant's data key in Postgres, set by a write-only API. The job token is signed, scoped to (tenant, repo, run, job, attempt), expires at the job timeout and works only while that attempt holds. Before step 1 the agent asks the job service with the token, and it returns only the secrets the workflow names, for trusted triggers only: fork pull requests get none, even after approval. They go over vsock into memory, never to disk
- **Live logs:** the agent masks secret values (and base64 and URL forms) outside the VM: best-effort defense in depth; the real boundary is that fork code gets no secrets. It sends numbered lines (job, step, seq) every 1 s to the job service node owning the job (hash of job_id), which streams them over server-sent events and writes a block to the object store every 30 s before acking; the agent keeps lines until acked
- **Files:** the job service hands out signed object store URLs, so artifact and cache bytes skip our services

**Size:** logs: 5 MB ÷ 360 s ≈ 14 KB/s per job × 126k ≈ 1.8 GB/s at peak over \~30 job service nodes (assumes a few viewers per job, normal for CI; thousands on one job need a fan-out tier); 126k ÷ 30 s ≈ 4.2k PUTs/s; 50 TB/day, ≈ 5 TB at an assumed 10× compression. Cache restores: 30% of jobs × 300 MB = 900 TB/day ≈ 10 GB/s average, \~31 GB/s at peak, straight from the object store

**When things fail:** a job service node dies → the agent resends unacked lines to the new owner (deduped by seq) and viewers resume from their last seq; secrets can't be fetched for \~2 min → the job fails before any step runs

**Trade-off:** I chose a throwaway microVM per job because jobs need root and run strangers' code and a container shares the host kernel; hardened containers start faster and pack denser, so they fit one company's trusted repos, never fork pull requests.

**If asked:**

- Environment secrets come only on protected branches, after the required approval
- Caches: a job writes only its own ref scope and reads its own plus the default branch's, so a pull request can't poison the default branch

**In the interview:** "Jobs run strangers' code as root, so each job gets its own microVM from a snapshot, never reused; a container shares the host kernel, so hardened containers are only for trusted internal repos. The host agent firewalls each VM: internet yes, of our addresses only the job service and object store, and hosts hold no database credentials, so an escape reaches only that host's jobs. The agent asks the job service with a job token tied to the attempt, and it returns only the secrets the workflow names; fork pull requests get none, even after approval, and that is the real boundary. Masking secrets in logs is best-effort on top. Files move on signed URLs. Here I'd do the math: 14 KB a second per job times 126k jobs is about 1.8 GB a second of logs at peak, and cache restores average 10 GB a second, so they skip our services."

**If there's time:** short-lived signed identity tokens for cloud deploys, so tenants store no long-lived cloud keys.
