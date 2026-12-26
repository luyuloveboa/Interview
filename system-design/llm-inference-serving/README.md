# LLM Inference Serving · system design, step by step

**Company tags:** `Anthropic` `OpenAI`

Whiteboard (Claude artifact): https://claude.ai/artifact/L64C6bqSfNPnrkRBwYbHyD · PDF: [llm-inference-serving.pdf](llm-inference-serving.pdf)

> Part 2 · Design: continuous batching on GPU replicas, a router sticky by conversation, admission control by priority

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; no interviewer list was given):

1. Users send a prompt to a chosen model and get the completion streamed back token by token
2. The platform serves many models (from small to \~70B parameters) to many tenants
3. A user can cancel a request; generation stops and its resources are freed
4. Prompts are moderated before they reach a GPU, and output is checked by a guard before it reaches the client

Below the line: fine-tuned adapters (LoRA), an offline batch API, multimodal input

### Non-functional requirements

- **Latency:** first token on screen (after the guard), p95 by prompt length: ≤ 2k tokens < 0.7 s (typical \~0.6 s), ≤ 4k < 1.0 s, ≤ 8k < 1.5 s (8k prompts are a small share; their path needs \~0.9 s before queueing, leaving \~0.6 s for queueing); then ≥ 30 tokens/s per stream
- **Efficiency:** GPUs are the main cost, so keep them busy (high tokens/s per GPU) without breaking the latency targets
- **Availability:** 99.9%; a failed GPU node must not fail the requests running on it
- **Scale:** \~10k requests/s at peak; on average \~2k prompt and \~500 output tokens each, so \~5M output tokens/s

### API

**Core**

- POST /v1/completions {model, messages, max_tokens, temperature, stream: true, conversation_id?} → request_id; tokens stream back over SSE, ending with usage {prompt_tokens, output_tokens}
- Moderation: a prompt that fails → 400 content_filtered (nothing reaches a GPU); output that fails the guard → stream ends with event {finish_reason: content_filter}, unchecked tokens never shown
- POST /v1/completions/{id}/cancel (closing the stream also cancels)

**Below the line**

- POST /v1/batches (offline jobs, results within 24 h) · GET /v1/models

Auth: API key → tenant, checked at the gateway

### Entities

**Core**

- **request**: request_id, tenant_id, model, prompt tokens, max_tokens, sampling params, priority (interactive / batch, from the tenant's class), state (queued / prefill / decoding / done / cancelled), tokens emitted
- **model**: model_id, weights location, GPUs per replica, max context

**Used by the deep dives**

- **replica** (DD2): replica_id, model_id, node, free KV blocks, queue depth, running batch, health
- **tenant limits** (DD3): tokens per minute, concurrent requests, priority class

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · stream a completion:** client → API gateway → Inference service, which runs the model on a GPU replica and streams each token back over SSE as it's generated

**Core 2 · many models:** each model has its own pool of replicas (a replica = the GPUs holding one copy of the weights, e.g. 8 GPUs for a 70B model)

**Core 3 · cancel:** the gateway tells the replica to stop when the client cancels or disconnects

**Core 4 · safety:** the Inference service checks the prompt with the Safety classifiers before any GPU work (\~30–50 ms), and holds generated tokens until the output guard passes them: the first \~10 with a fast classifier, then batches growing from \~20 toward 50 (\~20–30 ms each, checked while the next is generated), so text streams steadily at \~30 tokens/s. Classifiers run on their own GPU pool (\~a few % of the fleet); if slow or down, fail closed: after \~2 s the stream ends with a retryable error. Budget for a 2k prompt: input check \~50 ms + prefill \~0.15 s + first 10 tokens \~0.33 s + guard \~30 ms ≈ 0.55–0.6 s to the first visible token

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

- Continuous batching: the batch is re-formed every step (finished sequences leave, waiting ones join), and each step reads the weights once for all of them
- Paged KV cache: \~320 KB per token (70B, grouped-query attention), split into 16-token blocks of attention keys and values, allocated on demand like virtual memory (a request's KV cache is a list of blocks), so nothing fragments; 8×H100 holds \~1.2M tokens of KV
- Batch size is set by latency: ≥ 30 tokens/s per stream means a step every ≤ \~33 ms → \~250 running sequences, \~7.5k output tokens/s per replica; spare KV holds the prefix cache (DD2)
- Chunked prefill: prompts go in chunks of \~800 tokens mixed into decode steps, so steps stay \~30 ms (\~25k prefill tok/s per replica); an 8k prompt's first token is on screen at \~0.9 s

**Size:** worst case all-70B: \~170k concurrent streams ÷ 250 ≈ 700 replicas for decode; prefill runs in the same steps: 20M prompt tok/s × \~140 GFLOP ≈ 2.8 EFLOP/s ÷ (25k tok/s × 140 GFLOP ≈ 3.5 PFLOP/s per replica) ≈ 800 replicas, so prefill sets the count. Running prefill \~55% busy, so first tokens don't queue, gives \~1.4k replicas (\~11k GPUs), each prefilling \~14k of its \~25k tok/s

**When things fail:** KV memory runs out → batch sequences are preempted first, then the newest interactive ones (priority classes, DD3), recomputed later

**Trade-off:** I chose continuous batching with chunked prefill on one replica type because it's what vLLM does out of the box, keeps steps \~30 ms and needs no KV transfer. Prefill/decode disaggregation also works and is better for long-prompt traffic (8k+ tokens); I'd switch if mixed steps couldn't stay ≤ \~33 ms (streams below 30 tokens/s) or 8k+ prompts became a large share of traffic.

**In the interview:** "Decoding is bound by memory bandwidth: each step reads 140 GB of weights. I run a vLLM-style engine with continuous batching: the batch is re-formed every step and reads the weights once. KV is paged in 16-token blocks on demand, so nothing fragments. I size the batch by latency: 30 tokens a second means a step every 33 ms, about 250 sequences per replica. Prompts prefill in 800-token chunks inside decode steps. If KV memory runs out, batch sequences are preempted first, then the newest interactive ones. I chose one replica type over prefill and decode disaggregation because it needs no KV transfer; I'd switch if mixed steps dropped streams below 30 tokens a second or long prompts became common. Here I'd do the math: 10k requests a second at 500 tokens and 30 a second is about 170k streams, over 250 is about 700 decode replicas; prefill shares those steps and needs about 800, run 55 percent busy for first-token headroom, so about 1.4k replicas, 11k GPUs."

### Step 2 · DD2 Routing: sticky by conversation, least-loaded fallback

![Step 2 · DD2 Routing: sticky by conversation, least-loaded fallback](diagrams/step-2.png)

#### DD2 · Send each request to the right replica

**Problem:** \~1.4k replicas: random placement overloads some while others idle, and a chat's growing prompt is prefilled again on a different replica every turn

**Added:** Router per model, which replaces Step 0's Inference service and takes over its input check and output guard (it holds each stream's released tokens and streams them to the gateway); replicas report load; prefix caching on replicas

- Prefix caching: a replica keeps recent prompts' KV blocks keyed by a hash chain of 16-token blocks (salted by tenant); a request starting with the same blocks skips their prefill
- Prefill is \~80% of a 2k-in / 500-out request's compute and sets first-token time; a chat's next turn re-sends the whole conversation
- Routing: the Router consistent-hashes conversation_id (or the first message) over the model's replicas, so every turn lands where its prefix is cached. If that replica is above \~1.25× the pool's average load, pick the less loaded of two random replicas (power of two choices)
- Replicas report free KV blocks, queue and running batch every \~100 ms; Routers keep this in memory (soft state). Several Routers per model compute the same hash, so any of them can take a request

**Size:** Routers per model = ceil(streams ÷ 2,000), min 2 (cap to confirm by load test): \~12 KB per stream (prompt + released ids) → \~24 MB, \~1,700 guard RPC/s (2,000 × 30 tok/s ÷ \~35 per batch). \~170k streams → \~85 Routers; found via service discovery

**When things fail:** a Router misses a replica's reports for \~1 s → stops sending there; the ring moves its conversations, which costs one re-prefill each

**Trade-off:** I chose sticky hashing by conversation_id because it needs no prefix tracking, catches most reuse (chats re-send their history) and a miss only costs a re-prefill. Prefix-aware routing (replicas report cached prefix hashes) is better when unrelated requests share long system prompts; I'd switch if the prefix hit rate fell well below \~50%.

**In the interview:** "A chat re-sends its whole conversation every turn, and prefill is about 80 percent of a request's compute and sets first-token time. So replicas keep recent prompts' KV blocks keyed by a hash chain of 16-token blocks, and the Router consistent-hashes conversation_id over the model's replicas, so every turn lands where its prefix is cached. If that replica is above 1.25 times the pool's average load, I pick the less loaded of two random replicas. Replicas report free KV blocks and queue every 100 ms; Routers keep that as soft state and compute the same hash. If a replica misses reports for about a second, the Router stops sending there and its conversations move, costing one re-prefill each. I chose sticky hashing over prefix-aware routing because it needs no prefix tracking; I'd switch if the hit rate fell well below 50 percent. Here I'd do the math: one Router per 2,000 streams, about 24 MB of state, so 170k streams need about 85 Routers."

### Step 3 · DD3 Overload: admission control, priorities, autoscaling

![Step 3 · DD3 Overload: admission control, priorities, autoscaling](diagrams/step-3.png)

#### DD3 · Stay inside the latency targets under load

**Problem:** demand swings faster than GPUs can be added (loading 140 GB of weights takes minutes); without control, queues grow until every request misses its target

**Added:** admission in the Router, per-tenant limits, autoscaler; weights cached on local NVMe

- Per-tenant limits at the gateway: tokens per minute (a Redis bucket charged prompt + max_tokens at admission, the unused part refunded at the end) and concurrent requests (a Redis sorted set of request ids scored by expiry, refreshed while streaming and removed on done, cancel or error, so a dead gateway's slots expire), so one tenant can't take a model's capacity
- Priority from the tenant's plan: interactive > batch. Each replica's engine keeps the only queue, ordered by class; batch runs on spare capacity and is preempted first
- Deadline-aware: the Router estimates the wait from the replica's queue and throughput; if no replica can start an interactive request within its prompt length's first-token budget (NFR table: \~0.1 s of queueing for 2k, \~0.6 s for 8k), it returns 429 with Retry-After at once. Load reports are up to \~100 ms old and many Routers share them, so the replica checks the budget again on arrival and bounces a request it can't start in time; the Router tries one other replica, then returns 429
- Autoscaling on KV usage and queue time (not CPU): keep \~20% headroom; new replicas load weights from local NVMe (\~1–2 min) before taking traffic

**When things fail:** a whole pool saturated → batch is shed first, then new interactive requests are rejected, each tenant still capped by its own bucket so no single tenant takes the pool; running streams continue

**Trade-off:** I chose an early 429 from the replicas' queue estimates because it needs no shared queue state, protects first-token latency and lets clients back off. A central fair queue across tenants is better when requests can wait seconds (agents, batch); I'd switch if tenants kept hitting 429s on bursts that could have tolerated the delay.

**In the interview:** "GPUs take minutes to add, so I protect first-token latency with admission control. At the gateway, Redis token buckets cap each tenant's tokens per minute. Each replica keeps one queue, interactive before batch. The Router estimates the wait from each replica's queue; if no replica can start an interactive request within its first-token budget, it returns 429 at once. Reports are 100 ms old, so the replica checks again on arrival and bounces what it can't start in time; the Router tries one other replica, then returns 429. The autoscaler scales on KV usage and queue time with 20 percent headroom. If a pool saturates, batch is shed first, then new interactive requests, each tenant still capped by its own bucket. I chose an early 429 over a central fair queue because it needs no shared state; I'd switch if tenants could wait seconds. Here I'd do the math: the queueing budget is the target minus the path, about 0.1 seconds for a 2k prompt and 0.6 for 8k."

### Step 4 · DD4 Failures and cancellation mid-stream

![Step 4 · DD4 Failures and cancellation mid-stream](diagrams/step-4.png)

#### DD4 · Survive a dead GPU node; free cancelled work

**Problem:** across \~11k GPUs a node fails a few times a day; every stream on it would die. Abandoned requests must not keep burning GPU time

**Added:** resume on another replica from the Router's released tokens; cancel on disconnect; draining

- The Router already holds each stream's guard-released token ids (it runs the guard), plus the prompt and sampling params, in memory
- Replica dies mid-stream → the Router re-submits prompt + released token ids (ids, not text, so retokenizing can't change the context) to another replica at top priority, max_tokens reduced. Unreleased tokens are regenerated; the client sees a pause, no repeated text; re-prefilled tokens aren't billed again
- Finding the stream: request_id carries the id of the Router that holds it, so any gateway can forward POST /cancel there; the Router checks the tenant and tells the replica
- Cancel, client disconnect or a guard failure → the replica drops the sequence at the next step and frees its KV blocks
- Unhealthy GPUs (ECC or XID errors, slow steps) and deploys are drained: no new requests, running ones finish or move

**Size:** a failure re-admits up to \~250 streams, a full batch (\~560k re-prefill tokens; \~120 streams on average); at top priority on \~25 replicas: 560k ÷ 25 ÷ \~25k tok/s ≈ 0.9 s, so the last first token is back in \~1.2–1.4 s (\~0.5 s for a stream admitted alone). Detection adds up to \~1 s, so the user's pause is \~2.4 s at worst

**When things fail:** a gateway or Router dies → its streams end with a retryable error and the client re-sends; the replica cancels sequences whose Router connection dropped. Routers hold per-stream state (\~12 KB, \~2 GB fleet-wide) that dies with them; gateways hold only the SSE connection

**Trade-off:** I chose resuming from the Router's in-memory released tokens because the Router already holds them for the guard, it needs no new store, and it covers the common failure (GPU nodes). A replicated stream log with Last-Event-ID replay also survives Router or gateway crashes; I'd switch if those, or mobile reconnects, became a frequent complaint.

**In the interview:** "A GPU node fails a few times a day. The Router already holds each stream's guard-released token ids because it runs the guard. When a replica dies, the Router re-submits the prompt plus those token ids to another replica at top priority with max_tokens reduced. Ids, not text, so retokenizing can't change the context; the user sees a pause and no repeated text, and re-prefilled tokens aren't billed. The request id names its Router, so a cancel reaches it from any gateway. Cancel, disconnect or a guard failure drops the sequence at the next step and frees its KV blocks. If a Router or gateway dies, its streams end with a retryable error. I chose this over a replicated stream log because it needs no new store and covers the common failure; I'd switch if Router crashes or mobile reconnects became a common complaint. Here I'd do the math: a failure re-admits up to 250 streams, about 560k tokens; spread over 25 replicas at 25k tokens a second, that's about 0.9 seconds, so tokens return about 1.3 seconds after detection, about 2.4 in all."
