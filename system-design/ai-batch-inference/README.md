# Batch Inference API · system design, step by step

Whiteboard (Claude artifact): https://claude.ai/artifact/UM46cswSY8SFjWoER5srHm · PDF: [ai-batch-inference.pdf](ai-batch-inference.pdf)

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
- POST /batches/{id}/cancel
- GET /files/{id}/content → JSONL results {custom_id, response | error}

**Below the line**

- webhooks on completion, GET /batches?status=…

Auth: tenant API keys; files and batches belong to one tenant

### Entities

**Core**

- **batch**: batch_id, tenant_id, input file, model, deadline (created_at + 24 h), status, counts (pending, succeeded, failed, expired, cancelled), output and error file ids
- **request**: (batch_id, custom_id) → shard, status (pending → running (epoch) → succeeded / failed / expired / cancelled), attempts, result chunk, tokens billed

**Used by the deep dives**

- **shard** (DD1): up to \~1k requests of one batch, the unit a worker leases; lease (worker, epoch, expires_at), result chunks written, slack (DD3)
- **capacity budget** (DD2): per model and region, the batch tokens/s the fleet can take right now
- **dispatch order** (DD3): batches ranked by deadline slack
- **ledger entry** (DD4): (batch_id, custom_id) → tokens charged, written once

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · submit:** the Batch API stores the file in S3 and a batch row in Postgres

**Core 2 + 3 · run:** a Batch service picks up new batches, reads the file line by line, sends each request to the online inference path at a fixed rate, appends each answer to a results file, and marks the batch done

**Why start here:** the shortest path that meets the core requirements; make it clear first, then fix problems one at a time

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

**Changed:** a batch is split into shards tracked in DynamoDB; stateless Batch workers lease shards

- Validate, then split (an async job while the batch is validating): check every line (schema, model, token estimate), reject a bad file with line numbers, check the tenant's cap on enqueued tokens, then write request rows and shards of up to \~1k requests; a small releaser sweeps for new shards and shards whose lease expired and enqueues them (DD3 replaces it with the scheduler) (most batches are small, \~200 requests on average, so one shard). Requests sharing a long prefix are put in the same shard (DD3)
- A worker leases a shard (epoch + 1, \~2 min, renewed) and moves each request pending → running (epoch), calls the model, and keeps the outputs in memory
- Every \~100 requests it writes an immutable chunk object to S3 (shard/epoch/seq) holding those outputs, then commits them: per group of \~30 requests, one TransactWriteItems with a conditional update of the shard item (its epoch must still be the worker's; it also adds to the shard's succeeded and failed counters), each request running → succeeded (or failed) pointing at the chunk, and its ledger entry (DD4). Output is durable before the status says so, and a lost lease can't commit
- A resumed shard redoes only requests not yet succeeded or failed, so a crash costs at most \~100 requests of re-work, never billed twice
- Retries: timeouts and 5xx up to \~5 attempts; preemption (DD2) doesn't count as an attempt, only the 24 h expiry limits it; client errors (bad prompt, context too long) are final. A request failing the same way on several replicas is marked failed as a poison request
- Size: \~20M requests/day ≈ 230/s, \~100k shards/day; DynamoDB takes this easily. Request rows (\~200 B) ≈ 4 GB a day, kept 30 days

**Why shards of \~1k:** small enough that a lost shard is cheap to redo and work spreads over many workers; large enough that per-shard overhead stays small

**When things fail:** a worker dies → its lease expires and the shard is released again; another worker resumes from the request rows

### Step 2 · DD2 Spare capacity without hurting online

![Step 2 · DD2 Spare capacity without hurting online](diagrams/step-2.png)

#### DD2 · Fill the gaps, yield instantly

**Problem:** a fixed request rate either slows online traffic or wastes idle GPUs

**Changed:** batch requests run on the same inference fleet at low priority; a Capacity controller sets how much batch work the fleet can take

- Two classes in the engine: each replica's continuous-batching scheduler admits online requests first and fills spare batch slots and KV-cache space with batch requests, capped at \~50% of the KV cache. When online load rises, batch sequences are preempted at once (KV evicted, recomputed later) and go back to their shard; an SLO guardrail shrinks the cap if online p99 drifts
- Capacity controller: every \~10 s, per model and region, it reads fleet load (tokens/s in flight, KV-cache use, online queueing) and publishes a batch budget = target utilization (\~85%) − online load. The budget gates how many shards are released to the queue and how fast workers dispatch, so batch traffic rises at night and shrinks at peak
- Throughput: batch requests have no latency target, so they run at large batch sizes; a replica at full batch produces several times the tokens/s it does under latency limits
- Size: \~115k output tokens/s plus \~460k input tokens/s of prefill on average. A 70B-class 8-GPU replica at large batch does \~10k output and \~25k prefill tokens/s (more with fp8 and shared prefixes), so this is \~15–30 replicas' worth, a small slice of the idle half of an online fleet of a few hundred replicas (fleets run \~40–60% busy, sized for peak); DD3 adds dedicated capacity when it isn't enough

**Why share the fleet, not a separate one:** GPUs are bought for the online peak and sit half idle otherwise; batch revenue on them is nearly free, which is what pays for the 50% price

**When things fail:** the controller is down → the queue keeps gating dispatch at the last budget for \~1 min, then fall back to a small safe rate; preemption still protects online latency

### Step 3 · DD3 Meet every 24 h deadline

![Step 3 · DD3 Meet every 24 h deadline](diagrams/step-3.png)

#### DD3 · Deadline-aware, prefix-aware

**Problem:** with shared, fluctuating capacity, a big batch submitted late or a busy day can miss the 24 h deadline

**Added:** a Deadline scheduler that orders shards by slack and asks for more capacity when the forecast says a batch will be late

- Shards stay in DynamoDB until released. For each batch: remaining work (estimated tokens) and time left; slack = time left − remaining work ÷ the share of capacity it can expect. Every \~30 s the scheduler releases the least-slack shards into SQS: each batch row (not each shard) carries its latest start time (deadline − remaining work ÷ expected share) rounded to a 5-minute bucket, indexed by a GSI keyed by (bucket, hash shard) so no partition is hot; it doesn't move with the clock and is rewritten only when the bucket changes; the earliest bucket is the least slack, and its batches' unreleased shards go first, keeping only a few minutes of work queued within the capacity budget, so the order is enforced at release; a per-tenant fair share applies among batches with lots of slack
- Forecast: every \~5 min the scheduler publishes the remaining work due in the next hours next to the queue, where the Capacity controller reads it; the scheduler targets the deadline minus a finalization margin (\~30 min); the controller compares it with its capacity forecast (the online daily curve) and, if it falls short, requests reserved batch replicas (scale up, or borrow from a lower-priority pool) hours ahead, not at the deadline
- Prefix grouping: requests sharing a long prefix (system prompt, few-shot examples, a document) were put in the same shard; workers route by prefix hash to the same replica, so its KV cache is computed once and reused (with prefixes much longer than the rest of each prompt, most prefill is saved)
- Shape grouping: very long-context requests are sent where KV space is free, so they don't fragment many replicas
- Expiry: at 24 h, unfinished requests become expired (not charged; details in DD4); the batch completes with what finished

**Why least slack, not FIFO:** FIFO lets one huge early batch push small later ones past their deadlines; slack protects every deadline as long as total capacity suffices

**When things fail:** the scheduler is down → a standby releases shards by earliest deadline; reserved capacity requests can wait a few minutes

### Step 4 · DD4 Results and billing, exactly once

![Step 4 · DD4 Results and billing, exactly once](diagrams/step-4.png)

#### DD4 · Every request counted once

**Problem:** retries and crashes must not lose a result or bill a request twice, and output files of up to 50k lines must be assembled reliably

**Changed:** results and billing are committed once per request (DD1); a finalizer builds the output from the chunks

- Exactly once: a request leaves running for succeeded only in the transaction that checks the shard lease and writes its ledger entry, so it is charged exactly once, at the batch price, for the attempt that committed; failed, expired and cancelled requests are not charged. Output lines from attempts that never committed stay in their chunks but are never used
- Output: the finalizer streams through the batch's request rows, reads each request's line from the chunk its row points to, and writes results.jsonl and errors.jsonl through S3 multipart upload in ≥ 5 MB parts. A 50k-request batch (\~150 MB) takes seconds. Before that, partial results are served the same way from the requests done so far, under the provisional file ids in GET /batches/{id}
- Completion: the batch row keeps a count of unfinished shards, decremented in the same transaction that moves the shard to done (conditional on it not being done yet, whether by its last commit, cancel or expiry), so it happens exactly once and the batch row is touched once per shard, not per commit; at zero the batch moves to finalizing. Shards are found per batch through a (batch_id, status) index
- Counts: the per-shard counters (updated in the commit transaction) are summed for GET /batches, so the batch row isn't a hot item
- Cancel: the batch goes to cancelling; release of its shards stops, each shard's epoch is bumped first, as at expiry, so late worker commits fail; then running and pending rows become cancelled (conditional on not already succeeded or failed), uncharged; only already-committed requests count, then the output is assembled as usual. Expiry at 24 h is a hard stop: each shard's epoch is bumped first, revoking its lease so a late worker commit fails the epoch check, then running and pending rows are marked expired and not charged, then the output is assembled, with expired
- Retention: input and output files, chunks and request rows are kept 30 days, then deleted; ledger entries are rolled up into per-batch billing totals when the batch completes and then exported to cold storage, where finance keeps them (per request, for disputes) for years

**Why bill from the request row, not from model calls:** model calls can happen twice (retries, preemption); the request row's single commit is the one fact that happens once

**When things fail:** finalization fails → it is retried from the chunks; nothing is recomputed
