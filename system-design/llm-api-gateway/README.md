# LLM API Gateway · system design, step by step

Whiteboard (Claude artifact): https://claude.ai/artifact/AMM44c6PNxUMb7baaMyuXN · PDF: [llm-api-gateway.pdf](llm-api-gateway.pdf)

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
- **usage_event** (`started`, `provider_assigned`, `usage`): (request_id, type, attempt) key, key_hash, org_id, model, prompt_tokens, output_tokens, cost, started_at, finished_at
- **usage_rollup**: (org_id, key_hash, model, minute) → tokens, cost, requests

**Used by the deep dives**

- **bucket** (Redis, DD2): (key_hash, rpm | tpm) → tokens, last refill; reservation:{key_hash}:request_id → reserved tokens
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

- Keys are hashed (SHA-256) before lookup; the plain key is shown once at creation and never stored. Keys carry a checksum, so malformed ones are rejected without any lookup
- Each Gateway keeps an in-memory map key_hash → {org, limits, status}, loaded on first use from a read replica; \~1M active keys × \~200 bytes fits easily
- Every key change (create, revoke, new limits) is appended to a change log in Postgres; each Gateway re-reads the last \~10 s of it every \~1 s (sequences can commit out of order, so the overlap catches late ones), a few hundred cheap queries per second in total, so a revocation takes effect within \~1–2 s. A key loaded on first use is read together with the log position, from the same replica
- Unknown keys: a miss on the replica is checked on the primary (a just-created key may not have replicated), then cached as invalid for \~10 s. Floods of random keys are stopped by the checksum and per-IP limits at the edge

**Why cache in process:** a local lookup takes microseconds; even Redis would add a network round trip to every call

**When things fail:** Postgres replica down → cached keys keep working; new keys are read from another replica or the primary

### Step 2 · DD2 Token limits: reserve, then settle

![Step 2 · DD2 Token limits: reserve, then settle](diagrams/step-2.png)

#### DD2 · Limit tokens you can't count yet

**Problem:** token-per-minute limits need the request's tokens, but output length is only known at the end; counters must be shared by hundreds of Gateway instances in several regions

**Added:** Rate limit store (Redis Cluster per region): token buckets per key, reserve then settle

- One Lua script per request: take 1 from the key's rpm bucket and reserve the estimated tokens from its tpm bucket, recording reservation:{key_hash}:request_id; over either → 429 with Retry-After, nothing taken
- Estimate = prompt tokens (exact tokenizer for our models when short; bytes ÷ 3 otherwise or for providers) + max_tokens, capped at 4k when max_tokens is omitted; any overage is charged at settle, and the bucket may go briefly negative
- Settle when the reply ends, in one script: add (reserved − actual) back to the bucket (negative when the estimate was low; never above the bucket's capacity) and delete the reservation. Reservations live \~1 h, longer than any request, so one is missing only after an earlier settle, a TTL expiry or a Redis failover that lost it; then settle changes nothing (the original debit stands; a rare overage then goes uncounted), so nothing is counted twice. Billing is separate (DD3)
- A Gateway that crashes mid-stream never settles; the over-reservation heals as the bucket refills within a minute (the reservation's TTL only cleans up)
- Keys are spread by hash tag {key_hash}: \~100k script calls/s at peak in total (reserve + settle at the NFR's 50k req/s), each region's share on its own cluster of \~10 shards
- Regions: each region has its own buckets with the key's limit split by its recent traffic share (with a floor, so a quiet region still admits), rebalanced every minute
- Monthly budgets: Flink writes month-to-date spend per key to Redis every \~30 s, next to its buckets (DD3), read in the same script; with Kafka lag a key can overshoot by \~1–2 min of spend

**Why reserve max_tokens:** it never lets a key exceed its limit; clients that set a lower max_tokens get more concurrent requests

**When things fail:** a Redis shard down → its replica takes over in seconds; meanwhile Gateways fail open with a local bucket per instance (limit × 2 ÷ instances, accruing fractionally with a burst of 1, so the total stays near 2× the limit): loose briefly, never an outage

### Step 3 · DD3 Exact metering for billing

![Step 3 · DD3 Exact metering for billing](diagrams/step-3.png)

#### DD3 · Bill every token exactly once

**Problem:** billing must count every token exactly once; a usage row written by the Gateway is lost if it crashes, and third-party providers don't know our request ids

**Added:** Kafka usage topic, Flink, Usage DB (ClickHouse); reconciliation with backend and provider records

- Before calling the backend, the Gateway appends a `started` event (request_id, key, backend) to a local fsynced spool (sub-ms) that is produced to Kafka asynchronously (acks=all, idempotent producer); our request_id goes to providers as metadata where supported, and a `provider_assigned` event records their id when the response starts. When the stream ends, a `usage` event carries the backend's reported tokens (also on disconnect or cancel)
- Flink writes raw events to ClickHouse in a ReplacingMergeTree keyed by (request_id, type, attempt): a failover retry before the first token is a new attempt, and only the attempt that served the client emits `usage`. Replays collapse; invoices read the `usage` rows with FINAL, never the started ones
- Flink dedupes by (request_id, type, attempt) over \~1 h and keeps per-(org, key, model, minute) rollups for dashboards (\~1 min behind) and month-to-date spend in every region's Redis, under the key's {key_hash} tag, for budgets
- Reconciliation each hour, in both directions: `started` events with no `usage`, and backend or provider usage records with no `started`, are matched by request_id (ours, or the provider's id) against our model servers' logs and providers' usage exports. Usage is billed only from real backend counts; anything that can't be matched is flagged, not guessed; superseded failover attempts are expected to have no `usage`
- A client retry is a new request_id and generated new tokens, so it is billed: correct, the model did the work

**Why Kafka + ClickHouse:** a durable log decouples billing from the request path; keying raw rows by request_id makes replays harmless

**When things fail:** Kafka unavailable → events stay in Gateway spools; billing catches up, requests are unaffected

### Step 4 · DD4 Routing and failover across backends

![Step 4 · DD4 Routing and failover across backends](diagrams/step-4.png)

#### DD4 · Keep calls working when a backend fails

**Problem:** a model may be served by several backends (our GPU pools in two regions, a provider's API); one slowing down or failing must not fail every call

**Added:** route config per model alias; health tracking and circuit breakers in the Gateway

- Each alias (e.g. "large-latest") maps to ordered backends with weights; config lives in Postgres and reaches Gateways through the same change log as keys (DD1)
- Orgs can restrict backends (data residency, zero-retention terms); failover only ever picks a backend the org allows
- The Gateway tracks per backend: error rate, time to first token, open streams. Over a threshold → circuit open for \~30 s, traffic shifts to the next backend
- Retries only before the first token is sent: after that, the client has partial output, so the stream ends with an error event and the client decides
- Per-backend concurrency caps protect our GPU pools (each Gateway holds a weighted share of the cap, rebalanced every few seconds; when the cap is under \~10 per Gateway, shares are too coarse, so those backends use a shared semaphore in the Rate limit store instead, with the cap split per region (so acquire stays a local call): a counted lease per stream, renewed every \~10 s and expiring \~30 s after its Gateway stops renewing; if that Redis is down, every such backend loses its semaphore at once, so each Gateway falls back to a local cap of floor(the region's cap ÷ its Gateways) per backend, and a Gateway whose share is 0 sends that traffic to the next allowed backend: possibly under-used for a while, never overloaded); when every allowed backend is at its cap, the Gateway returns 429 (overloaded) rather than queueing for minutes. Paid tiers draw from reserved concurrency first
- The Gateway is stateless (state in Redis, Kafka, Postgres), runs in several zones per region behind an L4 load balancer, and streams through without buffering

**Why fail over only before the first token:** after tokens have been streamed, switching backends would splice two different answers together

**When things fail:** all allowed backends for a model down → fast 503 with Retry-After; other models are unaffected
