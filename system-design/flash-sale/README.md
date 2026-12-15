# Flash Sale · system design, step by step

**Company tags:** `TikTok` `Walmart`

Whiteboard (Claude artifact): https://claude.ai/artifact/MyS1haVk28QbZ8i6svU6gu · PDF: [flash-sale.pdf](flash-sale.pdf)

> Part 2 · Design: a Redis free list gates reserves, Postgres unit rows guarantee no oversell, holds expire and money settles after

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. Users can view the flash sale item
2. Users can secure/reserve an available unit for a limited time while the sale is active
3. Users who secure a unit can complete payment to purchase it

Note: the reservation step matters. Payment runs through a third party and takes seconds, so we can't hold inventory in an open DB transaction; the reservation takes a unit off the table immediately and money settles afterward

Below the line: browse/search the broader catalog; shipping, returns, refunds, order history; admins creating/configuring/managing flash sales

### Non-functional requirements

- **Never oversell:** at most 10k units held or sold, even when caches or Redis fail
- **Fair-ish:** in effect a random draw among first-second arrivals; one unit per user
- **Latency:** reserve p99 < 200 ms at peak, including fast "sold out" / "try again" answers
- **Availability:** the item page stays up under the spike (served from a CDN)
- **Scale (assumed):** 10k units of one item; \~1M users arrive in the first seconds, each retrying 2–3× → \~100k–1M reserve req/s at peak; hold = 10 min; payment takes a few seconds at a third-party provider

### API

**Core**

- GET /sales/{id} → item, price, starts_at, server time, status (upcoming / live / sold_out), units left (approx.)
- POST /sales/{id}/reservations → {reservation_id, expires_at} · 409 sold out · 429 try again (Retry-After)
- POST /reservations/{id}/payment → provider client secret (idempotent per reservation)
- GET /reservations/{id} → held / paying / sold / expired
- POST /webhooks/payments (provider → us, signed)

**Below the line**

- catalog search, orders, refunds UI, admin sale setup

Auth: logged in to reserve and pay (session token); viewing is anonymous

### Entities

**Core**

- **sale** (Postgres): sale_id PK, item_id, total_units (10k), price, starts_at, ends_at
- **unit** (Postgres, one row per unit, created with the sale): (sale_id, unit_no) PK, status (available / held / paying / releasing / sold), holder_user_id, reservation_id, expires_at, payment_intent_id (indexed), card_fingerprint; partial UNIQUE (sale_id, holder_user_id) WHERE status ≠ available; partial UNIQUE (sale_id, card_fingerprint) WHERE status = sold

**Used by the deep dives**

- **free list** (DD1, Redis): free:{sale} = list of available unit_nos; buyers:{sale} = hash of user id → time joined
- **sold-out flag** (DD2): in Sale service memory, \~1 s; status JSON cached 1 s at the CDN
- **payment intent** (DD3, at the provider): idempotency key = reservation_id, manual capture

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · view:** client → API gateway → Sale service reads sale + item from Postgres and returns price, start time, units left

**Core 2 · reserve:** in one short transaction, decrement the sale's available counter WHERE available > 0, then insert a hold row (user, expires_at = now + 10 min); DD1 replaces both with one row per unit

**Core 3 · pay:** Sale service creates a payment at the provider; the provider's webhook marks the reservation sold

**Why start here:** the shortest path that covers all three; the transaction ends before payment starts, so no lock is held during the slow third-party step

**Problems:**

1. Every reserve locks the same sale row: \~1k/s at best, while 100k+/s arrive
2. Millions load the page and keep hitting reserve, even after it's sold out
3. Unpaid holds never return; a webhook can be lost or arrive after the hold expired
4. Bots and multi-account users grab most units

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Reserve without overselling: Redis gate + unit rows

![Step 1 · DD1 Reserve without overselling: Redis gate + unit rows](diagrams/step-1.png)

#### DD1 · Reserve without overselling

**Problem:** 10k units, 100k+ reserve attempts/s; one hot counter row serializes them, yet we must never oversell

**Added:** Redis as the gate; Postgres unit rows stay the truth

- When the sale is created, Postgres gets 10k unit rows and Redis a list free:{sale} of their unit_nos
- Reserve = one Lua script: HSETNX user → now in buyers:{sale}, LPOP a unit_no; empty → HDEL, 409 sold out. Already in → look up their hold in Postgres; no row and joined > 5 s ago (an earlier attempt crashed) → HDEL and retry; younger → 429 try again (a double-click is still writing)
- Then a conditional write on that unit's row: UPDATE unit SET status = held, holder, reservation_id, expires_at WHERE unit_no = n AND status = available. Each winner touches a different row, so no lock contention
- 0 rows updated (a replayed or duplicate unit) → pop again (pop-only script). Write error or UNIQUE violation (the partial UNIQUE blocks a 2nd unit per user) → RPUSH the unit back, HDEL the user
- Losers never reach Postgres: \~10k winner writes plus one per released unit

**Size:** Lua \~1 ms + row update \~5 ms ≈ 10 ms per winner; one Redis shard runs \~100k scripts/s; free list = 10k ints

**When things fail:** Redis down → reserve returns 503 (fail closed) and a replica is promoted; list and buyers hash are rebuilt from rows. Sale service crashes after a pop → the DD3 sweeper re-adds the unit within 10 s

**Trade-off:** I chose a Redis list + conditional row update because the gate is O(1) in memory and Postgres still guards every unit. Postgres alone with FOR UPDATE SKIP LOCKED on unit rows also works and is better for small sales (≤ \~5k req/s); I'd use it when no Redis is available.

**In the interview:** "Redis is the gate and Postgres unit rows are the truth. At sale creation, Redis gets a free list of the 10k unit numbers. Reserve is one Lua script: it records the user in a buyers hash and pops a unit number; an empty list is an instant sold out, so losers never reach Postgres. The winner then flips that unit's row to held with a conditional update where status is available; each winner touches a different row, so there's no lock contention. If that write fails, or the unique index blocks a second unit for the same user, the unit goes back on the list. If Redis is down, reserve fails closed with a 503 and the list is rebuilt from the rows. Postgres alone with SKIP LOCKED is fine for small sales, under about 5k requests a second. Here I'd do the math: one Redis shard runs about 100k scripts a second, and only about 10k winner writes reach Postgres, about 10 ms each."

### Step 2 · DD2 The spike: CDN, admission, early sold-out

![Step 2 · DD2 The spike: CDN, admission, early sold-out](diagrams/step-2.png)

#### DD2 · Survive the spike

**Problem:** \~1M users arrive within seconds; page loads and reserve retries far exceed what the Sale service and one Redis shard should take

**Added:** CDN for the page; admission and early reject in the existing gateway and Sale service

- The item page is static at the CDN; GET /sales/{id} is cached with s-maxage = 1 s, so origin sees \~1 req/s per edge location. It carries server time; the button enables at starts_at
- Gateway token bucket per sale on reserve: admit \~20k req/s in total (each node takes 20k / live nodes, count from the load balancer every 10 s; burst ≈ 1/50 s; no coordination); the rest get 429 with a jittered Retry-After of 1–3 s
- Sold out: when LPOP returns empty, the Sale service keeps a local flag for 1 s and answers 409 without calling Redis; the cached status flips to sold_out within \~1 s and clients stop
- Expired holds return units (DD3), so the flag is rechecked every second and the button re-enables

**Size:** 1M users × 2–3 tries over \~5 s ≈ 500k req/s at the gateway (\~50 nodes × 10k/s); 20k/s admitted → 10k units claimed in \~0.5 s; Redis at 20% of one shard

**When things fail:** CDN down → page served by Sale service behind the same gateway limits; a gateway node lost → its share of tokens goes unused for a moment

**Trade-off:** I chose a token bucket plus a cached sold-out state because they reuse the gateway and CDN and units go in under a second; in effect a random draw among first-second arrivals. A waiting room (queue tickets, admitted in arrival order) is better when fairness must be strict; I'd add one if users complain or units ≫ 10k.

**In the interview:** "About 1M users arrive in seconds, so the page is static on the CDN, and the status call is cached for 1 second. The gateway runs a token bucket per sale that admits about 20k reserves a second in total and answers the rest with 429 and a jittered Retry-After of 1 to 3 seconds. Once the free list is empty, each Sale server keeps a local sold-out flag for a second and answers 409 without calling Redis; expired holds can return units, so the flag is rechecked every second. It reuses the gateway and CDN and is in effect a random draw among first-second arrivals; a waiting room is better if fairness must be strict. If the CDN is down, the Sale service serves the page behind the same limits. Here I'd do the math: 1M users times 2 to 3 tries over 5 seconds is about 500k a second, about 50 gateway nodes; 20k admitted a second claims 10k units in half a second."

### Step 3 · DD3 Hold expiry and payment

![Step 3 · DD3 Hold expiry and payment](diagrams/step-3.png)

#### DD3 · Hold expiry and payment

**Problem:** a hold must expire after 10 min; payment is async at a third party; webhooks are retried, late or lost; payment can race the expiry

**Changed:** a sweeper in the Sale service, idempotent payment, webhook + reconciliation

- Pay: create the intent first (idempotency key = reservation_id, manual capture), then UPDATE status = paying, payment_intent_id WHERE reservation_id = r AND status = held AND expires_at > now(). 0 rows (and not already paying with this intent) → void it; the client gets the secret only after the update
- Authorized webhook: read the row by payment_intent_id. Sold → duplicate, ignore. No row (unit released) → void. Else card check (DD4), capture, then status = sold WHERE status IN (paying, releasing). Card check fails → void/refund, then the sweeper's release (available, RPUSH, HDEL)
- Sweeper (every 10 s), rows past expires_at: held → available (WHERE status = held). Paying → claim first: status = releasing WHERE status = paying (0 rows → someone else won), then retrieve the intent: authorized → the webhook path; else cancel it. Canceled → available, holder cleared, RPUSH unit_no, HDEL buyer; already captured → sold. It also re-adds available units missing from the list
- Reconciliation (hourly): captures without a sold row (crash after capture) → mark sold or refund

**Size:** ≤ 10k holds; index on (status, expires_at): a few ms per sweep

**When things fail:** provider down → rows stay paying / releasing; rows stuck in releasing > \~1 min are retried the same way (retrieve and cancel are idempotent); a unit is released only after a confirmed cancel

**Trade-off:** I chose a 10 s sweeper over expires_at because the index is tiny and it reuses the Sale service. Redis key expiry or a delayed queue releases closer to the second; I'd switch if the hold dropped to under a minute.

**In the interview:** "Payment can race the 10-minute hold expiry. Pay creates the intent first, keyed by reservation_id with manual capture, then marks the row paying only if it's still held and unexpired; if that matches nothing, the intent is voided. The authorized webhook reads the row by intent id: sold means a duplicate, no row means the unit was released so we void, otherwise we capture and mark sold. A sweeper every 10 seconds frees expired held rows; a paying row it first claims as releasing, retrieves the intent, and frees the unit only after a confirmed cancel. If the provider is down, rows stay paying or releasing and get retried, since retrieve and cancel are idempotent. I chose a sweeper over Redis key expiry because the index is tiny; I'd switch if holds dropped under a minute. Here I'd do the math: at most 10k holds, indexed on status and expires_at, so a sweep takes a few milliseconds."

### Step 4 · DD4 Bots, fairness, limits

![Step 4 · DD4 Bots, fairness, limits](diagrams/step-4.png)

#### DD4 · Bots, fairness, limits

**Problem:** bots and multi-account users fire thousands of reserves at second 0 and resell; fair-ish means one unit per real person

**Changed:** existing gateway limits and account rules; no new component

- Reserve needs a logged-in account that existed before the sale was announced, with a verified phone; checked from the session token, no extra call
- One unit per user: the Redis buyers hash (fast path) and the partial UNIQUE on holder (guarantee)
- Gateway rate limits per user (2 reserve req/s) and per IP (\~20/s in total, higher for known carrier NATs); excess → 429 before the token bucket, so bots don't burn shared admission
- Card check before capture: the authorized webhook looks for a sold row in this sale with the same card fingerprint; found → void (no charge), "already bought with this card", unit released. The UNIQUE on sold rows backstops two same-card captures at once (→ refund)
- A CAPTCHA only for flagged traffic (datacenter IPs, brand-new devices), and only if the business asks

**Size:** buyers hash ≤ \~10k ids ≈ 1 MB; limit counters in gateway memory: the load balancer hashes user id to one node; per IP, each node enforces limit / live nodes (count from the load balancer, refreshed every 10 s) with a burst of \~3, so one user's retries aren't cut

**When things fail:** a gateway node lost → its users rehash and their counters restart; a real user misflagged → 429s only, never a wrongly sold unit

**Trade-off:** I chose account rules plus per-user and per-IP limits because they reuse the gateway and stop the cheap attacks; multi-account bots can still hold units until the card check voids them. Bot-scoring services or invite-only lotteries are better for high-resale drops; I'd add one if most winners turn out to be linked accounts.

**In the interview:** "Fair-ish means one unit per real person, using existing components. Only accounts that existed before the sale was announced, with a verified phone, can reserve, checked from the session token. The gateway limits each user to 2 reserves a second and each IP to about 20, before the token bucket, so bots don't burn shared admission. One unit per user is the Redis buyers hash as the fast path and the partial unique index as the guarantee. Multi-account buyers are caught before capture: at authorization, if a sold row in this sale has the same card fingerprint, we void with no charge and release the unit. A misflagged real user only sees 429s, never a wrongly sold unit. Bot scoring or invite-only lotteries are better for high-resale drops; I'd add one if most winners turn out to be linked accounts. Here I'd do the math: the buyers hash is at most 10k ids, about 1 MB, and limit counters fit in gateway memory, with each user on one node."
