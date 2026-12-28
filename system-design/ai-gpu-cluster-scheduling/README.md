# GPU Cluster Scheduling + Checkpointing · system design, step by step

**Company tags:** `OpenAI` `NVIDIA`

Whiteboard (Claude artifact): https://claude.ai/artifact/R5cWb8pKUX57t5f6u14rzU · PDF: [ai-gpu-cluster-scheduling.pdf](ai-gpu-cluster-scheduling.pdf)

> Part 2 · Design: a gang scheduler places whole jobs on topology-close GPUs, health agents report to it and it restarts failed runs on spare nodes in minutes, async sharded checkpoints keep lost work small, and quotas with preemption share the cluster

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
- GET /jobs/{id} → status (queued / starting / running / restarting / preempted / done / failed / cancelled), placement, restarts, last checkpoint step
- POST /jobs/{id}/cancel
- In the job: a signal (SIGTERM + a per-job grace period sized to its checkpoint upload) before preemption or drain, so the job can checkpoint; env vars give the rank layout and the last checkpoint to load; the training loop writes its step number to a node-local file, which the health agent reports

**Below the line**

- POST /reservations (book a block of GPUs for a date)
- GET /jobs/{id}/logs

Auth: SSO; team membership decides which quota a job draws on

### Entities

**Core**

- **job**: job_id, team, gpus, priority, image, command, status, placement (node list), max_runtime (capped at its queue's limit, DD4), borrowed (DD4), checkpoint_dir, restarts, last good checkpoint
- **node**: node_id, scalable unit (\~32 nodes sharing 8 rail leaf switches), spine group, health state (healthy / suspect / cordoned / spare), current jobs (small jobs can share a node, DD1)
- **team quota** (Job DB table): guaranteed GPUs, borrowing limit, usage, priority class

**Used by the deep dives**

- **scheduler lease** (DD1, Job DB): holder, epoch (every placement write checks it), expires_at
- **checkpoint** (DD3): job, step, one shard per rank, location (local NVMe, object store), complete flag

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 + 2 · run:** the Job API stores the job and creates one Kubernetes pod per node; the default scheduler places pods one at a time wherever GPUs are free

**Core 3 · recover:** the job saves a checkpoint to object storage now and then; if a node fails the job crashes, and the researcher resubmits it from the last checkpoint

**Core 4 · share:** first come, first served

**Why start here:** the shortest path that covers the core flows; make it clear first, then fix problems one at a time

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

- Gang admission: all of a job's pods or none, so no job holds GPUs while waiting and two big jobs can't deadlock
- Topology: \~32 nodes sharing 8 rail leaf switches form a scalable unit, under spine groups. The scorer fills whole nodes (NVLink), then the fewest units, then the fewest spine groups, so mostly data-parallel traffic crosses the spine
- Packing: small jobs share partly used nodes and leafs, keeping whole units free for big jobs (fragmentation is what stops a 4k-GPU job from starting)
- Backfill: a big job next in line reserves blocks as they free up; small jobs run in the gaps only if their max_runtime ends before the reservation (EASY backfilling)
- Rank layout: ranks are handed out in topology order, so NCCL's rings and trees follow the network
- Size: \~20k GPUs, scheduling decisions in seconds; a 16k-GPU job is 2,000 nodes ≈ 63 scalable units

**Trade-off:** I chose an off-the-shelf gang scheduler with a greedy topology score because it is proven and fast. A custom placement optimizer (an ILP over the fabric) is better when collectives dominate step time; I'd switch if placement-caused all-reduce time exceeds \~5% of a step.

**When things fail:** the scheduler is replicated with leader election; a new leader rebuilds state from the Job DB and the nodes' reported allocations; running jobs are untouched. Every placement and restart carries the leader's epoch, and the Job DB and the node agents refuse an older one, so an old leader that wakes up changes nothing

**In the interview:** "I replace pod-by-pod placement with a gang scheduler like Kueue or Volcano: a job is admitted only when all its pods fit, so there are no half-started jobs and two big jobs can't deadlock. Placement follows topology: the scorer fills whole nodes, then the fewest scalable units, then the fewest spine groups, so mostly data-parallel traffic crosses the spine. Small jobs pack into partly used nodes to keep whole units free; a big job next in line reserves blocks, and small jobs backfill only if their max_runtime ends before the reservation. I chose an off-the-shelf scheduler with a greedy score because it's proven and fast; I'd switch to an ILP optimizer if placement-caused all-reduce time passed about 5% of a step. If the leader dies, a new one rebuilds state from the Job DB and node reports, and nodes refuse the old leader's epoch; running jobs are untouched. Here I'd do the math: a 16k-GPU job is 2,000 of our 2,500 nodes, about 63 scalable units, so keeping whole units free is what lets it start."

### Step 2 · DD2 Detect failures, restart automatically

![Step 2 · DD2 Detect failures, restart automatically](diagrams/step-2.png)

#### DD2 · A dead GPU costs minutes, not a day

**Problem:** at 16k GPUs a failure comes every \~3 h; waiting for a human to notice and resubmit loses hours each time

**Changed:** a health agent on every node reports to the gang scheduler, which also runs the watchdog and restarts failed runs on hot spares

- Health agents watch GPU Xid and ECC errors, NVLink and InfiniBand links, thermals and PCIe errors, and report within seconds; the agent also reports the job's step counter
- Hangs: many failures crash nothing (a stuck NCCL collective), so the watchdog restarts a job whose step counter hasn't moved for \~10× its normal step time; NCCL's own timeout is set to match, as a backstop
- Restart: the scheduler stops the whole gang, cordons the suspect node, swaps in the nearest free spare from one pool, which takes the failed node's ranks so every survivor keeps its ranks and its local shard (\~3% ≈ 75 nodes, burned in, \~1 per scalable unit, so a leaf-switch failure that takes out a unit leaves spares in nearby units; freed nodes refill it) and restarts every rank from the last complete checkpoint, in \~5 min
- Triage: a hang with no health signal → each rank's last completed collective (NCCL flight recorder) names the lagging node to cordon; a job that fails 3× in an hour with no hardware signal (its own bug, like an exception, NaN or deadlock, even if the flight recorder named a node each time) is marked failed instead of restarting forever. Cordoned nodes get diagnostics; repeat offenders go to repair, the rest back to the spare pool
- Goodput: per interruption (\~every 3 h), \~5 min to restart plus \~7 min of lost work (half the \~10-min checkpoint interval, DD3, plus a full interval for the \~20% of failures that land in the \~2-min upload window) ≈ 12 of 180 min ≈ 7%, plus \~1–2% checkpoint pauses: \~91% goodput

**Trade-off:** I chose restarting the whole gang from the scheduler because it already owns placement and spares, is leader-elected, and \~12 min per 3 h is \~91% goodput. Elastic or in-place recovery (hot-swapping a rank, no reload) also works and is better above \~50k GPUs where failures come every hour; I'd switch if goodput drops below \~90%.

**When things fail:** the scheduler leader dies → jobs keep running; the new leader takes over watchdog and pending restarts within seconds

**In the interview:** "A health agent on every node reports GPU errors, NVLink and InfiniBand links, and the job's step counter to the gang scheduler. A stuck collective crashes nothing, so the watchdog restarts a job whose counter stalls for 10 step times. On a failure the scheduler stops the gang, cordons the suspect node, and swaps in the nearest of about 75 spares, which takes the failed node's ranks so survivors keep their local shards; every rank restarts from the last complete checkpoint in about 5 minutes. If a hang shows no hardware signal, each rank's last collective names the lagging node; a job failing 3 times in an hour with no hardware signal is marked failed. I chose whole-gang restart because the scheduler already owns placement and spares; I'd switch to elastic recovery above about 50k GPUs. Here I'd do the math: every 3 hours, 5 minutes to restart plus about 7 minutes of lost work, counting the upload window, is 12 of 180 minutes; with checkpoint pauses, about 91% goodput."

### Step 3 · DD3 Checkpoints that barely pause training

![Step 3 · DD3 Checkpoints that barely pause training](diagrams/step-3.png)

#### DD3 · Terabytes saved in seconds

**Problem:** saving several TB synchronously stalls the run for minutes, so checkpoints are rare and each failure loses more

**Changed:** sharded, asynchronous checkpoints written to local NVMe first, object storage in the background

- Sharded: each rank saves only its own shard, all in parallel. With fully sharded state (FSDP / ZeRO-3), a 405B model with Adam: bf16 weights \~0.8 TB + fp32 master \~1.6 TB + two fp32 moments \~3.2 TB ≈ 5.6 TB, \~2.8 GB per node over 2,000 nodes (\~350 MB per rank)
- Async: training pauses only to stop all ranks at one step, plan the save and copy GPU state to pinned host memory (\~5–10 s, mostly coordination; the 350 MB per rank copies in well under 1 s); a background thread writes it to local NVMe (seconds) and uploads to object storage (\~50 GB/s aggregate, \~2 min, overlapping training)
- Restore: surviving nodes load their shard from local NVMe; the replacement node reads only its own \~2.8 GB shard from object storage (seconds); if the newest upload isn't complete, everyone uses the previous checkpoint
- Complete flag: a checkpoint counts only when every rank's shard has landed; old ones are pruned, keeping the last few plus every \~1k steps
- Interval: Young and Daly's rule, √(2 × pause × time between failures) = √(2 × 10 s × 3 h) ≈ 8 min, so roughly every \~10 min; an upload is skipped if the previous one is still running

**Trade-off:** I chose local NVMe plus object storage because it is simple, the common failure loses one node, and the newcomer fetches one small shard. Copies in a peer node's RAM also work and are better when shards are large or object storage is slow; I'd switch if restore from object storage took more than \~1 min.

**When things fail:** a checkpoint write fails partway → it never gets its complete flag, and restarts use the previous one

**In the interview:** "I make checkpoints sharded and async: each rank saves only its own shard, all in parallel; training pauses only 5 to 10 seconds, mostly to line up all ranks, while GPU state is copied to pinned host memory, then a background thread writes to local NVMe and uploads it to object storage. On restart, survivors read local NVMe and only the replacement pulls its shard from object storage. A checkpoint counts only when every shard has landed, so a partial write is skipped and we use the previous one. I chose NVMe plus object storage over peer RAM copies because the common failure loses one node and the newcomer fetches one small shard; I'd switch if restore took over a minute. Here I'd do the math: a 405B model with Adam is about 5.6 TB, about 2.8 GB per node over 2,000 nodes, so the upload takes about 2 minutes at 50 GB a second; Young and Daly's rule with a 10-second pause and a failure every 3 hours gives about 8 minutes, so roughly every 10."

### Step 4 · DD4 Quotas, priorities and preemption

![Step 4 · DD4 Quotas, priorities and preemption](diagrams/step-4.png)

#### DD4 · Share fairly, preempt cheaply

**Problem:** first come, first served lets one team take everything, and big jobs wait behind a stream of small ones

**Changed:** quotas and priority classes are tables in the Job DB; the gang scheduler enforces them and preempts

- Quotas: each team has guaranteed GPUs; idle quota can be borrowed by other teams' jobs, marked borrowed, and reclaimed when the owner needs it
- Priority classes: production pretraining > research > opportunistic; within a class, teams are ordered by weighted fair share of recent usage
- Preemption order: borrowed jobs first (lowest priority, then the fewest GPUs); a job inside its team's guarantee is preempted only by a higher-priority job of the same team, so guarantees hold and a 2,000-node gang is almost never the victim
- Graceful: victims get SIGTERM with a grace period sized to their upload (\~2–3 min for the largest), finish a checkpoint to object storage (they'll restart on other nodes, so NVMe doesn't follow) and requeue with their place
- Big jobs: their wait is bounded by reservations (DD1), max_runtime per queue, above its longest run (production pretraining 60 days, research 7, opportunistic 1; at the cap a job is checkpointed and requeued behind waiting jobs, never killed mid-step; only preemption victims keep their place) and reclaiming borrowed GPUs within a few minutes (the victim's grace period); admins pin reservations for flagship runs

**Trade-off:** I chose a fixed order (borrowed first, then priority, then fewest GPUs) because it is predictable, easy to explain to teams, and spares big gangs (\~100k GPU-minutes per restart). Cost-based victim selection (GPUs × drain + restart + requeue) also works and is better with many mid-size jobs; I'd switch if preemption waste exceeds \~2% of cluster hours.

**When things fail:** a victim ignores SIGTERM → it is killed after the grace period and resumes from its last periodic checkpoint

**In the interview:** "Quotas and priority classes are tables in the Job DB, and the gang scheduler enforces them. Each team has guaranteed GPUs; idle quota can be borrowed by others, marked borrowed, and reclaimed when the owner needs it. Priority classes go pretraining, research, opportunistic. When it must preempt, it takes borrowed jobs first, lowest priority and then fewest GPUs; a job inside its team's guarantee is preempted only by a higher-priority job of the same team, so guarantees hold. Victims get SIGTERM with a grace period sized to their upload, checkpoint to object storage, and requeue with their place; one that ignores SIGTERM is killed and resumes from its last periodic checkpoint. Big jobs' waits are bounded by reservations and max_runtime caps. I chose a fixed order over cost-based victim selection because it's predictable; I'd switch if preemption waste passed 2% of cluster hours. Here I'd do the math: restarting a big gang costs about 100k GPU-minutes, and reclaiming borrowed GPUs takes the 2 to 3 minute grace period."
