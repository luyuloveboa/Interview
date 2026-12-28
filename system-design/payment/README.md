# Payment system · system design, step by step

**Company tags:** `OpenAI` `Netflix` `Databricks`

Whiteboard (Claude artifact): https://claude.ai/artifact/PvhQkQdU4qGNcRxAGi3SbA · PDF: [payment.pdf](payment.pdf)

> Part 2 · Design: one Postgres transaction writes the idempotency record, the intent CAS and the attempt, whose id is the PSP idempotency key; cards stay in a PCI zone behind tokens and a PCI service that forwards them to the PSP; a worker on the same DB settles timeouts and 3DS and delivers merchant webhooks from an outbox

## Part 1 · Requirements, API and data model

### Functional requirements

1. Merchant creates a payment intent
2. Customer pays it by card (3DS if needed)
3. Check a payment's status
4. List transaction history
5. The merchant is notified of each payment's final result (webhook)

Out of scope: refunds, disputes, payouts, saved cards

### Non-functional requirements

- Never charge twice, never lose a charge (strong consistency, idempotent APIs)
- Secure: PCI DSS, card data only in the PCI zone
- High availability for create and pay: 99.99% (≈ 4 min down per month), excluding PSP outages (a second PSP for never-sent requests is below the line)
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

- **payment_intent**: intent_id PK, merchant_id FK, amount, currency, status, client_secret_hash (confirm checks the browser's client_secret against it), attempt_id, version, created_at
- **payment_attempt**: attempt_id PK (= PSP idempotency key and merchant reference), intent_id FK, pm_id FK, psp, psp_ref, status, version
- **idempotency_record**: (merchant_id, key) PK, request_hash, state, attempt_id, response (+ lease_id, see DD1)
- **payment_method** (vault): pm_id PK, merchant_id FK, intent_id FK, single-use token + expires_at, encrypted PAN
- **webhook_endpoint**: endpoint_id PK, merchant_id FK, url, signing_secret (encrypted); the merchant registers it in the dashboard (endpoint API below the line)

Ledger entries (DD1) and webhook_delivery rows (DD3) are internal and live in those deep dives.

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, pink = PCI zone, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Flow:** merchant creates an intent → client confirms with the raw card → Payment service calls the PSP → result saved in Payment DB

- The gateway checks the API key against cached key hashes (only a hash is stored, like a password) and adds merchant_id; every query filters by it, so one merchant can't read another's intent
- Payment DB is one Aurora PostgreSQL cluster: intents, attempts and the ledger together
- History: an index on (merchant_id, created_at) served from an Aurora reader with cursor pagination; replica lag is the "few seconds" the requirements allow

**Why start here:** get the main flow clear first, then fix problems one at a time

**Problems:**

1. Client retries or PSP timeouts → the same payment may be charged twice
2. Card numbers pass through the gateway and every service → all of them are in PCI scope
3. PSP timeouts and 3DS leave payments stuck; merchants hear nothing (no webhooks)

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

**Below the line**

- Fraud: Cloudflare WAF, bot detection and per-IP rate limits at the edge (serving the iframe JS puts it in PCI scope); limits per BIN and card fingerprint (an HMAC of the PAN) inside the PCI service; a risk score can ask for 3DS
- Reconciliation and cold data: a daily job matches attempts ↔ ledger ↔ PSP settlement files (T+1 to T+3) by attempt_id over a 3 to 5 day window, unmatched → manual review; after 18 months rows go to S3 as Parquet, kept 7 years
- Keys: restricted keys, rotation with a grace period of up to 7 days, a leaked key revoked at once; PSP credentials and DB passwords in Secrets Manager; mTLS between services
- Second PSP: fail over only requests that were definitely never sent; never an `unknown` attempt
- History at scale: if the reader can't keep pages under 1 s, a DynamoDB read model keyed merchant_id#shard

### Step 1 · DD1 No double charge: idempotency and attempts

![Step 1 · DD1 No double charge: idempotency and attempts](diagrams/step-1.png)

#### DD1 · No double charge

**Problem:** client retries or PSP timeouts → the same payment may be charged twice

**Added:** idempotency records and attempts in Payment service + Payment DB (no new box)

- Intent = the order; attempt = one PSP call (a new card after a decline is a new attempt). Intent: requires_payment_method → processing → (requires_action) → succeeded / failed; a decline returns it to requires_payment_method. Attempt: pending → (requires_action / unknown) → succeeded / failed
- Idempotency record: (merchant_id, Idempotency-Key), 24 h, with a body hash. Same key again: done → stored response; in progress → 409; other body → 422
- Confirm is one local transaction: insert the record as `in_progress` with a lease (lease_id, 60 s, longer than the 20 s PSP timeout), compare-and-set the intent requires_payment_method → processing on its version, and insert the attempt as `pending`. A request with the same key waits on the record's primary key, then gets 409; a second confirm with a new key fails the CAS, so it can't start another charge. A partial unique index allows one active attempt per intent
- Then call the PSP with attempt_id as its idempotency key. The result commits in one transaction: attempt, intent, ledger entries on success (attempt_id, account, debit / credit, amount, currency), the webhook row (step 3) and the stored response, only if `lease_id = mine` and the attempt's version hasn't moved. A result through the worker or a PSP webhook (step 3) commits the same set in one transaction under the same version check, so the first one wins and the other only returns what the attempt shows
- Crash mid-request → the lease runs out and a retry with the same key takes over. It returns what the attempt shows (final status; `processing` for pending / unknown; next_action for requires_action) and never makes a new PSP key. A later result that makes the attempt final overwrites the stored response, so a late retry gets the final status

**Why one service and one DB (Aurora PostgreSQL):** one cluster takes \~1.5k TPS, and the duplicate check, the state change and the ledger commit together, so there is no cross-DB sync to build

**Size:** 10M payments/day ≈ 120 TPS, \~1.5k at peak; each confirm is two short transactions on one primary. Records live 24 h: a create key and a confirm key per payment ≈ 20M rows, a small table

**When things fail:**

- PSP timeout or a crash after the attempt is written → it stays pending / unknown and keeps its key (step 3)
- Primary DB down → 503 during failover; the client retries with the same key

**Trade-off:** I chose one Postgres transaction for the record, the intent CAS and the attempt over a separate Transaction service and DB, because nothing can commit half. A split is better for blast radius when the merchant API changes fast; then I'd add an outbox between the two.

**In the interview:** "I split a payment into an intent, the order, and attempts, one per PSP call, and keep both in one Postgres database with the idempotency records. Confirm is one local transaction: insert the record keyed by merchant and Idempotency-Key with a body hash and a 60-second lease, compare-and-set the intent from requires_payment_method to processing, and insert a pending attempt. A duplicate with the same key waits on the primary key and gets 409; a second confirm with a new key fails the compare-and-set, so it can't start another charge. The attempt_id is the PSP's idempotency key. Whichever result lands first, our call or a webhook, commits under the attempt's version, so the ledger posts once. If we crash mid-request, the lease runs out and the retry returns what the attempt shows, never a new key. I chose one database over a separate transaction service because the check, the state and the ledger commit together; I'd split only for blast radius. Here I'd do the math: 10M payments a day is about 120 a second, 1.5k at peak, which one Aurora cluster takes."

### Step 2 · DD2 Card security: add the PCI zone

![Step 2 · DD2 Card security: add the PCI zone](diagrams/step-2.png)

#### DD2 · Card data security (PCI)

**Problem:** card numbers flow through the gateway and Payment service → both are in PCI scope

**Added:** a PCI service (tokenizes, and swaps pm_id for the card when forwarding to the PSP) and the Card vault, in an isolated PCI zone

- The card form is an iframe on the PCI zone's domain. It encrypts the card with the zone's public key, so nothing in between can read the number
- The PCI service checks the pk_ key, binds the token to that merchant and returns a single-use token (15 min)
- At confirm, Payment exchanges the token for a payment_method bound to the intent; it's idempotent per (token, intent_id), so a retried confirm gets the same pm_id. A new card after a decline creates a new one
- Our services only pass token / pm_id; the PCI service swaps them for the card inside the zone and forwards it to the PSP (vault-and-forward)
- Envelope encryption: a DEK encrypts the card, the KEK lives in KMS / CloudHSM; rotation only re-wraps DEKs. CVC: PCI DSS forbids keeping it after authorization, even encrypted, so it's deleted when the result is known, or after 15 min at most

**Why:** PCI scope shrinks to the zone; the zone gets its own AWS account + mTLS; the PCI service can only call PSP domains

**Size:** each payment calls the PCI service 3 times (tokenize, token → pm_id, forward to the PSP) → up to \~4.5k/s at peak; tokens live 15 min, so at most 1.5k × 900 s ≈ 1.35M live tokens

**When things fail:** the vault and the PCI service run in multiple AZs and health checks remove bad nodes; an attempt not yet sent to the PSP is safe to retry

**Trade-off:** I chose our own vault and PCI service over the PSP's hosted card fields, because the card stays under our pm_id instead of being locked to one PSP. Hosted fields are better if we will only ever use one PSP and want the smallest PCI scope; then I'd drop the vault and PCI service. One PCI service does both tokenizing and forwarding; a separate egress proxy is better when the zone is big enough to split duties.

**In the interview:** "I keep card data in an isolated PCI zone. The card form is an iframe on the zone's domain that encrypts the card with the zone's public key, so nothing in between can read it. A PCI service checks the pk_ key and returns a single-use token for that merchant, valid 15 minutes. At confirm, Payment swaps it for a payment_method bound to the intent, idempotent, so a retried confirm gets the same pm_id. Our services only pass tokens; the same service swaps in the card for the PSP. I chose our own vault over the PSP's hosted card fields so the card isn't locked to one PSP; if we only ever use one PSP, hosted fields give a smaller PCI scope. The CVC is deleted once authorization is known, or after 15 minutes at most. Here I'd do the math: each payment calls the PCI service three times, to tokenize, swap and forward, so the zone carries up to 4.5k a second at peak, and 15-minute tokens mean at most about 1.35M live."

### Step 3 · DD3 PSP timeouts and async results: add Payment worker

![Step 3 · DD3 PSP timeouts and async results: add Payment worker](diagrams/step-3.png)

#### DD3 · PSP timeouts, 3DS and webhooks

**Problem:** after a PSP timeout the attempt is stuck in `unknown`; 3DS results arrive later; merchants must hear about results, and failed deliveries need retries

**Added:** Payment worker (same codebase, background jobs on Payment DB); PSP webhooks into Payment service; webhook_delivery rows (delivery_id, event_id, endpoint_id, payload (intent_id, its status and version), created_at, next_attempt_at, status) as the outbox

- Timeouts: each PSP call has a 20 s timeout and a circuit breaker. A timeout returns no psp_ref, so attempt_id goes as both the PSP idempotency key and the merchant reference. Within 15 min the worker resends the identical request through the PCI service with the same key (CVC still kept): the PSP returns the original result or charges once. After 15 min the CVC is gone: status lookups only, straight to the PSP over mTLS (no card data)
- Still unclear → the attempt stays `unknown` and blocks new attempts (the merchant sees `processing`). It closes when the PSP confirms it never got the request, or reconciliation finds the result; a late authorization on a closed attempt is voided automatically, with an alert. A sweep every 5 min picks up attempts stuck in pending / unknown
- 3DS: the PSP returns a challenge; attempt and intent become `requires_action` and confirm returns next_action with a redirect_url. PSP webhooks (3DS results, late authorizations) are verified by signature, deduped by PSP event_id and applied only as a forward transition (pending / requires_action / unknown → succeeded / failed), committed with a CAS on the attempt's version. After 15 min the worker asks the PSP to cancel and marks the attempt failed only once the PSP confirms; if the PSP says it was authorized, take the success
- Merchant webhooks: a state change writes a webhook_delivery row in the same transaction (outbox). The worker claims due rows in a short transaction (SELECT … FOR UPDATE SKIP LOCKED, set next_attempt_at = now + backoff, commit), then, outside any transaction, sends to the endpoint's url with an HMAC-SHA256 signature (its signing_secret) + timestamp and marks the row done; backoff up to 3 days. Events carry event_id, created_at and version (at least once, may reorder); private IPs are blocked (SSRF)

**Why jobs in the DB, not a queue:** the job row commits with the state change, so no event is lost and there is no relay to run

**Size:** at least one merchant event per payment → up to \~1.5k sends/s at peak, 10M+/day; sweeps read only active attempts through the partial index, not the 10M new rows a day

**When things fail:**

- Worker crashes → the claimed row comes due again at its next_attempt_at for another worker; merchants dedupe by event_id
- Merchant endpoint still failing after 3 days → marked failed + alert; replay by hand
- PSP down → the breaker opens and requests not yet sent fail fast with a retryable error; an `unknown` attempt never goes anywhere with a new key

**Trade-off:** I chose DB-polled jobs in one worker over SQS + Kafka, because the job and the state change commit together and \~1.5k/s is fine for indexed polling. A queue or log is better when many teams consume the events or the rate outgrows one database; then I'd stream the same outbox rows into Kafka.

**In the interview:** "A timeout returns no psp_ref, so attempt_id is the PSP idempotency key. Each call has a 20-second timeout and a circuit breaker. For 15 minutes, while the CVC is kept, the worker resends the identical request with the same key, so the PSP returns the original result or charges once. After that it only looks up status; if still unclear, the attempt stays unknown and blocks new attempts, and a late authorization on a closed attempt is voided. 3DS results come back as PSP webhooks, verified and deduped by event_id; an unfinished challenge is cancelled after 15 minutes. Merchant webhooks are outbox rows written with the state change; the worker claims them with skip locked in a short transaction, sends outside it, and retries up to 3 days. I chose this over SQS and Kafka because the job commits with the state; I'd add Kafka for many consumers. Here I'd do the math: one event per payment is up to 1.5k sends a second at peak, fine for indexed polling."
