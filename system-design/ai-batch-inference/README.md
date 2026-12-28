# Batch Inference API · system design, step by step

**Company tags:** `Anthropic`

Whiteboard (Claude artifact): https://claude.ai/artifact/49kLUJyVrcrACBM3zwxhvr · PDF: [ai-batch-inference.pdf](ai-batch-inference.pdf)

> Part 2 · Design: batches are split into durable shards that workers lease; they run on the online fleet's spare capacity at low priority, ordered by deadline, and every request's result is recorded and billed exactly once

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. Developers upload a JSONL file of up to 50k inference requests (each with a custom_id) and create a batch with a 24 h completion window, at \~50% of the online price
2. They can check a batch's status and counts (pending, succeeded, failed, expired, cancelled) and cancel it
3. When it ends, they download a results file and an errors file, one line per request, matched by custom_id; partial results are available early

Below the line: streaming results, per-request webhooks, priority tiers beyond 24 h, fine-tuned models (same path, DD2 of the LoRA design)

### Non-functional requirements

- **Deadline:** ≥ 99% of batches have every request in a final state within 24 h (the output file may follow minutes later); requests not done by then are marked expired and not charged
- **Don't hurt online traffic:** batch work must not move online p99 latency; it uses capacity online traffic isn't using
- **Durable, billed once:** no accepted request is lost, and none is charged twice, across any crash or retry
- **Cheap:** run at high utilization (big batches, shared prefixes) so a \~50% price still has margin
- **Scale (assumed):** \~20M batch requests/day across \~100k batches; \~2k input + \~500 output tokens each → \~40B input and \~10B output tokens/day ≈ \~115k output tokens/s on average

### API

**Core**

- POST /files {purpose: batch} → file_id (JSONL: {custom_id, method, url, body} per line, ≤ 50k lines, ≤ 500 MB)
- POST /batches {input_file_id, endpoint, completion_window: 24h, metadata} + Idempotency-Key ((tenant, key) → batch_id is stored, so a retry returns the same batch) → batch_id
- GET /batches/{id} → status (validating / in_progress / finalizing / completed / expired / cancelling / cancelled / failed), counts, output_file_id, error_file_id (provisional ids for partial results while in progress)
- POST /batches/{id}/cancel (409 while validating)
- GET /files/{id}/content → JSONL results {custom_id, response | error}

**Below the line**

- webhooks on completion, GET /batches?status=…

Auth: tenant API keys; files and batches belong to one tenant

### Entities

**Core**

- **batch**: batch_id, tenant_id, input file, model version (pinned when the file, which names one model, is validated; a rollout keeps the old version serving until its batches end, ≤ 24 h), deadline (created_at + 24 h), status, updated_at, request total, counts (pending, succeeded, failed, expired, cancelled; while in progress GET sums the shards' succeeded / failed counters and pending = total minus both; the finalizer writes the final counts), output and error file ids
- **request**: (batch_id, custom_id) → shard, status (pending → succeeded / failed / expired / cancelled; the in-flight state is the shard's lease), attempts, result chunk, tokens billed (set once, in the commit that moves it to succeeded, DD4)

**Used by the deep dives**

- **shard** (DD1): PK batch_id, SK shard_id; LSI (batch_id, status); claim index GSI (status, deadline), so workers claim earliest deadline first (DD1, DD3); up to \~1k requests of one batch, the unit a worker leases; status (open / leased / done / cancelled / expired), deadline, lease (worker, epoch, expires_at), result chunks written, succeeded / failed counters

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · submit:** the Batch API stores the file in S3 and a batch row in Postgres

**Core 2 + 3 · run:** a Batch service picks up new batches, reads the file line by line, sends each request to the online inference path at a fixed rate, appends each answer to a results file, and marks the batch done

**Why start here:** the shortest path that covers the core flows; make it clear first, then fix problems one at a time

**Problems:**

1. One process walks a 50k-line file: a crash loses its place, and restarting re-runs (and re-bills) requests already done
2. A fixed rate either competes with online traffic (hurting its latency) or leaves GPUs idle at night
3. First come, first served: a few huge batches can push others past their 24 h deadline, and nothing reacts when the fleet is short
4. Retries and crashes make it unclear which requests succeeded, and billing can count a request twice

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Durable shards, leased by workers

![Step 1 · DD1 Durable shards, leased by workers](diagrams/step-1.png)

#### DD1 · A crash costs one shard

**Problem:** one process per batch loses its place on a crash and re-runs work

**Changed:** batches, requests and shards all move to DynamoDB (Postgres dropped); a batch is split into shards; stateless Batch workers claim shards under a lease

- Validate, then split (async): check every line and the tenant's token cap, reject a bad file with line numbers, then write request rows and shards of up to \~1k requests (most batches fit one shard); keys are fixed and rows are written only if absent, so the split can be re-run, and the batch turns in_progress only after its last shard is written
- Claim: workers Query a GSI on (status, deadline) for open shards (or leased ones whose lease expired) and take one with a conditional write (epoch + 1, \~2 min lease, renewed); a worker that loses the race tries the next
- Commit: every \~100 requests the worker writes an immutable chunk to S3, then one transaction per \~30 requests: shard epoch still mine (+ its counters), each request → succeeded / failed pointing at the chunk, with its tokens billed (DD4). A lost lease can't commit
- Retries: timeouts and 5xx up to \~5 attempts (preemption doesn't count)
- Size: \~20M requests/day ≈ 230/s, \~100k shards/day, so only a few claims per second; request rows (\~200 B) ≈ 4 GB/day, kept 30 days

**When things fail:** a worker dies → its lease expires, the next claim picks the shard up and redoes only unfinished requests (≤ \~100 of re-work, never a double charge)

**Trade-off:** I chose claiming straight from DynamoDB: at a few claims per second one conditional write is the whole protocol, and the shard row is the only state. A queue (SQS) in front is better at thousands of claims/s with many pollers; I'd add one if claim contention or a hot index partition shows up.

**In the interview:** "I split each batch into shards of up to about 1k requests in DynamoDB, and stateless workers claim them. A worker queries the status and deadline index for open shards, or expired leases, and takes one with a conditional write that bumps the epoch and sets a 2 minute lease. Every 100 requests it writes an immutable chunk to S3, then commits in transactions that check the epoch is still its own and write each request's status and tokens billed, so a worker that lost its lease can't commit. If a worker dies, the next claim redoes only unfinished requests, at most about 100, never charged twice. I chose claiming straight from DynamoDB over SQS because at a few claims a second one conditional write is the whole protocol; I'd add a queue at thousands of claims a second. Here I'd do the math: 20M requests a day is about 230 a second and about 100k shards a day, so a few claims a second."

### Step 2 · DD2 Spare capacity without hurting online

![Step 2 · DD2 Spare capacity without hurting online](diagrams/step-2.png)

#### DD2 · Fill the gaps, yield instantly

**Problem:** a fixed request rate either slows online traffic or wastes idle GPUs

**Changed:** batch requests run on the same inference fleet at low priority; each worker adapts its own concurrency

- Two classes in the engine: each replica's continuous-batching scheduler admits online requests first and fills spare slots with batch requests, capped at \~50% of the KV cache and by a per-step batch token budget that keeps online time per output token and time to first token at their SLO (batch prefill is chunked). When online load rises, batch sequences are preempted at once (KV evicted, recomputed later); when batch slots are full the replica answers 429
- Same safety checks: workers enter the fleet through its normal front door, so prompts are moderated before a GPU sees them and outputs before they are stored, as in [LLM Inference Serving](../llm-inference-serving/README.md); a filtered request ends as failed, with no retry and no charge, and shows content_filtered in the errors file
- AIMD per worker: +1 in-flight batch request every few seconds of success, halve on a 429 or rising queue depth (as in TCP), so batch traffic grows at night and shrinks at peak with no central controller
- Size: \~115k output + \~460k prefill tokens/s on average. A 70B-class 8-GPU replica at large batch does \~10k output and \~25k prefill tokens/s, so \~30 replicas (prefill + decode share replicas), fewer with prefix reuse: a small slice of the idle half of an online fleet of a few hundred replicas

**When things fail:** an online burst → batch sequences are preempted instantly and workers back off within seconds; a misbehaving worker can only fill the batch budget, since the engine admits online first and caps batch tokens per step

**Trade-off:** I chose engine priority + per-worker AIMD: the engine already knows its spare capacity, and backoff needs no extra service. A central Capacity controller handing out a batch budget is better when many batch products must split capacity by policy; I'd add one if workers' backoff oscillates or starves one product.

**In the interview:** "Batch runs on the online fleet at low priority. Each replica's scheduler admits online requests first and fills spare slots with batch work, capped at about 50% of the KV cache and by a per-step batch token budget, so online token latency stays at its SLO; when online load rises, batch sequences are preempted at once, and a full replica answers 429. Workers run AIMD: add one in-flight request every few seconds of success, halve on a 429 or rising queue depth, so batch grows at night and shrinks at peak. A misbehaving worker can only fill that budget. Batch goes through the same moderation as online, and a filtered request lands in the errors file. I chose engine priority plus AIMD over a central capacity controller because the engine already knows its spare capacity; I'd add one if many batch products must split capacity by policy. Here I'd do the math: about 115k output and 460k prefill tokens a second, at about 10k and 25k per 8 GPU replica, is about 30 replicas, a small slice of the idle half of a few hundred."

### Step 3 · DD3 Meet every 24 h deadline

![Step 3 · DD3 Meet every 24 h deadline](diagrams/step-3.png)

#### DD3 · Deadline-aware, prefix-aware

**Problem:** with shared, fluctuating capacity, a big batch or a busy day can miss the 24 h deadline

**Changed:** workers claim shards earliest-deadline-first from the claim GSI; a backlog-due alert and autoscale rule adds capacity hours ahead

- Order: the claim Query returns open shards sorted by deadline (with equal 24 h windows, oldest batch first); a worker picks at random among the first \~20 to avoid racing. A batch is at most 50k requests (≤ \~50 shards), so one batch can't take every worker, and older batches always go first
- Backlog due: a metric of estimated tokens due in the next \~6 h (deadline minus a \~30 min finalization margin) vs recent batch throughput; when it projects a miss, an autoscale rule adds reserved batch replicas and an alert pages
- Prefix grouping: requests sharing a long prefix are in the same shard; workers pass the prefix hash to the front door, which routes them to one replica, so its KV cache is computed once and reused
- Expiry: the \~5 min sweep (DD4) finds batches past their 24 h deadline and runs the expiry path: unfinished requests become expired, not charged

**When things fail:** the fleet is short for hours → the alert fires and replicas are added; if still short, the oldest deadlines are met first and the rest expire uncharged

**Trade-off:** I chose plain earliest-deadline-first on the claim index: with equal 24 h windows it meets every deadline whenever capacity suffices, and it's one sort key. A least-slack scheduler with per-batch work estimates is better with mixed windows (1 h and 24 h tiers) or very uneven batches; I'd build it when we add tiers.

**If there's time:** a work-conserving per-tenant share of leased shards, if one tenant's many batches start delaying others.

**In the interview:** "Workers claim earliest deadline first from the same claim index, so there's no separate scheduler. A worker picks randomly among the first 20 open shards to avoid racing; a batch is at most about 50 shards, so it can't take every worker. Requests sharing a long prefix go in one shard and route by prefix hash to one replica, so the KV cache is computed once. I chose plain earliest deadline first over a least-slack scheduler because with equal 24 hour windows it meets every deadline whenever capacity suffices; I'd build least slack when we add 1 hour tiers. If the fleet is short for hours, an alert pages and autoscaling adds reserved replicas; if still short, the oldest deadlines finish first and the rest expire uncharged. Here I'd do the math: 6 hours at the 115k output tokens a second average is about 2.5B tokens; if more is due in the next 6 hours than recent throughput delivers, autoscaling adds replicas hours before a deadline slips."

### Step 4 · DD4 Results and billing, exactly once

![Step 4 · DD4 Results and billing, exactly once](diagrams/step-4.png)

#### DD4 · Every request counted once

**Problem:** retries and crashes must not lose a result or bill a request twice, and output files of up to 50k lines must be assembled reliably

**Changed:** results and billing are committed once per request (DD1); a finalizer builds the output from the chunks

- Exactly once: a request is charged only in the transaction that checks the shard lease and moves it to succeeded with its tokens billed, so it is charged once; failed, expired and cancelled requests are not charged
- Output: the finalizer streams the request rows, reads each line from its chunk, and writes results.jsonl and errors.jsonl by S3 multipart upload (seconds for 50k); partial results are built the same way on GET of a provisional file id, from the rows that have succeeded so far
- Completion: after a shard closes (done, cancelled or expired), the worker queries its batch's shards (same partition key batch_id) via the (batch_id, status) LSI, strongly consistent; if no shard is open or leased, it moves the batch from in_progress or cancelling to finalizing with a conditional write, so the finalizer runs once, and never on a half-split batch. A sweep every \~5 min covers crashes: it re-checks in_progress batches, starts expiry for those past their deadline, and re-runs the step for any batch stuck in validating, finalizing or cancelling for over 10 min. Running it twice is safe: the same rows give the same output files, and the final status write is conditional
- Cancel (409 while validating, so never mid-split) and expiry: close every shard and bump its epoch (late commits fail), then finalize as usual; the finalizer first marks any row still pending cancelled or expired, like its shard (uncharged), so a crash in between leaves none behind
- Retention: files, chunks and request rows 30 days; succeeded rows' tokens billed rolled up per batch at finalize and exported for finance as an upsert keyed by batch_id, so a re-run sends the same record

**When things fail:** the finalizer dies → the sweep finds the batch still in finalizing and rebuilds the files from the chunks; nothing is recomputed

**Trade-off:** I chose a consistent query of the shard index over an unfinished-shard counter: no extra state to keep in sync, and it runs once per shard (\~100k/day). A counter decremented in the commit transaction is better for batches with tens of thousands of shards; I'd switch if completion queries became costly.

**In the interview:** "A request is charged only in the transaction that checks the shard lease and moves it to succeeded with its tokens billed, so it's charged exactly once; failed, expired and cancelled ones aren't. When a shard closes, the worker does a strongly consistent query of its batch's shards; if none is open or leased, a conditional write moves the batch from in_progress or cancelling to finalizing, so one finalizer starts. A 5 minute sweep expires batches at 24 hours and re-runs any stuck in validating, finalizing or cancelling after a crash. The finalizer builds the results and errors files from the S3 chunks by multipart upload, so a re-run writes the same files. Cancel and expiry bump the shard epoch, so late commits fail. I chose that query over an unfinished-shard counter because there's no extra state to sync; I'd switch for batches of tens of thousands of shards. Here I'd do the math: 100k shards a day is 100k completion queries a day, about one a second."
