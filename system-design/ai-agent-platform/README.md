# AI Agent Platform · system design, step by step

Whiteboard (Claude artifact): https://claude.ai/artifact/DVN7zDFdGp3qC5JDwBZUbh · PDF: [ai-agent-platform.pdf](ai-agent-platform.pdf)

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
- GET /runs/{id}/events (SSE; Last-Event-ID resumes after a reconnect) → step started, model output (streamed), tool call, tool result, approval requested, run finished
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
- **snapshot** (DD1): the rebuilt run state every \~20 steps
- **inbox item** (DD1): an approval, message or cancel waiting for the worker
- **context summary** (DD3): a summary event that replaces older turns in the prompt
- **blob** (DD3): a large tool output in S3, referenced from an event

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 + 2 · run:** the Agent service gets POST /runs and runs the loop in one process: call the model through the LLM Gateway, execute the tool calls it asks for, append both to the conversation, repeat until the model answers or the budget runs out; the conversation is saved in Postgres after each step

**Core 3 · watch:** the client holds a WebSocket to that same process, which pushes each step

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

**Changed:** the run is an append-only event log; stateless workers take runs under a lease and rebuild them from the log

- Run store: (run_id, seq) → event in DynamoDB, plus one run item holding the lease (worker, epoch, expires_at). Every event write is a TransactWriteItems: a ConditionCheck that the run's epoch is still mine + a put of seq n only if it doesn't exist. A worker that lost its lease (GC pause, partition) is fenced out, and two workers can never both write step n
- Hot path: a worker claims the lease (epoch + 1, \~60 s, renewed every \~20 s) and keeps looping through steps while the run can progress, with no queue round-trip: \~4 transactional writes per step at \~10–20 ms each keeps overhead < 100 ms
- Wake-up: the queue is only for starting or resuming a run that no one holds. A relay reads DynamoDB Streams and sends such runs to SQS (the outbox); the worker deletes the message once it holds the lease, and drops a duplicate if the lease is already held. A sweeper re-queues any run whose lease expired with no one on it
- Rebuild = replay: model outputs and tool results come from the log, never asked for again, so a replay is deterministic and costs no tokens. A snapshot event every \~20 steps (\~80 events) bounds what a rebuild reads
- Inputs from outside (approvals, messages, cancel) go to a per-run inbox, not the log; the worker moves them into the log between steps. The relay queues the run on every inbox write (a worker that finds the lease held drops the message), and releasing a lease is a conditional write that fails while the inbox counter is non-zero, so no input can slip in unseen. Cancel is checked between steps and before each tool call; during a long call the worker polls the run's inbox counter every \~1 s and tells the Tool gateway to abort the call (and kill its sandbox)
- Size: \~1k steps/s peak × \~4 events ≈ 4k writes/s, \~5 KB each (larger outputs to S3, DD3) ≈ 20 MB/s, plus \~1k lease renewals/s. Workers mostly wait on I/O: \~1k active runs each (async), so \~20–40 workers

**Why an event log:** it is the idea behind Temporal; Temporal itself works too (a workflow per run, model and tool calls as activities), within its history limits

**When things fail:** a worker dies → its lease expires within \~60 s, the sweeper re-queues the run, another worker replays and continues; a model call in flight is made again (no side effects)

### Step 2 · DD2 Tools: side effects once, approvals that wait

![Step 2 · DD2 Tools: side effects once, approvals that wait](diagrams/step-2.png)

#### DD2 · Never send the email twice

**Problem:** a timeout or a crash between calling a tool and saving its result can run it twice; approvals can take hours; tool output can carry prompt injection

**Added:** a Tool gateway every tool call goes through: idempotency, permissions, risk policy

- Before calling, the worker appends tool_call_started with key = hash(run_id, step, call index); after, tool_call_result. The gateway also gets the run's epoch and rejects a stale one. On replay, a call with a result is skipped; a call started without a result is the danger case
- Tools declare whether they accept an idempotency key. The gateway sends the key (Idempotency-Key to the customer's API; a sandbox treats it as a named execution and returns the stored result). A keyed or read-only call is simply retried; for any other, the gateway asks the tool's status endpoint if it has one, else records unknown: a risky one goes to a human, any other is reported to the model as "outcome unknown" and never re-run automatically. So keyed tools run once, and the rest never repeat silently
- Permissions: short-lived credentials scoped to the run's tools; code runs in a Firecracker microVM sandbox (the Code Sandbox design), its files snapshotted to S3 between steps and the VM released whenever the run waits
- Approvals: the risk policy marks a call risky (by tool, or any send/pay/delete after untrusted web content entered the context, the main prompt-injection defense); the worker appends approval_requested with a hash of the exact arguments and the run waits, its lease and sandbox released. Only users with the tenant's approver role can decide, checked apart from the run's credentials; the decision is a conditional write (first of approve, deny or timeout wins), and the call runs only if its arguments still match the hash. A scheduler fires the \~24 h deadline as a deny
- Results are checked against the tool's output schema and trimmed (DD3); failures are retried with backoff (keyed or read-only tools only), then shown to the model as errors

**Why stop instead of retrying:** a payment or an email sent twice is worse than a run that pauses

**When things fail:** a tool times out → keyed: retry; not keyed: check status or ask; never a silent repeat

### Step 3 · DD3 Context: fit the window, hit the cache

![Step 3 · DD3 Context: fit the window, hit the cache](diagrams/step-3.png)

#### DD3 · 30 steps, one context window

**Problem:** 30 steps of tool outputs overflow the context window, and resending \~20k+ tokens every step is most of the cost

**Changed:** the worker keeps the prompt append-only between compactions, so the prompt cache covers almost all of it, and moves large outputs to S3

- Layout: system prompt + tool schemas → summary of older steps → every later step, in order → the new input. Each step only appends, and the cache breakpoint moves to the end, so the next call reuses everything before it (cached input costs \~10% of fresh; writing the cache \~1.25×). With \~85% of input tokens cached, input cost drops \~4×
- Compaction: when the prompt passes \~70% of the window, the older half of the steps is summarized in one cheap model call, written as a context_summary event, and dropped from the prompt: one cache miss per compaction, not per step. The full log stays in the Run store, so a replay rebuilds the same prompt
- Cache lifetime is \~5 min, so a run that waited longer (an approval, a slow tool) pays one full read on resume; self-hosted models route a run back to the same replica so its KV cache is still there
- Large outputs: a tool result over \~4k tokens goes to the Blob store (S3); the prompt gets the first part plus a handle, and a read_blob tool lets the model page through the rest
- Guards: the budget (steps, tokens, cost, deadline) is checked before every model call; the same call with the same arguments \~3 times stops the run as a loop
- Size: \~30M model calls/day × \~20k tokens ≈ 600B input tokens a day, \~85% from cache; \~10% of tool results go to S3

**Why summarize, not truncate:** a summary keeps the facts the model found in a few hundred tokens

**When things fail:** the summarizer call fails → keep the steps and retry next step; a truly full window stops the run with a clear error

### Step 4 · DD4 Live streaming and fair sharing

![Step 4 · DD4 Live streaming and fair sharing](diagrams/step-4.png)

#### DD4 · Many tenants, one fleet

**Problem:** clients must follow a run that moves between workers, without gaps, and one tenant's burst must not starve the rest

**Changed:** the change relay also writes every event to a Redis stream per run that the API serves over SSE; queues and the LLM Gateway share capacity per tenant

- Streaming: the relay copies events from DynamoDB Streams into an events stream per run in Redis (XADD, the last \~1k events, expiring \~10 min after the run ends), so a worker crash can't leave a gap. Any API server serves GET /events from it; each XADD uses the explicit id seq, so a duplicate from the at-least-once stream is rejected; older events come from the Run store
- Tokens: the worker writes model output in \~100 ms chunks, id (seq, offset), to a separate chunks stream per run (one writer per stream, so ids stay in order), and the API merges the two by seq; the SSE id is seq:offset, so Last-Event-ID resumes at an exact chunk. Chunks of the call in progress are never trimmed, only those of finished calls, so a reconnect resumes mid-call; if a call is re-made after a crash, a call_restarted event tells the client to drop the partial text
- Fair queueing: each tenant has its own queue (or SQS fair-queue groups); workers pull round-robin across tenants with per-tenant caps on running runs
- Model capacity: the LLM Gateway enforces per-tenant tokens/min and concurrent calls (the LLM API Gateway design); a run over its limit is parked and re-queued with backoff, not held on a worker
- Priorities: interactive runs (a user is watching) go ahead of background ones in the same tenant
- Retention: event logs, blobs and sandbox snapshots expire per tenant policy (default 30 days); deleting a tenant deletes them
- Size: \~20k active runs, \~25% in a model call at any moment × \~10 chunks/s ≈ 50k XADD/s at peak → a Redis cluster of \~3–5 shards; API servers hold \~10k SSE connections each

**Why Redis streams, not reading the Run store:** live tailing needs push and low latency; the Run store stays the source of truth

**When things fail:** Redis is lost → clients reconnect and read the Run store by seq (slower, nothing missed); a tenant hits its limit → its runs slow down, others are untouched
