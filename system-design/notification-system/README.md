# Notification System · system design, step by step

**Company tags:** `Salesforce` `DoorDash` `CoreWeave`

Whiteboard (Claude artifact): https://claude.ai/artifact/5kLoZn9j8nd2NWzVnzB8iJ · PDF: [notification-system.pdf](notification-system.pdf)

> Part 2 · Design: accept once, queue per channel, workers that retry and fail over, preferences checked before enqueue, bulk in its own lane

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. Internal services send a notification to a user on push (APNs / FCM), SMS, email or in-app, from a template
2. Users' preferences (opt-outs per category and channel) and quiet hours are respected
3. Notifications can be scheduled, and bulk campaigns can target up to 100M users
4. A retried request never makes the user receive the same notification twice

Below the line: building segments, A/B tests, rich analytics, a template editor UI

### Non-functional requirements

- **Latency:** transactional (OTP, security alert) handed to the provider in < 2 s p99, even while a campaign runs
- **Reliability:** an accepted notification is never lost; at-least-once to the provider, deduped within a 24 h window
- **Availability:** the accept API 99.99%; one provider's outage must not stop other channels
- **Scale (assumed):** 1B notifications/day ≈ 12k/s average, \~60k/s peak; mix \~70% push, 15% in-app, 14% email, 1% SMS; 500M users, \~1B device tokens; rows \~500 B, kept 30 days

### API

**Core**

- POST /notifications {idempotency_key, user_id, category, template_id, params, channels?, to?, send_at?, expires_at?} → 202 {notification_id}; to = the phone or email itself, sent with OTP and security
- POST /campaigns {idempotency_key, template_id, segment_id, channels, send_at?} → campaign_id · POST /campaigns/{id}/cancel
- PUT /users/{id}/preferences · POST /devices {user_id, device_id, platform, token}
- GET /users/{id}/inbox?cursor (in-app list)

**Below the line**

- GET /notifications/{id} (status) · provider delivery-receipt webhooks

Auth: mTLS between services; each sending service has a quota

### Entities

**Core**

- **notification** (Notification DB, Cassandra): (notification_id, channel) PK, user_id, sender, category, campaign_id (bulk only), template_id + params, to?, status (missing = queued / sent / failed / suppressed / cancelled), attempts, send_at, expires_at; TTL 30 days after send_at (or after accept); only workers write status and attempts, except accept-time suppressed, written only if the row has no status yet, so a retry can't overwrite sent
- **preferences**: user_id PK, phone, email (each with a suppressed flag), (category, channel) → on / off, timezone, locale, quiet hours
- **device**: (user_id, device_id) → platform, token, last_seen · **template**: (template_id, channel, locale) → body
- **inbox** (in-app): (user_id, created_at, notification_id) PK, read; created_at is set at accept time, so a redelivery rewrites the same row

**Used by the deep dives**

- **send claim** (DD1, Redis): id:channel → sending / sent
- **scheduled** (Notification DB): (minute bucket, shard) → notification ids, plus a bucket row: lease_until, done; used by send_at and quiet hours (DD3)
- **campaign + chunk** (DD4): campaign_id, template_id, segment_id, channels, send_at, status, chunk_n → offset range in the segment export, cursor (last offset produced), claim_owner + claim_until (taken by a conditional write, renewed while working), done

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · send:** a service calls POST /notifications → Notification service looks up preferences and device tokens in Notification DB, renders the template, calls the provider (APNs / FCM, SMS vendor, email vendor) and writes the status row; in-app = a row in the user's inbox

**Core 2 · preferences:** opted-out channels are skipped before sending

**Core 3 · scheduled / bulk:** send_at rows are polled every minute; a campaign loops over the segment calling the same path

**Why start here:** one service and one DB cover the core flows; make it clear first, then fix problems one at a time

**Problems:**

1. Sending is synchronous: a slow provider blocks callers, and a caller's retry sends twice
2. Providers time out, throttle and go down; failed sends are simply lost
3. Users get marketing at 3 a.m. and 20 pushes an hour
4. A 100M-user campaign fills every worker, so OTPs wait behind it

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Queue per channel, idempotency keys

![Step 1 · DD1 Queue per channel, idempotency keys](diagrams/step-1.png)

#### DD1 · Accept fast, send from a queue, never twice

**Problem:** \~60k/s at peak; providers take 50 ms–2 s; callers retry on timeouts, so the same request arrives twice

**Added:** Kafka (one topic per channel), Channel workers, Redis

- Accept: notification_id = hash(sender, idempotency_key); push splits into channels push-apns and push-fcm by the user's device platforms; upsert one row per channel, every column except status and attempts (missing status = queued), produce one message per channel keyed by user_id → 202. A retry rewrites the same rows without touching status and produces again; the send claim drops the duplicate
- 202 only after the Kafka ack: a failed produce or a crash returns no 202 and the caller retries with the same key. Only deferred rows (future send_at; quiet hours in DD3) go in the scheduled table. Cost: a caller that gives up leaves a queued row unsent
- Workers per topic (push-apns, push-fcm, SMS, email, in-app) consume, render, send and set status; each scales on its own topic's lag
- Kafka is at-least-once, so before sending a worker SETs claim id:channel = sending NX EX 1 min, then sent EX 24h. A copy that sees sent is skipped; one that sees sending goes to a 30 s retry topic
- Push uses apns-collapse-id / FCM notification tag = notification_id, so a duplicate that slips through is collapsed on the device

**Size:** 60k msgs/s × \~1 KB ≈ 60 MB/s into Kafka: \~100 partitions per busy topic. Redis: 1B claims/day × \~80 B ≈ 80 GB, a small cluster

**When things fail:** a worker dies mid-send → the redelivered copy waits in the retry topic until the claim expires, then sends (rare duplicate); Redis lost → dedup falls back to the (id, channel) row's status

**Trade-off:** I chose Kafka topics per channel and Redis SET NX because both handle 60k/s easily and keep channels isolated. A DB-backed queue (SKIP LOCKED) is simpler and better below \~1k/s; I'd use it for a small product.

**In the interview:** "The API derives notification_id from the sender and idempotency key, upserts one row per channel without touching status, and produces one Kafka message per channel, keyed by user. It returns 202 only after the Kafka ack, so a failed produce means the caller retries with the same key. Kafka is at-least-once, so before sending a worker does SET NX on a Redis claim for that id and channel, sending for a minute, then sent for a day; a copy that sees sent is skipped. If a worker dies mid-send, the redelivered copy waits until the claim expires, a rare duplicate. If Redis is lost, dedup falls back to the row's status. I chose Kafka and Redis over a DB-backed queue with SKIP LOCKED, which is simpler and better below about 1k a second. Here I'd do the math: 60k messages a second at about 1 KB is 60 MB a second, and 1B claims a day at 80 bytes is about 80 GB of Redis."

### Step 2 · DD2 Retries, provider outages, failover

![Step 2 · DD2 Retries, provider outages, failover](diagrams/step-2.png)

#### DD2 · Providers fail: retry, back off, fail over

**Problem:** providers return 5xx, time out, throttle (429) and sometimes go down for an hour; one bad provider must not block a channel

**Changed:** workers classify errors, retry topics in Kafka, per-provider circuit breakers, a second SMS and email vendor

- Permanent errors (invalid token, unsubscribed address) → status = failed, no retry; dead tokens are deleted, hard bounces suppress the address
- Transient errors → DEL the claim, then retry topics with growing delay (30 s, 5 min, 30 min), then a DLQ; the message carries attempts and expires_at, and an expired OTP is dropped, not sent late
- Each worker keeps a circuit breaker per provider: > 20% errors over 30 s → open, probe every 10 s
- SMS (Twilio + a second vendor) and email (SES + a second vendor) route by weight; an open breaker moves traffic to the other one. APNs / FCM have no alternative: an open breaker pauses only that provider's topic (no retries burned); messages wait in Kafka (3 days)
- Provider account limits are token buckets in Redis; when empty the worker pauses its partitions instead of failing sends

**Size:** a 1-hour FCM outage at \~30k/s = \~100M messages ≈ 100 GB waiting in Kafka; drained at 2× rate in \~1 h after recovery

**When things fail:** a timeout may hide a send that actually went through, so failing over can duplicate an SMS; accepted, it's rare and safer than losing an OTP

**Trade-off:** I chose Kafka retry topics and in-worker breakers because they reuse Kafka and need no new service. A delay queue (SQS) gives per-message delays and is better when backoff must be exact; I'd switch if retry topics multiplied.

**In the interview:** "Workers classify provider errors. Permanent ones, like an invalid token or a hard bounce, mark the row failed with no retry. Transient ones delete the claim and go through retry topics at 30 seconds, 5 minutes and 30 minutes, then a DLQ, and an expired OTP is dropped, not sent late. Each worker keeps a circuit breaker per provider: over 20% errors in 30 seconds opens it. SMS and email have a second vendor, so an open breaker shifts traffic there; APNs and FCM have no alternative, so the breaker pauses only that provider's topic and messages wait in Kafka. A timeout can hide a send that went through, so failover may duplicate an SMS, which beats losing an OTP. I chose retry topics over a delay queue like SQS because they reuse Kafka; I'd switch if retry topics multiplied. Here I'd do the math: a 1-hour FCM outage at 30k a second is about 100M messages, 100 GB in Kafka, drained at double rate in about an hour."

### Step 3 · DD3 Preferences, quiet hours, per-user limits

![Step 3 · DD3 Preferences, quiet hours, per-user limits](diagrams/step-3.png)

#### DD3 · Respect the user: preferences, quiet hours, limits

**Problem:** users opt out per category, sleep in many time zones, and leave apps that spam them; security alerts must still get through

**Changed:** Notification service checks preferences, quiet hours and per-user limits before enqueue; Redis counters; a scheduled table in Notification DB

- Category decides the rules: security and OTP bypass quiet hours and limits; transactional respects opt-outs and is never rate-limited; social (likes, follows) respects opt-outs and limits; marketing also needs explicit opt-in (email unsubscribe, SMS consent)
- Preferences come from Notification DB with a 1-min local cache; an opt-out applies within a minute
- Quiet hours (user's time zone): non-urgent → a row in the scheduled table for when they end; the minute poller re-runs it through the same checks
- The poller is a loop in every Notification service instance. Each minute it claims due (minute, shard) buckets with a conditional write (a 2-min lease), sends each row through the checks to Kafka, and marks the bucket done only after every produce is acked. It also looks for older buckets not done, so a crash or an outage delays them but loses none. A row due within the next minute skips the table and is sent right away, so no row lands in a bucket already claimed; a bucket run twice is safe, because the DD1 send claim drops repeats
- Per-user limits (marketing and social only): INCR user:channel:hour (push counts once, before its platform split) and user:marketing:day in Redis (e.g. ≤ 5 pushes/hour, ≤ 3 marketing/day); over the limit → suppressed

**Size:** 500M preference rows × \~200 B ≈ 100 GB; counters at most \~60k INCR/s at peak (only marketing and social count), trivial for Redis

**When things fail:** Redis down → limits fail closed for marketing, open for social; preferences unreadable → send only security and OTP, to the address in the request (to), and delay the rest; a retried accept can count twice against per-user limits; rare, accepted

**Trade-off:** I chose checking once at accept time plus a re-check when scheduled rows fire because it keeps workers simple and the window is about a minute for the critical and normal lanes; bulk, which can lag, re-checks opt-outs and quiet hours in the worker (DD4). A full re-check in every worker right before sending is better when all queues back up for hours; I'd add it if lag regularly passed minutes.

**In the interview:** "Before enqueue, the Notification service applies the category's rules. Security and OTP bypass quiet hours and limits; transactional respects opt-outs and is never rate-limited; marketing also needs explicit opt-in. During quiet hours in the user's time zone, a non-urgent send becomes a row in the scheduled table, and a poller loop in the service leases each minute's bucket, re-runs the checks, and marks it done only after Kafka acks, so a crash loses nothing. Per-user limits apply only to marketing and social, as Redis counters per channel per hour and marketing per day; over the limit it's suppressed. If Redis is down, limits fail closed for marketing and open for social; if preferences are unreadable, only security and OTP go, to the address in the request, and the rest waits. I chose checking at accept time over checking right before sending because workers stay simple; only bulk, which can lag, checks again in the worker, and I'd extend that if other lanes lagged minutes. Here I'd do the math: 500M preference rows at about 200 bytes is 100 GB, and about 60k counter increments a second is trivial for Redis."

### Step 4 · DD4 100M-user campaigns in their own lane

![Step 4 · DD4 100M-user campaigns in their own lane](diagrams/step-4.png)

#### DD4 · Bulk campaigns without starving OTPs

**Problem:** a 100M-user campaign = 100M sends in minutes; on shared topics, an OTP sits behind millions of marketing messages

**Changed:** campaign fan-out in Notification service; topics per channel × lane (critical, normal, bulk); a worker pool per lane

- campaign_id = hash(sender, idempotency_key), inserted only if absent, as are its chunk rows, so a retried POST adds any chunks a crash left out and changes nothing else. It is split into \~1,000 chunks of 100k user ids from the segment's export; fan-out instances claim chunks once send_at has passed, run the DD3 checks per user and produce to the bulk topics
- Each chunk keeps its own cursor, so a crash resumes mid-chunk; notification_id = hash(campaign_id, user_id), so a re-run chunk rewrites the same row (status untouched) and the DD1 send claim drops the repeat
- Lanes: critical (OTP, security), normal (transactional, social), bulk (campaigns). Separate pools, so bulk never queues ahead of an OTP
- Bulk gets at most \~50% of each provider's token bucket and a total cap (e.g. 50k/s), leaving headroom for the other lanes
- The bulk lane can lag 35 min (hours in an outage), so a bulk worker re-reads the user's preferences before sending: a new opt-out is marked suppressed, and inside quiet hours it writes a scheduled row for their end instead of sending; the poller sends it back to the bulk lane with its campaign_id, so the cancel check still applies
- Cancel sets campaign status = cancelled (fan-out stops) and adds its id to a Redis set (TTL 7 days). Bulk messages carry campaign_id; workers check the set (1-min local cache) before sending and mark hits cancelled

**Size:** 100M pushes at 50k/s ≈ 35 min; 100M rows × \~500 B ≈ 50 GB

**When things fail:** a fan-out instance dies → its chunk's claim expires and another resumes from the cursor; a provider slows → only the bulk lane backs up; cancel takes effect within \~1 min, so up to \~3M sends may still go out

**Trade-off:** I chose separate topics and worker pools per lane because isolation is guaranteed and easy to reason about. One shared topic with weighted fair consumption uses capacity better when bulk is rare; I'd switch if idle lane pools became costly.

**In the interview:** "A campaign is split into about 1,000 chunks; fan-out instances claim them and run the preference checks. Each chunk keeps a cursor, so a dead instance's chunk resumes from it; notification_id is a hash of campaign and user, so a re-run chunk rewrites the same row and the send claim drops the repeat; cancel puts the id in a Redis set workers check. Critical, normal and bulk lanes have their own topics and pools, so a campaign never queues ahead of an OTP. Bulk gets half of each provider's quota, at most 50k a second. Because bulk can lag, its workers re-read the user's preferences before sending: a new opt-out is dropped, and inside quiet hours the send is scheduled for their end. I chose separate pools over one shared topic with weighted fair consumption because isolation is guaranteed; I'd switch if idle pools got costly. Here I'd do the math: 100M pushes at 50k a second is about 35 minutes, too long to trust a quiet-hours check made at fan-out."
