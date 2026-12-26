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

- GET /sales/{id} → item, price, starts_at, server time, status (upcoming / live / sold_out / ended), units left (approx.)
- POST /sales/{id}/reservations → {reservation_id, expires_at} · 409 sold out / not started / ended · 429 try again (Retry-After)
- POST /reservations/{id}/payment → provider client secret (idempotent per reservation)
- GET /reservations/{id} → held / paying / sold, read from the unit row holding that reservation_id (not available); 404 once the hold is released, which the client shows as expired
- POST /webhooks/payments (provider → us, signed)

**Below the line**

- catalog search, orders, refunds UI, admin sale setup

Auth: logged in to reserve and pay (session token); viewing is anonymous

### Entities

**Core**

- **sale** (Postgres): sale_id PK, item_id, total_units (10k), price, announced_at, starts_at, ends_at
- **unit** (Postgres, one row per unit, created with the sale): (sale_id, unit_no) PK, status (available / held / paying / sold), holder_user_id, reservation_id (indexed), expires_at, payment_intent_id (indexed); partial UNIQUE (sale_id, holder_user_id) WHERE status ≠ available

**Used by the deep dives**

- **free list** (DD1, Redis): free:{sale} = list of available unit_nos; holder:{sale} = hash user_id → unit_no; loaded:{sale} set when both are built
- **sale status** (DD2): JSON cached 1 s at the CDN, units left from the free list's length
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

**Next:** DD1 fixes problem 1, DD2 fixes 2 and 4, DD3 fixes 3; new or changed components get an orange outline

### Step 1 · DD1 Reserve without overselling: Redis gate + unit rows

![Step 1 · DD1 Reserve without overselling: Redis gate + unit rows](diagrams/step-1.png)

#### DD1 · Reserve without overselling

**Problem:** 10k units, 100k+ reserve attempts/s; one hot counter row serializes them, yet we must never oversell

**Added:** Redis as the gate; Postgres unit rows stay the truth

- When the sale is created, Postgres gets 10k unit rows and Redis a list free:{sale} of their unit_nos, then a key loaded:{sale}
- Sale window: the Sale service refuses a reserve before starts_at or from ends_at on (409 not started / ended) before it calls Redis, using its own NTP-synced clock and the sale row cached in memory. The page's button is only a convenience, so a script can't take units early; holds made in time can still be paid after ends_at
- Reserve = one Lua script. It first looks the user up in holder:{sale}: found → it returns that unit_no, so a winner whose first answer was lost gets the same unit back even after the list is empty. Else it LPOPs a unit_no and records the holder; loaded:{sale} missing → 503, an empty list (Redis deletes it) with loaded:{sale} present → 409 sold out, so losers never reach Postgres (\~10k winner writes plus one per released unit)
- Then a conditional write on that unit's row: UPDATE unit SET status = held, holder, reservation_id, expires_at WHERE unit_no = n AND status = available. Each winner touches a different row, so no lock contention. 0 rows updated → if this user already holds it (a retry), return that reservation; otherwise (a stale unit) drop the holder entry and try again
- One unit per user: the partial UNIQUE on (sale_id, holder_user_id) is the guarantee. If Redis lost the holder entry and the user pops a second unit, the write gets a UNIQUE violation, that unit is RPUSHed back and the existing reservation is returned. Any other write error also puts the unit back. Whatever puts a unit back removes its holder entry in the same script

**Size:** the Lua script runs \~10 µs on the shard, so one Redis shard runs \~100k scripts/s; a winner's reserve ≈ \~1 ms Redis round trip + \~5 ms row update ≈ 6 ms, \~10 ms with network (assumed); free list = 10k ints. Postgres gets one update per winner, so while units last its write rate is DD2's admitted rate: 20k single-row updates/s for \~0.5 s, each on a different row, \~200 in flight at 10 ms (a pool of a few hundred connections)

**When things fail:** Redis down → reserve returns 503 (fail closed) and a replica is promoted; the list and the holder hash are rebuilt from the unit rows, then loaded:{sale} is set, so a Redis that restarts empty answers 503, never a false sold out. Sale service crashes after a pop → the DD3 sweeper re-adds the unit within 10 s

**Trade-off:** I chose a Redis list + conditional row update because the gate is O(1) in memory and Postgres still guards every unit. Postgres alone with FOR UPDATE SKIP LOCKED on unit rows also works and is better for small sales (≤ \~5k req/s); I'd use it when no Redis is available.

**In the interview:** "Redis is the gate and Postgres unit rows are the truth. Redis holds a free list of the 10k unit numbers. The Sale service refuses any reserve outside the sale window, so a script can't start early. Reserve is one Lua script: a user who already holds a unit gets it back, so a retry is safe; otherwise it pops one, and an empty list is an instant sold out, so losers skip Postgres. The winner then flips that unit's row to held with a conditional update where status is available; each winner touches a different row, so no lock contention. A partial unique index on the holder guarantees one unit per user even if Redis forgets. If Redis is down or restarts empty, a missing loaded flag makes reserve fail closed with a 503 until the list is rebuilt from the rows. Postgres alone with SKIP LOCKED is fine for small sales, under 5k requests a second. Here I'd do the math: one Redis shard runs about 100k scripts a second, and only about 10k winner writes reach Postgres, about 10 ms each."

### Step 2 · DD2 The spike and fairness: CDN, admission, limits

![Step 2 · DD2 The spike and fairness: CDN, admission, limits](diagrams/step-2.png)

#### DD2 · Survive the spike, one unit per real person

**Problem:** \~1M users arrive within seconds; page loads and reserve retries far exceed what the Sale service and one Redis shard should take, and bots and multi-account users fire thousands of reserves at second 0

**Added:** CDN for the page; admission, limits and early reject in the existing gateway and Sale service

- The item page is static at the CDN; GET /sales/{id} is cached with s-maxage = 1 s, so origin sees \~1 req/s per edge location. It carries server time; the button enables at starts_at, and the Sale service enforces it (DD1)
- Gateway limits, in this order: per user (2 reserve req/s; the load balancer hashes by user id, so one node sees all of a user's requests), so one script can't burn shared admission; then a token bucket per sale that admits \~20k req/s in total (each node takes 20k / live nodes, count from the load balancer every 10 s; no coordination). The rest get 429 with a jittered Retry-After of 1–3 s
- Account rules: reserve needs a logged-in account that existed before the sale was announced, with a verified phone; checked from the session token, no extra call. This is what stops one person with many new accounts. There is no per-IP limit: units go in half a second, so a limit loose enough for a shared carrier or office IP wouldn't stop bots
- Sold out: the script answers 409 straight from Redis (at most the admitted 20k/s, 20% of one shard), and the cached status flips to sold_out within \~1 s. Expired holds return units (DD3), so clients keep polling that cached status slowly (every 10–30 s) and enable the button again when units left > 0 and the sale hasn't ended

**Size:** 1M users × 2–3 tries over \~5 s ≈ 500k req/s at the gateway (\~50 nodes × 10k/s); 20k/s admitted → 10k units claimed in \~0.5 s; Redis at 20% of one shard. Nearly every admitted request wins while units last, so 20k/s is also the Postgres write rate (DD1); the bucket is the knob: if one primary can't take it, 10k/s still sells out in \~1 s. Per-user counters live in gateway memory: the load balancer hashes user id to one node

**When things fail:** CDN down → page served by Sale service behind the same gateway limits; a gateway node lost → its users rehash, their counters restart and its share of tokens goes unused for a moment; a real user misflagged → 429s only, never a wrongly sold unit

**Trade-off:** I chose a token bucket, a per-user limit, account rules and a cached sold-out state because they reuse the gateway and CDN and units go in under a second; in effect a random draw among first-second arrivals. A waiting room (queue tickets, admitted in arrival order) is better when fairness must be strict, and bot scoring or invite-only lotteries for high-resale drops; I'd add one if most winners turn out to be linked accounts.

**In the interview:** "The page is static on the CDN, and the status call is cached for 1 second. The gateway first limits each user to 2 reserves a second, then a token bucket per sale admits about 20k reserves a second and answers the rest with 429. Only accounts that existed before the sale was announced, with a verified phone, can reserve; that stops multi-account bots better than an IP limit, which would also block real users behind one carrier IP. Once the free list is empty, Redis answers sold out, the cached status shows it within a second, and pages keep polling slowly, because expired holds bring units back after 10 minutes. It's in effect a random draw among first-second arrivals; a waiting room is better if fairness must be strict. A misflagged user only sees 429s. Here I'd do the math: 1M users times 2 to 3 tries over 5 seconds is about 500k a second, about 50 gateway nodes; 20k admitted a second claims 10k units in half a second, also 20k Postgres row updates a second."

### Step 3 · DD3 Hold expiry and payment

![Step 3 · DD3 Hold expiry and payment](diagrams/step-3.png)

#### DD3 · Hold expiry and payment

**Problem:** a hold must expire after 10 min; payment is async at a third party; webhooks are retried, late or lost; payment can race the expiry

**Changed:** a sweeper in the Sale service, idempotent payment, webhook + reconciliation; the provider's intent decides any race between capture and release

- Pay: create the intent first (idempotency key = reservation_id, manual capture), then UPDATE status = paying, payment_intent_id WHERE reservation_id = r AND status = held AND expires_at > now(). 0 rows (and not already paying with this intent) → void it; the client gets the secret only after the update
- Authorized webhook: read the row by payment_intent_id. Sold → duplicate, ignore. No paying row (unit released) → void. Else capture, then status = sold WHERE status = paying
- Sweeper (every 10 s), rows past expires_at: held → available WHERE status = held AND reservation_id = r AND expires_at < now(), so a slow sweeper can't free someone's newer hold, then RPUSH the unit. Paying → retrieve the intent first: authorized (its webhook was lost) → take the webhook path above. Otherwise cancel it; only if the cancel succeeds, status = available WHERE status = paying AND reservation_id = r, then RPUSH. If the capture already won, the cancel fails and the webhook marks the row sold. It also re-adds available units missing from the list
- Reconciliation (hourly): captures without a sold row (crash after capture) → mark sold or refund

**Size:** ≤ 10k holds; index on (status, expires_at): a few ms to find expired rows. All unpaid holds expire together at minute 10: e.g. 1,000 paying rows × 2 provider calls × 200 ms, 50 at a time ≈ 8 s

**When things fail:** provider down → expired rows stay paying and the next sweep retries the cancel (cancel is idempotent); a unit is released only after a confirmed cancel, so it is never sold twice

**Trade-off:** I chose a 10 s sweeper over expires_at because the index is tiny and it reuses the Sale service. Redis key expiry or a delayed queue releases closer to the second; I'd switch if the hold dropped to under a minute.

**In the interview:** "The provider's intent decides any race with the 10-minute hold. Pay creates the intent first, keyed by reservation_id with manual capture, then marks the row paying only if it's still held and unexpired; if that matches nothing, the intent is voided. The authorized webhook reads the row by intent id: sold is a duplicate, no paying row means released so we void, else we capture and mark sold. A sweeper every 10 seconds frees expired held rows; for an expired paying row it retrieves the intent: if it's authorized, the webhook was lost, so it captures; otherwise it cancels and frees the unit only if the cancel succeeds. If the provider is down, the next sweep retries. I chose a sweeper over Redis key expiry because the index is tiny; I'd switch if holds dropped under a minute. Here I'd do the math: at most 10k holds, indexed on status and expires_at, so finding expired rows takes a few milliseconds. The big sweep is at minute 10: say 1,000 abandoned payments, two provider calls each, 50 at a time, about 8 seconds."
