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
- **KV block** (DD1): fixed 16-token page of attention keys and values on the GPU; a request's KV cache is a list of blocks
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
- Paged KV cache: \~320 KB per token (70B, grouped-query attention), split into 16-token blocks allocated on demand like virtual memory, so nothing fragments; 8×H100 holds \~1.2M tokens of KV
- Batch size is set by latency: ≥ 30 tokens/s per stream means a step every ≤ \~33 ms → \~250 running sequences, \~7.5k output tokens/s per replica; spare KV holds the prefix cache (DD2)
- Chunked prefill: prompts go in chunks of \~800 tokens mixed into decode steps, so steps stay \~30 ms (\~25k prefill tok/s per replica); an 8k prompt's first token is on screen at \~0.9 s

**Size:** worst case all-70B: \~170k concurrent streams ÷ 250 ≈ 700 for decode; prefill: 20M prompt tok/s × \~140 GFLOP ≈ 2.8 EFLOP/s → + \~700 replicas' worth of extra capacity → \~1.4k replicas (\~11k GPUs); each prefills \~14k of its \~25k tok/s (\~55% busy)

**When things fail:** KV memory runs out → batch sequences are preempted first, then the newest interactive ones (priority classes, DD3), recomputed later

**Trade-off:** I chose continuous batching with chunked prefill on one replica type because it's what vLLM does out of the box, keeps steps \~30 ms and needs no KV transfer. Prefill/decode disaggregation also works and is better for long-prompt traffic (8k+ tokens); I'd switch if prefill took > \~40% of step time and hurt decode speed.

**In the interview:** "I run a vLLM-style engine: continuous batching reads the weights once per step for \~250 sequences, and a paged KV cache avoids fragmentation; I cap the batch so every stream still gets 30 tokens/s."

### Step 2 · DD2 Routing: sticky by conversation, least-loaded fallback

![Step 2 · DD2 Routing: sticky by conversation, least-loaded fallback](diagrams/step-2.png)

#### DD2 · Send each request to the right replica

**Problem:** \~1.4k replicas: random placement overloads some while others idle, and a chat's growing prompt is prefilled again on a different replica every turn

**Added:** Router per model; replicas report load; prefix caching on replicas

- Prefix caching: a replica keeps recent prompts' KV blocks keyed by a hash chain of 16-token blocks (salted by tenant); a request starting with the same blocks skips their prefill
- Prefill is \~80% of a 2k-in / 500-out request's compute and sets first-token time; a chat's next turn re-sends the whole conversation
- Routing: the Router consistent-hashes conversation_id (or the first message) over the model's replicas, so every turn lands where its prefix is cached. If that replica is above \~1.25× the pool's average load, pick the less loaded of two random replicas (power of two choices)
- Replicas report free KV blocks, queue and running batch every \~100 ms; Routers keep this in memory (soft state). Several Routers per model compute the same hash, so any of them can take a request

**Size:** Routers per model = ceil(streams ÷ 2,000), min 2 (cap to confirm by load test): \~12 KB per stream (prompt + released ids) → \~24 MB, \~1,700 guard RPC/s (2,000 × 30 tok/s ÷ \~35 per batch). \~170k streams → \~85 Routers; found via service discovery

**When things fail:** a Router misses a replica's reports for \~1 s → stops sending there; the ring moves its conversations, which costs one re-prefill each

**Trade-off:** I chose sticky hashing by conversation_id because it needs no prefix tracking, catches most reuse (chats re-send their history) and a miss only costs a re-prefill. Prefix-aware routing (replicas report cached prefix hashes) is better when unrelated requests share long system prompts; I'd switch if the prefix hit rate fell well below \~50%.

**In the interview:** "I hash conversation_id to a replica so the next turn hits its cached prefix, and fall back to the less loaded of two random replicas when it's hot; a wrong guess only costs a re-prefill."

### Step 3 · DD3 Overload: admission control, priorities, autoscaling

![Step 3 · DD3 Overload: admission control, priorities, autoscaling](diagrams/step-3.png)

#### DD3 · Stay inside the latency targets under load

**Problem:** demand swings faster than GPUs can be added (loading 140 GB of weights takes minutes); without control, queues grow until every request misses its target

**Added:** admission in the Router, per-tenant limits, autoscaler; weights cached on local NVMe

- Per-tenant limits at the gateway: tokens per minute and concurrent requests (Redis token buckets), so one tenant can't take a model's capacity
- Priority from the tenant's plan: interactive > batch. Each replica's engine keeps the only queue, ordered by class; batch runs on spare capacity and is preempted first
- Deadline-aware: the Router estimates the wait from the replica's queue and throughput; if no replica can start an interactive request within its prompt length's first-token budget (NFR table: \~0.1 s of queueing for 2k, \~0.6 s for 8k), it returns 429 with Retry-After at once
- Autoscaling on KV usage and queue time (not CPU): keep \~20% headroom; new replicas load weights from local NVMe (\~1–2 min) before taking traffic

**When things fail:** a whole pool saturated → batch is shed first, then new interactive requests are rejected per tenant fairly; running streams continue

**Trade-off:** I chose an early 429 from the replicas' queue estimates because it needs no shared queue state, protects first-token latency and lets clients back off. A central fair queue across tenants is better when requests can wait seconds (agents, batch); I'd switch if tenants kept hitting 429s on bursts that could have tolerated the delay.

**In the interview:** "Each replica keeps one priority queue; the Router returns 429 at once if no replica can start the request within its first-token budget, batch is shed first, and I autoscale on KV usage and queue time."

### Step 4 · DD4 Failures and cancellation mid-stream

![Step 4 · DD4 Failures and cancellation mid-stream](diagrams/step-4.png)

#### DD4 · Survive a dead GPU node; free cancelled work

**Problem:** across \~11k GPUs a node fails a few times a day; every stream on it would die. Abandoned requests must not keep burning GPU time

**Added:** resume on another replica from the Router's released tokens; cancel on disconnect; draining

- The Router already holds each stream's guard-released token ids (it runs the guard), plus the prompt and sampling params, in memory
- Replica dies mid-stream → the Router re-submits prompt + released token ids (ids, not text, so retokenizing can't change the context) to another replica at top priority, max_tokens reduced. Unreleased tokens are regenerated; the client sees a pause, no repeated text; re-prefilled tokens aren't billed again
- Cancel, client disconnect or a guard failure → the replica drops the sequence at the next step and frees its KV blocks
- Unhealthy GPUs (ECC or XID errors, slow steps) and deploys are drained: no new requests, running ones finish or move

**Size:** a failure re-admits \~250 streams (\~560k re-prefill tokens); at top priority on \~25 replicas: 560k ÷ 25 ÷ \~25k tok/s ≈ 0.9 s, so the last first token is back in \~1.2–1.4 s (\~0.5 s for a stream admitted alone)

**When things fail:** a gateway or Router dies → its streams end with a retryable error and the client re-sends; the replica cancels sequences whose Router connection dropped. Routers hold per-stream state (\~12 KB, \~2 GB fleet-wide) that dies with them; gateways hold only the SSE connection

**Trade-off:** I chose resuming from the Router's in-memory released tokens because the Router already holds them for the guard, it needs no new store, and it covers the common failure (GPU nodes). A replicated stream log with Last-Event-ID replay also survives Router or gateway crashes; I'd switch if those, or mobile reconnects, became a frequent complaint.

**In the interview:** "The Router already holds released tokens for the guard, so if a replica dies I re-submit prompt plus those token ids elsewhere and the user just sees a pause; a Router or gateway crash ends with a retryable error."
