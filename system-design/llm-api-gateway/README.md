# LLM API Gateway · system design, step by step

**Company tags:** `Scale AI` `Perplexity`

Whiteboard (Claude artifact): https://claude.ai/artifact/RDSaQ9xYFQoHzQRhLeVYy1 · PDF: [llm-api-gateway.pdf](llm-api-gateway.pdf)

> Part 2 · Design: cached key checks, token-based limits with reserve-and-settle, exact usage metering through Kafka

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; no interviewer list was given):

1. Developers call many models (ours and third-party providers) through one API with an API key
2. Each key has limits (requests and tokens per minute, monthly spend) that are enforced
3. Every request's token usage is metered for billing and per-key dashboards

Below the line: response caching, prompt logging for debugging, fine-grained model permissions

### Non-functional requirements

- **Low overhead:** the gateway adds < 20 ms p99 before the model is called
- **Availability:** 99.99%: the gateway is in front of every request, so it must not be the outage
- **Accurate billing:** every generated token is billed exactly once, even across crashes and retries; dashboards may lag a minute
- **Scale:** \~50k requests/s at peak, \~5M output tokens/s, \~1M active API keys

### API

**Core**

- POST /v1/chat/completions {model, messages, max_tokens, stream} with Authorization: Bearer <api key> → completion (SSE when streaming); response headers carry remaining limits; final event carries usage
- GET /v1/usage?key=&from=&to=&granularity=minute|day → tokens and cost per model

**Below the line**

- POST /v1/keys · DELETE /v1/keys/{id} (rotate, revoke) · PUT /v1/keys/{id}/limits

Auth: API key (only its hash is stored); the usage API uses the console login

### Entities

**Core**

- **api_key**: key_hash PK, org_id, project_id, status (active / revoked), limits {rpm, tpm, monthly_budget}
- **usage_event** (`started`, `usage`): (request_id, type, attempt) key, key_hash, org_id, model, backend, region, prompt_tokens, output_tokens, cost, ts (request start, gives the rollup minute), inserted_at
- **usage_rollup**: (org_id, key_hash, model, granularity minute | day, period_start) → tokens, cost, requests (minutes rebuilt from deduped `usage` rows, days from those minutes, DD3)

**Used by the deep dives**

- **bucket** (Redis, DD2): (key_hash, rpm | tpm) → tokens, last refill; mtd_spend:{key_hash}; region_share:{key_hash} (this region's split, no TTL); streams:{backend} (DD4): Gateway → open streams, reported_at
- **model route** (DD4): model alias → ordered backends (our pools, provider regions), concurrency cap; per-org allowed backends
- **change log** (DD1): seq → (kind: key | route, id), committed_at

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · one API:** the client calls the Gateway, which looks up the key in Postgres, picks the backend for the model, forwards the request and streams the answer back

**Core 2 · limits:** the Gateway counts requests and tokens per key in Postgres and refuses with 429 when over

**Core 3 · metering:** each finished request writes a usage row; billing sums them monthly

**Why start here:** the shortest path that covers all three; make it clear first, then fix problems one at a time

**Problems:**

1. A database read per request for the key adds latency and makes Postgres the bottleneck at 50k/s
2. Output tokens aren't known until the reply ends, so token limits checked up front are wrong, and updating counters in Postgres per request doesn't scale
3. A crash between the reply and the usage write loses billing; a retry can bill twice
4. When a backend slows or fails, every call to that model fails with it

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Fast auth: key cache and instant revocation

![Step 1 · DD1 Fast auth: key cache and instant revocation](diagrams/step-1.png)

#### DD1 · Check every key in microseconds

**Problem:** a key check on every request must take microseconds, yet a revoked key must stop working within seconds

**Changed:** Gateway instances cache keys in memory and poll a change log

- Keys are hashed (SHA-256) before lookup; the plain key is shown once and never stored. A checksum in the key, an HMAC with a server secret, rejects forged or malformed keys without any lookup, so only keys we issued can reach the primary
- Each Gateway keeps key_hash → {org, limits, status} in memory, loaded on first use from a read replica
- Every key change (create, revoke, new limits) is appended to a change log in Postgres; each Gateway polls it every \~1 s, starting 10 s before the last change it has read (the overlap catches out-of-order commits), so a revocation applies within \~1–2 s, and after a gap of any length the next poll reads everything it missed. As a backstop, every \~5 min it re-reads the last hour of the log, for a commit that landed more than 10 s late
- Unknown key: a replica miss is checked on the primary (a just-created key may not have replicated), then cached as invalid for \~10 s

**Size:** \~1M active keys × \~200 B ≈ 200 MB per Gateway; polling is a few hundred cheap queries/s in total

**When things fail:** Postgres replica down → polls and new keys go to another replica or the primary; if none answers, cached keys keep working, and revocations wait until polling is back

**Trade-off:** I chose an in-process cache plus polling a change log because keys fit in memory, lookups take microseconds and it adds no new system. Redis lookups or pushed invalidations (pub/sub) are better when revocation must be sub-second or keys don't fit in memory; I'd switch if polling load on Postgres passed a few thousand queries/s.

**In the interview:** "Every Gateway keeps the keys in memory, loaded on first use from a read replica. Keys are SHA-256 hashed before lookup, and an HMAC checksum in the key rejects forged ones without a lookup, so fake keys never reach the primary. Every key change goes into a Postgres change log, and each Gateway polls it every second from 10 seconds before the last change it read; the overlap catches out-of-order commits, and a Gateway that was cut off catches up. A revocation applies within 1 to 2 seconds. A replica miss is checked on the primary, since a new key may not have replicated, then cached as invalid for 10 seconds. If the replica is down, cached keys still work. I chose an in-process cache plus polling over Redis or pub/sub because keys fit in memory and it adds no system; I'd switch for sub-second revocation. Here I'd do the math: 1M active keys at about 200 bytes is 200 MB per Gateway, so a check is a memory lookup in microseconds."

### Step 2 · DD2 Token limits: reserve, then settle

![Step 2 · DD2 Token limits: reserve, then settle](diagrams/step-2.png)

#### DD2 · Limit tokens you can't count yet

**Problem:** token limits need the request's tokens, but output length is only known at the end; counters are shared by hundreds of Gateways

**Added:** Rate limit store (Redis Cluster per region): token buckets per key, reserve then settle

- One Lua script per request: take 1 from the rpm bucket and reserve the estimate from the tpm bucket; an estimate above the key's whole tpm limit → 400, since it could never fit; either one empty → 429 with Retry-After; otherwise admit even if tpm goes negative, so a request bigger than the region's share still starts
- Estimate = prompt bytes ÷ 3 (a slightly high guess at prompt tokens, no tokenizer on the hot path) + max_tokens (4k if omitted). Settle adds back (reserved − actual), capped at bucket capacity; sent once, never retried (a lost settle only under-admits until the bucket refills). A retry before the first token settles the failed attempt first. A crashed Gateway never settles; the bucket just refills, in \~1 min or longer if tpm went negative
- Regions (3 Gateway regions): each gets 10% of the key's limit (e.g. 10 rpm of a 100 rpm key) so an idle region can still start; the other 70% splits by each region's share of the key's usage in the last minute, which the DD3 job computes from `usage` rows every \~30 s and writes to each region's Redis (no usage in the last minute → the last split stays; equal for a new key)
- Monthly budgets: a scheduled job writes month-to-date spend per key to Redis every \~30 s (DD3), read by the same script; overshoot ≤ \~1 min of spend

**Size:** \~100k script calls/s at peak (reserve + settle), spread by {key_hash} over \~10 shards per region

**When things fail:** a Redis shard down → its replica takes over in seconds; meanwhile each Gateway fails open with a local bucket of limit × 2 ÷ Gateways: it debits the estimate at admission, settles to actual at the end, and admits while the balance is > 0 (may go negative), so the fleet stays near 2× the limit (100k tpm, 300 Gateways → \~667 tpm each)

**Trade-off:** I chose reserve-then-settle because it's one Lua call each way, a key can overshoot its limit by at most one request per region, and it corrects to actual usage. Charging only actual tokens after the reply is simpler and better when limits are loose; I'd switch if clients complained that reserving max_tokens cuts their concurrency.

**In the interview:** "Output length is only known at the end, so I reserve, then settle. One Lua script takes one from the requests bucket and reserves prompt bytes divided by 3 plus max_tokens from the tokens bucket; an empty bucket is a 429. At stream end I add back reserved minus actual, once, never retried; a crashed Gateway never settles, so its reservation just refills over time. Each region gets a 10% floor and splits the rest by its share of last minute's usage, written by the metering job. If a Redis shard fails, each Gateway fails open with a local bucket of twice the limit divided by Gateways, so the fleet stays near 2 times the limit. I chose this over charging only actual tokens after the reply because it caps overshoot; I'd switch if clients complained that reserving max_tokens cuts their concurrency. Here I'd do the math: 50k requests a second is about 100k script calls with reserve and settle, spread over about 10 shards per region."

### Step 3 · DD3 Exact metering for billing

![Step 3 · DD3 Exact metering for billing](diagrams/step-3.png)

#### DD3 · Bill every token exactly once

**Problem:** billing must count every token exactly once; a usage row written by the Gateway is lost if it crashes, and third-party providers don't know our request ids

**Added:** Kafka usage topic; Usage DB (ClickHouse) consuming Kafka directly; daily reconciliation

- Before calling the backend, the Gateway appends a `started` event (request_id, key, backend) to a local fsynced spool, produced to Kafka async (acks=all). At stream end (or disconnect/cancel), a `usage` event carries the backend's token counts
- A Kafka engine table + materialized view feed a ReplacingMergeTree keyed by (request_id, type, attempt), so replays collapse; invoices read `usage` rows with FINAL, never `started`. A failover retry is a new attempt; only the serving attempt emits `usage`
- Rollups are not a materialized view, because a view sums each insert before the merge drops replayed duplicates. Every \~30 s a scheduled job finds the minutes (by ts) touched by rows inserted since its last run, with \~1 min of overlap so a slow insert is not missed (inserted_at, so late spool replays and reconciliation writes count; recomputing a minute twice is harmless), recomputes those minutes' per-(org, key, model) rollups from `usage` rows with FINAL into a ReplacingMergeTree keyed by (org, key, model, granularity, period_start), then recomputes the touched days' day rows from their minute rows, and pushes month-to-date spend (sum of the month's day rows, at most 31 per key and model, read with FINAL) and each region's share of every key's last-minute usage to Redis (DD2). Each run reads only the touched days' minutes (usually just today's), never the whole month. Dashboards run \~1 min behind
- Daily reconciliation by request_id (sent to providers as metadata) against our model servers' logs and providers' usage exports: a request_id with no `usage` at all (Gateway crashed mid-stream) gets the usage event of its highest attempt written from the backend record; its earlier attempts are failed failovers and are skipped, never billed; only a highest attempt with no backend record, or backend records with no `started`, are flagged, never guessed

**Size:** 50k req/s × 2 events × \~200 B ≈ 20 MB/s into Kafka

**When things fail:** Kafka unavailable → events stay in Gateway spools; billing catches up, requests are unaffected

**Trade-off:** I chose ClickHouse consuming Kafka directly because ReplacingMergeTree dedupes by request_id and a scheduled SQL job rebuilds rollups from the deduped rows, so there's no stream job to run. Flink is better for second-level spend alerts or joins across streams; I'd switch if budgets had to stop keys within seconds or rollups outgrew SQL.

**In the interview:** "Before calling the backend, the Gateway writes a started event to a local fsynced spool, produced to Kafka, and at stream end a usage event with the backend's token counts. ClickHouse consumes Kafka into a ReplacingMergeTree keyed by request id, type and attempt, so replays collapse. If Kafka is down, events wait in the spools. If a Gateway crashes mid-stream, daily reconciliation against our server logs and provider exports writes the missing usage for the highest attempt only, since earlier attempts were failed failovers, and flags the rest. Rollups and month-to-date spend come from a job that every 30 seconds recomputes touched minutes from deduped rows, then their day totals, so a replay never double-counts. I chose ClickHouse plus that job over Flink because there's no stream job to run; I'd switch if budgets had to stop keys within seconds. Here I'd do the math: 50k requests a second times 2 events at about 200 bytes is 20 MB a second into Kafka."

### Step 4 · DD4 Routing and failover across backends

![Step 4 · DD4 Routing and failover across backends](diagrams/step-4.png)

#### DD4 · Keep calls working when a backend fails

**Problem:** a model may be served by several backends (our GPU pools in two regions, a provider's API); one slowing down or failing must not fail every call

**Added:** route config per model alias; health tracking, circuit breakers and concurrency shares in the Gateway

- Each alias (e.g. "large-latest") maps to ordered backends with weights; config lives in Postgres and reaches Gateways through the same change log as keys (DD1). Failover only picks a backend the org allows (data residency, zero retention)
- Per backend, the Gateway tracks error rate, time to first token and open streams; over a threshold → circuit open \~30 s, traffic shifts to the next backend
- Retries only before the first token is sent: after that the stream ends with an error event and the client decides
- Concurrency caps protect our GPU pools: every \~2 s each Gateway reports its open streams per backend to the Rate limit store in that backend's region (one hash per backend, entries older than \~10 s are ignored, so a dead Gateway drops out; one cross-region call per backend, off the request path), so the total it reads covers all 3 Gateway regions, and sets share = own + (cap − total) ÷ Gateways, min 1 (cap 10,000, 300 Gateways → \~33 each). Full → next allowed backend, else 429 (overloaded), never queueing. That Redis down or unreachable → keep the last shares. Size: 300 Gateways every 2 s = 150 writes/s per backend region

**When things fail:** all allowed backends for a model down → fast 503 with Retry-After; other models are unaffected

**Trade-off:** I chose per-Gateway shares because admission is a local counter, and seconds of imbalance are harmless at caps of thousands. A Redis semaphore with leases (renewed \~10 s, expiring \~30 s; on Redis loss a local max(1, cap ÷ Gateways), else 429) is exact and better for small caps: with a minimum of 1 per Gateway, a cap below \~300 (one per Gateway) can't be honored, so route config refuses caps under \~3,000 (\~10 per Gateway); I'd switch to the semaphore if we had to serve them.

**In the interview:** "Each model alias maps to ordered backends, and failover only picks backends the org allows. Per backend each Gateway tracks error rate, time to first token and open streams; past a threshold its circuit opens for 30 seconds. I retry only before the first token; after that the stream ends with an error and the client decides. To protect GPU pools, every 2 seconds each Gateway reports its open streams to Redis in that backend's region, so the total covers all regions, and takes a share of the cap; when full it moves on, else 429, never queues. If that Redis is down, it keeps its last shares. I chose local shares over a Redis semaphore with leases because admission is a local counter; the semaphore is better for small caps. Here I'd do the math: a cap of 10,000 over 300 Gateways is about 33 each, and caps under about 3,000 are rejected, since 300 Gateways need about 10 streams each to share it well."
