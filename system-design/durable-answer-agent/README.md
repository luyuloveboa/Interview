# Durable Answer Agent · system design, step by step

**Company tags:** `Perplexity`

PDF: [durable-answer-agent.pdf](durable-answer-agent.pdf)

> Part 2 · Design: a query becomes a row in the jobs DB plus an append-only event log; stateless workers lease queries, replay finished steps from the log instead of paying for them again, and checkpoint the streamed answer every \~2 s; clients follow any query over SSE from any API server and reconnect with the last event id; provider calls go through a client library with timeouts, retries, circuit breakers and a fallback provider, and cancel stops new paid calls within \~10 s

Related: [AI Agent Platform](../ai-agent-platform/README.md) (general agent runs), [LLM API Gateway](../llm-api-gateway/README.md) (shared provider routing) and [LLM Web Search](../ai-llm-web-search/README.md) (one search step). This design focuses on what differs: one kind of job, small enough for the SQL database we already have, and one answer stream that must survive crashes and reconnects.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. A user asks a question and gets a query id at once; the agent then runs many search and LLM steps, for up to several minutes
2. The user sees live progress (steps, sources found) and the answer as it streams
3. The user can close the app and come back, on the same or another device, and continue from where they left off, or read the finished answer with citations
4. The user can cancel a running query

Below the line: the search index and ranking, writing the prompts, follow-up conversations, billing, safety of page content (see LLM Web Search)

### Non-functional requirements

- **Durable:** an accepted query is never lost; a worker crash costs only the calls in flight and \~30 s, never the paid steps already finished
- **Live:** a step shows up within \~1 s of finishing; answer text lags the model by < 300 ms; a reconnect shows every missed event once, with no gaps or duplicates
- **Resilient to providers:** a provider outage or rate limit slows queries down, it doesn't fail them; ≥ 99% of queries finish
- **Bounded cost:** each query has a step, token and time budget; a cancelled query starts no new paid call and stops the one in flight within \~10 s
- **Scale (assumed):** 2M deep queries/day (\~23/s on average, \~70/s at peak); a query takes \~3 min and \~20 steps (\~10 searches, \~10 LLM calls, the last one streams a \~30 s answer); \~13k queries running at peak (70/s × 180 s); \~1,400 provider calls/s at peak (700 search, 700 LLM)

### API

- POST /queries {question, idempotency_key} → {query_id, state}
- GET /queries?limit=20 → the user's recent queries (query_id, question, state), so another device can find a running one
- GET /queries/{query_id} → state, steps so far, answer (partial or final), citations
- GET /queries/{query_id}/events (SSE; Last-Event-ID to resume) → step events and answer chunks
- POST /queries/{query_id}:cancel

Auth: user session → user_id; every call checks that the query is the caller's

### Entities

- **query** (jobs DB, SQL): query_id PK (time-ordered, so it carries the created day), user_id, idempotency_key (unique per user), question, state (queued / running / done / failed / cancelled), lease_owner, lease_epoch, lease_expires_at, attempts (claims after an expired lease; fail at 3), code_version (set at the first claim), run_after, cancel_requested, budget used (steps, tokens), answer uri; index (user_id, query_id DESC) for the recent-queries list; partial index (run_after) WHERE state is queued or running, for claims
- **event** (jobs DB, partitioned by the query's created day, which query_id carries, so a query that runs past midnight stays in one partition): (created_day, query_id, seq) PK, type (step_started / step_done / answer_text / waiting / reset / done / failed / cancelled), step_no, payload (inline ≤ 8 KB, else object store uri), provider, tokens; the one log for both resume and reconnect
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

**Why start here:** the simplest design that covers the core flows; then fix the problems one by one

**Problems:**

1. A crash or a deploy loses every running query on that server, with all the LLM and search calls already paid for
2. Progress and the answer live in one process: a client that reconnects to another server, or after a restart, sees nothing; polling misses tokens
3. One timeout or 429 from a provider fails the whole query; a slow provider holds it forever; cancel can't reach a query on another server
4. Nobody knows how often the answer is right

**Next:** each deep dive fixes one problem, and Evals fixes the last; new or changed parts are orange

### Step 1 · DD1 Durable job state and step checkpoints

![Step 1 · DD1 Durable job state and step checkpoints](diagrams/step-1.png)

#### DD1 · A worker crash costs one call, not the query

**Problem:** the agent loop's only state is in process memory, so any crash or deploy loses the query and the money spent on it

**Changed:** a query is a row plus an append-only event log in the jobs DB; stateless agent workers lease a query, rebuild it by replaying the log, and record each step before and after its call

- **Submit:** POST /queries inserts the query (queued) with (user_id, idempotency_key) unique, so a retried submit returns the same query_id; the API server does nothing else
- **Claim:** each worker polls every \~1 s: select up to 20 queries that are queued, or running with an expired lease, whose run_after has passed, FOR UPDATE SKIP LOCKED; it sets lease_owner, lease_epoch + 1 and lease_expires_at = run_after = now + 30 s (so polls don't re-read healthy running rows), and every 10 s renews all its leases the same way in one UPDATE … WHERE state = running AND lease_owner = me, which also returns cancel flags. A query keeps the code version that first claimed it, and workers also ship the previous version's loop, so a replay never runs a changed loop over old outputs. The table is the queue, so there is no separate queue to keep in sync
- **Fencing:** every append inserts only if the query's lease_epoch is still mine (checked under a share lock on the query row) and (query_id, seq) is new, so a worker that lost its lease gets an error and drops the query
- **Step checkpoint and replay:** before a call, append step_started (step_no, input hash); after it, append step_done with the output (over 8 KB → object store). A worker that takes over reads the log (\~55 events, one range read) and reruns the agent loop; each step_no that has step_done returns the stored output with no call, so the loop makes the same decisions and pays nothing again. A step_started without step_done is redone: searches and LLM calls are reads, so redoing one costs money but has no side effect. Deploys drain: an old worker stops claiming and finishes its queries before it exits
- **Answer:** the final answer streams for \~30 s; every \~2 s the worker appends answer_text (text so far and its offset) so a reconnecting client can catch up (DD2). After a crash the new worker simply reruns the answer step (one LLM call, \~30 s) and appends reset so clients clear the old text; a retry or fallback of that call does the same (DD3). Before done, code checks each citation against this query's own log (that page was fetched, the quoted text is in it); done and the stored answer carry only the ones that pass, so a made-up source is never shown as a citation
- **Budget:** the step_started insert also checks the query's budget (40 steps, 400k tokens, 10 min; LLM steps capped lower while a provider breaker is open, DD3); over it, the worker writes the best answer it can from the steps so far

**Size:** \~55 events per query (20 steps × 2, \~15 answer checkpoints, start and end); peak 70 queries/s × 55 ≈ 4k event inserts/s (average \~1.3k/s), plus 13k lease renewals every 10 s ≈ 1.3k row updates/s, so \~5.5k writes/s at peak; 2M × 55 = 110M rows/day × \~2 KB ≈ 220 GB/day, kept 7 days (\~1.5 TB) in daily partitions, then only the query row and the answer stay. Workers: 13k running queries mostly wait on providers; async workers hold \~500 each, so 26 are enough and we run 40 across zones

**Cost:** \~10 LLM calls × \~15k input tokens at an assumed $3 per 1M ≈ $0.45, \~5k output tokens at $15 ≈ $0.08, 10 searches at $5 per 1,000 ≈ $0.05: ≈ $0.60 a query, most of which a crash would pay again without the checkpoints

**When things fail:** a worker dies → its lease expires within 30 s, another worker claims the query and replays it; only the calls in flight are made again. The jobs DB primary fails → a synchronous standby takes over in \~30 s with no committed event lost; leases that expired meanwhile are claimed and replayed like a crash. A query whose replay crashes 3 times is marked failed with its partial answer, and a failed event is appended so watchers see it end

**Trade-off:** I chose the SQL database we already run as job table, queue and log, because \~5.5k writes/s at peak fits one primary and there is one kind of job. A workflow engine, or a log store plus a separate queue, is better with many workflow types, timers and signals, or past \~10k events/s; I'd switch then rather than rebuild those features by hand.

**In the interview:** "Each query is a row plus an append-only event log in the SQL database we already run, which is also the queue. Workers claim with SKIP LOCKED under a 30-second lease with an epoch, and every append checks that epoch, so a worker that lost its lease can't write. I log step_started before each provider call and step_done with the output after it. On a crash, another worker replays the log, and each finished step returns its stored output with no call, so paid steps never repeat; only the call in flight is redone, safe because they're reads. If the crash hits the final answer, I rerun that one LLM call and reset the stream. I'd switch to a workflow engine for many workflow types or past 10k events a second. Here I'd do the math: 55 events per query at 70 queries a second is about 4k inserts a second, plus 13k lease renewals every 10 seconds, so about 5.5k writes a second, which fits one primary."

### Step 2 · DD2 Stream progress to clients that reconnect

![Step 2 · DD2 Stream progress to clients that reconnect](diagrams/step-2.png)

#### DD2 · Leave, come back, miss nothing

**Problem:** the worker running a query and the API server holding the client's connection are different machines; the client may disconnect at any time and come back to any server

**Changed:** committed events have a seq in the jobs DB; the worker also appends each event and each \~100 ms answer chunk to a per-query log in an in-memory stream cache; any API server tails it over SSE and fills gaps from the jobs DB

- **Two kinds of entries:** step events and answer checkpoints are durable (seq in the jobs DB); answer chunks are best-effort and carry only their text offset. Step events and checkpoints go to the DB first and the stream cache second, so the cache never shows an event the log lacks; on a seq gap or \~15 s with no entry the API server reads the jobs DB after its last seq, so a crash between the two writes can't hide a done or cancelled event; answer chunks may run up to \~2 s ahead of the last checkpoint
- **Event id and reconnect:** the SSE id is "seq:offset" (last committed seq, answer offset). On reconnect the API server first opens the stream cache tail, then reads events after seq from the jobs DB and sends the newest answer_text since the last reset past the client's offset, then the tailed entries; events are deduped by seq and chunks by offset, so nothing is missed between the two reads and nothing shows twice
- **Reconnect across a reset:** the client's offset belongs to the answer it was watching. If the events after its seq include a reset, the server treats the offset as 0: it sends the reset, then the whole new answer_text
- **Reset:** after a worker crash or an answer retry the stream gets reset (DD1, DD3) and clients clear the answer text. Every cache entry carries the writer's lease_epoch and a reset after a takeover carries the new one, so API servers drop entries from an older epoch: a worker that lost its lease can't mix its chunks into the new answer
- **Come back later:** for a done query, GET /queries/{id} returns the final answer and citations, no stream needed. Another device finds a running query with GET /queries and opens its stream; the API server checks ownership on every connection

**Size:** \~2,100 answers streaming at peak (70/s × 30 s) × 10 chunks/s = 21k chunk appends/s, plus \~2.8k step events and \~1k checkpoints ≈ 25k appends/s; 3 cache shards by query_id (\~8k/s each). Connections: \~15k open SSE streams at peak; one API server holds \~10k idle connections, we run 6 across zones

**When things fail:** an API server dies → the client reconnects to another one with its event id and misses nothing. A stream cache shard is lost → API servers fall back to polling the jobs DB every \~1 s for those queries; only chunks newer than the last 2 s checkpoint go missing, and the next checkpoint fills them in. A slow client → the server skips chunks and sends the latest answer_text

**Trade-off:** I chose SSE plus a stream cache because the stream is one-way and the cache keeps tokens off the database. Polling the jobs DB every \~1 s, with no new component, is enough for the committed events; I'd use it alone if the answer were shown only when finished, and switch to WebSockets only if the client had to send more than cancel.

**In the interview:** "The worker writes each event to the jobs DB first, then to a per-query stream cache, plus answer chunks every 100 ms. Any API server tails that cache over SSE. The event id is the last committed seq plus the answer offset. On reconnect the server opens the cache tail first, then reads events after that seq from the DB and the newest answer checkpoint, deduping by seq and offset, so nothing is missed or shown twice. After a worker crash the stream gets a reset; a client that missed it starts the new answer from offset zero, and entries from an older lease epoch are dropped. I chose SSE plus a cache because the stream is one way and the cache keeps tokens off the database; I'd use WebSockets only if the client sent more than cancel. If a cache shard is lost, servers poll the DB every second, and after 15 quiet seconds they check it anyway. Here I'd do the math: 2,100 answers streaming at peak times 10 chunks a second, plus events, is about 25k appends a second on 3 shards."

### Step 3 · DD3 Flaky providers, rate limits and cancel

![Step 3 · DD3 Flaky providers, rate limits and cancel](diagrams/step-3.png)

#### DD3 · A provider failing slows queries down, it doesn't fail them

**Problem:** each query makes \~20 calls to outside providers that time out, return 5xx and 429, or slow down; one failure must not fail the query, a waiting query must not hold a worker, and cancel must stop the spending

**Changed:** every provider call goes through a client library in the worker: timeouts per call kind, bounded retries, a circuit breaker per provider with an ordered fallback, parking when no provider can serve, and a cancel check before each paid call

- **Timeouts and retries:** search 5 s; LLM: 10 s to the first token, 15 s between tokens, 120 s in total. Timeouts, 5xx and 429 are retried up to 3 times with exponential backoff and jitter, honoring Retry-After; a 400 (bad request, prompt too long) goes back to the agent loop as a step error. A retry or fallback of the streaming answer call first appends reset (as after a crash), so clients clear the partial text instead of getting the new answer spliced onto it
- **Fallback:** each call kind has an ordered list: LLM A then B, search A then B. A breaker per provider opens when errors pass 20% over 30 s or p95 latency doubles; for 30 s calls go to the next provider, then a few probe calls test the first again. The provider used is recorded in step_done, and replay reuses the stored output, so a fallback never makes replay differ
- **Park instead of wait:** when every provider for a call kind is refusing or down for over 30 s, the worker appends a waiting event (users see "waiting for provider"), sets run_after, and puts the query back to queued with no lease, so a parked query holds no worker and a resume doesn't count as a crash attempt
- **Cancel:** POST cancel sets cancel_requested; if the query has no live lease (queued or parked) the same transaction also sets it cancelled, bumps lease_epoch and appends the cancelled event, which the API server then also adds to the stream cache, so other open clients see it, else the worker does when it sees the flag. The step_started insert reads the flag, and the lease renewal every 10 s returns it and aborts the call in flight, so no paid call runs more than \~10 s after cancel

**Size:** peak 700 LLM calls/s against provider A's 1,000/s quota; with \~3% transient errors, retries add \~3%. A down → B's 500/s quota can't carry 700/s for long, so while A's breaker is open the budget caps LLM steps at 6 per query (\~10 on average normally; 70/s × 6 × 1.03 retries ≈ 430/s fits B's 500/s); short bursts retry or park, so queries slow down and get a little shallower instead of failing.

**When things fail:** provider A slow but not failing → the time-to-first-token timeout and the latency breaker move traffic to B; both LLM providers down → queries park with run_after and resume when a probe succeeds; a query that hits its 10 min budget while parked finishes with the answer text already checkpointed, marked partial, or fails as "providers unavailable" if no answer was started

**Trade-off:** I chose a library in each worker, because the workers are the only callers and the fallback and breakers need no shared store. A separate LLM gateway service with central quotas is better when several services share the same providers and quotas; I'd move these calls behind one then.

**In the interview:** "Provider calls go through a library in the worker. Search times out at 5 seconds. Timeouts, 5xx and 429s are retried up to 3 times with backoff; a 400 becomes a step error. A breaker per provider opens at 20% errors or doubled latency and falls back to the second provider; a retry or fallback mid-answer first appends reset, so clients clear the partial text. If every provider refuses for over 30 seconds, the query parks with run_after, so it holds no worker. Cancel sets a flag that the lease renewal returns every 10 seconds, so paid calls stop within about 10 seconds. I chose a library since the workers are the only callers; I'd use an LLM gateway once several services share providers. Here I'd do the math: peak is 700 LLM calls a second against A's 1,000 quota; B's 500 can't carry 700, so while A is down the budget caps LLM steps at 6 per query, about 430 a second, and queries get shallower instead of failing."

### Evals · Is the answer right, also in an outage?

**Problem:** when provider A is down, this design moves to provider B and cuts LLM steps to 6 on its own, so that mode needs a score as much as a new prompt does

- **Bar:** ≥ 85% of answers right with every claim backed by its source, ≤ 3 points below today's version, cost and time per query ≤ 10% above; in outage mode ≤ 10 points below normal, else DD3 should keep 10 steps and park what doesn't fit B's quota. Never, whatever the average: a citation of a page this query never fetched
- **Cases:** \~400 questions with a reference answer that a person checked: single facts, comparisons, news with the date in the question, vague ones, some with no good answer, where it should say so; 100 held out from tuning
- **Grading:** code checks citations against the query's own log. A judge model from a third vendor compares the answer with the reference and each claim with its source, once it agrees with people on ≥ 90% of 200 answers
- **Old vs new:** both see recorded searches and pages (a new search runs live, cut off at the recording date, and is recorded for both), 3 runs each; then 5% of queries, watching cancels and repeated questions. Confirmed mistakes join the set without personal details

**Size:** 400 × 3 runs × \~$0.60 ≈ $700 per version, plus \~$500 for outage mode (6 LLM steps ≈ $0.40). If 1 question in 5 flips between runs, the noise is \~1.3 points, so the limit is 3

**In the interview:** "This design changes the answer on its own: when provider A is down, it moves to provider B and cuts the LLM steps to 6, so I score that mode too. I keep about 400 questions with reference answers a person checked: single facts, comparisons, news with a date, and some with no good answer. Code checks that every citation is a page this query fetched. A judge model compares the answer with the reference and each claim with its source; it's from a third vendor, so it doesn't favor A or B, and I trust it only once it agrees with people. Old and new see the same recorded searches, 3 runs each, and I block on a drop of more than 3 points. If outage mode loses more than 10, I'd park queries instead of answering badly. Then 5 percent of traffic, and confirmed mistakes join the set. Here I'd do the math: 400 questions times 3 runs at 60 cents is about 700 dollars a version, about 1,200 with outage mode."
