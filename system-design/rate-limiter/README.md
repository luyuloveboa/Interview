# Rate Limiter · system design, step by step

**Company tags:** `Google` `xAI` `Salesforce`

Whiteboard (Claude artifact): https://claude.ai/artifact/Wg92MXWRTEs5pWVEfNTR6h · PDF: [rate-limiter.pdf](rate-limiter.pdf)

> Part 2 · Design: token buckets in a sharded Redis, checked at the API gateway

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (server-side, per HTTP request, for a social media platform's API):

1. The system should identify clients by user ID, IP address, or API key to apply appropriate limits
2. The system should limit HTTP requests based on configurable rules (e.g., 100 API requests per minute per user)
3. When limits are exceeded, the system should reject requests with HTTP 429 and include helpful headers (rate limit remaining, reset time)

Out of scope: complex querying or analytics on rate limit data, long-term persistence of rate limiting data

### Non-functional requirements

- **Low latency:** the check adds < 10 ms per request (p99)
- **Availability over consistency:** a brief over-limit (a few extra requests) is fine; the limiter never takes the API down (only endpoints marked fail-closed, such as login, refuse while it's out)
- **Accurate across instances:** a limit holds across all gateway instances in a region, not per instance
- **Scale:** 100M daily users; \~1M requests/s at peak

### API

**Core**

- check(request) → for each matching (rule, client key): allowed, remaining, reset_at; the gateway calls it on every request
- Responses carry X-RateLimit-Limit / Remaining / Reset for the most restrictive rule (Reset = when its bucket is full again); a rejected request is HTTP 429 with Retry-After (when one token is back)

**Below the line**

- Admin CLI: ratelimit rules publish rules.yaml (scope, limit, window, burst, fail_mode, overrides per client key) (ops only, DD4; rejects a burst under 1 s of refill, DD2)

Auth: clients send an API key or a user token; the IP comes from our load balancer

### Entities

**Core**

- **rule**: rule_id PK, scope (client type: user / IP / API key; endpoint or all; tier), limit, window, burst, fail_mode (open / closed), overrides per client key (a partner's own limit, which the gateway passes to the script in place of the rule's)

**Used by the deep dives**

- **bucket** (Redis): key = {client key}:rule_id, braces = Redis hash tag → tokens, last_refill; expires when idle. The client key is built per rule from its client type (user:123, ip:1.2.3.4, key:abc); one request can match several rules (per user, per IP, per endpoint), each with its own bucket
- **rule set** (Redis, DD4): rules:v{n} = the whole rule set as one blob; rules:current = n

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · identify:** client → API gateway, which finds the rules that match the request and builds each rule's client key: the user ID from the token, the API key, or the IP

**Core 2 · limit:** each gateway instance keeps in-memory counters per (rule, client key) in fixed 1-minute windows; every matching rule must allow, then the request goes to the backend services

**Core 3 · reject:** any rule over its limit → 429 with X-RateLimit-Remaining, X-RateLimit-Reset and Retry-After

**Why at the gateway:** it already sees and authenticates every request, so abuse stops before it reaches any service

**Problems:**

1. The load balancer spreads a client over N gateway instances, each counting alone: the real limit becomes N × 100
2. Fixed windows allow 2× the limit across a boundary (100 at 0:59, 100 more at 1:00)
3. Sharing the counters means one store taking \~1M+ checks/s: it needs sharding, and one hot client can overload a shard
4. That shared store becomes a single point of failure: requests either fail or go unchecked when it's down
5. Rules live in gateway config: changing a limit means a redeploy

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 One limit across all gateways: token buckets in Redis

![Step 1 · DD1 One limit across all gateways: token buckets in Redis](diagrams/step-1.png)

#### DD1 · Accurate limits across all gateways

**Problem:** a limit must hold across all gateway instances, and bursts at window edges must be bounded

**Options:** fixed window (2× bursts at the boundary); sliding window log (exact, stores every request); sliding window counter (weighted current + previous window, close to exact); token bucket (chosen): capacity = the rule's burst (e.g. 20), refilled at limit / window, so at most burst + limit in any window

**Added:** Redis, holding one bucket per (rule, client key)

- Keys are hash-tagged by client ({user:123}:r7), so one client's buckets sit on one shard and one Lua script checks them together: refill by elapsed time, take a token from each only if all allow. Atomic, so two gateways can't both take the last token
- A request touches one shard per key it's limited on (user, API key, IP): up to three, called in parallel; a token taken before another says no isn't refunded (slightly strict, fine)
- Time comes from Redis (TIME) inside the script, so gateway clock skew doesn't matter
- Idle buckets expire (TTL = time to refill completely)

**Size:** \~300M active keys (users, IPs, API keys × rules) × \~200 B ≈ 60 GB

**Trade-off:** I chose a token bucket in Redis because it's two numbers per key, allows natural bursts and one Lua script keeps it atomic. A sliding window log is better when a contract says "never more than 100 in any 60 s"; I'd use it for those few rules only.

**When things fail:** a slow Redis call → time out after \~5 ms and apply the rule's failure mode (DD3)

**In the interview:** "I keep a token bucket per rule and client key in Redis: capacity is the rule's burst, refilled at limit over window, so a client gets at most burst plus limit in any window instead of the 2x edge burst of fixed windows. Keys are hash-tagged by client, so all of one client's buckets sit on one shard, and one Lua script refills them by elapsed time and takes a token from each only if all allow. That's atomic, so two gateways can't both take the last token. The script uses Redis time, so gateway clock skew doesn't matter. If Redis is slow, I time out at about 5 ms and apply the rule's failure mode. I chose it because it's two numbers per key; for a contract that says never more than 100 in any 60 seconds, I'd use a sliding window log for just those rules. Here I'd do the math: about 300M active keys times 200 bytes is about 60 GB."

### Step 2 · DD2 1M requests/s: shard Redis, deny cache

![Step 2 · DD2 1M requests/s: shard Redis, deny cache](diagrams/step-2.png)

#### DD2 · Scale to 1M requests/s

**Problem:** \~1M requests/s, each touching 1–3 shards (\~2 on average) → \~2M scripted calls/s; one Redis node handles \~50k scripted calls/s

**Changed:** Redis Cluster, sharded by client hash tag; gateways keep a local deny cache

- Keys spread over 16,384 hash slots on \~60 primaries (\~35k calls/s each, \~65% load, headroom for busy keys and failovers); adding shards moves slots
- Gateways keep pooled connections to every shard: one parallel call per shard, < 1 ms inside the region
- Deny cache: after a 429, the gateway caches "blocked until Retry-After" for that (rule, client key) and rejects matching requests locally, so abusive hot keys never reach Redis. Retry-After is whole seconds, so the admin CLI rejects a rule whose burst is under one second of refill: the bucket can't overflow while a gateway waits, and the cache never under-admits
- A busy legitimate key (a partner API key) costs its shard at most its own limit per second: above it the deny cache answers locally (Retry-After is whole seconds, so \~1 call/s per gateway). A shard has \~15k calls/s of headroom, so only a key whose limit is above \~10k requests/s could crowd it
- Regions: each region has its own gateways and Redis Cluster and checks only its own Redis, so no check crosses regions. A user or API key that hits two regions gets up to the limit in each (accepted, like IP limits)

**Trade-off:** I chose Redis Cluster plus a deny cache because sharding by client spreads load evenly and the abusers who create hot keys are exactly the ones the deny cache absorbs; the price is that a rule's burst must be at least 1 s of refill (a rule that truly needs a smaller one would skip the deny cache and pay one Redis call per request). Hot-key batching (gateways take several tokens per call, unused ones expire in \~1 s) is better when one key's limit passes \~10k/s; I'd add it then.

**When things fail:** one shard overloaded → only its keys slow down; the deny cache sheds abusive load first

**In the interview:** "I run Redis Cluster sharded by the client hash tag, with one parallel call per shard, under 1 ms in region. The key piece is a deny cache: after a 429 the gateway caches 'blocked until Retry-After' for that rule and client and rejects locally, so abusers, who are exactly the hot keys, stop hitting Redis. A busy partner key costs its shard at most its own limit per second, because above it the deny cache answers locally; only a key whose limit is above about 10k a second could crowd a shard, and then I'd add hot-key batching. If one shard is overloaded, only its keys slow down. Each region checks only its own cluster, so a key that hits two regions gets the limit in each, which I accept. Here I'd do the math: 1M requests a second times about 2 shards is 2M scripted calls a second; one node does about 50k, so I run about 60 primaries at 35k each, about 65% load, for headroom."

### Step 3 · DD3 High availability: replicas, fail open or closed

![Step 3 · DD3 High availability: replicas, fail open or closed](diagrams/step-3.png)

#### DD3 · High availability

**Problem:** the limiter sits in front of every request; if Redis is down, the API must not go down with it

**Changed:** each shard gets a replica with automatic failover; each rule has a failure mode; gateways fall back to local buckets at 1/N of the rule

- Each primary has a replica in another zone; Redis Cluster promotes it in \~10–20 s. Async replication may lose a few seconds of counts, which is fine
- Fail open (most rules): if Redis doesn't answer within \~5 ms, the gateway uses a local bucket at 1/N of the rule (N = live gateways in the region from service discovery, assume about 100; refill limit/N, capacity burst/N, at least 3 tokens) and counts it in a "limiter_fail_open" metric that alerts. Our L7 load balancer spreads each request (not each connection) evenly, so the total across gateways stays near the limit for user, API key and IP rules alike; small limits get at most about 3N extra requests (the 3-token floor, so an unlucky gateway rarely rejects a user under the limit)
- Fail closed (login, password reset, other sensitive endpoints): reject with 503, because brute force costs more than a short outage there
- A circuit breaker stops calling a dead shard for a few seconds, so timeouts don't pile up

**Trade-off:** I chose local buckets at 1/N of the rule because, with the LB spreading requests evenly, they keep each client near its limit during an outage with no new store and no routing change, and the API stays up; behind an L4 balancer a client pinned to one long-lived connection would get only about 1/N for the 10 to 20 s failover, which I'd accept. Plain fail open (allow all) is simpler and fine when backends can absorb unlimited traffic for a whole outage.

**When things fail:** a whole region's Redis down → that region runs on local buckets (closed for sensitive endpoints) until it recovers, with an alert

**In the interview:** "Each primary has a replica in another zone, promoted in 10 to 20 seconds, losing a few seconds of counts at most. For the gap, each rule has a failure mode. Most fail open: if Redis doesn't answer in 5 ms, the gateway uses a local bucket at one Nth of the rule, where N is the live gateways from service discovery, and bumps a fail-open metric that alerts. Our L7 load balancer spreads each request evenly, so the local buckets add up to about the limit for user, key and IP rules alike. Login and password reset fail closed with 503, because brute force costs more than a short outage. I chose this over plain allow-all because it keeps limits with no new store; allow-all is fine only if backends absorb unlimited traffic. Here I'd do the math: about 100 gateways each run one hundredth of the rule, so the total stays near 1x; with a 3-token floor, unlucky gateways rarely reject users under the limit, at the cost of about 300 extra requests at most for small limits."

### Step 4 · DD4 Change rules without a redeploy

![Step 4 · DD4 Change rules without a redeploy](diagrams/step-4.png)

#### DD4 · Dynamic rules

**Problem:** limits change often (new endpoints, abuse responses, paid tiers); a redeploy per change is too slow

**Added:** a versioned rule set in the existing Redis, published by an admin CLI; gateways keep the rules in memory

- Rule files live in git; the admin CLI validates them and writes the whole set as rules:v{n} to every region's cluster, then sets rules:current = n in each
- Every gateway reads rules:current every \~30 s and loads the blob when it changes; \~100 gateways × 2 polls/min ≈ 200 tiny reads/min per region cost Redis nothing
- All matching rules apply, each with its own bucket: an endpoint rule (10 posts/min) stacks with the global per-user rule (100 requests/min)
- A changed rule keeps existing buckets, clamped to the new capacity; rollback = set rules:current back
- Tiers come from the API-key record or the user's token, cached for a few minutes

**Trade-off:** I chose a polled blob in Redis because rules are small, change a few times a day and \~30 s to apply is fine. A Rules service with a DB and push (long poll) is better when many teams edit rules through a UI with audit and approvals; I'd add it then.

**When things fail:** Redis unreachable → gateways keep the last rules they loaded, also saved to local disk so a restart still has them; only changes wait

**In the interview:** "Rules are one versioned blob in the Redis we already have. The admin CLI validates rule files from git, writes the whole set as rules:v{n} to every region's cluster, then sets rules:current to n. Every gateway reads rules:current about every 30 seconds, loads the blob when it changes, and keeps the rules in memory. All matching rules apply with their own buckets, so a 10 posts a minute endpoint rule stacks with the 100 requests a minute user rule. A changed rule keeps existing buckets, clamped to the new capacity, and rollback is setting rules:current back. If Redis is unreachable, gateways keep the last rules they loaded; only changes wait. Each gateway also saves the rules to local disk, so one that restarts during the outage still has them. I chose a polled blob because rules are small and change a few times a day; I'd add a Rules service with push when many teams need a UI with audit and approvals. Here I'd do the math: about 100 gateways polling twice a minute is about 200 tiny reads a minute per region, which costs nothing."
