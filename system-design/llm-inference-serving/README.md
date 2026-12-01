# LLM Inference Serving · system design, step by step

Whiteboard (Claude artifact): https://claude.ai/artifact/7WWao8SARGuSYiLbbLp2Sq · PDF: [llm-inference-serving.pdf](llm-inference-serving.pdf)

> Part 2 · Design: continuous batching on GPU replicas, a cache-aware router, admission control by priority

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; no interviewer list was given):

1. Users send a prompt to a chosen model and get the completion streamed back token by token
2. The platform serves many models (from small to \~70B parameters) to many tenants
3. A user can cancel a request; generation stops and its resources are freed
4. Prompts are moderated before they reach a GPU, and output is checked by a guard before it reaches the client

Below the line: fine-tuned adapters (LoRA), an offline batch API, multimodal input

### Non-functional requirements

- **Latency:** first token on screen (after the guard) \~0.6 s typical (2k prompt) and < 1.5 s p95 up to \~8k tokens; then ≥ 30 tokens/s per stream
- **Efficiency:** GPUs are the main cost, so keep them busy (high tokens/s per GPU) without breaking the latency targets
- **Availability:** 99.9%; a failed GPU node must not fail the requests running on it
- **Scale:** \~10k requests/s at peak; on average \~2k prompt and \~500 output tokens each, so \~5M output tokens/s

### API

**Core**

- POST /v1/completions {model, messages, max_tokens, temperature, stream: true, conversation_id?} → request_id; tokens stream back over SSE, ending with usage {prompt_tokens, output_tokens}
- Moderation: a prompt that fails → 400 content_filtered (nothing reaches a GPU); output that fails the guard → stream ends with event {finish_reason: content_filter}, unchecked tokens never shown
- POST /v1/completions/{id}/cancel (a closed stream cancels only after \~30 s without a reconnect, DD4)

**Below the line**

- POST /v1/batches (offline jobs, results within 24 h) · GET /v1/models

Auth: API key → tenant, checked at the gateway

### Entities

**Core**

- **request**: request_id, tenant_id, model, prompt tokens, max_tokens, sampling params, priority (interactive / batch, from the tenant's class), state (queued / prefill / decoding / done / cancelled), tokens emitted
- **model**: model_id, weights location, GPUs per replica, max context

**Used by the deep dives**

- **replica** (DD2): replica_id, model_id, node, free KV blocks, queue depth, running batch, cached prefix hashes, health
- **KV block** (DD1): fixed 16-token page of attention keys and values on the GPU; a request's KV cache is a list of blocks
- **tenant limits** (DD3): tokens per minute, concurrent requests, priority class
- **stream log** (DD4, Redis): request_id → prompt ref, sampling params, released token ids, replica, TTL \~1 h

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · stream a completion:** client → API gateway → Inference service, which runs the model on a GPU replica and streams each token back over SSE as it's generated

**Core 2 · many models:** each model has its own pool of replicas (a replica = the GPUs holding one copy of the weights, e.g. 8 GPUs for a 70B model)

**Core 3 · cancel:** the gateway tells the replica to stop when the client cancels or disconnects

**Core 4 · safety:** the Inference service checks the prompt with the Safety classifiers before any GPU work (\~30–50 ms), and holds generated tokens until the output guard passes them: the first \~10 with a fast classifier (an explicit exception, so first text appears sooner), then batches growing from \~20 toward 50 (\~20–30 ms each, checked while the next is generated). The gateway shows the first \~10 tokens over \~0.7 s, so the next 20-token batch arrives as they finish; generation's \~10% surplus over display then builds a small buffer, and text streams steadily at \~30 tokens/s. Classifier load: \~10k input checks/s plus \~200k output batches/s, batched on their own GPU pool (\~a few % of the fleet). If they're slow or down, fail closed: after \~2 s the stream ends with a retryable error, never releasing unchecked text. Budget for a 2k prompt: input check \~50 ms + prefill \~0.15 s + first 10 tokens \~0.33 s + guard \~30 ms ≈ 0.55–0.6 s to the first visible token

**Why start here:** the shortest path that meets the core requirements; make it clear first, then fix problems one at a time

**Problems:**

1. One request at a time leaves the GPU mostly idle: generating a token reads all the weights for one sequence
2. Picking any replica ignores load and wastes work that another replica has already done (shared prompt prefixes)
3. A traffic spike queues everything behind it and blows the time-to-first-token target for everyone
4. A GPU node failure kills every stream on it

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 GPU efficiency: continuous batching, paged KV cache

![Step 1 · DD1 GPU efficiency: continuous batching, paged KV cache](diagrams/step-1.png)

#### DD1 · Batch every step, page the KV cache

**Problem:** decoding is limited by memory bandwidth, not compute: each step reads \~140 GB of weights (70B, FP16) to produce one token per sequence, so one sequence at a time uses a few % of the GPU

**Changed:** the replica runs an inference engine (vLLM-style) with continuous batching and a paged KV cache

- Continuous batching: the scheduler re-forms the batch at every step. Finished sequences leave and waiting ones join right away, instead of waiting for the whole batch to end. Each step reads the weights once for the whole batch
- KV cache: \~320 KB per token for a 70B model with grouped-query attention (80 layers × 8 KV heads × 128 dims × 2 × 2 bytes). On an 8×H100 replica (640 GB): \~140 GB weights, \~400 GB KV ≈ 1.2M tokens
- Paging: KV is split into 16-token blocks allocated on demand, like virtual memory, so a sequence holds only what it has generated and nothing fragments
- Batch size is set by the latency target: ≥ 30 tokens/s per stream means a step every ≤ \~33 ms, which on TP8 allows \~250 running sequences → \~7.5k output tokens/s per replica; the spare KV holds the prefix cache (DD2)
- Chunked prefill: prompts are processed in chunks of up to \~512 tokens mixed into decode steps, so a step stays \~30 ms and decoding streams keep \~30 tokens/s. The first token of an 8k prompt is generated after ≈ 16 steps ≈ \~0.5 s; with the input check and the first \~10-token guard batch it's on screen at \~0.9 s, leaving \~0.5 s of the p95 budget for queueing. When prefill takes > \~40% of a pool's step time (long-prompt traffic, as in the 70B worst case below, which is sized with this split), the pool is split into prefill replicas that hand the KV cache to decode replicas
- Fleet, worst case if every request used a 70B model: decode \~170k concurrent streams (10k/s × \~17 s each) ÷ 250 ≈ 700 replicas; prefill 20M prompt tokens/s, \~half served from prefix cache → \~1.4 EFLOP/s ≈ 350 more → \~1k replicas (\~8k GPUs). Smaller models need far less
- When KV memory runs out, batch sequences are preempted first, then the newest interactive ones (blocks freed, recomputed later)

**Why not static batching:** a batch waits for its longest sequence; short replies would sit idle and new requests would wait

**When things fail:** a prompt longer than the model's context is rejected up front with 400

### Step 2 · DD2 Routing: least-loaded, prefix-cache aware

![Step 2 · DD2 Routing: least-loaded, prefix-cache aware](diagrams/step-2.png)

#### DD2 · Send each request to the right replica

**Problem:** \~1k replicas: random placement overloads some while others idle, and the same prompt prefix is prefilled again and again on different replicas

**Added:** Router per model; replicas report load and cached prefixes; prefix caching on replicas

- Each replica reports every \~100 ms: free KV blocks, waiting queue, running batch, and changes to its cached prefixes (each cached chain's hashes at depths of 4, 16, 64 and 256 blocks, as deltas); Routers keep this in memory (soft state, rebuilt from reports)
- Prefix caching: a replica keeps recent prompts' KV blocks keyed by a hash chain of 16-token blocks; a request starting with the same blocks skips their prefill. Hashes are salted with tenant_id, so one tenant's prompts can't speed up (and so be detected by) another's
- Prefill is \~80% of the compute of a 2k-in / 500-out request and sets the time to first token, so reuse matters: a chat's next turn re-sends the whole conversation
- Routing: the gateway consistent-hashes conversation_id (or a hash of the first messages) over the model's Routers, as listed in service discovery, so all turns reach the same Router, which sends the next turn to the replica that served the last one unless it's above \~1.25× the pool's average load; otherwise to the replica whose reported prefixes match the prompt longest, among the least loaded (power of two choices)
- Several Routers run behind the gateway; they may disagree slightly, which only costs a cache miss
- One Router pool per model; small models pack several replicas per node, large ones span 8 GPUs

**Why prefix-aware:** reusing a cached prefix cuts both GPU cost and time to first token

**When things fail:** a Router loses a replica's reports for \~1 s → it stops sending there; its running streams carry on

### Step 3 · DD3 Overload: admission control, priorities, autoscaling

![Step 3 · DD3 Overload: admission control, priorities, autoscaling](diagrams/step-3.png)

#### DD3 · Stay inside the latency targets under load

**Problem:** demand swings faster than GPUs can be added (loading 140 GB of weights takes minutes); without control, queues grow until every request misses its target

**Added:** admission in the Router, per-tenant limits, autoscaler; weights cached on local NVMe

- Per-tenant limits at the gateway: tokens per minute and concurrent requests (Redis token buckets), so one tenant can't take a model's capacity
- Priority classes come from the tenant's plan: interactive > batch (offline work). Each replica's engine keeps the only queue, ordered by class; Routers keep only soft state (in-flight streams are recoverable from the stream log, DD4) and admit from the replicas' reports
- Deadline-aware: the Router estimates a request's wait from the chosen replica's queue and recent throughput; if no replica can start an interactive request within its first-token budget (measured after the guard), it returns 429 with Retry-After at once instead of timing out later
- Batch work runs only on spare capacity and is preempted first, which keeps GPUs busy at night
- Autoscaling on KV usage and queue time (not CPU): keep \~20% headroom; new replicas load weights from local NVMe or a peer (\~1–2 min) before taking traffic

**Why reject early:** a fast 429 lets the client back off or retry; a request that waits 30 s and then times out wasted a slot and the user's time

**When things fail:** a whole model pool saturated → batch is shed first, then new interactive requests are rejected per tenant fairly. Headroom only protects admission; streams already running keep their KV and continue (except under KV exhaustion, where DD1's preemption applies; a replica failure is handled by resume, DD4)

### Step 4 · DD4 Failures and cancellation mid-stream

![Step 4 · DD4 Failures and cancellation mid-stream](diagrams/step-4.png)

#### DD4 · Survive a dead GPU node; free cancelled work

**Problem:** across \~8k GPUs a node fails a few times a day; every stream on it would die. A reconnecting client must get the rest of its answer, and abandoned requests must not keep burning GPU time

**Added:** Stream log (Redis, TTL \~1 h); resume on another replica; cancel with a grace period

- The Router records each request in the stream log (prompt ref, sampling params, replica) and appends each batch the guard releases (\~1 per second per stream): \~170k streams ≈ \~200k appends/s, \~30 MB/s at \~150 B each, pipelined per Router. Memory sets the size: 10k req/s × 1 h × \~3 KB ≈ 100 GB → \~14 Redis shards of \~12 GB (\~65% full, room for fragmentation and replica sync), each with a replica. A released batch goes to the gateway once its append is acked, or after \~50 ms anyway (the stream is then marked not resumable). On resume, a log shorter than the client's Last-Event-ID restarts the reply with a reset instead of continuing.
- Replica dies mid-stream → its \~250 streams are re-admitted at top priority, spread over several replicas: each re-sends the prompt plus the released token ids (ids, not text, so retokenizing can't change the context) with max_tokens reduced; tokens still waiting for the guard are regenerated, and generation continues. The client sees a pause, no repeated text; usage doesn't count the re-prefilled tokens again
- Gateway dies → the client reconnects with Last-Event-ID (token offset) to another gateway, which replays from the stream log
- Explicit cancel, or a guard failure → the replica drops the sequence at the next step and frees its KV blocks. When its gateway connection drops, the Router starts a \~30 s timer and cancels unless a gateway re-attaches through the stream log (which sets a reader lease), so a blip doesn't kill a reply
- Unhealthy GPUs (ECC or XID errors, slow steps) and deploys are drained: no new requests, running ones finish or move

**Why resume from released tokens:** re-running the prompt would produce different text than what's on screen

**When things fail:**

- A Router dies or is cut off → the gateway re-sends to another Router, which takes the stream by bumping its owner epoch in the log (appends check the epoch, so the old Router's are rejected and it cancels its sequence) and resumes as above; a replica also cancels a sequence on its own once its Router has been gone for the grace period
- Stream log shard lost → streams continue; only a resume in that window restarts the reply
