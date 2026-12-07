# GPU Cluster Scheduling + Checkpointing · system design, step by step

Whiteboard (Claude artifact): https://claude.ai/artifact/3VhSroFtJgDXg5QJ9JsJhB · PDF: [ai-gpu-cluster-scheduling.pdf](ai-gpu-cluster-scheduling.pdf)

> Part 2 · Design: a gang scheduler places whole jobs on topology-close GPUs, health agents and a job controller restart failed runs on spare nodes in minutes, async sharded checkpoints keep lost work small, and quotas with preemption share the cluster

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. Researchers submit training jobs: a container, a number of GPUs (8 to \~16k), a priority, the team's quota
2. The scheduler starts a job only when all its GPUs are available, and places them close together on the network
3. Jobs survive hardware failures: they checkpoint and resume automatically, without a human
4. Teams share the cluster by quota; higher-priority work can preempt lower-priority work

Below the line: inference serving, the data pipeline, experiment tracking UI, scheduling across several clusters

### Non-functional requirements

- **High goodput:** a big run spends > 90% of its GPU time making progress, despite failures, restarts and checkpoints
- **High utilization:** > 90% of GPUs allocated to jobs; idle GPUs only as hot spares
- **Topology-aware:** a job's GPUs share NVLink inside a node and as few network switch hops as possible between nodes
- **Fair:** each team gets its guaranteed share; big jobs start within a bounded wait
- **Scale (assumed):** one cluster of \~20k H100s (2,500 nodes × 8, InfiniBand); a few large runs (4k–16k GPUs) plus hundreds of small jobs; at 16k GPUs a run sees an interruption every \~3 h (Meta reported 419 in 54 days for Llama 3)

### API

**Core**

- POST /jobs {image, command, gpus, priority, team, max_runtime?, checkpoint_dir} → job_id
- GET /jobs/{id} → status (queued / starting / running / restarting / preempted / done / failed), placement, restarts, last checkpoint step; GET /jobs/{id}/logs
- POST /jobs/{id}/cancel
- In the job: a signal (SIGTERM + a per-job grace period sized to its checkpoint upload) before preemption or drain, so the job can checkpoint; env vars give the rank layout and the last checkpoint to load

**Below the line**

- POST /reservations (book a block of GPUs for a date)

Auth: SSO; team membership decides which quota a job draws on

### Entities

**Core**

- **job**: job_id, team, gpus, priority, image, status, placement (node list), restarts, last good checkpoint
- **node**: node_id, scalable unit (\~32 nodes sharing 8 rail leaf switches), spine group, health state (healthy / suspect / cordoned / spare), current job
- **team quota**: guaranteed GPUs, borrowing limit, usage

**Used by the deep dives**

- **topology** (DD1): node → scalable unit → spine group; the placement scorer's map
- **health event** (DD2): node, signal (GPU Xid error, ECC, NVLink or InfiniBand link down, NCCL timeout, no progress), time
- **checkpoint** (DD3): job, step, one shard per rank, location (peer RAM, local NVMe, object store), complete flag
- **preemption** (DD4): victim job, reason, cost (GPUs × (drain + restart + requeue wait))

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 + 2 · run:** the Job API stores the job and creates one Kubernetes pod per node; the default scheduler places pods one at a time wherever GPUs are free

**Core 3 · recover:** the job saves a checkpoint to object storage now and then; if a node fails the job crashes, and the researcher resubmits it from the last checkpoint

**Core 4 · share:** first come, first served

**Why start here:** the shortest path that meets the core requirements; make it clear first, then fix problems one at a time

**Problems:**

1. Pod-by-pod placement starts half a job (its other pods wait, holding GPUs), deadlocks two big jobs against each other, and scatters ranks across distant switches, slowing every all-reduce
2. At 16k GPUs something fails every few hours; each failure kills the run and waits for a human, losing hours
3. A 400B-parameter model's training state is several TB; writing it synchronously stalls thousands of GPUs for minutes, so people checkpoint rarely and lose more on each failure
4. First come, first served lets one team take the cluster and makes big jobs wait behind a stream of small ones

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Gang, topology-aware placement

![Step 1 · DD1 Gang, topology-aware placement](diagrams/step-1.png)

#### DD1 · All GPUs or none, close together

**Problem:** a job needs all its GPUs at once and close together; pod-by-pod placement gives neither

**Changed:** a gang scheduler (like Volcano, Kueue or Slurm) admits a job only when its whole gang fits, and picks the placement by network topology

- Gang admission: a job's pods are placed together or not at all, so no job holds part of the cluster while waiting for the rest, and two big jobs can't deadlock
- Topology: the InfiniBand fabric is rail-optimized: each node's 8 NICs go to 8 rail leaf switches, and \~32 nodes sharing those leafs form a scalable unit, under spine groups. The scorer fills whole nodes (8 GPUs on NVLink), then the fewest scalable units, then the fewest spine groups, so tensor and pipeline parallel groups stay inside a node or one unit and mostly data-parallel traffic crosses the spine
- Packing small jobs: jobs under a node share partly used nodes and leafs, keeping whole scalable units and spine groups free for big jobs (fragmentation is what stops a 4k-GPU job from starting)
- Backfill: when a big job is next but its GPUs aren't free yet, the scheduler reserves the blocks as they free up and lets small jobs run in the gaps only if their max_runtime (defaulted per queue if not given) ends before the reservation starts (EASY backfilling)
- Rank layout: ranks are handed out in topology order, so NCCL's collective groups (rings, trees) follow the network
- Size: \~20k GPUs, scheduling decisions in seconds; a 16k-GPU job is 2,000 nodes ≈ 65 scalable units at \~31 usable nodes each, leaving each unit's spare free

**Why not the default scheduler:** it scores one pod at a time and can't express "all or nothing" or "close together"

**When things fail:** the scheduler is replicated with leader election; a new leader rebuilds state from the Job DB and the nodes' reported allocations; running jobs are untouched

### Step 2 · DD2 Detect failures, restart automatically

![Step 2 · DD2 Detect failures, restart automatically](diagrams/step-2.png)

#### DD2 · A dead GPU costs minutes, not a day

**Problem:** at 16k GPUs a failure comes every \~3 h; waiting for a human to notice and resubmit loses hours each time

**Added:** a health agent on every node, a Job controller that restarts failed runs on spare nodes, and pre-flight checks

- Health agents watch GPU Xid and ECC errors, NVLink and InfiniBand link state, thermals and PCIe errors, and report to the controller within seconds; the job itself reports its step counter
- Hangs: many failures don't crash anything (a stuck NCCL collective). The controller's watchdog restarts a job whose step counter hasn't moved for \~10× its normal step time; NCCL timeouts are set to match
- Restart: the controller stops the whole gang, cordons the suspect node, writes a spare request to the Job DB, which the scheduler fills with a spare in the same scalable unit (one per unit, \~3% of nodes, \~78 in all, burned in; with none free, a small job there is preempted; if the big job owns the whole unit, a spare from another unit under the same spine group is used, accepting an extra switch hop until a triaged node refills the pool), and restarts every rank from the last complete checkpoint. Done automatically, in \~5–10 min
- Pre-flight: before a job starts and after any swap, each node runs a quick GPU and NCCL all-reduce test, so a bad node is caught before it can hang 2,000 others
- Bad-node triage: cordoned nodes get diagnostics; repeat offenders go to repair, the rest back to the spare pool
- Goodput: with an interruption every \~3 h, \~10 min to restart plus the work since the last checkpoint (half the interval on average) costs \~14% at a 30-min interval and \~8% at 10 min, plus \~1–2% of checkpoint pauses: just at the 90% target. DD3's restore from RAM and NVMe (instead of \~2 min of object-storage reads), warm containers and pre-flight already run on spares cut restart to \~5 min, bringing the loss to \~7% and leaving some margin

**Why restart the whole gang:** synchronous training can't continue with a rank missing; replacing one node and reloading everyone is simpler and fast enough

**When things fail:** the controller is down → jobs keep running; a failure meanwhile waits for it to come back (it's replicated, with leader election)

### Step 3 · DD3 Checkpoints that barely pause training

![Step 3 · DD3 Checkpoints that barely pause training](diagrams/step-3.png)

#### DD3 · Terabytes saved in seconds

**Problem:** saving several TB synchronously stalls the run for minutes, so checkpoints are rare and each failure loses more

**Changed:** sharded, asynchronous checkpoints written in tiers: peer RAM and local NVMe first, object storage in the background

- Sharded: each rank saves only its own shard of the weights and optimizer state, all ranks in parallel. Assuming fully sharded state (FSDP / ZeRO-3, each rank holding a unique shard), a 405B model with Adam: bf16 weights \~0.8 TB + fp32 master \~1.6 TB + two fp32 moments \~3.2 TB ≈ 5.6 TB, \~2.8 GB per node over 2,000 nodes
- Async: training pauses only to copy GPU state to pinned host memory (\~5–10 s with synchronization); a background thread then writes it to local NVMe (seconds) and uploads to object storage (\~50 GB/s aggregate, so \~2 min, overlapping training)
- Peer copy: each node also sends its shard to a partner node's RAM in a different scalable unit and rack (so one switch or rack failure can't take both copies), held by a node-resident checkpoint daemon (shared memory) that outlives the training processes, so losing one node is recovered from RAM and NVMe in seconds even after the gang is stopped; object storage is the fallback when several nodes go at once
- Complete flag: a checkpoint counts only when every rank's shard has landed; restarts load the newest complete one. Old ones are pruned, keeping the last few plus every \~1k steps
- Interval: by Young and Daly's rule, √(2 × pause × time between failures) = √(2 × 10 s × 3 h) ≈ 8 min, so checkpoint roughly every \~10 min; the object-storage upload skips an interval if the previous one is still uploading

**Why tiers:** most failures lose one node; recovering from a neighbour's RAM avoids reading 5.6 TB back from storage

**When things fail:** a checkpoint write fails partway → it never gets its complete flag, and restarts use the previous one

### Step 4 · DD4 Quotas, priorities and preemption

![Step 4 · DD4 Quotas, priorities and preemption](diagrams/step-4.png)

#### DD4 · Share fairly, preempt cheaply

**Problem:** first come, first served lets one team take everything, and big jobs wait behind a stream of small ones

**Added:** quotas and priorities in a Policy store; the scheduler preempts by cost

- Quotas: each team has guaranteed GPUs; idle quota can be borrowed by other teams' jobs, marked borrowed, and reclaimed when the owner needs it
- Priority classes: production pretraining > research experiments > opportunistic (borrowed or best-effort). Within a class, teams are ordered by weighted fair share of recent usage
- Preemption: to start a higher-priority or reclaimed job, the scheduler picks victims by cost: GPUs × (checkpoint, drain and restart time + expected requeue wait), plus the risk of losing work if a graceful checkpoint fails; it prefers borrowed and opportunistic jobs, and a 2,000-node gang's restart costs so much that small jobs go first
- Graceful: victims get SIGTERM with a per-job grace period, checkpoint (DD3) — or, if a periodic upload is already running, finish that one and resume from it — and must finish the object-storage upload before their nodes are released, since a requeued job usually lands on different nodes and the peer-RAM and NVMe copies don't follow it; the grace period is sized to that upload (\~2–3 min for the largest jobs), with upload bandwidth reserved for preemption drains; they requeue with their place and resume from the durable copy, so preemption costs minutes of their time, not progress
- Big jobs: a queued big job's wait is bounded by reservations (DD1, against max_runtimes) plus reclaiming borrowed GPUs within \~2 min; a 16k-GPU job starts within minutes when it can preempt lower-priority or borrowed work; otherwise it waits up to the remaining max_runtime of same-class runs, so max_runtime is capped per queue (e.g. 7 days, longer runs checkpoint and requeue) and admins pin reservations for flagship runs

**Why preempt by cost, not just priority:** restarting a 2,000-node job wastes \~100k+ GPU-minutes; preempting ten small jobs wastes a few hundred

**When things fail:** a victim ignores SIGTERM → it is killed after the grace period and resumes from its last periodic checkpoint
