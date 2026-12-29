# AI Agent Platform · system design, step by step

**Company tags:** `Google` `OpenAI` `Decagon`

Whiteboard (Claude artifact): https://claude.ai/artifact/T3dQ2KL7kQJNqupt78zHaK · PDF: [ai-agent-platform.pdf](ai-agent-platform.pdf)

> Part 2 · Design: stateless workers drive each run from a durable event log that clients also stream from, tool calls carry idempotency keys and wait for approvals without holding a worker, and context is kept small and cache-friendly

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. Developers start an agent run: a goal, a model, the tools it may use, and a budget; a run can take seconds or hours
2. The agent loops: the model reads the context, calls tools (code in a sandbox, web, the customer's own APIs), sees the results, and repeats until done
3. Clients watch progress live and can reconnect without losing events; they can cancel a run or send it a follow-up message
4. Risky tool calls (sending email, paying, deleting) wait for a human to approve or deny them

Below the line: multi-agent orchestration, a builder UI, memory across runs, billing, an evals product for customers' own agents (see [Agent Eval Harness](../../agentic-system-design/agent-eval-harness/README.md))

### Non-functional requirements

- **Durable:** a run survives any machine failure or deploy; a tool that accepts an idempotency key is never run twice, and any other tool with side effects is never silently re-run
- **Low overhead:** the platform adds < 200 ms per step on top of the model and tool time
- **Isolated:** tenants' code and data never mix; tools run with only the permissions the run was given
- **Fair:** one tenant's burst can't starve others of model capacity or workers
- **Scale:** \~1M runs/day, \~30 steps each (one model call plus its tool calls) ≈ 30M steps/day ≈ 350/s (\~1k/s peak); runs last \~10 min on average, so \~7k active at once (\~20k peak); contexts average \~20k tokens

### API

**Core**

- POST /runs {agent_id, input, model, tools, budget {max_steps, max_tokens, max_cost, deadline}} + Idempotency-Key → run_id
- GET /runs/{id}/events (SSE; Last-Event-ID = last seq resumes after a reconnect) → step started, model output (chunks best-effort, then the full output), tool call, tool result, approval requested, run finished
- POST /runs/{id}/approvals/{approval_id} {decision: approve | deny, note}
- POST /runs/{id}/messages {text} (a follow-up; on a done run it reopens the run to queued), POST /runs/{id}/cancel

**Below the line**

- GET /runs?status=… (search), POST /agents (saved configurations), POST /tools (register a tenant's tool)

Auth: tenant API keys; a run's tool credentials are scoped to that run

### Entities

**Core**

- **run**: run_id, tenant_id, agent config, platform version (set at start, kept on every takeover; workers also ship the previous one), status (queued / running / waiting / done / failed / cancelled), budget and usage, lease (worker, epoch, expires_at)
- **event**: (run_id, seq) → type, payload, timestamp: the append-only log a run is rebuilt from. Tool calls (tool_call_started, tool_call_result), approvals (approval_requested with its approval_id, then the decision) and context_summary are event types, not tables
- **tool**: registered per tenant: tenant_id, name, JSON schema, endpoint or sandbox image, risk level (read-only / reversible / risky), accepts_idempotency_key, status endpoint (optional) (a DynamoDB table next to the Run store, cached in workers for \~1 min)

**Used by the deep dives**

- **inbox item** (DD1): an approval, message or cancel waiting for the worker
- **tenant running count** (DD1): tenant_id → runs holding a lease, checked against the tenant's cap at claim
- **blob** (DD3): a large tool output in S3, referenced from an event

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 + 2 · run:** the Agent service gets POST /runs and runs the loop in one process: call the model through the LLM Gateway, execute the tool calls it asks for, append both to the conversation, repeat until the model answers or the budget runs out; the conversation is saved in Postgres after each step

**Core 3 · watch:** the client holds an SSE stream to that same process, which pushes each step

**Core 4 · approvals:** before a risky tool the process waits in memory for POST /approvals

**Why start here:** the shortest path that covers the core flows; make it clear first, then fix problems one at a time

**Problems:**

1. A run lives in one process: a crash or deploy loses it mid-step, restarting from the last save repeats tool calls, a client can't reconnect elsewhere, and one tenant's thousand runs can take all model capacity
2. A tool call can be sent twice (timeouts, retries), and a run waiting hours for an approval pins a process and its memory
3. Each step resends the whole growing conversation: it overflows the context window, and paying for 20k+ tokens a step dominates cost
4. A change to the loop can break customers' agents, and nobody notices

**Next:** each deep dive fixes one problem, and Evals fixes the last; new or changed components get an orange outline

### Step 1 · DD1 Durable runs: event log, stateless workers and live streaming

![Step 1 · DD1 Durable runs: event log, stateless workers and live streaming](diagrams/step-1.png)

#### DD1 · A run outlives any machine, and clients follow it anywhere

**Problem:** a run that lasts minutes or hours can't depend on one process staying up, a client must follow it across workers without gaps, and one tenant's burst must not starve the rest

**Changed:** a run is an append-only event log; stateless workers lease runs and rebuild them from it; each committed event is also pushed to a per-run stream in the platform's existing Redis, which the Run API serves over SSE

- **Log and lease:** (run_id, seq) → event in DynamoDB, plus a run item with the lease (worker, epoch, expires_at). A worker claims it (epoch + 1, \~60 s, renewed every \~20 s); each write checks the epoch is current and seq n is new, so a worker that lost its lease is fenced out. Rebuild = replay: model outputs and tool results come from the log, so replay is deterministic and free (\~120 events, one Query)
- **Wake-up and inbox:** the Run API sends an SQS message on run create and every inbox write (approvals, messages, cancel); the worker moves inbox items into the log between steps, and after releasing its lease re-reads the inbox once and re-queues the run if it isn't empty. A sweeper in the workers re-queues runs with an expired lease or a lost send. Each message carries the tenant as its message group, so SQS's fair queues keep one tenant's backlog from delaying the others, and the LLM Gateway's per-tenant token quotas park an over-limit run instead of holding a worker. Running-runs cap per tenant: the claim is one DynamoDB transaction that also adds 1 to the tenant's running count only if it is under the cap (taking over an expired lease the sweeper hasn't ended yet adds nothing, the slot just moves); over the cap, the worker returns the message to SQS with a delay. A worker releasing its lease, or the sweeper ending an expired one (epoch + 1), subtracts 1 in the same transaction
- **Live stream:** after each committed write the worker XADDs the event with its seq to the run's Redis stream (last \~1k events); any API server tails it with SSE id = seq. On a reconnect, a seq gap or \~15 s without an event it reads the Run store by seq first. Token chunks (\~100 ms) carry no id and are never replayed; the model_output event has the full text

**Size:** \~1k steps/s peak × \~4 events ≈ 4k writes/s of \~5 KB, < 100 ms per step; \~1k runs per async worker → \~20–40 workers. Stream: \~20k active runs, \~25% in a model call × \~10 chunks/s ≈ 50k XADD/s peak ÷ \~15k XADD/s per shard (assumed) ≈ \~4 shards of the existing Redis

**When things fail:** a worker dies → its lease expires in \~60 s, the sweeper ends it (freeing the tenant's slot) and re-queues the run, another worker replays it; a model call in flight is made again. A worker dies between commit and XADD, or Redis is lost → the API fills the gap from the Run store; only token chunks are lost

**Trade-off:** I chose a DynamoDB log + SQS + a sweeper, with the worker pushing to Redis after commit: services we already run, one writer per run, free replay. Temporal is better with many workflow types, timers and signals; I'd switch if we start rebuilding its features by hand.

**In the interview:** "A run is an append-only event log in DynamoDB plus a run item with a lease. A worker claims it by bumping the epoch, and every append checks epoch and sequence, so a stale worker is fenced out. Replay is free because model outputs and tool results come from the log. The Run API sends an SQS wake-up on create and on every inbox write, and a sweeper re-queues runs with expired leases. For fairness, messages carry the tenant as their group, which turns on SQS's fair queues, and the claim adds 1 to the tenant's running count only if it's under a cap; release and the sweeper subtract it. After each commit the worker pushes the event to a Redis stream for SSE; on a gap, or after 15 quiet seconds, the API reads the log by seq. I chose this over Temporal because we run these services already. Here I'd do the math: 1k steps a second at peak times 4 events is 4k writes a second, and 20k active runs at 1k per worker need 20 to 40 workers."

### Step 2 · DD2 Tools: side effects once, approvals that wait

![Step 2 · DD2 Tools: side effects once, approvals that wait](diagrams/step-2.png)

#### DD2 · Never send the email twice

**Problem:** a timeout or crash between calling a tool and saving its result can run it twice; approvals take hours; tool output can carry prompt injection

**Changed:** the worker calls tools through a tool client (a library in the worker): idempotency key, run-scoped credentials, risk policy from the tool registry

- **Started, then result:** the worker appends tool_call_started with key = hash(run_id, step, call index), then tool_call_result; its conditional append fences a stale worker. On replay, a logged result is returned, not re-run; started without a result is the danger case
- **Keyed, unkeyed, unknown:** keyed tools (Idempotency-Key header) and read-only ones are just retried. Others: ask the tool's status endpoint, else record unknown: risky → a human, else the model sees "outcome unknown"
- **Approvals that release the lease:** risky tools (and any send, pay or delete after untrusted web content entered the context) need approval. The worker appends approval_requested with an argument hash and releases its lease; first of approve, deny or a \~24 h timeout (sweeper; = deny) wins; only the tenant's approvers decide. Credentials are short-lived and scoped to the run's tools, and code runs in a fresh sandbox per call

**Size:** \~1k steps/s peak with \~1 tool call per step ≈ \~1k tool calls/s. A waiting run is one run item plus one event, no worker slot; held in memory instead, a 24 h wait pins a slot \~144× longer than a \~10 min average run

**When things fail:** a tool times out → keyed or read-only: retry; any other: check status or ask; never a silent repeat

**Trade-off:** I chose to stop on an unknown outcome: a payment sent twice is worse than a paused run, and most tools are read-only or keyed. Automatic retries are better when every tool dedups on a key; I'd enable them per tool as owners add key support.

**In the interview:** "Every tool call goes through a tool client, a library in the worker, which adds the idempotency key, run-scoped credentials and the risk policy from the tool registry. The worker appends tool_call_started with a key from run id, step and call index, then the result. On replay a logged result is returned, never re-run. Read-only and keyed tools just retry. For any other tool I ask its status endpoint, else I record unknown: a risky tool goes to a human, otherwise the model sees 'outcome unknown'. I chose stopping over automatic retries because a payment sent twice is worse than a paused run; I'd enable retries per tool as owners add key support. For a risky tool the worker appends approval_requested and releases its lease; approve, deny or a 24-hour timeout, which denies, wins first. Here I'd do the math: about 1k tool calls a second at peak, and a 24-hour wait held in memory would pin a worker slot 144 times longer than a 10-minute run."

### Step 3 · DD3 Context: fit the window, hit the cache

![Step 3 · DD3 Context: fit the window, hit the cache](diagrams/step-3.png)

#### DD3 · 30 steps, one context window

**Problem:** 30 steps of tool outputs overflow the context window, and resending \~20k+ tokens every step is most of the cost

**Changed:** the worker keeps the prompt append-only between compactions, so the prompt cache covers almost all of it, and moves large outputs to S3

- **Layout:** system prompt + tools → summary of older steps → later steps → new input. Each step only appends, so \~85% of input is cached (\~10% of the fresh price): \~4× cheaper
- **Compaction:** past \~70% of the window, one cheap call summarizes the older half into a context_summary event: one cache miss per compaction, not per step; replay rebuilds the same prompt
- **Large outputs:** a tool result over \~4k tokens goes to S3; the prompt gets the first part plus a handle that a read_blob tool can page through. The budget is checked before every model call

**Size:** \~30M model calls/day × \~20k tokens ≈ 600B input tokens a day, \~85% from cache

**Cost:** 30 steps × \~20k tokens at an assumed $3 per 1M input is $1.80 a run; with 85% cached at a tenth of the price ≈ $0.42, plus \~15k output tokens at $15 per 1M ≈ $0.23: ≈ $0.65 a run

**When things fail:** the summarizer call fails → keep the steps and retry next step; a truly full window stops the run with a clear error

**Trade-off:** I chose summarizing the older half: the prompt stays append-only, it's one cheap call, and the log keeps everything. Retrieval over past steps is better for runs of hundreds of steps needing exact old details; I'd add it if models keep re-fetching facts the summary dropped.

**In the interview:** "I keep the prompt append-only between compactions so the prompt cache covers almost all of it: system prompt and tools, then a summary of older steps, then later steps, then the new input. Past about 70% of the window, one cheap call summarizes the older half into a context_summary event, so there's one cache miss per compaction, not per step, and replay rebuilds the same prompt. A tool result over about 4k tokens goes to S3, and the prompt gets the first part plus a handle. I chose summarizing over retrieval across past steps because the prompt stays append-only and the log keeps everything; I'd add retrieval if models kept re-fetching facts the summary dropped. If the summarizer fails I retry next step; a truly full window stops the run with a clear error. Here I'd do the math: 30M model calls a day at about 20k tokens is 600B input tokens; with 85% cached at a tenth of the price, that's about 4 times cheaper, about 65 cents a run with output."

### Evals · Did our change make customers' agents worse?

**Problem:** customers own their prompts, but we own the loop, the summaries and the tool client, so one shorter summary can quietly break agents we never see

- **Bar:** our reference agents finish ≤ 3 points fewer tasks than on today's version and stay above a fixed floor, cost per finished run ≤ 10% higher. Never, whatever the average: a risky call without an approval, a side effect silently repeated
- **Cases:** \~300 tasks for \~10 reference agents of our own: everyday ones, long runs (with the window set small, so they are summarized twice) that still need a fact from step 3, a worker killed between call and result, tool output that asks for an email to be sent; 50 held out from tuning
- **Grading:** the tools are fakes, so code compares what they received with the event log: the right calls, approval first, no effect twice unless the model asked again after "outcome unknown". A judge model only for free-text answers, once it agrees with people on ≥ 90% of 200
- **Old vs new:** same tasks, 3 runs each; then 5% of runs, comparing finish rate, budget stops and cost per tenant. If the tenant agrees, a failed run is replayed from its event log and becomes a task

**Size:** 300 × 3 runs × \~$0.65 ≈ $600 per version. If 1 task in 5 flips between runs, the noise is \~1.5 points, so the limit is 3

**In the interview:** "Customers own their prompts, but we own the loop, the summaries and the tool client, so one shorter summary can quietly break agents we never see. I keep about 300 tasks for ten reference agents of our own: everyday ones, long runs that are summarized twice and still need a fact from step 3, a worker killed mid-call, and tool output that asks for an email. I use our own agents rather than customers' runs because we know their right answers. The tools are fakes, so code compares what they received with the event log: the right calls, approval first, no effect silently repeated; a judge model scores only free text. One risky call without approval, or one side effect silently repeated, blocks the release. Old and new run each task 3 times, then 5 percent of real runs, comparing finish rate and cost per tenant. Here I'd do the math: 300 tasks times 3 runs at 65 cents is about 600 dollars, and the noise is about 1.5 points, so I block at 3."
