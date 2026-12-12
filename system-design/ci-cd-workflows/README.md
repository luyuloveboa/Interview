# CI/CD Workflow System · system design, step by step

**Company tags:** `OpenAI`

> Part 2 · Design: the code host's events land in a durable log; a trigger service records each event once and, in one transaction, writes the run and its whole job DAG under a unique key, so redelivery never starts a second run; a dispatcher per runner pool hands queued jobs to hosts by weighted fair share within each tenant's concurrency quota, and an autoscaler grows the fleet only for runnable work; every job runs in its own throwaway microVM, and everything that crosses the VM wall (secrets in, logs, artifacts and caches out) goes through the host agent or a short-lived job token

Diagrams are Mermaid. Orange = new or changed in that step. Leases and the sweeper work as in [Job Scheduler](../job-scheduler/README.md) (DD3), microVMs started from snapshots as in [Code Execution Sandbox](../code-execution-sandbox/README.md) (DD1, DD2), and fleet metrics and alerts (queue wait, host health) as in [Metrics Monitoring](../metrics-monitoring/README.md); this design focuses on what differs: turning an event into a DAG exactly once, sharing one fleet fairly between a million tenants, and running hostile code next to secrets.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. A push or pull request starts every workflow whose trigger matches, as defined in the repo's YAML files at that commit; a workflow run is a DAG of jobs (needs, matrix)
2. Each job runs its steps on a fresh, isolated runner of the size it asks for; the result is shown on the commit or pull request
3. Logs stream live while a job runs and are kept afterwards; jobs upload artifacts and save and restore caches
4. Secrets reach the jobs allowed to use them; tenants share the fleet fairly within their plan's quota

Below the line: self-hosted runners, the YAML language itself (expressions, reusable workflows), scheduled and manual triggers, billing, a marketplace of shared steps

### Non-functional requirements

- **Exactly once:** each matching event starts exactly one run; a job's result is recorded once, and a job that may have deployed is never silently run twice
- **Start fast:** queued → running p95 < 30 s while the tenant is under its quota
- **Fair:** one tenant's burst never delays another tenant that is under its quota
- **Secure:** all code is hostile, pull requests from forks most of all; no job sees another job's files, secrets or network
- **Scale (assumed):** 1M tenants; 20M push and pull request events/day (\~230/s average, \~700/s peak); 2M runs/day × 5 jobs = 10M jobs/day (\~120/s average, \~350 starts/s peak); average job 6 min on 2 vCPU / 8 GB → \~42k jobs running on average, \~126k at peak; logs \~5 MB per job

### API

- Code host → event log: push and pull_request events (event_id, repo, ref, sha, from_fork)
- GET /repos/{repo}/runs?ref= · GET /runs/{run_id} → jobs and their states · POST /runs/{run_id}:cancel · POST /runs/{run_id}:rerun
- GET /jobs/{job_id}/logs?follow=true → server-sent events, resumable from a sequence number
- PUT /repos/{repo}/secrets/{name} {value} (write-only, never read back)
- From inside a job, with its job token: POST /artifacts {name} → upload URLs · GET /caches?key= → download URL · POST /caches {key} → upload URL

### Entities

- **tenant**: tenant_id, plan, concurrency quota and weight per runner pool
- **event** (Postgres): event_id PK (from the code host), repo_id, kind, ref, sha, from_fork, received_day, seq (log offset; the log is partitioned by repo, so it orders one repo's events), state (new / planned)
- **run** (Postgres, partitioned by the event's received_day): run_id, repo_id, event_id, received_day, workflow_path, sha, state, conclusion, attempt (a rerun adds 1); unique (repo_id, event_id, workflow_path, received_day)
- **job** (Postgres, same partition as its run): job_id, run_id, tenant_id, pool (e.g. linux-2cpu), needs, needs_remaining, state (blocked / queued / assigned / running / succeeded / failed / skipped / cancelled), attempt (fencing token), host_id, first_step_started, finished_at, updated_at (indexed)
- **concurrency group** (Postgres): (repo_id, group) PK, latest seq, run_id
- **host** (Postgres): host_id, pool, free VMs, lease_until
- **secret**: (repo or environment, name) → ciphertext + the tenant's wrapped data key
- **log block, artifact, cache blob** (object store): logs by (job, step, block); artifacts by (run, name), expire after 30 days; caches by (repo, ref scope, key) → content hash, blobs stored under (repo, ref scope, hash), 10 GB per repo, least recently used evicted

## Part 2 · Design, step by step

### Step 0 · Baseline (high-level design)

```mermaid
flowchart LR
  CH[Code host] -- "webhook: push, PR" --> API[API servers]
  API -- "read YAML at sha" --> CH
  API --> PG[(Postgres: runs, jobs, secrets)]
  API -- "ready jobs" --> Q[(One FIFO queue)]
  Q --> RN[Runner machines: containers, long-lived]
  RN -- "logs at end, artifacts" --> OBJ[(Object store)]
  RN -- "job done" --> API
  US[User] -- "runs, logs" --> API
```

#### Step 0: works, but has problems

**Core 1 · trigger:** the code host calls a webhook; the API reads the workflow files at that commit, inserts a run and its jobs, and queues the jobs with no needs

**Core 2 · DAG:** when a job finishes, the API queues the jobs whose needs are now all done

**Core 3 · run:** runner machines pop jobs and run each in a container; secrets are passed in as environment variables

**Core 4 · logs and files:** the runner uploads the log and any artifacts when the job ends

**Why start here:** the simplest thing that meets every functional requirement; then fix the problems one by one

**Problems:**

1. A lost webhook starts no run, a redelivered one starts two, and a crash halfway leaves a run with half its jobs; two jobs finishing at once can both miss (or both queue) a shared dependent
2. One FIFO queue: a tenant that pushes 5,000 jobs blocks everyone behind it; a fixed fleet idles at night and queues at peak
3. Containers on long-lived machines share a kernel and a disk, so a hostile pull request can read the next job's files or secrets; logs appear only at the end, and secrets in the environment leak into them

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 From event to job DAG, exactly once

```mermaid
flowchart LR
  CH[Code host] -- "ref updates, PR events" --> EL[(Event log, by repo)]:::new
  EL --> TR[Trigger service: record event, then plan]:::new
  TR -- "read YAML at sha" --> CH
  TR -- "one txn: run + all jobs" --> PG[(Postgres: events, runs, jobs)]:::new
  HA[Runner hosts] -- "job done, attempt n" --> DAG[DAG updater]:::new
  DAG -- "one txn: unblock dependents" --> PG
  PG -- "outbox" --> ST[Status publisher]:::new
  ST -- "commit status" --> CH
  PG -- "queued jobs" --> Q[(Job queue)]
  classDef new stroke:#f60,stroke-width:3px
  class EL,TR,PG,DAG,ST new
```

#### DD1 · One run per matching event, and a DAG that moves forward once

**Problem:** delivery is at least once and workers crash; we need exactly one run per event and per workflow, and each dependent job queued exactly once

**Changed:** consume a durable event log instead of webhooks; record events first and plan them second; create the run and all its jobs in one transaction under a unique key; move the DAG with conditional updates under a lock on the run

- **Record:** the code host already writes every ref update and pull request event to a durable log (kept 7 days). The trigger service inserts each event with event_id as primary key (ON CONFLICT DO NOTHING) and then commits its offset. Recording is one cheap insert, so a slow repo never holds up a log partition; a redelivered event is a no-op
- **Plan:** planners claim events in state new (FOR UPDATE SKIP LOCKED), read the workflow files at the event's sha (cached by file hash), match triggers (branches, paths, event kind) and expand matrices (cap 256 jobs). In one transaction they insert each run with unique (repo_id, event_id, workflow_path, received_day), all its jobs (blocked, or queued if they have no needs) and mark the event planned. A crash before commit just replans; the sha is immutable, so the result is the same. A YAML error becomes one failed run that shows the error
- **Concurrency groups:** if the workflow sets one (e.g. per branch), the same transaction locks the group's row (FOR UPDATE) and compares seq: a newer event cancels the group's current run and takes the row; an older one (planned late by a parallel planner) creates its run already cancelled. So a new push always supersedes the old one, never the reverse; running jobs of a cancelled run are stopped by their host within 10 s (DD2)
- **Move the DAG:** "job done" carries (job_id, attempt). The updater locks the run row, sets the job to succeeded or failed only if it is assigned or running with that attempt (0 rows → a duplicate or stale report, ignored), decrements needs_remaining of each dependent, queues those that reach 0 with all needs succeeded and skips those with a failed need (unless they run always), cascading. The run lock means two jobs finishing at once can't both miss a dependent
- **Report:** when every job is terminal the run gets its conclusion and an outbox row (run_id, run attempt, conclusion) in the same transaction; the status publisher posts each run's rows in order and drops a row older than the run's current attempt, so a retried old "failed" can't overwrite a rerun's "success"

**Size:** writes at peak: 700 events/s + 70 runs/s × (1 run + 5 jobs) = 420 inserts/s + 350 job starts/s × \~4 state changes = 1,400/s ≈ 2.5k writes/s; one Postgres primary with a synchronous standby, runs and jobs partitioned by the event's received day and kept 90 days; that day is fixed per event, so a replan after midnight lands in the same partition and the unique key still holds. Locks are per run (5 jobs), so they never contend across tenants

**When things fail:** the trigger service crashes after the insert but before the offset commit → the event is redelivered and ignored; the code host can't serve the YAML → the event stays new and is retried with backoff, other events go on; Postgres fails over → writes pause \~30 s, the log keeps the events, nothing is lost

**Trade-off:** I chose a unique key plus one transaction per run because the DAG is small (5 jobs, 256 at most) and lives in one database we already have. A durable workflow engine that replays a history also gives exactly-once steps and is better when runs wait for days on approvals and timers; I'd switch when those features dominate the YAML.

**In the interview:** "I record each event once by its id, then create the run and its whole DAG in one transaction under a unique (repo, event, workflow) key, and each job result is a conditional update under the run's lock, so redelivery and races can't start or queue anything twice."

### Step 2 · DD2 Fair scheduling and autoscaling

```mermaid
flowchart LR
  PG[(Postgres: jobs, tenants, hosts)] -- "queued jobs, moves out of assigned or running (by updated_at, last 30 s re-read each poll)" --> DSP[Dispatcher per pool: per-tenant queues, quota, weighted fair share]:::new
  HA[Host agents: 40 VM slots per host, host identity only] -- "long poll: free slots" --> DSP
  DSP -- "assign job, attempt n" --> HA
  HA -- "heartbeat every 10 s: held job ids, first step started; reply lists cancelled jobs and unstarted jobs it lacks" --> DSP
  DSP -- "lease, assignments, first_step_started" --> PG
  SW[Lease sweeper]:::new -- "hosts past lease" --> PG
  AS[Autoscaler]:::new -- "runnable queued + running" --> PG
  AS -- "add or drain hosts" --> FL[Host fleet: 1,000 to 3,500 bare-metal hosts]:::new
  classDef new stroke:#f60,stroke-width:3px
  class DSP,HA,SW,AS,FL new
```

#### DD2 · No tenant waits behind another tenant's burst, and the fleet follows demand

**Problem:** one FIFO lets the biggest pusher take the fleet, and a fixed fleet is either idle or short

**Changed:** one dispatcher per runner pool keeps a queue per tenant and picks by weighted fair share within each tenant's quota; host leases replace per-job heartbeats; an autoscaler sizes the fleet to the work that is allowed to run

- **Quota:** each plan has a concurrency quota per pool (free 20 jobs, paid 500, larger by contract). A tenant at its quota stays in its own queue and blocks nobody else
- **Fair share:** when a host agent asks for work, the dispatcher picks the tenant with the lowest running / weight among those with queued jobs and below quota, then that tenant's oldest job, and assigns it with a conditional update (queued → assigned, attempt + 1, host_id). With spare capacity, quota is the only limit; when the fleet is at its maximum, backlogged tenants share it in proportion to weight
- **Dispatcher:** leader per pool by a lease in Postgres; queued jobs and running counts held in memory per tenant and rebuilt from the queued, assigned and running rows on takeover. A tenant's count goes up on assign and down when a job it counted leaves assigned or running (a terminal state from the DAG updater, or the sweeper's re-queue), which the dispatcher reads from the jobs table every second by updated_at (indexed), re-reading the last 30 s each time: a row's updated_at is its transaction's start time, and the transaction can commit after the cursor has passed it (e.g. a DAG updater waiting on the run lock), so the window is longer than any transaction (10 s transaction timeout). Each change applies once per (job_id, attempt, state), so a re-read or a re-queued job is never counted twice, and a full recount from the queued, assigned and running rows every 5 min backs it up. Pools are by runner size (2, 8, 32 vCPU), so each dispatcher packs one shape
- **Leases per host, not per job:** hosts never write to Postgres; each host agent renews its own lease_until (120 s) every 10 s through the dispatcher, with a short-lived host identity that the dispatcher, DAG updater and log service accept only for that host's lease and assigned jobs; each heartbeat lists the job ids the host holds (a finished job stays listed until the DAG updater acks its "done" report), and the reply re-sends any job assigned to that host more than 10 s ago that the list lacks and that has no first_step_started (same attempt, so the agent ignores a duplicate), so a lost assignment reply can't leave a job stuck; a started job missing from the list fails with "runner lost", never re-sent; the sweeper looks for hosts past their lease (as in Job Scheduler DD3). A job finishes through the DAG updater (DD1) with its attempt, so a late report from a lost host is ignored
- **Fencing the host:** before step 1 the agent asks the dispatcher for one conditional update (assigned, same attempt, first_step_started unset → running, first_step_started set) and waits for the ack; if the ack is lost (dispatcher takeover, Postgres failover) it retries, and a retry that finds the row running with its attempt and first_step_started set counts as a win, since only the host holding that attempt could have set it. The sweeper's re-queue is conditional on the same row (assigned, first_step_started unset), so exactly one wins. An agent that hasn't renewed its lease for 90 s (< 120 s) kills all its VMs, so a partitioned host stops before the sweeper acts; 90 s is well past the worst routine pause (Postgres failover \~30 s + dispatcher takeover \~15 s + one 10 s interval ≈ 55 s), at the cost of a lost host's jobs re-queuing about a minute later
- **Cancel:** the API cancel and concurrency-group cancels only mark rows; the reply to each 10 s heartbeat lists that host's jobs now cancelled, and the agent destroys those VMs
- **Autoscaler:** every 30 s, desired VMs = running + queued jobs that are runnable under their tenant's quota + 10% headroom; desired hosts = ceiling(desired / 40). It adds hosts at once (\~3 min to boot and load the base image) and removes them slowly: a draining host takes no new jobs and is released when empty. Jobs over quota don't count, so one tenant's backlog can't grow the fleet

**Size:** peak 126k jobs / 40 per host ≈ 3,150 hosts, plus 10% headroom ≈ 3,500; average 42k / 40 ≈ 1,050 hosts. The daily ramp (42k → 126k over \~4 h) is \~350 VMs/min, so one 3-min host boot is \~1,050 VMs ≈ 27 hosts, far inside the 10% headroom (\~12.6k VMs ≈ 315 hosts). Dispatch: 350 assignments/s at peak across pools; host heartbeats 3,500 / 10 s = 350 writes/s

**When things fail:** a host dies or is cut off → it has killed its own VMs by 90 s, its lease expires at 120 s; jobs still assigned (no first_step_started) go back to the front of their tenant's queue; jobs that had started (first_step_started set) fail with "runner lost" and the user reruns them, so a deploy step never runs twice unseen. The dispatcher dies → the standby takes the lease in \~15 s and rebuilds from queued, assigned and running rows, so no tenant goes past its quota; conditional assignment means no job goes to two hosts. Postgres fails over or the dispatcher changes leader → renewals pause up to \~55 s, under the 90 s self-kill, so running jobs carry on; a fence whose ack was lost is retried and counts as won if the row already shows it. An assignment reply is lost → the next heartbeat doesn't list the job and the dispatcher sends it again. A change commits after the dispatcher's cursor passed its updated_at → the 30 s re-read picks it up, and the 5-min recount catches anything else, so quota never leaks and no queued job is stranded. A host agent restarts and forgets its jobs → on startup, before its first heartbeat, it destroys every VM on the host (VM processes outlive the agent), so no orphan keeps running a deploy with its secrets; its next heartbeat lists none; unstarted ones are re-sent, started ones fail with "runner lost", and the fence can't be won twice, so no step runs twice. Cloud out of capacity → queues grow, fair share still holds, and the run page shows the wait

**Trade-off:** I chose one in-memory dispatcher per pool with fair share computed at pick time because 350 decisions/s is small and one process sees every tenant. Per-tenant queues in a message broker, or a general cluster scheduler, also work and are better past \~10k dispatches/s or for many resource types (GPUs, memory-heavy shapes); I'd move to one then.

**In the interview:** "Each pool's dispatcher keeps a queue per tenant and gives the next free slot to the tenant furthest below its weighted share, never past its quota, and the autoscaler counts only jobs that are allowed to run, so one tenant's burst waits in its own queue and doesn't grow the fleet."

### Step 3 · DD3 Hostile code, secrets, logs and files

```mermaid
flowchart LR
  HA[Host agent, outside the VM] -- "start from snapshot, vsock" --> VM[MicroVM per job, destroyed after]:::new
  HA -- "job token" --> SEC[Secret service: policy, decrypt]:::new
  SEC --> KEYS[(Key service: master keys)]:::new
  VM -- "stdout over vsock" --> HA
  HA -- "masked lines, seq" --> LOG[Log service: owner per job]:::new
  LOG -- "blocks every 30 s or 1 MB" --> OBJ[(Object store: logs, artifacts, caches)]
  US[Viewer] -- "follow logs" --> LOG
  VM -- "all network traffic" --> EG[Egress gateway: allowlist, other internal ranges blocked]:::new
  EG -- "job token, get signed URLs" --> ART[Artifact and cache service]:::new
  EG -- "upload, download" --> OBJ
  EG -- "everything else" --> NET[Internet]
  classDef new stroke:#f60,stroke-width:3px
  class VM,SEC,KEYS,LOG,ART,EG new
```

#### DD3 · A fresh VM per job, and a guarded wall around it

**Problem:** jobs run arbitrary code, often from strangers' pull requests, and need root to build containers; secrets must reach only the right jobs, logs must stream live without leaking them, and large files must move without the API in the path

**Changed:** one microVM per job, thrown away after; the host agent outside the VM injects secrets and masks logs; every service call from a job carries a job token that dies with the job

- **VM per job:** each job gets its own microVM with its own kernel, restored from a snapshot in \~150 ms (as in Code Execution Sandbox DD1, DD2): root inside the VM, a shared read-only base image with the common toolchains (\~30 GB, on the host's NVMe) plus a copy-on-write disk that is deleted with the VM. A VM is never reused, so nothing carries over between jobs. Network goes out only through the egress gateway (internet yes; of our own addresses only the public or private-endpoint addresses of the artifact and cache API and the object store are allowlisted; every other internal range and the metadata service no; bandwidth capped); hosts hold only a host identity scoped to their own jobs, no database or key credentials, so a VM escape reaches at most that host's own jobs, never the database or other hosts' jobs and secrets
- **Job token:** signed, scoped to (tenant, repo, run, job, attempt), expires at the job's timeout. Services also check that the job is still assigned or running with that attempt, so the token is useless once the job ends. Checkout uses a short-lived read token for that one repo
- **Secrets:** stored encrypted with the tenant's data key, which a key service wraps with a master key. Before step 1 the host agent asks the secret service with the job token; it returns only the secrets the workflow names, and only for trusted triggers: fork pull requests get none, even after a maintainer approves the run (approval only lets it start), and environment secrets come only on protected branches after the required approval. The agent passes them over vsock into the step's environment in memory, never to disk
- **No long-lived cloud keys:** a job can ask for a short-lived signed identity token (repo, ref, environment) that the tenant's cloud account trusts, so deploys need no stored key. It is issued on the same terms as secrets: never to fork pull requests, and with an environment claim only after that environment's approval
- **Live logs:** the agent reads the VM's output, masks every secret value (and its base64 and URL-encoded forms) outside the VM, where the job can't turn it off, numbers lines by (job, step, seq) and sends batches every 1 s to the log node that owns the job (hash of job_id). That node pushes lines to viewers at once over server-sent events, writes a block to the object store every 30 s or 1 MB (at 14 KB/s a job hits 30 s first), then acks the seq; the agent keeps lines until acked. Finished jobs are read from the blocks
- **Artifacts and caches:** a job asks with its token and gets signed, multipart object store URLs, so bytes pass only through the egress gateway, never through our services. Cache blobs are content-addressed within their ref scope, under (repo, ref scope, hash); a job reads caches of its own ref and the default branch but writes keys and blobs only to its own ref, so bytes a pull request uploads under a real bundle's hash never sit where the default branch reads or skips an upload as "already exists", and a pull request can't poison the default branch's cache

**Size:** logs: 5 MB / 360 s ≈ 14 KB/s per job × 126k jobs ≈ 1.8 GB/s (\~14 Gbps) at peak over \~30 log nodes; one PUT per job every 30 s = 126k / 30 ≈ 4.2k PUTs/s at peak, \~1.4k/s average ≈ 120M objects/day; 10M × 5 MB = 50 TB/day, \~5 TB compressed, \~450 TB for 90 days. Artifacts: 10% of jobs × 100 MB = 100 TB/day, \~3 PB at 30 days. Cache restores: 30% of jobs × 300 MB = 900 TB/day ≈ 10 GB/s average, \~31 GB/s at peak, from the object store in the same region, through the egress gateway, so it scales out with the fleet. Secret fetches: at most 350/s. A new host loads the 30 GB base image once (\~24 s at 10 Gbps)

**When things fail:** a log node dies → the agent resends unacked lines to the new owner (duplicates dropped by seq) and viewers reconnect from their last seq; the secret service is down → the agent retries for \~2 min, then fails the job with "secrets unavailable" before any step ran and frees the VM and quota slot, the rest run; a VM misbehaves (mining, scanning) → the gateway's limits and detection kill it and flag the tenant; a host looks compromised → drain it, keep it for forensics, reimage it

**Trade-off:** I chose a throwaway microVM per job because jobs need root and run strangers' code, and a container shares the host kernel. Containers in a hardened sandbox start faster and pack denser, and are better for a single company's trusted repos; I'd use them only for internal tenants, never for fork pull requests.

**In the interview:** "Every job gets its own microVM restored from a snapshot and destroyed afterwards; secrets come in and masked logs go out through the host agent outside the VM, fork pull requests get no secrets or cloud identity tokens, and artifacts and caches move on signed URLs bound to a job token that dies with the job."
