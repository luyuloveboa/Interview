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
- POST /images {input key, pipeline, wait_s ≤ 10, idempotency_key} → {output_url} or {batch_id} (a batch of one, in the fast lane)
- GET /batches/{batch_id} → state, total, done, failed
- GET /batches/{batch_id}/results?state=failed&cursor= → per item: input, pipeline, status, output url or error code
- POST /batches/{batch_id}:cancel

### Entities

- **tenant settings** (config, not a table): tenant_id, weight, quotas (queued tasks, single-image rate)
- **batch** (Postgres, sharded by batch_id): batch_id = hash(tenant_id, idempotency_key), tenant_id, pipelines (validated and normalized), manifest uri, split offset, lease_until (for the split), total, webhook url, finished_at, webhook_pending (next retry time; null once sent or given up), state (splitting / running / done / partially_failed / failed / cancelled), lane (fast / batch)
- **task** (sharded by hash(batch_id, item_index / 10k), so a big batch spreads over every shard): (batch_id, item_index, pipeline_index) PK, input key, state (queued / leased / done / failed / cancelled), attempt, lease_until, crash_count, mem_estimate (set only when the cgroup kills a task, so the retry doubles it), error code, output key
- **batch_progress** (on the same shard as the chunk's tasks): (batch_id, chunk = item_index / 10k, slot = item_index mod 16) → done, failed counters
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

**Why start here:** the simplest design that covers the core flows; then fix the problems one by one

**Problems:**

1. One worker per batch: 1M images × 0.4 core-s / 16 cores ≈ 7 h; a crash restarts it from zero and writes outputs again under new names; no progress until it ends; the same image and pipeline are recomputed every time
2. All threads share one process: one decompression bomb (a 50 KB PNG that declares 100k × 100k pixels, 40 GB decoded) or a few huge images OOM-kill the process and every image in flight
3. FIFO: one tenant's backlog makes everyone wait, single-image calls included

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Tasks, leases and content-addressed outputs

![Step 1 · DD1 Tasks, leases and content-addressed outputs](diagrams/step-1.png)

#### DD1 · A crash costs one task, a retry writes the same object

**Problem:** a whole batch on one machine is slow, all-or-nothing on a crash, and a retry writes duplicate outputs and gives no progress

**Changed:** one task row per (image, pipeline), leased by any worker; content-addressed output keys; 16 progress rows per 10k-item chunk; a sweeper loop in the API servers

- **Submit and split:** the API validates pipelines against the op schema (a typo fails once, not 1M times) and checks inputs are under in/{tenant_id}/; batch_id = hash(tenant, idempotency_key), so a retried submit hits the same row. A worker claims the split under a lease (the batch's lease_until) and inserts task rows in 10k chunks with ON CONFLICT DO NOTHING from the saved offset, so a crashed split resumes without duplicates; then it sets total and moves the batch to running
- **Lease:** UPDATE … SET state = leased, attempt = attempt + 1, lease_until = now + 60 s on up to 8 queued tasks picked with FOR UPDATE SKIP LOCKED, shards in round robin; renewed every 20 s
- **Content-addressed output:** the worker reads the input only under in/{task's tenant}/ (else forbidden), hashes it and HEADs out/{tenant}/{input hash}/{pipeline_hash}. A hit decodes nothing (a hit older than a day is copied onto itself to restart its 30-day expiry); else it runs the pipeline and PUTs to that key, atomically. pipeline_hash includes the engine version, so a rolling upgrade never mixes outputs; the cache is per tenant
- **Finish once:** one transaction sets the task done with its output key WHERE attempt matches and state = leased, and increments one of its chunk's 16 progress rows (same shard). A worker whose lease was taken over matches 0 rows; its late PUT rewrote the same key
- **Errors and the end:** input errors (corrupt, unsupported, forbidden) fail at once with a code; transient errors retry up to 5 times; a task whose lease expires 3 times fails as worker_lost. Every 5 s the sweeper (the API server holding a Postgres advisory lock on shard 0; it then scans every shard) requeues expired leases and finalizes a batch whose progress rows add up to total: results file, final state and webhook_pending in one transaction, then the webhook, retried with backoff for up to 24 h, then given up (at least once; clients dedupe by batch_id, and GET /batches still has the result)

**Size:** peak 5k finishes/s; 4 row writes per task (insert, lease, finish, progress) ≈ 20k/s, \~5k/s per shard. 100M rows/day kept 7 days × 200 B ≈ 140 GB. Object store at peak: 5k × 2 MB ≈ 10 GB/s read, \~2.5 GB/s written; outputs 50 TB/day × 30 days ≈ 1.5 PB. A 1M batch on the full fleet: 400k core-s / 2,560 cores ≈ 2.6 min, 6.4k tasks/s; tasks run roughly in chunk order, so only \~4 chunks (one per shard) are active at once, \~1.6k finishes/s each, too hot for one row; over 16 rows that is \~100 updates/s each

**When things fail:** a worker dies → its leases expire in 60 s and the tasks rerun elsewhere, writing the same keys; a shard is down → only its tasks pause (shard 0 also holds the sweeper's lock, so requeues and finalizing wait for it); the sweeper's server dies → another takes the lock, and finalizing is only delayed

**Trade-off:** I chose task rows in Postgres with SKIP LOCKED over a message queue because state, progress, cancel and leases live in one store we need anyway. A queue carries more throughput, but status would still need a database; I'd move dispatch to a queue past \~50k tasks/s.

**In the interview:** "A batch becomes one task row per image and pipeline. Workers lease up to 8 rows with SKIP LOCKED and an attempt number. The output key is the tenant, a hash of the input and a hash of the pipeline and engine version, so a retry rewrites the same object and a repeat is a cache hit that decodes nothing. Finishing is one transaction that sets the task done only if the attempt still matches and bumps one of 16 counters for its chunk, so no row gets hot, and a worker whose lease was taken over matches zero rows. A task that kills its worker 3 times fails as worker_lost. I chose Postgres rows over a message queue because state, progress and leases live in one store; I'd move dispatch to a queue past 50k tasks a second. Here I'd do the math: a 1M batch is 400k core-seconds over 2,560 cores, about 2.6 minutes; 5k finishes a second at 4 row writes each is 20k a second, about 5k per shard."

### Step 2 · DD2 Memory limits: probe first, sandbox every task

![Step 2 · DD2 Memory limits: probe first, sandbox every task](diagrams/step-2.png)

#### DD2 · A bomb or a huge image fails alone, the worker never OOMs

**Problem:** a thread pool admits work by thread count, but tasks differ 1,000× in memory; a file's size says nothing about its decoded size, and one OOM kills every task in the process

**Changed:** inside the worker: a header probe before decoding, admission against a memory budget, and a sandboxed child process per task with a hard limit

- **Probe:** a small bounds-checked parser reads only the header (width, height, channels, bit depth, frames), then walks the pipeline on dimensions alone. Estimate = largest (input + output) of any step × bytes per pixel × that op's buffer factor (a float blur is 4×) × frames. Above 100 MP per frame or 4 GB in total the task fails as input_too_large without decoding a pixel; a decompression bomb dies here
- **Admission:** each worker has a 48 GB task budget and a weighted semaphore in bytes: a task starts only when its memory limit (1.5× the estimate) fits, in lease order, so big tasks aren't starved; a worker leases only while it has free budget
- **Sandboxed child:** each task runs in a fresh child forked from a clean parent with the decoders pre-loaded, up to 16 at once, one per core. The child gets its own cgroup with a memory limit of 1.5× the estimate, a CPU-time limit proportional to the pixels and a wall-clock limit (2× the CPU limit); no network, pipes only, a syscall filter, and it exits after one task, so a hacked decoder never sees another tenant. A time-limit kill fails the task as timeout through DD1's attempt-checked finish; a segfault fails it as decoder_crashed

**Size:** typical task 12 MP × 4 B × 2 buffers ≈ 100 MB, a 150 MB limit; 16 at once ≈ 2.4 GB of 48 GB. The largest task (4 GB, a 6 GB limit) fits 8 per worker. A probe (\~4 KB read) and a fork take \~1 ms each, small next to a 0.4 core-s task. The bomb above declares 10^10 pixels, 100× over the cap

**When things fail:** a header that lies → the decoder, told the probed dimensions, or the cgroup kills only that process, and the worker keeps its other 15 tasks; the task is retried once with the estimate doubled (under the 4 GB cap), then fails as exceeded_memory; a decoder exploit → contained by the sandbox; a task that spins or stalls → the CPU-time or wall-clock limit kills it as timeout

**Trade-off:** I chose a header probe, a size cap and a process per task over a tiled streaming engine because it bounds memory with ordinary decoders and keeps small images fast. Streaming handles any size, but not every op streams and it is slower on small images; I'd add it as a separate lane if customers need gigapixel scans.

**In the interview:** "File size says nothing about decoded size, so I probe before decoding. A small bounds-checked parser reads only the header and estimates peak memory from dimensions. Anything over 100 megapixels or 4 GB fails as input_too_large without decoding a pixel. The rest is admitted against a 48 GB per-worker budget. Each task runs in a fresh forked child with its own cgroup, a memory limit of 1.5 times the estimate, CPU and wall-clock limits, no network and a syscall filter. I chose this over a tiled streaming engine because it bounds memory with ordinary decoders and keeps small images fast; I'd add streaming as a separate lane for gigapixel scans. A header that lies is killed by the cgroup, retried once with double the estimate, then fails as exceeded_memory. Here I'd do the math: 12 MP at 4 bytes and 2 buffers is about 100 MB, a 150 MB limit, so 16 tasks reserve 2.4 GB of 48; the bomb declares 10 to the 10 pixels, 100 times the cap."

### Step 3 · DD3 Per-tenant fairness and a fast lane

![Step 3 · DD3 Per-tenant fairness and a fast lane](diagrams/step-3.png)

#### DD3 · Everyone gets their share within seconds

**Problem:** SKIP LOCKED hands out tasks in queue order; one tenant's backfill of 20 batches × 1M images is \~8M core-s, \~50 min of the whole fleet, and every other tenant and every single-image call waits behind it

**Changed:** a dispatcher with a queue per tenant in memory gives each free slot to the tenant furthest below its weighted CPU share; a capped fast lane for single images; quotas at submit

- **Dispatcher:** an average task is 0.4 s, so the fleet re-shares within seconds just by choosing the next task well; nothing is preempted. It loads each active tenant's queued tasks in pages of 1,000, a tenant's batches in round robin. Workers long-poll with free slots (a slot counts as free only while the byte budget has room) and the task ids they finished since the last poll, and get up to 8 tasks. Each slot goes to the tenant with the fewest (cores in use now ÷ weight), counted from dispatch to the reported finish, or to lease expiry if the worker died. No history is kept, so an idle fleet runs one tenant at 100%
- **Leases:** the dispatcher writes leases to Postgres (attempt + 1, lease_until) in one multi-row update per shard every 50 ms, WHERE state = queued, and hands out only the rows it returns; finishing, the sweeper and the attempt check are unchanged from DD1
- **Fast lane:** the API pushes the committed task's id to the dispatcher (a lost push is caught by the next scan) and polls the row every 100 ms until done or wait_s. Served first, capped at 30% of slots while batch work is waiting; a per-tenant rate limit on POST /images keeps batch work out
- **Quotas, cancel and scaling:** batches up to 1M items, at most 20M queued tasks per tenant, else 429. Cancel: the API sets the batch cancelled and marks its queued tasks cancelled, the dispatcher drops them, the split stops at its next chunk, and once the split has stopped and nothing is leased the sweeper cancels any task added meanwhile and finalizes. The worker group's autoscaling policy sizes the fleet to finish the queued core-seconds within 5 min and to keep the fast lane under 25% of slots, between 40 and 160 workers

**Size:** 5k leases/s at peak from memory; 500 active tenants × 1,000 task ids is 500k ids, tens of MB. Fast-lane waits: 1.5k single images/s × \~1 s × 10 polls/s ≈ 15k primary-key reads/s over 4 shards. With 3 tenants at equal weight and a full backlog each, each holds \~850 of the 2,560 cores within a few seconds. Average load 1,160 × 0.4 ≈ 464 cores ≈ 30 workers, so off-peak the fleet sits at its 40-worker floor

**When things fail:** dispatcher crashes → a standby rebuilds the queues from Postgres (state = queued) in seconds; tasks leased but never handed out are requeued after 60 s. If both are down, workers fall back to DD1's SKIP LOCKED leasing, losing fairness, not progress

**Trade-off:** I chose a dispatcher with per-tenant queues over fair-sequence stamps in Postgres because fairness by real CPU cost needs a live global view. Stamps need no new service but must guess cost before the probe; I'd use them if fairness by task count were enough.

**In the interview:** "One tenant's backfill could hold the whole fleet for nearly an hour, so I add a dispatcher that keeps a queue per tenant in memory. Tasks average 0.4 seconds, so fairness is just picking the next task well. Each free slot goes to the tenant with the fewest cores in use divided by weight; workers report finished task ids on each poll. Leases are still written to Postgres only where state is queued. Single images get a fast lane, served first but capped at 30% of slots while batch work waits. I chose a dispatcher over fair-sequence stamps because fairness by real CPU cost needs a live global view; stamps would do if task count were enough. If the dispatcher crashes, a standby rebuilds from Postgres, and workers can fall back to SKIP LOCKED. Here I'd do the math: 20 batches of 1M is 8M core-seconds, about 50 minutes of 2,560 cores; with 3 equal tenants, each gets about 850 cores within seconds."
