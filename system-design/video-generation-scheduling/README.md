# Video Generation Scheduling · system design, step by step

**Company tags:** `OpenAI`

PDF: [video-generation-scheduling.pdf](video-generation-scheduling.pdf)

> Part 2 · Design: a job is split into stages with their own worker pools; the denoising stage is gang-scheduled on whole GPU slices by priority tier and per-user fair share, with admission control when demand passes capacity; latents are checkpointed so a lost node or a preemption costs a few steps

Related: [GPU Cluster Scheduling](../ai-gpu-cluster-scheduling/README.md) (training jobs that run for weeks) and [Batch Inference](../ai-batch-inference/README.md) (many short requests). Video generation sits between them: each job is minutes long, needs several GPUs at once, and a user is waiting for it.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. A user submits a prompt (text, optional image) with a length and resolution, and gets a job id at once
2. The job runs through the pipeline: prompt check, text encoding, denoising, decoding to frames, video encoding, output check; the user sees status, queue position and an estimate
3. Paid tiers get faster service than free; no single user can take over the fleet
4. The finished video is stored and the user is notified; the user can cancel

Below the line: the model itself, training, editing an existing video, billing

### Non-functional requirements

- **Use the GPUs:** GPUs are the scarce, expensive part; keep them busy on denoising, not on CPU work or waiting
- **Predictable:** paid jobs start within \~1 min at p95 even at peak; free jobs may wait or be turned away at peak, with an honest estimate
- **Resilient:** a lost GPU node or a preemption costs a few denoising steps of a long job (a short job just reruns, ≤ 30 s), not the whole job; no job is lost or charged twice
- **Scale (assumed):** \~1M videos/day (\~12/s on average), peak \~60 submissions/s; job shapes: 5 s at 480p = 1 GPU × 30 s; 10 s at 720p = 4 GPUs × 60 s; 20 s at 1080p = 8 GPUs × 3 min (the GPUs of one job must be on one node, linked by NVLink); fleet 1,500 nodes × 8 GPUs = 12,000 GPUs; at peak demand is \~14,000 GPUs, more than the fleet

### API

- POST /videos {prompt, image?, seconds, resolution, idempotency_key} → {job_id, state, eta} (a retried POST with the same key returns the same job)
- GET /videos/{job_id} → state, queue position, eta, progress (step k of n), url when done
- POST /videos/{job_id}:cancel
- Notification on completion (push / webhook)

### Entities

- **job** (Postgres): job_id PK, user_id, idempotency_key (unique per user), tier, shape (seconds, resolution → GPUs, est. GPU-seconds), state (queued / running stage X / done / failed / cancelled), submitted_at, attempt (fencing token), failures (job's own errors, fail at 3), checkpoint uri, output uri
- **user_usage** (scheduler memory, rebuilt from job rows indexed by user_id, state): user_id → running jobs, recent GPU-seconds
- **node** (scheduler memory, rebuilt from heartbeats): node_id, free GPUs, model loaded, health

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · submit:** the API checks the request, inserts a job row and pushes it on one queue

**Core 2 · run:** a worker node with 8 GPUs pops a job and runs every stage on its GPUs, start to finish

**Core 3 · tiers:** none yet; first come, first served

**Core 4 · deliver:** the worker uploads the MP4, marks the job done and notifies the user

**Why start here:** the simplest thing that meets every functional requirement; then fix the problems one by one

**Problems:**

1. A 1-GPU job holds a whole 8-GPU node, and the GPUs sit idle during prompt checks and video encoding, which are CPU work
2. FIFO: at peak demand passes capacity, so paid users wait behind free ones, and one user with 500 jobs blocks everyone
3. A node failure halfway through a 3-minute job throws all of it away, and urgent work can't take GPUs from a running job

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Split the pipeline into stages

![Step 1 · DD1 Split the pipeline into stages](diagrams/step-1.png)

#### DD1 · Keep the big GPUs on denoising only

**Problem:** running the whole pipeline on one 8-GPU node wastes GPUs on CPU stages and on jobs that need only 1 GPU

**Changed:** each stage has its own worker pool sized for its work; jobs move between stages through the jobs table; the denoise pool hands out GPU slices that match the job's shape

- **Stages:** (1) prompt check and text encoding (\~1 s, small GPUs), (2) denoising (\~90% of all GPU time, H100 nodes), (3) decoding latents to frames, checking the output and encoding the MP4 on the same worker (\~10%, smaller GPUs with a hardware video encoder). Raw frames of a 20 s 1080p clip are \~3 GB, so they never leave that worker; only the MP4 goes to the object store
- **Hand-off:** a stage first writes its output to the object store under a key with job_id and attempt (text embedding, latents, MP4), then advances the job's state in Postgres with an update that applies only if the attempt and lease are still its own; a sweeper deletes objects no job row points to. Workers of the text and decode stages pull jobs from that state (SELECT … FOR UPDATE SKIP LOCKED, lease 60 s, renewed by heartbeat); denoising is placed by the scheduler instead, which tracks node heartbeats and guards writes with the attempt (DD3)
- **Slices:** the denoise scheduler treats a node as 8 GPUs and places a job on 1, 4 or 8 of them on one node (one job never spans nodes; its GPUs talk over NVLink). It packs small jobs onto nodes that already have some busy GPUs, so 8-GPU jobs still find empty nodes
- The model weights stay loaded on every denoise node, so a job starts in seconds

**Size:** mix by count 60% small, 30% medium, 10% large ≈ 0.6 × 30 + 0.3 × 240 + 0.1 × 1,440 ≈ 234 GPU-seconds per job. On average 12 jobs/s ≈ 2,800 GPUs busy (DD2 fills the rest with preemptible work); at peak 60 jobs/s ≈ 14,000 GPUs, more than the 12,000 in the fleet, so DD2 decides who waits. Decode-and-encode pool \~10% of that on cheaper GPUs; their hardware encoders handle the 60 MP4s/s at peak. Postgres: a few state changes per job, \~300 writes/s at peak

**When things fail:** a stage worker dies → its lease expires in 60 s and another worker takes the job from the last saved output. A stage keeps failing on one job (bad input) → the job's failure count (errors caused by the job itself, separate from attempt, which is only a fencing token) reaches 3 and the job fails with a reason and isn't charged

**Trade-off:** I chose separate pools with the object store between stages because denoising dominates GPU time and the other stages want different hardware. Running all stages on one node avoids moving latents (hundreds of MB) between pools, and is better while the fleet is small; I'd keep that until CPU stages waste more than \~10% of GPU time.

**In the interview:** "I split the pipeline into stages with their own pools, so the H100s only denoise, about 90% of GPU time. Decode, output check and MP4 encoding share one worker, because a 1080p clip's raw frames are about 3 GB. Each stage writes its output to the object store under job_id and attempt, then advances the job row only if the attempt and lease are still its own. If a worker dies, its 60-second lease expires and another resumes from the last output; a job that fails 3 times on its own errors fails without a charge. The scheduler gives each job 1, 4 or 8 GPUs on one node. One node for everything avoids moving latents, and I'd keep it while the fleet is small and CPU stages waste under about 10% of GPU time. Here I'd do the math: the mix averages about 234 GPU-seconds per job, so 12 jobs a second keeps about 2,800 GPUs busy, and 60 at peak needs 14,000, more than our 12,000."

### Step 2 · DD2 Who runs next: tiers, fair share, admission

![Step 2 · DD2 Who runs next: tiers, fair share, admission](diagrams/step-2.png)

#### DD2 · At peak, paid jobs first, nobody hogs, free users get an honest answer

**Problem:** at peak demand passes the fleet; FIFO makes paid users wait behind free ones and lets one user fill the queue

**Changed:** queues per tier with shares, a cap on running jobs per user, backfill for packing, and admission control at submit

- **Per-user cap:** free users run 1 job at a time, paid 5, enterprise by contract; more jobs wait in the user's own list (just their job rows in state queued, oldest first; no separate table) and don't enter the scheduler's queue until a slot frees. The scheduler counts running jobs and recent GPU-seconds per user in memory, rebuilt from the jobs table, so no separate counter can leak
- **Tiers:** the scheduler keeps a queue per tier and gives GPUs by share (enterprise 50%, paid 40%, free 10% of GPU-seconds); a tier that uses less leaves its share to the others and takes it back by preemption (DD3). Unused share passes down the tiers in order (enterprise, then paid, then free); free keeps a 10% floor plus whatever is left. A tier's share means its share after this: with enterprise at 20%, paid's share is 40% + 30% = 70% and free's is 10%, so paid at 60% with free at 20% is below its share and can preempt free. Inside a tier, the user with the fewest recent GPU-seconds goes first
- **Packing:** when an 8-GPU job is next but no node has 8 free GPUs, the scheduler reserves the node that will free up soonest and meanwhile backfills small jobs that will finish before then. An 8-GPU job of a tier running below its share gets a node within \~15–50 s (15 s before preempting, then up to 30 s for 1-GPU user jobs to finish): the scheduler picks a node whose 4- and 8-GPU jobs are all from tiers running above their share or the lowest tier, preempts them and any lowest-tier work there (DD3) and lets its 1-GPU user jobs finish (≤ 30 s); if no node qualifies, it falls back to reserving the node that frees up soonest. A free 8-GPU job waiting more than 2 min gets a node drained for it
- **Admission control:** the API estimates wait time from the tier's queue length in GPU-seconds divided by the tier's current GPU rate. Free requests whose estimate is above 15 min are turned away with "high demand, try later" instead of waiting; paid requests always queue and get an estimate
- **Off-peak:** user jobs keep only \~2,800 of the 12,000 GPUs busy on average, so the rest run a lowest tier with no share: "relaxed" jobs (users choose a slower, cheaper mode), batch and eval work, and internal research jobs, all checkpointed and preemptible (DD3), with enough queued to fill several thousand GPUs off-peak

**Size:** the scheduler decides \~60 placements/s over 12,000 GPUs in memory, rebuilt from node heartbeats and the jobs table after a restart. Paid p95 start ≤ 1 min holds as long as paid + enterprise demand stays under \~90% of the fleet; the shares and admission push the rest of the peak onto free users. Off-peak, the lowest tier fills the \~9,000 GPUs user jobs leave idle on average and gives them back by preemption (DD3) when user demand returns

**When things fail:** the scheduler crashes → a standby takes over within seconds and rebuilds its view from heartbeats and job rows; running jobs aren't affected, new placements pause briefly. Estimates drift → each finished job updates the GPU-seconds model per shape

**Trade-off:** I chose tier shares with per-user caps and admission control because demand passes capacity every day, so somebody must wait and it should be the free tier, told up front. Strict priority (paid always first) is simpler but can starve free users for hours; I'd use it only for an emergency tier.

**In the interview:** "At peak demand passes the fleet, so someone must wait, and it should be the free tier, told up front. A per-user cap: free users run one job, paid five, and extra jobs wait in the user's own list, so one user can't fill the queue. Tiers get GPU shares, enterprise 50%, paid 40%, free 10%; inside a tier, the user with the fewest recent GPU-seconds goes first. An 8-GPU job reserves the node that frees soonest while small jobs backfill. At submit, the API estimates wait from queued GPU-seconds over the tier's GPU rate, and turns away free requests over 15 minutes. If the scheduler crashes, a standby rebuilds from heartbeats and job rows. Strict priority is simpler but can starve free users for hours, so I'd keep it for an emergency tier only. Here I'd do the math: about 60 placements a second fits in memory, and paid p95 under a minute holds while paid and enterprise demand stays under about 90% of the fleet."

### Step 3 · DD3 Node failures, preemption and cancel

![Step 3 · DD3 Node failures, preemption and cancel](diagrams/step-3.png)

#### DD3 · A lost node costs a few steps, not the job

**Problem:** a node dies halfway through a 3-minute 8-GPU job; an enterprise burst needs GPUs that free jobs hold; a user cancels

**Changed:** denoising saves its latents every 10 steps; jobs resume from the last checkpoint on another slice; the scheduler preempts at step boundaries; results are written once by attempt

- **Checkpoint (every job except 1-GPU user jobs, which just rerun and lose ≤ 30 s):** denoising is a loop of \~50 steps over a latent tensor (a few hundred MB for a 1080p clip). Every 10 steps the worker uploads the latent, the step number and the random state, and records the uri on the job row. Resuming from step 30 with the same state gives the same video
- **Node failure:** 3 missed heartbeats (15 s) → the scheduler marks the slice lost, bumps the job's attempt (the fencing token; it doesn't count toward failing the job) and puts it back at the front of its tier's queue; the new slice resumes from the checkpoint. A node that comes back is fenced: its writes carry the old attempt and are rejected
- **Preemption:** when a job of a tier running below its share waits more than 15 s, the scheduler may preempt jobs of any tier running above its share (the same rule as DD2 packing); it picks victims on one node, so that the GPUs freed there add up to the slice needed. A victim finishes its current step (\~4 s for a large job), uploads its latent right away and releases its GPUs; it requeues at the front of its tier, keeping its progress. 1-GPU user jobs are never preempted: they finish within 30 s anyway; lowest-tier work (DD2 Off-peak) is preempted at its next step or checkpoint whatever its size
- **Cancel:** sets the job state; the worker checks it each step and stops, freeing the slice within one step (≤ \~4 s for a large job)
- **Exactly once:** the output and the charge are keyed by job_id and recorded only by the current attempt, so a retry never makes two videos or two charges; a duplicate submit maps to the same job_id through its idempotency key
- **Poison jobs:** a job whose own errors reach 3 (on different nodes) fails for good, so one bad prompt can't take down slice after slice; node losses and preemptions don't count

**Size:** checkpoint upload \~300 MB every \~35 s for a large job ≈ 10 MB/s per job, and \~100 MB every \~12 s for a 4-GPU job ≈ 8 MB/s; at peak \~1,000 of each running ≈ 10 + 8 ≈ 20 GB/s into the object store in total, still fine for a regional store. Lost work on a node failure ≤ 10 steps ≈ 20% of a long job's GPU time, ≤ 30 s for a short job, only for the jobs on that node

**When things fail:** object store slow → the worker keeps denoising and skips that checkpoint (less safety, no stall). Many nodes fail at once (a rack) → their jobs requeue at the front with their checkpoints; paid ones are placed first

**Trade-off:** I chose checkpointing latents every 10 steps because the latent is small compared with the GPU time it represents, and it makes preemption as cheap as failure recovery. Rerunning from scratch is simpler and fine for 30-second jobs, so 1-GPU user jobs skip checkpoints entirely; I'd skip them for 4-GPU jobs too if node failures were rare.

**In the interview:** "Long jobs save their latent every 10 of about 50 steps, with the random state, so resuming gives the same video. If a node misses 3 heartbeats, the scheduler bumps the job's attempt and requeues it at the front of its tier; the old node's writes carry the old attempt and are rejected. Preemption reuses this: a victim finishes its current step, uploads its latent and requeues with its progress. Output and charge are written only by the current attempt, so a retry never makes two videos or two charges. I chose checkpoints over rerunning from scratch because a few hundred MB of latent is cheap next to minutes of GPU time; 1-GPU jobs lose at most 30 seconds, so they just rerun. Here I'd do the math: a large job uploads about 300 MB every 35 seconds, about 10 MB a second; with about 1,000 large and 1,000 medium jobs at peak that's about 20 GB a second, and a failure loses at most 20% of a job."
