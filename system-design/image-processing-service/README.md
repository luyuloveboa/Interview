# Image Processing Service · system design, step by step

**Company tags:** `Anthropic`

PDF: [image-processing-service.pdf](image-processing-service.pdf)

> Part 2 · Design: a batch is split into one task per (image, pipeline) in Postgres; workers lease tasks, write each output under a content-addressed key so a retry rewrites the same object and a repeat is a cache hit, and the current lease holder records the result once; every task's memory is estimated from the image header before decoding and runs in a sandboxed process with a hard limit, so a bad or huge image fails alone; a dispatcher hands the next slot to the tenant using the least of its share right now

Leasing work items and recording each result once work as in [Batch Inference](../ai-batch-inference/README.md), the decoder sandbox as in [Code Execution Sandbox](../code-execution-sandbox/README.md), and per-tenant request limits as in [Rate Limiter](../rate-limiter/README.md); this design focuses on what differs: tasks that vary 1,000× in memory, hostile image files, and many tenants sharing one CPU fleet.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. Submit one image or a batch (up to 1M images) with one or more pipelines of transforms (resize, crop, rotate, filters, format conversion); a batch gets an id at once
2. Every (image, pipeline) result is stored and downloadable; a bad image fails only its own item, with a reason
3. See progress (done, failed, total) while a batch runs and a per-item result list at the end; optional webhook; cancel
4. A single image comes back in about a second

Below the line: AI transforms on GPUs (upscaling, background removal), fetching inputs from arbitrary URLs (inputs are uploaded to our object store with presigned URLs), billing, a UI

### Non-functional requirements

- **Every item accounted for:** each item ends done or failed with a reason; a retry never produces two results or counts twice in progress
- **Isolation:** a corrupt, malicious or huge image fails alone; it never takes down a worker or other tasks
- **Fair:** one tenant's backlog doesn't delay others; single-image calls p95 < 2 s
- **Scale (assumed):** 5k tenants; 100M tasks/day ≈ 1,160/s on average, \~5k/s at peak; 30% single-image calls, 70% from batches; median input 2 MB, 12 MP; an average task costs 0.4 core-seconds, so peak is \~2,000 busy cores; workers have 16 cores and 64 GB, up to 160 of them (2,560 cores)

### API

- POST /batches {inputs: manifest uri or list of object keys, all under in/{tenant_id}/, pipelines: [[{op, params}]], webhook?, idempotency_key} → {batch_id, state}
- POST /images {input key, pipeline, wait_s ≤ 10} → {output_url} or {batch_id} (a batch of one, in the fast lane)
- GET /batches/{batch_id} → state, total, done, failed, cached
- GET /batches/{batch_id}/results?state=failed&cursor= → per item: input, pipeline, status, output url or error code
- POST /batches/{batch_id}:cancel

### Entities

- **tenant**: tenant_id, weight, quotas (queued tasks, single-image rate)
- **batch** (Postgres, sharded by batch_id): batch_id = hash(tenant_id, idempotency_key), tenant_id, pipelines (validated and normalized), manifest uri, split offset, split_lease_until, total, failure_check_done, webhook_pending, webhook_attempts, state (splitting / running / done / partially_failed / failed / cancelled), lane (fast / batch)
- **task** (sharded by hash(batch_id, item_index / 10k), so a big batch spreads over every shard): (batch_id, item_index, pipeline_index) PK, state (queued / leased / done / failed / cancelled), attempt, lease_until, crash_count, mem_estimate, error code, output key, cached
- **batch_progress** (on each shard holding the batch's tasks): (batch_id, slot 0–15) → done, failed, cancelled, cached counters
- **output** (object store): out/{tenant_id}/{sha256 of input}/{pipeline_hash}.{ext}, pipeline_hash = hash(normalized pipeline, engine version), kept 30 days

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · submit:** the API stores the batch and puts one message on a queue

**Core 2 · process:** a worker takes the batch and runs its images through a 16-thread pool; each image is wrapped in try/except, so a bad one is recorded as failed and the rest go on

**Core 3 · results:** outputs go to the object store; the batch is marked done when the last image finishes

**Core 4 · single image:** a batch of one

**Why start here:** the simplest thing that meets every functional requirement; then fix the problems one by one

**Problems:**

1. One worker per batch: 1M images × 0.4 core-s / 16 cores ≈ 7 h; a crash restarts it from zero and writes outputs again under new names; no progress until it ends; the same image and pipeline are recomputed every time
2. All threads share one process: one decompression bomb (a 50 KB PNG that declares 100k × 100k pixels, 40 GB decoded) or a few huge images OOM-kill the process and every image in flight
3. FIFO: one tenant's backlog makes everyone wait, single-image calls included

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Tasks, leases and content-addressed outputs

![Step 1 · DD1 Tasks, leases and content-addressed outputs](diagrams/step-1.png)

#### DD1 · A crash costs one task, a retry writes the same object

**Problem:** a whole batch on one machine is slow, all-or-nothing on a crash, and a retry writes duplicate outputs and gives no progress

**Changed:** a batch becomes one task row per (image, pipeline); any worker leases a few tasks at a time; each output's key is derived from its content, so retries and repeats land on the same object; progress is counted as tasks finish

- **Submit:** the API validates each pipeline against the op schema (known ops, parameter bounds), so a typo fails the batch at once instead of 1M times, and checks that the manifest or keys are under in/{tenant_id}/; batch_id = hash(tenant, idempotency_key), so a retried submit hits the same row. Workers also claim batches in splitting whose split_lease_until has passed (SKIP LOCKED on the batch row), stream the manifest and insert task rows in 10k chunks with ON CONFLICT DO NOTHING from the saved offset, extending the lease with each chunk's offset update, so a crashed split is picked up when its lease lapses, without duplicates. At the end it sets total and moves the batch to running
- **Lease:** a worker with free threads runs UPDATE … SET state = leased, attempt = attempt + 1, lease_until = now + 60 s WHERE state = queued … RETURNING on up to 8 tasks chosen with FOR UPDATE SKIP LOCKED, on a shard picked round robin, and runs only the rows returned; every 20 s it renews the leases of all tasks it holds, running or waiting for memory (DD2)
- **Content-addressed output:** the worker reads the input, only under in/{task's tenant}/ (else forbidden_input), hashes it and HEADs out/{tenant}/{input hash}/{pipeline_hash}. If it exists, the task is a cache hit and nothing is decoded; a hit older than a day is copied onto itself with a refreshed metadata tag (server-side, no decode; S3 rejects a copy that changes nothing) to restart its 30-day expiry, so it lives as long as the new batch needs. Otherwise it runs the pipeline and PUTs the output to that key; a PUT is atomic, so readers never see half a file. The worker computes pipeline_hash from the normalized pipeline stored at submit and its own engine version, so during a rolling upgrade each version writes its own key and never serves the other's output. The cache is per tenant, so one tenant can't learn what another processed
- **Finish once:** one transaction sets the task done with its output key WHERE attempt matches and state = leased, and increments a progress slot on the task's own shard (item_index mod 16); a worker whose lease was taken over matches 0 rows and its late PUT rewrote the same key, so nothing is duplicated
- **Errors:** input errors (corrupt, unsupported, too large, forbidden) fail the task at once with a code; transient errors (object store timeout) retry with backoff up to 5 times; a task whose lease expires 3 times (it keeps killing its worker) is failed by the sweeper as worker_lost, bumping the failed counter in the same transaction. A batch whose first 1,000 tasks fail more than half is cancelled as high_failure_rate (checked once, failure_check_done), since that is usually wrong permissions or a bad manifest; the client fixes it and resubmits, and items already done are cache hits
- **Progress and end:** GET sums the 16 slots on each shard (64 in all). Every 5 s the sweeper requeues expired leases and finalizes batches whose total is set (never one still splitting) and whose slots (done + failed + cancelled) add up to it: it streams a results file (one line per item: input, pipeline, status, output or error) to the object store, and in one transaction sets done / partially_failed / failed (cancelled after a cancel) and webhook_pending. It then sends the webhook, retrying pending ones with backoff on each run, so delivery is at least once; the client dedupes by batch_id

**Size:** peak 5k finishes/s plus \~625 lease queries/s (8 tasks each); 4 row writes per task (insert, lease, finish, slot) ≈ 20k/s, \~5k/s per shard. 100M rows/day kept 7 days ≈ 700M rows × 200 B ≈ 140 GB, \~35 GB per shard, in daily partitions. Object store at peak: 5k × 2 MB ≈ 10 GB/s read, 5k × 0.5 MB ≈ 2.5 GB/s written; outputs 50 TB/day × 30 days ≈ 1.5 PB. A 1M batch on the full fleet: 400k core-s / 2,560 cores ≈ 2.6 min, 6.4k tasks/s ≈ 25k row writes/s; spread over 4 shards in 10k-item chunks that is \~6.4k/s per shard, and 64 slots take \~100 updates/s each

**When things fail:** a worker dies → its leases expire in 60 s and the tasks rerun elsewhere, writing the same keys; a Postgres shard is down → only tasks on that shard pause (a quarter of a big batch), workers lease from the other shards and retry their finish reports; a sweeper crash only delays finalizing or a webhook, the next run picks it up

**Trade-off:** I chose task rows in Postgres with SKIP LOCKED over a message queue because per-item state, progress, cancel and leases live in one store we already need. A queue with visibility timeouts carries more throughput, but status and results would still need a database; I'd move dispatch to a queue past \~50k tasks/s.

**In the interview:** "A batch becomes one task row per image and pipeline. Workers lease up to 8 rows with SKIP LOCKED with an attempt number. The output key is the tenant, a hash of the input and a hash of the pipeline and engine version, so a retry rewrites the same object and a repeat is a cache hit that decodes nothing. Finishing is one transaction that sets the task done only if the attempt still matches and increments a progress slot, so a worker whose lease was taken over matches zero rows. I chose task rows in Postgres over a message queue because state, progress, cancel and leases live in one store; I'd move dispatch to a queue past 50k tasks a second. A task that kills its worker 3 times fails as worker_lost. Here I'd do the math: a 1M batch is 400k core-seconds over 2,560 cores, about 2.6 minutes; at 5k finishes a second, 4 row writes each is 20k a second, about 5k per shard."

### Step 2 · DD2 Memory limits: probe first, sandbox every task

![Step 2 · DD2 Memory limits: probe first, sandbox every task](diagrams/step-2.png)

#### DD2 · A bomb or a huge image fails alone, the worker never OOMs

**Problem:** a thread pool admits work by thread count, but tasks differ 1,000× in memory; a file's size says nothing about its decoded size, and one OOM kills every task in the process

**Changed:** the worker estimates each task's peak memory from the header before decoding, rejects what is over the limit, admits the rest against a memory budget, and runs each task in its own sandboxed process with a hard limit

- **Probe:** read only the header (width, height, channels, bit depth, frames) from the first few KB with a small bounds-checked parser, not the full decoder (which runs only in the sandbox), then walk the pipeline on dimensions alone to get each step's output size (crop shrinks, upscale and rotate grow). Estimate = largest (input + output) of any step × bytes per pixel × that op's factor for float or scratch buffers (a blur in float is 4×) × frames. Above 100 MP per frame or 4 GB in total the task fails as input_too_large without decoding a pixel; a decompression bomb dies here
- **Admission:** each worker has a 48 GB budget for tasks (the rest for the OS and buffers) and a weighted semaphore in bytes: a task starts only when its memory limit (1.5× the estimate, below) fits, in lease order, so big tasks aren't starved. A typical 12 MP task needs \~100 MB, so 16 run at once; a worker leases only while it has free budget
- **Hard limit:** each task runs in a fresh child forked from a clean parent with the decoders pre-loaded (\~1 ms fork, small next to a 0.4 s task), up to 16 at once, one per core, single-threaded inside; the child gets its own cgroup with a memory limit of 1.5× the estimate, a CPU-time limit proportional to the pixels and a wall-clock limit (2× the CPU limit). On either time limit the worker kills the child and marks the task failed as timeout through the same attempt-checked finish step as DD1, so it is not retried as a lost lease. The decoder is also told the probed dimensions, so a header that lies is stopped by the decoder, and anything that slips through is killed by the cgroup: that task is retried once with the estimate doubled if that stays under the 4 GB cap, then fails as exceeded_memory
- **Sandbox:** image decoders are a classic attack surface, so the processes have no network, read input and write output only through pipes, and run under a syscall filter; a segfault fails that task as decoder_crashed. Each child exits after its one task, so a hacked decoder never sees another task or tenant, and its memory goes back at once
- **Retry routing:** the estimate is saved in mem_estimate, so a retried big task can be leased only by a worker with that much free budget

**Size:** typical task 12 MP × 4 B × 2 buffers ≈ 100 MB, a 150 MB limit; 16 at once ≈ 2.4 GB, far under 48 GB. The largest allowed task (4 GB, a 6 GB limit) fits 8 per worker. A probe reads \~4 KB and takes \~1 ms, and so does a fork, small next to a 0.4 core-s task. The bomb above declares 10^10 pixels, 100× over the cap, and is rejected after one small read

**When things fail:** a header that lies → the decoder's pixel limit or the cgroup kills only that process, the worker keeps its other 15 tasks; a decoder exploit → contained by the sandbox with no network and no files; a task that spins → the CPU-time limit kills it; one blocked with no CPU → the wall-clock limit kills it; either fails as timeout

**Trade-off:** I chose a header probe, a size cap and a process per task over a tiled streaming engine because it bounds memory with ordinary decoders and keeps small images fast. Streaming handles any size, but not every op streams and it is slower on small images; I'd add it as a separate lane if customers need gigapixel scans.

**In the interview:** "File size says nothing about decoded size, so I probe before decoding. A small bounds-checked parser reads only the header and estimates peak memory from dimensions. Anything over 100 megapixels or 4 GB fails as input_too_large without decoding a pixel. The rest is admitted against a 48 GB per-worker budget. Each task runs in a fresh forked child with its own cgroup, a memory limit of 1.5 times the estimate, CPU and wall-clock limits, no network and a syscall filter. I chose this over a tiled streaming engine because it bounds memory with ordinary decoders and keeps small images fast; I'd add streaming as a separate lane for gigapixel scans. A header that lies is killed by the cgroup, retried once with double the estimate, then fails as exceeded_memory. Here I'd do the math: 12 MP at 4 bytes and 2 buffers is about 100 MB, a 150 MB limit, so 16 tasks reserve 2.4 GB of 48; the bomb declares 10 to the 10 pixels, 100 times the cap."

### Step 3 · DD3 Per-tenant fairness and a fast lane

![Step 3 · DD3 Per-tenant fairness and a fast lane](diagrams/step-3.png)

#### DD3 · Everyone gets their share within seconds

**Problem:** SKIP LOCKED hands out tasks in queue order; one tenant's backfill of 20 batches × 1M images is \~8M core-s, \~50 min of the whole fleet, and every other tenant and every single-image call waits behind it

**Changed:** a dispatcher keeps a queue per tenant in memory and gives each free slot to the tenant furthest below its weighted share of CPU; single images use a capped fast lane; quotas apply at submit and the fleet scales on backlog

- **Short tasks make it simple:** an average task is 0.4 s, so the fleet re-shares within seconds just by choosing the next task well; nothing needs to be preempted
- **Dispatcher:** it loads each active tenant's queued tasks from Postgres in pages of 1,000, taking a tenant's batches in round robin so their small batch isn't stuck behind their big one. Workers long-poll with their free slots and memory budget and get up to 8 tasks. Each slot goes to the tenant with the fewest (cores in use right now ÷ weight); a task counts from dispatch until the worker reports it finished on its next poll, so a tenant of 10-30 s tasks is charged as they start, not after. No history is kept, so a tenant that ran alone on an idle fleet is not punished when others arrive; an idle fleet runs one tenant at 100%
- **Leases:** the dispatcher writes leases to Postgres (attempt + 1, lease_until) in one multi-row update per shard every 50 ms, WHERE state = queued, and hands out only the rows it returns, so a task cancelled meanwhile is skipped; finishing, the sweeper and the attempt check are unchanged from DD1
- **Fast lane:** after committing the task row, the API pushes its id to the dispatcher's fast-lane queue; Postgres stays the truth, so a lost push is picked up by the next scan. The API then polls the task row every 100 ms until done or wait_s. The fast lane is served before batch work, capped at 30% of slots so it can't starve batches; above the cap they compete like batch tasks. A per-tenant rate limit on POST /images keeps tenants from moving batch work into the fast lane
- **Quotas:** batches up to 1M items, at most 20M queued tasks per tenant; above that a submit gets 429 with the current backlog. A cancel sets the batch cancelled, drops its queued tasks from the dispatcher and marks them cancelled, bumping the cancelled counters in the same transactions; leased ones finish. A split still running checks the batch state before each 10k-row chunk; once cancelled it stops, sets total to the rows already inserted, and repeats the cancel on queued tasks once, catching a chunk that landed during the cancel, so the batch still adds up to total
- **Autoscaler:** sets the worker count to finish the queued core-seconds within 5 min, plus the current rate, between 40 and 160 workers; a new worker takes \~1 min to start

**Size:** 5k leases/s at peak from memory; 500 active tenants × a page of 1,000 task ids is 500k ids, tens of MB. Lease writes: 20 updates/s per shard × 4 shards, carrying the same 5k rows/s DD1 already wrote. Fast-lane waits: 1.5k single images/s × \~1 s × 10 polls/s ≈ 15k primary-key reads/s over 4 shards. With 3 tenants at equal weight and a full backlog each, each holds \~850 of the 2,560 cores within a few seconds, even if one ran alone on all of them before: freed slots go to the newcomers until they catch up, and a 0.4 s task frees its core quickly. Average load 1,160 × 0.4 ≈ 464 cores, so the fleet sits at \~40 workers off-peak

**When things fail:** dispatcher crashes → a standby takes over in seconds and rebuilds the queues from Postgres (state = queued); running tasks finish straight to Postgres, and tasks it leased but never handed out are requeued by the sweeper after 60 s. Workers can fall back to SKIP LOCKED leasing from DD1 if both dispatchers are down, losing fairness, not progress

**Trade-off:** I chose a dispatcher with per-tenant queues over fair-sequence stamps in Postgres because fairness by real CPU cost needs a live global view. Stamps need no new service but must guess cost before the probe; I'd use them if fairness by task count were enough, and shard dispatchers by tenant past \~50k leases/s.

**In the interview:** "One tenant's backfill could hold the whole fleet for nearly an hour, so I add a dispatcher that keeps a queue per tenant in memory. Tasks average 0.4 seconds, so fairness is just picking the next task well. Each free slot goes to the tenant with the fewest cores in use divided by weight. Leases are still written to Postgres only where state is queued, so a cancelled task is skipped. Single images go to a fast lane served first but capped at 30% of slots. I chose a dispatcher over fair-sequence stamps in Postgres because fairness by real CPU cost needs a live global view; stamps would do if task count were enough. If the dispatcher crashes, a standby rebuilds from Postgres, and workers can fall back to SKIP LOCKED, losing fairness, not progress. Here I'd do the math: 20 batches of 1M is 8M core-seconds, about 50 minutes of 2,560 cores; with 3 equal tenants, each gets about 850 cores within seconds."
