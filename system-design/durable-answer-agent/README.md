# Durable Answer Agent · system design, step by step

**Company tags:** `Perplexity`

PDF: [durable-answer-agent.pdf](durable-answer-agent.pdf)

> Part 2 · Design: a query becomes a row in the jobs DB plus an append-only event log; stateless workers lease queries, replay finished steps from the log instead of paying for them again, and checkpoint the streamed answer every \~2 s; clients follow any query over SSE from any API server and reconnect with the last event id; provider calls go through a client library with timeouts, retries, circuit breakers, a fallback provider and per-worker quota shares, and cancel stops new paid calls within \~10 s

Related: [AI Agent Platform](../ai-agent-platform/README.md) (event log, fenced leases, live streaming for general agent runs), [LLM API Gateway](../llm-api-gateway/README.md) (routing and failover across backends as a shared service) and [LLM Web Search](../ai-llm-web-search/README.md) (what one search step does inside). This design focuses on what differs: one kind of job, small enough to run on the SQL database we already have, and a single answer stream that must survive crashes and reconnects.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. A user asks a question and gets a query id at once; the agent then runs many search and LLM steps, for up to several minutes
2. The user sees live progress (steps, sources found) and the answer as it streams
3. The user can close the app and come back, on the same or another device, and continue from where they left off, or read the finished answer with citations
4. The user can cancel a running query

Below the line: the search index and ranking, answer quality and prompts, follow-up conversations, billing, safety of page content (see LLM Web Search)

### Non-functional requirements

- **Durable:** an accepted query is never lost; a worker crash costs only the calls in flight and \~30 s, never the paid steps already finished
- **Live:** a step shows up within \~1 s of finishing; answer text lags the model by < 300 ms; a reconnect shows every missed event once, with no gaps or duplicates
- **Resilient to providers:** a provider outage or rate limit slows queries down, it doesn't fail them; ≥ 99% of queries finish
- **Bounded cost:** each query has a step, token and time budget; a cancelled query starts no new paid call and stops the one in flight within \~10 s
- **Scale (assumed):** 2M deep queries/day (\~23/s on average, \~70/s at peak); a query takes \~3 min and \~20 steps (\~10 searches, \~10 LLM calls, the last one streams a \~30 s answer); \~13k queries running at peak (70/s × 180 s); \~1,400 provider calls/s at peak (700 search, 700 LLM)

### API

- POST /queries {question, idempotency_key} → {query_id, state}
- GET /queries/{query_id} → state, steps so far, answer (partial or final), citations
- GET /queries/{query_id}/events (SSE; Last-Event-ID to resume) → step events and answer chunks
- POST /queries/{query_id}:cancel

### Entities

- **query** (jobs DB, SQL): query_id PK, user_id, idempotency_key (unique per user), question, state (queued / running / done / failed / cancelled), lease_owner, lease_epoch, lease_expires_at, attempts (claims after an expired lease; fail at 3), run_after, cancel_requested, budget used (steps, tokens), code_version, answer uri
- **event** (jobs DB, partitioned by day): (query_id, seq) PK, type (step_started / step_done / answer_text / waiting / reset / done / failed / cancelled), step_no, payload (inline ≤ 8 KB, else object store uri), provider, tokens; the one log for both resume and reconnect
- **blob** (object store): large step outputs (search results, fetched pages) and the final answer

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · ask:** the API server starts the agent loop as an in-memory task and returns a query_id

**Core 2 · progress and answer:** the task keeps steps and answer text in memory; the client polls the same server (sticky session)

**Core 3 · come back:** works only while that server is up and the client reaches the same server

**Core 4 · cancel:** the server stops the in-memory task

**Why start here:** it is today's service with a query id added; the simplest thing that meets every functional requirement, then fix the problems one by one

**Problems:**

1. A crash or a deploy loses every running query on that server, with all the LLM and search calls already paid for
2. Progress and the answer live in one process: a client that reconnects to another server, or after a restart, sees nothing; polling misses tokens
3. One timeout or 429 from a provider fails the whole query; a slow provider holds it forever; cancel can't reach a query on another server

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Durable job state and step checkpoints

![Step 1 · DD1 Durable job state and step checkpoints](diagrams/step-1.png)

#### DD1 · A worker crash costs one call, not the query

**Problem:** the agent loop's only state is in process memory, so any crash or deploy loses the query and the money spent on it

**Changed:** a query is a row plus an append-only event log in the jobs DB; stateless agent workers lease a query, rebuild it by replaying the log, and record each step before and after its call

- **Submit:** POST /queries inserts the query (queued) with (user_id, idempotency_key) unique, so a retried submit returns the same query_id; the API server does nothing else
- **Claim:** each worker polls every \~1 s: select up to 20 queries that are queued, or running with an expired lease, whose run_after has passed and whose code_version is empty (never claimed) or the worker's own, FOR UPDATE SKIP LOCKED; it sets lease_owner, lease_epoch + 1 and lease_expires_at = now + 30 s, and every 10 s renews all its leases in one UPDATE … WHERE lease_owner = me, which also returns cancel flags (4 statements/s, not 1.3k calls/s). The table is the queue, so there is no separate queue to keep in sync
- **Fencing:** every append reads the query row FOR SHARE and inserts only if its lease_epoch is still mine and (query_id, seq) is new; the share lock makes an append wait for a claim in progress, so a worker that lost its lease gets an error and drops the query, never a write after the new owner read the log
- **Step checkpoint:** before a call, append step_started (step_no, input hash); after it, append step_done with the output (over 8 KB → object store, uri in the event). Steps in parallel (5 searches at once) get their own step_no
- **Replay:** a worker that takes over reads the log (\~55 events, one range read) and reruns the agent loop's code; each step_no that has step_done returns the stored output with no call, so the loop makes the same decisions and pays nothing again. step_started without step_done is redone: searches and LLM calls are reads, so redoing one costs money but has no side effect. The first claim pins the query to that worker's code_version; a deploy keeps the old version running until its queries finish (minutes). A query whose version has no live workers (its lease expiry or run_after passed over 1 min ago) keeps its pin, and any worker's poll marks it failed (under the row lock, bumping lease_epoch as cancel does, so a stale owner can't append after it) with its partial answer, reason "version retired", and a failed event is appended so watchers see it end; this also covers a rollback or a crash-looping version, accepted because such queries are rare and the user can re-ask; replay never crosses versions, so a stored output always matches its step
- **Answer checkpoint:** the final answer streams for \~30 s; every \~2 s the worker appends answer_text (text so far and its offset). After a crash the new worker calls the LLM with the same prompt and the saved text as the start of its reply, so it pays only for the rest, and appends reset(offset) so clients cut back to that point (DD2)
- **Budget:** the step_started insert also checks the query's budget (40 steps, 400k tokens, 10 min; LLM steps capped lower while a provider breaker is open, DD3); over it, the worker writes the best answer it can from the steps so far

**Size:** \~55 events per query (20 steps × 2, \~15 answer checkpoints, start and end); peak 70 queries/s × 55 ≈ 4k inserts/s, average \~1.3k/s; 2M × 55 = 110M rows/day × \~2 KB ≈ 220 GB/day, kept 7 days (\~1.5 TB) in daily partitions, then only the query row and the answer stay. Object store: \~500 KB of search results per query ≈ 1 TB/day. Workers: 13k running queries mostly wait on providers; async workers hold \~500 each, so 26 are enough and we run 40 across zones. Claim polling: 40 workers × 1/s, nothing for the DB

**When things fail:** a worker dies → its lease expires within 30 s, another worker claims the query and replays it; the calls in flight are made again (one LLM call or a few searches). The jobs DB primary fails → a synchronous standby takes over in \~30 s with no committed event lost (so seqs the stream cache showed stay valid); that would outlast most 30 s leases, so its first statement pushes lease_expires_at to now + 30 s on all running rows before any claim, and the owners keep their queries and retry appends. A query whose replay crashes 3 times is marked failed with its partial answer, and a failed event is appended so watchers see it end

**Trade-off:** I chose the SQL database we already run as job table, queue and log, because 4k inserts/s fits one primary and there is one kind of job. A workflow engine, or a log store plus a separate queue, is better with many workflow types, timers and signals, or past \~10k events/s; I'd switch then rather than rebuild those features by hand.

**In the interview:** "Each query is a row plus an append-only event log in the SQL database we already run, which is also the queue. Workers claim with SKIP LOCKED under a 30-second lease with an epoch, and every append checks that epoch, so a worker that lost its lease can't write. I log step_started before each provider call and step_done with the output after it. On a crash, another worker replays the log, and each finished step returns its stored output with no call, so paid steps never repeat; only the call in flight is redone, which is safe because they're reads. The answer is checkpointed every 2 seconds, so a resumed answer pays only for the rest. I'd switch to a workflow engine for many workflow types or past 10k events a second. Here I'd do the math: 55 events per query at 70 queries a second is about 4k inserts a second, which fits one primary."

### Step 2 · DD2 Stream progress to clients that reconnect

![Step 2 · DD2 Stream progress to clients that reconnect](diagrams/step-2.png)

#### DD2 · Leave, come back, miss nothing

**Problem:** the worker running a query and the API server holding the client's connection are different machines; the client may disconnect at any time and come back to any server

**Changed:** committed events have a seq in the jobs DB; the worker also appends each event and each \~100 ms answer chunk to a per-query log in an in-memory stream cache; any API server tails it over SSE and fills gaps from the jobs DB

- **Two kinds of entries:** step events and answer checkpoints are durable (seq in the jobs DB); answer chunks are best-effort and carry only their text offset. The worker writes the DB first and the stream cache second, so the cache never shows something the log doesn't have
- **Event id:** the SSE id is "seq:offset" (last committed seq, answer offset). The client keeps the last one it rendered
- **Reconnect:** the API server first opens the stream cache tail (from its oldest kept entry), then reads events after seq from the jobs DB and sends the newest answer_text past the client's offset, then the tailed entries; events are deduped by seq and chunks by offset, so nothing is missed between the two reads and nothing shows twice
- **Reset:** after a worker crash the stream gets reset(offset) (DD1); clients cut their text back to the checkpoint and the new chunks continue from there. Every cache entry carries the writer's lease_epoch and reset carries the new one, so API servers drop entries from an older epoch: a worker that lost its lease but still reaches the cache can't mix its chunks into the new answer (it stops writing once a renewal or append is refused)
- **Come back later:** the query is done → GET /queries/{id} returns the final answer and citations from the query row and object store, no stream needed. Several devices can watch the same query; each connection tails on its own
- **Auth:** the API server checks that the user owns the query when the connection opens; query ids are random, so they can't be guessed

**Size:** \~2,100 answers streaming at peak (70/s × 30 s) × 10 chunks/s = 21k chunk appends/s, plus \~2.8k step events and \~1k checkpoints ≈ 25k appends/s; 3 cache shards by query_id (\~8k/s each). Memory: last 500 entries × \~200 B = 100 KB per query × 13k ≈ 1.3 GB. Connections: \~15k open SSE streams at peak; one API server holds \~10k idle connections, we run 6 across zones

**When things fail:** an API server dies → the client reconnects to another one with its event id and misses nothing. A stream cache shard is lost → API servers fall back to polling the jobs DB every \~1 s for those queries; only chunks newer than the last 2 s checkpoint go missing, and the next checkpoint fills them in. A slow client → the server skips chunks and sends the latest answer_text instead of buffering without limit

**Trade-off:** I chose SSE plus a stream cache because the stream is one-way and the cache keeps tokens off the database. The database's own notify, with no new component, is enough for the \~4k committed events/s; I'd use it alone if the answer were shown only when finished, and switch to WebSockets only if the client had to send more than cancel.

**In the interview:** "The worker writes each event to the jobs DB first, then to a per-query stream cache, plus answer chunks every 100 ms. Any API server tails that cache over SSE. The event id is the last committed seq plus the answer offset. On reconnect the server opens the cache tail first, then reads events after that seq from the DB and the newest answer checkpoint, deduping by seq and offset, so nothing is missed or shown twice. After a worker crash the stream gets a reset to the checkpoint, and entries from an older lease epoch are dropped. I chose SSE plus a cache because the stream is one way and the cache keeps tokens off the database; I'd use WebSockets only if the client sent more than cancel. If a cache shard is lost, servers poll the DB every second. Here I'd do the math: 2,100 answers streaming at peak times 10 chunks a second, plus events, is about 25k appends a second on 3 shards."

### Step 3 · DD3 Flaky providers, rate limits and cancel

![Step 3 · DD3 Flaky providers, rate limits and cancel](diagrams/step-3.png)

#### DD3 · A provider failing slows queries down, it doesn't fail them

**Problem:** each query makes \~20 calls to outside providers that time out, return 5xx and 429, or slow down; one failure must not fail the query, a waiting query must not hold a worker, and cancel must stop the spending

**Changed:** every provider call goes through a client library in the worker: timeouts per call kind, bounded retries, a circuit breaker per provider with an ordered fallback, a per-worker share of each provider's quota, and a cancel check before each paid call

- **Timeouts:** search 5 s; LLM: 10 s to the first token, 15 s between tokens, 120 s in total. A stuck call is cut and counted as a failure, never waited on forever
- **Retries:** timeouts, 5xx and 429 are retried up to 3 times with exponential backoff and jitter, honoring Retry-After; a 400 (bad request, prompt too long) is not retried, it goes back to the agent loop as a step error (shrink the context, skip the source)
- **Fallback:** each call kind has an ordered list: LLM A then B, search A then B. A breaker per provider opens when errors pass 20% over 30 s or p95 latency doubles; for 30 s calls go to the next provider, then a few probe calls test the first again. The provider used is recorded in step_done, and replay reuses the stored output, so a fallback never makes replay differ
- **Mid-answer fallback:** if the answer stream breaks, the retry or the fallback continues from the last checkpoint with the saved text as the start of the reply, the same as crash resume (DD1)
- **Quota share:** each provider's rate limit is split across live workers (limit ÷ workers, counted from lease heartbeats every 10 s), so a worker checks a local token bucket, not a shared store. A call that would pass its share waits in the worker up to 30 s; longer, the worker appends a waiting event (users see "waiting for provider"), sets run_after, and puts the query back to queued with no lease, so a parked query holds no worker and a resume doesn't count as a crash attempt
- **Cancel:** POST cancel sets cancel_requested in one transaction; if the query has no live lease (queued or parked) it also sets state cancelled, bumps lease_epoch (fencing out a worker whose lease just expired) and appends the cancelled event under the row lock, else the worker appends it when it sees the flag. The step_started insert reads the flag in the DB and the client's check before every paid call, retries included, reads the flag from the last renewal, so no new paid call starts more than \~10 s after it; the lease renewal (every 10 s) returns the flag and aborts the call in flight, and the provider stops billing tokens once the stream is closed

**Size:** peak 700 LLM calls/s against provider A's 1,000/s quota (25/s per worker × 40); with \~3% transient errors, retries add \~3%. A down → B's 500/s quota can't carry 700/s for long, so while A's breaker is open the budget caps LLM steps at 6 per query (\~10 on average normally; 70/s × 6 × 1.03 retries ≈ 430/s fits B's 500/s); short bursts wait or park, so queries slow down and get a little shallower instead of failing. Search: 700/s split the same way. Cancel: new calls and the call in flight both stop within \~10 s (one LLM call at most)

**When things fail:** provider A slow but not failing → the time-to-first-token timeout and the latency breaker move traffic to B; both LLM providers down → queries park with run_after and resume when a probe succeeds; a query that hits its 10 min budget while parked can't call an LLM to write an answer, so it finishes with the answer text already checkpointed, marked partial, or fails as "providers unavailable" if no answer was started. A cancel during a retry backoff → the client's check before the retry sees the flag once a renewal (≤ 10 s) brings it, so the retry doesn't run

**Trade-off:** I chose a library in each worker with local quota shares, because the workers are the only callers and the shares need no shared store. A separate LLM gateway service with central quotas is better when several services share the same providers and quotas; I'd move these calls behind one then.

**In the interview:** "Provider calls go through a library in the worker. Each call kind has a timeout, 5 seconds for search. Timeouts, 5xx and 429s are retried up to 3 times with backoff; a 400 becomes a step error. A breaker per provider opens at 20% errors or doubled latency and falls back to the second provider; replay reuses the stored output, so it never differs. Each worker keeps a local quota share; a wait over 30 seconds parks the query, so it holds no worker. Cancel sets a flag that lease renewals return every 10 seconds, so paid calls stop within about 10 seconds. I chose a library since the workers are the only callers; I'd use an LLM gateway once several services share providers. Here I'd do the math: peak is 700 LLM calls a second against A's 1,000 quota; B's 500 can't carry 700, so while A is down the budget caps LLM steps at 6 per query, about 430 a second, and queries get shallower instead of failing."
