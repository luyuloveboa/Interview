# Payment system · system design, step by step

**Company tags:** `OpenAI` `Netflix` `Databricks`

Whiteboard (Claude artifact): https://claude.ai/artifact/PvhQkQdU4qGNcRxAGi3SbA · PDF: [payment.pdf](payment.pdf)

> Part 2 · Design: start simple; each deep dive adds components

## Part 1 · Requirements, API and data model

### Functional requirements

1. Merchant creates a payment intent
2. Customer pays it by card (3DS if needed)
3. Check a payment's status
4. List transaction history

Out of scope: refunds, disputes, payouts, saved cards

### Non-functional requirements

- Never charge twice, never lose a charge (strong consistency, idempotent APIs)
- Secure: PCI DSS, card data only in the PCI zone
- High availability for create and pay: 99.99% (≈ 4 min down per month)
- Low latency for history: a page loads in < 1 s (p99); a new payment can take a few seconds to show up in the list
- 10M payments/day ≈ 120 TPS, \~1.5k TPS at peak

### API

- POST /payment_intents {amount, currency} → id, client_secret
- POST /tokens {encrypted card} → token (PCI zone)
- POST /payment_intents/{id}/confirm {token} → status (+ next_action for 3DS)
- GET /payment_intents/{id} → status
- GET /transactions?cursor= → list, next_cursor

Keys: the merchant's server uses the secret key (sk_: full access, never in the browser) to create intents. The browser uses the publishable key (pk_: public, can only tokenize and confirm) plus that intent's client_secret. Create and confirm take an Idempotency-Key

### Entities

- **payment_intent**: intent_id PK, merchant_id FK, amount, currency, status, attempt_id, version
- **payment_attempt**: attempt_id PK (= PSP idempotency key and merchant reference), intent_id FK, pm_id FK, merchant_id, amount, currency, psp, psp_ref, status, version
- **idempotency_record**: (merchant_id, key) PK, request_hash, state, attempt_id, lease_id, response
- **ledger_entry**: entry_id PK, attempt_id FK, account, debit / credit, amount, currency
- **payment_method** (vault): pm_id PK, merchant_id FK, intent_id FK, encrypted PAN
- **webhook_delivery**: delivery_id PK, event_id, endpoint_id, next_attempt_at, status

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, pink = PCI zone, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Flow:** merchant creates an intent → client confirms with the raw card → Payment service calls the PSP → result saved in Payment DB

**Why start here:** get the main flow clear first, then fix problems one at a time

**Problems:**

1. Client retries or PSP timeouts → the same payment may be charged twice
2. Card numbers pass through the gateway and every service → all of them are in PCI scope
3. No fraud checks, no history or webhooks, no reconciliation

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 No double charge: add Transaction service

![Step 1 · DD1 No double charge: add Transaction service](diagrams/step-1.png)

#### DD1 · No double charge

**Problem:** client retries or PSP timeouts → the same payment may be charged twice

**Added:** Transaction service + Transaction DB; Payment DB becomes Intent DB

- Intent = the order; attempt = each PSP call (several after declines)
- States — intent: requires_payment_method → (requires_action) → processing → succeeded, or failed on a non-retryable error; a decline or rollback returns it to requires_payment_method; attempt: pending → (requires_action / unknown) → succeeded / failed / abandoned
- Idempotency record: (merchant_id, Idempotency-Key), 24 h, with a body hash. Same key again: done → stored response; in progress → 409; other body → 422. An async result (3DS webhook, Recovery resend, 5-min sweep) that makes the attempt terminal also overwrites the stored response with it, so a late retry gets the final status
- The first request inserts it as `in_progress` with a lease (lease_id, 60 s, longer than the 20 s PSP timeout) and picks the attempt_id right away
- Confirm moves the intent requires_payment_method → processing with a compare-and-set that also records the attempt_id, so a second confirm, even with a new key, can't start another charge
- Crash mid-request → the lease runs out and the retry takes over. Same attempt_id: a succeeded or failed attempt is returned (after the matching intent CAS); abandoned → the rollback CAS, return that state; else rerun the forward CAS (another attempt_id → 409) and continue (attempt IF NOT EXISTS, same PSP key; an abandoned row → no PSP call); pending → `processing`, requires_action → next_action. Responses are written only `WHERE lease_id = mine`
- No retry comes → a sweeper takes the expired lease (CAS on lease_id); Transaction inserts the attempt as `abandoned` IF NOT EXISTS, which rolls the intent back. A `pending` / `unknown` attempt may have charged, so the intent stays `processing` until the 5-min status sweep; a `succeeded` / `failed` one gets the matching intent CAS. Either way the record is marked done
- Write the attempt (pending) before calling the PSP; attempt_id is the PSP idempotency key. At most one active attempt per intent (partial unique index WHERE status IN (pending, requires_action, unknown))

**Why two services and DBs (Aurora PostgreSQL):** one cluster could take \~1.5k TPS; the split is for blast radius: the money path vs a fast-changing merchant API

**When things fail:**

- PSP timeout or a crash after `pending` → the attempt stays `pending` / `unknown`; never a new key (step 5)
- Primary DB down → 503 during failover; the client retries with the same key

**In the interview:** "I split a payment into an intent, which is the order, and attempts, one per PSP call, and make every write idempotent. The first confirm inserts an idempotency record keyed by merchant and Idempotency-Key, with a body hash and a 60-second lease, and picks the attempt_id. A compare-and-set moves the intent to processing and records that attempt, so a second confirm, even with a new key, can't start another charge. The attempt is written as pending before the PSP call, and its id is the PSP's idempotency key. The same key returns the stored response; a different body gets 422. If we crash mid-request, the lease runs out and the retry takes over with the same attempt_id; a pending or unknown attempt may have charged, so it never gets a new key. Here I'd do the math: 10M payments a day is about 120 a second, 1.5k at peak, which one Aurora cluster could take, so splitting Transaction from Payment is for blast radius, not load."

### Step 2 · DD2 Card security: add the PCI zone

![Step 2 · DD2 Card security: add the PCI zone](diagrams/step-2.png)

#### DD2 · Card data security (PCI)

**Problem:** card numbers flow through the gateway, Payment and Transaction → all of them are in PCI scope

**Added:** Tokenization, Card vault and PCI proxy in an isolated PCI zone

- The card form is an iframe on the PCI zone's domain. It encrypts the card with the zone's public key, so no proxy or CDN in between can read the number
- Tokenization checks the pk_ key, binds the token to that merchant and returns a single-use token (15 min)
- At confirm, Payment exchanges the token for a payment_method bound to the intent (line not drawn); it's idempotent per (token, intent_id), so a retried confirm gets the same pm_id
- Retries and a failover to PSP B reuse that payment_method; a new card after a decline creates a new one
- Our services only pass token / pm_id; the PCI proxy swaps them for the card inside the zone and forwards it to the PSP (vault-and-forward)
- Envelope encryption: a DEK encrypts the card, the KEK lives in KMS / CloudHSM; rotation only re-wraps DEKs
- CVC: PCI DSS forbids keeping it after authorization, even encrypted. It's deleted when the authorization result is known, or after 15 min at most
- The card fingerprint (for fraud limits) is an HMAC of the PAN, computed inside the zone

**Why:** PCI scope shrinks to the zone, plus the Edge as a service provider (step 3); the zone gets its own AWS account + mTLS; the proxy can only call PSP domains

**When things fail:** Vault and proxy run in multiple AZs and health checks remove bad nodes; attempts not yet sent to the PSP are safe to retry

**In the interview:** "I keep card data in an isolated PCI zone. The card form is an iframe on the zone's domain that encrypts the card with the zone's public key, so no proxy or CDN in between can read it. Tokenization checks the pk_ key and returns a single-use token bound to that merchant. At confirm, Payment swaps it for a payment_method bound to the intent, idempotent, so a retried confirm gets the same pm_id. Our services only pass tokens; the PCI proxy swaps in the card inside the zone and forwards it to the PSP. I chose vault-and-forward because PCI scope shrinks to the zone and the Edge instead of every service. The CVC is deleted once authorization is known, or after 15 minutes at most. Vault and proxy run in several AZs, and an attempt not yet sent is safe to retry. Here I'd do the math: every confirm goes through the proxy once, so the zone carries at least the 1.5k payments a second at peak."

### Step 3 · DD3 Fraud: add Edge and Risk

![Step 3 · DD3 Fraud: add Edge and Risk](diagrams/step-3.png)

#### DD3 · Fraud prevention

**Problem:** card testing — bots try stolen cards with many small charges; plus stolen-card fraud

**Added:** Edge (Cloudflare), Risk service

- Cloudflare fronts all public traffic: confirm, the merchant API and the card iframe (its lines to the gateway aren't drawn)
- It serves the iframe's JS, so it could change the code that encrypts the card. It is therefore in PCI scope as a service provider (its AOC), with CSP and script-change monitoring on the iframe (PCI DSS 6.4.3 / 11.6.1)
- Edge: WAF + bot detection, rate limits per IP and device. Limits per BIN and card fingerprint run inside Tokenization, the only place that can read the card
- Payment asks Risk for a score → allow / 3DS / block
- 3DS: the attempt is sent with 3DS requested; the PSP returns a challenge, attempt and intent become `requires_action`, and confirm returns next_action with a redirect_url. The result comes back by PSP webhook (step 5)
- 3DS expiry: after 15 min a sweep asks the PSP to cancel by attempt_id and marks the attempt failed only once the PSP confirms; if the PSP says it was authorized, take the success. A late success on a failed attempt is voided automatically, with an alert
- After 3DS succeeds, liability for fraud chargebacks shifts to the issuer (other dispute types don't)
- Watch decline rates per merchant and tighten limits automatically on spikes

**Why Cloudflare:** a global edge blocks bad traffic early and its bot detection is mature; Risk keeps velocity counters in Redis for millisecond reads and writes

**When things fail:** Risk times out → fall back to rules (3DS above a small amount, tighter velocity limits); never block payments entirely

**In the interview:** "I stop fraud in two layers. Cloudflare fronts all public traffic with a WAF, bot detection and rate limits per IP and device, so card-testing bots are dropped at a global edge before they reach us. Limits per BIN and card fingerprint run inside Tokenization, the only place that can read the card. Then Payment asks Risk for a score: allow, 3DS or block. For 3DS, confirm returns a redirect and the result comes back by PSP webhook; after it, fraud chargeback liability shifts to the issuer. If a challenge isn't finished in 15 minutes, a sweep asks the PSP to cancel and marks the attempt failed only once the PSP confirms. If Risk times out, I fall back to rules, 3DS above a small amount and tighter limits, and never block all payments. Here I'd do the math: at 1.5k payments a second at peak, every confirm reads and bumps velocity counters, so Risk keeps them in Redis for millisecond reads and writes."

### Step 4 · DD4 Events: add Kafka, History, Webhook

![Step 4 · DD4 Events: add Kafka, History, Webhook](diagrams/step-4.png)

#### DD4 · Events: consistency, history, webhooks

**Problem:** intents and attempts live in two DBs with no distributed transaction; history queries and webhooks shouldn't load the payments DB

**Added:** Kafka + Debezium, History service + History DB, Webhook service

- Confirm stays synchronous: Payment calls Transaction, gets the result and updates the intent before replying, so a GET right after confirm sees the new status
- Transaction writes the state and an outbox row in one local transaction; Debezium reads the Postgres WAL and publishes to Kafka
- Kafka brings later results (an `unknown` resolved, a PSP webhook) back to Payment, and fans events out to History and Webhook. The Kafka → Payment and Kafka → History lines are left out of the diagram
- Events carry the attempt's version, and Payment ignores older ones. If Payment crashed after Transaction succeeded, the intent shows `processing` for a few seconds; a GET on a `processing` intent also asks Transaction for the latest attempt
- Partition by intent_id so each payment's events stay in order
- History: read model in DynamoDB with cursor pagination; single-payment status is still read from Payment
- Hot merchants: pk = merchant_id#shard, shard = hash(intent_id) % N. N is fixed per merchant at onboarding by volume tier (1 for most, 16 for large ones) and never changes; a page reads the N shards in parallel and merges by created_at. A GSI on status serves filters
- Webhook: HMAC-SHA256 signature + timestamp, sent to the merchant (line not drawn)

**Why Kafka:** several consumer groups each read the same events, events can be replayed, and Debezium integrates natively; RabbitMQ deletes messages once consumed, so no replay

**Why DynamoDB:** queries by merchant + time, read-heavy, scales automatically

**When things fail:**

- Kafka down → events stay in the outbox table; Debezium resumes from its replication slot. Alert on slot lag: a stuck slot keeps WAL and can fill the disk
- Consumer crashes → re-read from the last committed offset, dedupe by event_id
- Poison message → after a few retries, move it to a retry topic / DLQ so the partition isn't blocked

**In the interview:** "Intents and attempts live in two databases with no distributed transaction, so I use an outbox. Confirm stays synchronous: Payment calls Transaction and updates the intent before replying, so a GET right after sees the status. Transaction writes the state and an outbox row in one local transaction, and Debezium reads the WAL into Kafka, partitioned by intent_id so each payment stays in order. I picked Kafka over RabbitMQ because several consumer groups read the same events and can replay them; RabbitMQ deletes a message once consumed. Events carry the attempt's version, so Payment ignores older ones, and consumers dedupe by event_id after a crash. If Kafka is down, events wait in the outbox and Debezium resumes from its slot; I alert on slot lag, since a stuck slot fills the disk. Here I'd do the math: 1.5k payments a second at peak is small for Kafka; the History read model in DynamoDB must serve pages under 1 second, and a big merchant gets 16 shards read in parallel."

### Step 5 · DD5 Async results & timeouts: add Recovery, SQS, 2nd PSP

![Step 5 · DD5 Async results & timeouts: add Recovery, SQS, 2nd PSP](diagrams/step-5.png)

#### DD5 · PSP webhooks, timeouts and recovery

**Problem:** after a PSP timeout the attempt is stuck in `unknown`; 3DS and other results arrive later; failed webhook deliveries need retries; there is only one PSP

**Added:** Recovery worker (PSP webhooks + polling), SQS (+ DLQ), a second PSP

- PSP webhooks (3DS results, late authorizations) come into Recovery worker: verify the PSP's signature, dedupe by PSP event_id, update the attempt through Transaction
- attempt_id is sent as both the PSP idempotency key and the merchant reference, because a timeout returns no psp_ref; lookups and settlement files match on it
- On timeout Transaction puts the attempt_id on SQS (line not drawn). Within 15 min Recovery has Transaction resend the identical request with the same key (CVC still kept): the PSP returns the original result or charges once
- After 15 min: no more resends and the CVC is deleted; status lookups only (no card data, so Recovery calls the PSP directly over mTLS)
- Still unclear → the attempt stays `unknown` and blocks new attempts (the merchant sees `processing`). It closes when the PSP confirms it never got the request, or reconciliation finds the result; a late authorization on a closed attempt is voided automatically
- A sweep every 5 min picks up attempts stuck in `pending` or `unknown` (3DS ones have their own expiry, step 3)
- Merchant webhooks: retries in the first hour via SQS with backoff; longer schedules (up to 3 days) are webhook_delivery rows (Intent DB) with next_attempt_at, since SQS delays cap at 15 min. Block private IPs (SSRF); events carry created_at + version because standard SQS doesn't keep order
- PSP router + Resilience4j: per-PSP timeouts and circuit breakers; fail over only requests that were definitely never sent; each attempt records its psp

**Why SQS:** visibility timeout — a taken message is invisible; if it isn't deleted in time it becomes visible again for another worker. Slow tasks extend it (ChangeMessageVisibility); after maxReceiveCount it moves to the DLQ. Fully managed

**When things fail:**

- Recovery worker crashes → the message becomes visible again for another worker
- Merchant endpoint keeps failing → DLQ + alert; replay by hand
- Never retry an `unknown` attempt on another PSP — it could charge twice

**In the interview:** "Recovery worker takes PSP webhooks, verified and deduped by PSP event_id, and polls. A timeout returns no psp_ref, so attempt_id goes as both the PSP idempotency key and the merchant reference. On a timeout Transaction puts the attempt on SQS, and for 15 minutes Recovery has it resend the identical request with the same key, so the PSP returns the original result or charges once. After that the CVC is gone, so it only looks up status; if still unclear, the attempt stays unknown and blocks new attempts, and a 5-minute sweep catches stuck ones. I use SQS because its visibility timeout hands a crashed worker's message to another. The second PSP sits behind circuit breakers, but only requests definitely never sent fail over; an unknown attempt never goes to another PSP, since it could charge twice. Here I'd do the math: SQS delays cap at 15 minutes but merchant webhook retries run up to 3 days, so after the first hour they become webhook_delivery rows."

### Step 6 · DD6 Reconciliation & cold data: add Recon, S3

![Step 6 · DD6 Reconciliation & cold data: add Recon, S3](diagrams/step-6.png)

#### DD6 · Reconciliation and cold data

**Problem:** our books and the PSP's books may disagree; the payments DB keeps growing

**Added:** Reconciliation (Spark), Cold storage (S3)

- Ledger: double-entry and append-only, written in the same Transaction DB transaction that moves an attempt to succeeded (via the API or Recovery), with its outbox event, so attempts and the ledger never disagree; mistakes are fixed only with reversal entries
- Daily three-way reconciliation: attempts ↔ ledger ↔ PSP settlement files. Spark reads the nightly export of attempts and ledger in S3 (an export/ prefix of the Cold storage bucket, expiring after \~30 days), never the live Aurora
- Settlement files arrive T+1 to T+3 with fees, so match by attempt_id (our merchant reference) over a rolling 3–5 day window; what's still unmatched after the window goes to an exception queue for manual review
- After 18 months, transactions are exported to S3 as Parquet and deleted from Aurora only after verification
- Storage classes: S3 Standard-IA, then Glacier Instant Retrieval, which Athena can still query; kept 7 years for compliance, then deleted

**Why Spark and S3:** Spark joins large datasets in batch and scales out; S3 is cheap with 11 nines of durability

**When things fail:**

- Reconciliation job fails → rerun safely; it overwrites its date partition
- Archiving writes to S3 first, verifies, then deletes from the DB, so a failure halfway loses nothing

**In the interview:** "Every day I reconcile three ways: attempts, ledger and PSP settlement files. The ledger is double-entry and append-only, written in the same Transaction DB transaction that marks an attempt succeeded, so attempts and ledger never disagree. Spark reads a nightly export in S3, never live Aurora, so reconciliation can't load the money path. Settlement files arrive T+1 to T+3 with fees, so I match by attempt_id over a rolling 3 to 5 day window, and anything still unmatched goes to an exception queue for manual review. I chose Spark and S3 because Spark joins large datasets in batch and S3 is cheap and durable. A failed job just reruns, since it overwrites its date partition. Archiving writes Parquet to S3 and verifies before deleting from Aurora, so a failure halfway loses nothing. Here I'd do the math: 10M payments a day for 18 months is about 5.5 billion payments in Aurora before archiving, then 7 years in S3 for compliance."

### Step 7 · DD7 Auth & keys: add Key service, Secrets Manager

![Step 7 · DD7 Auth & keys: add Key service, Secrets Manager](diagrams/step-7.png)

#### DD7 · Authentication and keys

**Problem:** who is calling the API? What if a key leaks? How do our services, and we and the PSP, trust each other?

**Added:** Key service + Key store, Secrets Manager; the gateway checks keys; mTLS everywhere

- Two key types: secret key (`sk_live_…`) only on the merchant backend, full access; publishable key (`pk_live_…`) in the frontend, can only tokenize and confirm with a client_secret
- client_secret: one per intent, works only for that payment
- Restricted keys: narrower scopes (e.g. read-only access to transactions)
- Store only a hash of each key, like a password; keys have a readable prefix and are shown only once, at creation
- The gateway caches key hashes with their expires_at, fetched from Key service, which also pushes revocations (lines not drawn)
- Tokenization checks pk_ keys through the same cached lookup and revocation push, and enforces the merchant's allowed origins (lines not drawn)
- Rotation: the old key keeps working for a grace period the merchant picks (up to 7 days). Calls with it succeed with a warning header, and last_used_at shows which servers still use it. Idempotency keys belong to the merchant, not the API key, so a retry with the new key still dedupes
- Ownership: the gateway passes merchant_id and every service query filters by it, so one merchant can't read another's intent (IDOR)
- mTLS between services (Istio / SPIFFE identities) with identity-based authorization; mTLS client certs or request signing toward the PSP, private keys in an HSM
- Webhooks: a signing secret per endpoint, HMAC-SHA256(timestamp + body); the merchant verifies it and rejects old requests (replay protection). These secrets are KMS-encrypted in the DB, since there can be millions

**Why Secrets Manager:** PSP credentials and DB passwords stay out of code and config; KMS-encrypted, auto-rotated, every access audited (lines from services not drawn)

**Why store only hashes:** a stolen DB yields no usable keys; keys are high-entropy random strings, so SHA-256 is enough (no bcrypt needed)

**When things fail:**

- Key service down → the gateway keeps checking keys from its cache; new keys and revocations just take effect later
- Secrets Manager down → services keep the secrets they loaded and refresh every few minutes; during rotation the old and new DB passwords both work for a while, so a late refresh doesn't break connections
- Key leaked → GitHub secret scanning reports it; we revoke it at once (no grace period) and notify the merchant

**In the interview:** "The merchant backend uses a secret key with full access; the browser uses a publishable key that can only tokenize and confirm, plus a client_secret that works for one payment. I store only a SHA-256 hash of each key, so a stolen database yields nothing usable; bcrypt isn't needed because keys are high-entropy random strings. The gateway passes merchant_id and every query filters by it, so one merchant can't read another's intent. Rotation keeps the old key working for a grace period of up to 7 days with a warning header, and idempotency keys belong to the merchant, so a retry with the new key still dedupes. A leaked key found by secret scanning is revoked at once with no grace. If Key service is down, the gateway keeps checking from its cache; new keys and revocations land later. Here I'd do the math: every API call checks a key, and payments alone peak at 1.5k a second, so the gateway caches key hashes and Key service pushes revocations."
