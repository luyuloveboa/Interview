# AI Agent Platform · system design, step by step

**Company tags:** `Google` `OpenAI` `Decagon`

Whiteboard (Claude artifact): https://claude.ai/artifact/T3dQ2KL7kQJNqupt78zHaK · PDF: [ai-agent-platform.pdf](ai-agent-platform.pdf)

> Part 2 · Design: stateless workers drive each run from a durable event log, tool calls carry idempotency keys and wait for approvals without holding a worker, and context is kept small and cache-friendly

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. Developers start an agent run: a goal, a model, the tools it may use, and a budget; a run can take seconds or hours
2. The agent loops: the model reads the context, calls tools (code in a sandbox, web, the customer's own APIs), sees the results, and repeats until done
3. Clients watch progress live and can reconnect without losing events; they can cancel a run or send it a follow-up message
4. Risky tool calls (sending email, paying, deleting) wait for a human to approve or deny them

Below the line: multi-agent orchestration, a builder UI, memory across runs, billing, evaluating agent quality

### Non-functional requirements

- **Durable:** a run survives any machine failure or deploy; a tool that accepts an idempotency key is never run twice, and any other is never silently re-run
- **Low overhead:** the platform adds < 200 ms per step on top of the model and tool time
- **Isolated:** tenants' code and data never mix; tools run with only the permissions the run was given
- **Fair:** one tenant's burst can't starve others of model capacity or workers
- **Scale:** \~1M runs/day, \~30 steps each (one model call plus its tool calls) ≈ 30M steps/day ≈ 350/s (\~1k/s peak); runs last \~10 min on average, so \~7k active at once (\~20k peak); contexts average \~20k tokens

### API

**Core**

- POST /runs {agent_id, input, model, tools, budget {max_steps, max_tokens, max_cost, deadline}} + Idempotency-Key → run_id
- GET /runs/{id}/events (SSE; Last-Event-ID = last seq resumes after a reconnect) → step started, model output (chunks best-effort, then the full output), tool call, tool result, approval requested, run finished
- POST /runs/{id}/approvals/{approval_id} {decision: approve | deny, note}
- POST /runs/{id}/messages {text} (a follow-up), POST /runs/{id}/cancel
- Tools are registered per tenant: name, JSON schema, endpoint or sandbox image, risk level (read-only / reversible / risky)

**Below the line**

- GET /runs?status=… (search), POST /agents (saved configurations)

Auth: tenant API keys; a run's tool credentials are scoped to that run

### Entities

**Core**

- **run**: run_id, tenant_id, agent config, status (queued / running / waiting / done / failed / cancelled), budget and usage, lease (worker, epoch, expires_at)
- **event**: (run_id, seq) → type, payload, timestamp: the append-only log a run is rebuilt from
- **tool**: tenant_id, name, schema, endpoint, risk level, accepts_idempotency_key, status endpoint (optional)

**Used by the deep dives**

- **tool call** (DD2): (run_id, step, call_index) → idempotency key, status (started / succeeded / failed / unknown), result
- **approval** (DD2): approval_id, run_id, the call it guards, decision, deadline
- **inbox item** (DD1): an approval, message or cancel waiting for the worker
- **context summary** (DD3): a summary event that replaces older turns in the prompt
- **blob** (DD3): a large tool output in S3, referenced from an event

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 + 2 · run:** the Agent service gets POST /runs and runs the loop in one process: call the model through the LLM Gateway, execute the tool calls it asks for, append both to the conversation, repeat until the model answers or the budget runs out; the conversation is saved in Postgres after each step

**Core 3 · watch:** the client holds an SSE stream to that same process, which pushes each step

**Core 4 · approvals:** before a risky tool the process waits in memory for POST /approvals

**Why start here:** the shortest path that meets the core requirements; make it clear first, then fix problems one at a time

**Problems:**

1. A run lives in one process: a crash or deploy loses it mid-step, and restarting from the last save repeats tool calls that already happened
2. A tool call can be sent twice (timeouts, retries), and a run waiting hours for an approval pins a process and its memory
3. Each step resends the whole growing conversation: it overflows the context window, and paying for 20k+ tokens a step dominates cost
4. A client tied to one process can't reconnect elsewhere, and one tenant's thousand runs can take all model capacity

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Durable runs: event log + stateless workers

![Step 1 · DD1 Durable runs: event log + stateless workers](diagrams/step-1.png)

#### DD1 · A run outlives any machine

**Problem:** a run that lasts minutes or hours can't depend on one process staying up

**Changed:** a run is an append-only event log; stateless workers lease runs and rebuild them from it

- Run store: (run_id, seq) → event in DynamoDB, plus a run item with the lease (worker, epoch, expires_at). Each write checks my epoch is current and seq n is new, so a worker that lost its lease is fenced out
- Hot path: a worker claims the lease (epoch + 1, \~60 s, renewed every \~20 s) and loops through steps; \~4 writes per step keeps overhead < 100 ms
- Wake-up: the Run API sends an SQS message on run create and every inbox write (dropped if the lease is held); a sweeper re-queues runs with an expired lease or a lost send
- Rebuild = replay: model outputs and tool results come from the log, so replay is deterministic and free; a run is \~120 events, one Query
- Inbox: approvals, messages and cancel wait in a per-run inbox; the worker moves them into the log between steps. After releasing its lease it re-reads the inbox once and requeues the run if it isn't empty
- Size: \~1k steps/s peak × \~4 events ≈ 4k writes/s of \~5 KB; \~1k runs per async worker → \~20–40 workers

**When things fail:** a worker dies → its lease expires in \~60 s, the sweeper re-queues the run, another worker replays it; a model call in flight is made again

**Trade-off:** I chose a DynamoDB log + SQS + a sweeper: services we already run, one write path, free replay. Temporal is better with many workflow types, timers and signals; I'd switch if we start rebuilding its features by hand.

**In the interview:** "A run is an append-only event log in DynamoDB plus a run item with a lease. A worker claims the lease by bumping the epoch; every append checks that its epoch is current and the sequence is new, so a worker that lost its lease is fenced out. Replay is deterministic and free because model outputs and tool results come from the log. The Run API sends an SQS wake-up on create and on every inbox write, and a sweeper re-queues runs with expired leases or lost sends. I chose DynamoDB, SQS and a sweeper over Temporal because we already run them; I'd switch if we started rebuilding timers and signals by hand. If a worker dies, its lease expires in about 60 seconds and another worker replays; only the in-flight model call is redone. Here I'd do the math: 1k steps a second at peak times 4 events is 4k writes a second, and at 1k runs per worker, 20k active runs need 20 to 40 workers."

### Step 2 · DD2 Tools: side effects once, approvals that wait

![Step 2 · DD2 Tools: side effects once, approvals that wait](diagrams/step-2.png)

#### DD2 · Never send the email twice

**Problem:** a timeout or crash between calling a tool and saving its result can run it twice; approvals take hours; tool output can carry prompt injection

**Added:** a Tool gateway every tool call goes through: idempotency, permissions, risk policy

- The worker appends tool_call_started with key = hash(run_id, step, call index), then tool_call_result; its conditional append fences a stale worker. On replay, started without a result is the danger case
- Keyed tools (Idempotency-Key header) and read-only ones are just retried. A logged tool_call_result is returned, not re-run; a sandbox call restores the snapshot id in the last committed tool_call_result (files in S3) and records its new id in its own result, so a retry starts from the same state. Others: ask a status endpoint, else record unknown: risky → a human, else the model sees "outcome unknown"
- Permissions: short-lived credentials scoped to the run's tools; code runs in a fresh Firecracker sandbox per call
- Approvals: risky by tool, or any send/pay/delete after untrusted web content entered the context (the prompt-injection defense). The worker appends approval_requested with an argument hash and releases its lease; first of approve, deny or \~24 h timeout (sweeper) wins; only the tenant's approvers decide
- **When things fail:** a tool times out → keyed: retry; not keyed: check status or ask; never a silent repeat

**Trade-off:** I chose to stop on an unknown outcome: a payment sent twice is worse than a paused run, and most tools are read-only or keyed. Automatic retries are better when every tool dedups on a key; I'd enable them per tool as owners add key support.

**In the interview:** "Every tool call goes through a Tool gateway. The worker appends tool_call_started with a key hashed from run id, step and call index, then the result. A logged result is returned, never re-run. Read-only and keyed tools just retry. For any other tool I ask its status endpoint, and if there isn't one I record unknown: a risky tool goes to a human, otherwise the model sees 'outcome unknown'. I chose stopping over automatic retries because a payment sent twice is worse than a paused run; I'd enable retries per tool as owners add key support. Approvals cover risky tools, plus any send, pay or delete after untrusted web content entered the context, which is my injection defense. The worker appends approval_requested and releases its lease; approve, deny or a 24-hour timeout wins first. Here I'd do the math: with about 20k runs active at peak, runs waiting up to a day must not pin workers, and releasing the lease makes a wait cost one stored event."

### Step 3 · DD3 Context: fit the window, hit the cache

![Step 3 · DD3 Context: fit the window, hit the cache](diagrams/step-3.png)

#### DD3 · 30 steps, one context window

**Problem:** 30 steps of tool outputs overflow the context window, and resending \~20k+ tokens every step is most of the cost

**Changed:** the worker keeps the prompt append-only between compactions, so the prompt cache covers almost all of it, and moves large outputs to S3

- Layout: system prompt + tools → summary of older steps → later steps → new input. Each step only appends, so \~85% of input is cached (\~10% of the fresh price): \~4× cheaper
- Compaction: past \~70% of the window, one cheap call summarizes the older half into a context_summary event: one cache miss per compaction, not per step; replay rebuilds the same prompt
- Large outputs: a tool result over \~4k tokens goes to S3; the prompt gets the first part plus a handle, and a read_blob tool pages the rest
- Guards: the budget is checked before every model call; the same (tool, args) pair 3 times in a row (model text ignored) stops the run as a loop
- Size: \~30M model calls/day × \~20k tokens ≈ 600B input tokens a day, \~85% from cache

**When things fail:** the summarizer call fails → keep the steps and retry next step; a truly full window stops the run with a clear error

**Trade-off:** I chose summarizing the older half: the prompt stays append-only, it's one cheap call, and the log keeps everything. Retrieval over past steps is better for runs of hundreds of steps needing exact old details; I'd add it if models keep re-fetching facts the summary dropped.

**In the interview:** "I keep the prompt append-only between compactions so the prompt cache covers almost all of it: system prompt and tools, then a summary of older steps, then later steps, then the new input. Past about 70% of the window, one cheap call summarizes the older half into a context_summary event, so there's one cache miss per compaction, not per step. A tool result over about 4k tokens goes to S3; the prompt gets the first part plus a handle, and a read_blob tool pages the rest. I chose summarizing over retrieval across past steps because the prompt stays append-only and the log keeps everything; I'd add retrieval if models kept re-fetching facts the summary dropped. If the summarizer fails I retry next step; a truly full window stops the run with a clear error. Here I'd do the math: 30M model calls a day at about 20k tokens is 600B input tokens; with 85% cached at a tenth of the price, that's about 4 times cheaper."

### Step 4 · DD4 Live streaming and fair sharing

![Step 4 · DD4 Live streaming and fair sharing](diagrams/step-4.png)

#### DD4 · Many tenants, one fleet

**Problem:** clients must follow a run across workers without gaps, and one tenant's burst must not starve the rest

**Changed:** the worker also pushes each event to a per-run stream in the platform's existing Redis cluster, which the API serves over SSE; queues and the LLM Gateway share capacity per tenant

- Streaming: after each committed write the worker XADDs the event (with its seq) to the run's stream (last \~1k events). Any API server tails it; SSE id = seq, and on a reconnect or seq gap it reads the Run store by seq first
- Tokens: best-effort \~100 ms chunks in the same stream carry no SSE id and are never replayed; a reconnect replays committed events from its last seq, and the model_output event carries the full text to re-render
- Fair queueing: one SQS fair queue, MessageGroupId = tenant_id, so a tenant's backlog doesn't delay others' messages; a worker claiming a run over its tenant's cap on running runs returns it with a delay
- Model capacity: the LLM Gateway enforces per-tenant tokens/min; a run over its limit is parked and re-queued with backoff, not held on a worker
- Size: \~20k active runs, \~25% in a model call × \~10 chunks/s ≈ 50k XADD/s peak → \~3–5 shards of the existing Redis cluster

**When things fail:** a worker dies between commit and XADD, or Redis is lost → the API fills the gap from the Run store (only chunks lost); a tenant at its limit slows, others don't

**Trade-off:** I chose the worker pushing to Redis after each commit: one writer per run, no extra service, and the Run store fills any gap. A CDC relay (DynamoDB Streams → Redis) is better with many writers per run; I'd switch if gap reads became a real load.

**In the interview:** "After each commit, the worker XADDs the event with its seq to a per-run stream in our existing Redis cluster, and any API server tails it over SSE with the seq as the event id. On a reconnect, a seq gap or a lost Redis, the API reads the Run store by seq first, so only token chunks are lost. Those go in the same stream every 100 ms but carry no id and are never replayed; the final model_output event has the full text. I chose the worker pushing after commit over a CDC relay because there's one writer per run; I'd switch if gap reads became real load. For fairness, SQS is a fair queue grouped by tenant, a run over its tenant's cap goes back with a delay, and the LLM Gateway enforces tokens per minute. Here I'd do the math: 20k active runs, about 25% in a model call, at 10 chunks a second is 50k XADDs a second, so 3 to 5 shards."
