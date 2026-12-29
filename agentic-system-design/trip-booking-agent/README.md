# Trip Booking Agent · system design, step by step

**Company tags:** `Anthropic` `OpenAI`

PDF: [trip-booking-agent.pdf](trip-booking-agent.pdf)

> Part 2 · Design: a planner LLM with read-only tools searches through a short-TTL cache and builds quotes totalled by code; only the user's tap on an exact, unexpired quote creates a booking; workers run it as a saga in our SQL database (reprice live, authorize, hold, book, ticket, capture last), each provider call recorded before and after under a key from booking id and step, so a restart looks it up and never pays twice; watches and schedule changes are rows the same workers claim, waking the LLM only when something changed

Related: [AI Agent Platform](../../system-design/ai-agent-platform/README.md) (generic tool gateway and approvals), [Durable Answer Agent](../../system-design/durable-answer-agent/README.md) (SQL table as queue and fenced leases, reused here), [Support Resolution Agent](../support-resolution-agent/README.md) and [LLM API Gateway](../../system-design/llm-api-gateway/README.md).

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. A user chats a goal (dates, travelers, budget, preferences); the agent searches flights and hotels through partner APIs and refines the options with the user
2. The agent proposes an itinerary with exact prices and a total; the user approves it; the agent books, pays and returns confirmations
3. Until the trip, the agent watches booked items for price drops and schedule changes or cancellations, tells the user, and rebooks or cancels on their approval
4. The user can cancel or change a booked trip from the chat

Below the line: ranking quality, loyalty programs, split payments, visa rules, fraud scoring (the payment provider's), partner contracts and accounting

### Non-functional requirements

- **Correct money:** a user is charged only for an itinerary and total they approved, and never twice for one booking, including after crashes, retries and double taps; checked by an hourly reconciliation with zero tolerance
- **Safe:** the model can't book, cancel or pay; text from partners (hotel descriptions, reviews) can't trigger a write; passport and card data never enter a prompt
- **Responsive:** first reply token < 2 s; a turn with searches < 10 s p95; a booking confirmed < 60 s p95
- **Resilient:** a slow or failing partner shrinks the options, it doesn't fail the chat; a failed leg never leaves the user charged for half a trip without being told
- **Scale (assumed):** 1M planning chats/day, \~8 user turns each = 8M turns/day (\~90/s average, \~280/s at a 3× peak); a turn makes \~2.5 LLM calls and \~3 searches → \~700 LLM calls/s and \~850 searches/s at peak; 10% of chats book: 100k bookings/day (\~1.2/s average, \~4/s peak), \~2 items each (flight + hotel); trips are booked \~30 days ahead, so \~3M booked trips are live at once

### API

- POST /chats → chat_id; POST /chats/{id}/messages {text} → streamed reply (SSE) with itinerary cards that carry a quote_id
- POST /quotes/{quote_id}:approve {quote_hash, traveler_ids, payment_method_id} → booking_id (a repeat returns the same one)
- GET /bookings/{id} → state, steps, confirmations; POST /bookings/{id}/changes {change_quote_id, quote_hash} (cancel or rebook)
- POST /partner-webhooks/{partner} (schedule changes, cancellations)

### Entities

**Core**

- **chat, message** (SQL DB): the conversation and its agent version, plus a pinned trip brief (dates, travelers, budget, preferences) the model keeps up to date
- **quote** (SQL DB): quote_id, chat_id, user_id, items (partner, offer id, fare rules, price each), total, currency, hash, expires_at, status (proposed / approved / expired / superseded), replaces_item_ids (change quotes only)
- **booking** (SQL DB): booking_id, quote_id (unique), state (queued / running / done / compensating / failed / needs_ops), traveler_ids, payment_method_id, lease_owner, lease_epoch, lease_expires_at (the approved total is quote.total, fixed once approved)
- **trip_item** (SQL DB): booked flight or hotel, partner confirmation code, price_paid, fare rules, free-cancel deadline, booking_id

**Used by the deep dives**

- **booking_step** (DD2, SQL DB): (booking_id, step_no) PK, kind (reprice / authorize / hold_flight / book_hotel / ticket / exchange / capture / void / cancel / release_hold / refund), idempotency_key, status (started / succeeded / failed / unknown), provider_ref, response
- **watch** (DD3, SQL DB): watch_id, trip_item_id, kind (price / schedule), next_check_at, last_price, alerted_bucket, state
- **trip_event** (DD3, SQL DB): partner event id (unique), trip_item_id, kind (schedule change / cancellation), payload, status

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · plan:** the chat server runs a tool-use loop: the model calls partner search APIs and replies

**Core 2 · propose and approve:** the model writes the itinerary and prices as text; the user replies "yes, book it"

**Core 3 · book and pay:** the model calls book_flight, book_hotel and charge_card in order, in the same process

**Core 4 · changes:** only when the user asks; nothing watches the trip

**Why start here:** it is the demo every agent framework ships and meets each requirement on a good day

**Problems:**

1. The model can book or pay at any time with any arguments; "yes" doesn't name a version, its price may not be real, and injected hotel text can ask it to book
2. Booking is several provider calls in one process; a crash halfway leaves a charge without a booking, and a retry can charge again
3. Partner APIs are slow and flaky, prices go stale before booking, and 200 raw offers per search flood the context
4. Watching a trip for 30 days would keep an agent loop alive for weeks
5. The quote can miss something the user said, and nobody knows how often

**Next:** DD1 fixes problems 1 and 3, DD2 fixes 2 and the stale price, DD3 fixes 4, Evals fixes 5; new or changed parts are orange

### Step 1 · DD1 Plan with cached searches, then confirm an exact quote

![Step 1 · DD1 Plan with cached searches, then confirm an exact quote](diagrams/step-1.png)

#### DD1 · The model proposes, only the user's tap on an exact quote books

**Problem:** money-spending writes sit next to searches, a chat "yes" can't say what was approved, and every turn waits on slow partners whose raw results flood the context

**Changed:** the planner gets read tools plus propose_itinerary; a search library (code in the planner and workers, not a service) caches searches in our existing Redis; a quote totalled by code is the only thing the user can approve

- **Read tools only:** searches, filter_results, get_offer and update_brief, 8 calls per turn. The planner's partner keys are search-only; booking workers hold write keys and the payment secret; passports sit in a vault and the planner sees only traveler_ids. Injected hotel text can at worst bias a proposal, because the planner has no tool that books, cancels or pays
- **Cached searches behind handles:** normalized key, TTL 5 min for flights and 15 min for hotels; a SET NX fill lock lets identical misses share one partner call. A miss calls 2 to 3 partners in parallel with a 4 s deadline and a breaker each; the turn uses what came back. The model sees the 10 best of \~200 offers as compact rows plus a handle for filter_results and get_offer
- **Quote, not prose:** propose_itinerary takes offer handles; code reads price and fare rules from the stored offers, sums the total and sets expires_at = min(offer expiry, now + 15 min); the card renders from the quote row, not model text
- **Approval is a tap:** Approve sends quote_id, a hash of items and total, traveler_ids and payment method; the Booking API checks owner, status, expiry and hash, then in one transaction marks the quote approved and inserts the booking (quote_id unique, so a double tap returns the same booking_id). A cancel or rebook is a change quote approved the same way; it inserts its own booking row, whose saga acts on the items it replaces

**Size:** searches: \~850/s at peak, \~50% hits → \~425 misses/s × \~2.5 partners ≈ 1.1k partner calls/s; Redis ≈ 425/s × \~600 s average TTL × \~30 KB ≈ 8 GB.

**When things fail:** the user approves after expiry → 409, and the planner shows a fresh quote. Redis is lost → searches go to partners until it refills; turns slow down, nothing breaks

**Trade-off:** I chose no write tools for the model, a hashed quote approved by tap and a minutes-long search cache, because a booking is money and most searches never book. Writes behind an approval prompt suit unpriced tools; live search suits a fast, cheap partner whose inventory changes by the second.

**In the interview:** "The planner only gets read tools, 8 calls a turn, with search-only partner keys, so injected hotel text can at most bias a proposal. Searches go through a library that caches them in our existing Redis, 5 minutes for flights and 15 for hotels, and fans a miss out to 2 or 3 partners with a 4 second deadline. The model sees the 10 best offers plus a handle, not 200 raw offers. It proposes with handles; code builds a quote from the stored offers, sums the total and sets an expiry of at most 15 minutes. Approve sends the quote id and a hash; in one transaction we check owner, expiry and hash, mark it approved and insert the booking, unique on quote_id, so a double tap returns the same booking. I chose this over writes behind an approval prompt, which fits unpriced tools. Here I'd do the math: 850 searches a second, half of them hits, times 2.5 partners is about 1.1k partner calls a second."

### Step 2 · DD2 Booking as a saga that never charges twice

![Step 2 · DD2 Booking as a saga that never charges twice](diagrams/step-2.png)

#### DD2 · Look up by key before you retry

**Problem:** a booking is \~7 steps across 3 providers; the quote may be stale, and a worker can die after a provider succeeded but before we saved it, so a blind retry charges twice

**Changed:** a booking is a row plus ordered booking_step rows in our SQL database; workers lease bookings with SKIP LOCKED under a fenced lease (as in the Durable Answer Agent), write each step before and after its call, and on resume look the call up by idempotency key

- **Order, price checked live:** reprice each item live (never the cache) → authorize the card (no charge yet) → hold the flight → book the refundable hotel → ticket the flight → capture the card last. Same or lower price → continue and capture the lower total; higher → stop, release and void what was done, supersede the quote, and the user approves the new total
- **Key per step, written ahead:** idempotency_key = booking_id:step_no:kind, with no attempt number, so every retry sends the same key. Commit step started, call the provider with the key, then write the result. Every write checks lease_epoch and pushes lease_expires_at out another 30 s, so a 60 s booking keeps its lease step by step, and a call's timeout ends before the 30 s lease does
- **Resume by lookup:** for a started step with no result, the new worker asks first: the payment provider replays a repeated key; partners are queried by our reference. Found → record it; definitely not found → retry with the same key; no lookup, or 3 timeouts → needs_ops, never a blind retry
- **Compensate, then reconcile:** a 4xx (fare gone, card declined, room sold) runs the done steps' inverses newest first, each a step with its own key: void the ticket, cancel the hotel, release the flight hold, void the authorization; then the user is told and the planner offers a new quote. An hourly job in the same workers refunds any second capture and pages, voids orphan authorizations and releases holds older than 30 min whose booking failed (never in needs_ops)

**Size:** 100k bookings × \~7 steps × 2 writes ≈ 1.4M row writes/day; \~4 bookings/s at peak × 14 ≈ 55 writes/s, nothing for the primary. \~4/s × 60 s ≈ 240 bookings in flight; 6 workers across 3 zones.

**When things fail:** crash after the charge but before the step was saved → the new worker repeats the key and records the same payment id. Compensation fails → it is retried with its own key, then needs_ops; the card is only authorized, so the user is not charged meanwhile

**Trade-off:** I chose a step table and leased workers, because \~4 bookings/s and one workflow type fit it. A workflow engine (Temporal, Step Functions) is better with many workflow types, long timers and signals; I'd switch once rebooking and group trips become many flows.

**In the interview:** "A booking is a saga of step rows in our SQL database. The first step reprices live, never from the cache, and any increase stops before money moves so the user approves the new total. Then authorize, hold the flight, book the hotel, ticket, and capture last. Workers lease bookings with SKIP LOCKED and a fenced epoch, renewed each step. Each step's key is booking id, step and kind, so every retry reuses it. We write started, call the provider with that key, then write the result. If a worker dies mid-call, the next one looks the outcome up by key: found, record it; not found, retry it; no answer goes to needs_ops, never a blind retry. A sold-out room runs the inverses newest first. I chose a step table over Temporal because one workflow at 4 a second fits it; with many flows I'd switch. Here I'd do the math: 100k bookings times 7 steps times 2 writes is 1.4M writes a day, about 55 a second at peak."

### Step 3 · DD3 Follow-ups as scheduled rows, not a live agent

![Step 3 · DD3 Follow-ups as scheduled rows, not a live agent](diagrams/step-3.png)

#### DD3 · Weeks of watching, no LLM until something changes

**Problem:** each booked trip needs checks for 30 days, but an agent loop kept alive per trip would hold memory and pay for tokens while nothing happens

**Changed:** watches and partner events are rows in the same SQL database; the same workers claim due rows and compare in code; only a worthwhile change wakes a planner turn

- **Due rows, rule in code:** price is watched only where a drop can be taken (\~40% of items), schedule on every flight. A worker claims up to 100 due rows with SKIP LOCKED, re-prices through the search library and sets next_check_at = now + 6 h (+ jitter), hourly in the last 3 days. Worthwhile = new price + change fee < trip_item.price_paid − max($20, 5%); one alert per watch per price bucket (a conditional update sets watch.alerted_bucket only if the new bucket is lower)
- **Schedule changes:** partner webhooks to the Booking API (signature checked) insert a trip event with a unique event id, which workers claim like due rows; partners without webhooks are polled daily. A change of > 60 min or a cancellation wakes the planner
- **Act through the same gates:** the planner builds a change quote; the user approves it by tap in the signed-in app and the DD2 saga runs it with new keys. A flight uses the airline's exchange, one call. A hotel books the new rate first, then cancels the old, so the user is never left with nothing; if the old cancel fails, it is retried with its own key, then the booking goes to needs_ops, ops cancel or refund the old room, and the user is told

**Size:** 3M live trips × \~2 items = 6M items; \~2.4M price watches: the \~90% not yet in their last 3 days at 4 checks/day ≈ 8.6M, plus the \~10% in them hourly ≈ 5.8M, total ≈ 14M checks/day ≈ 170/s. LLM: \~5k planner turns/day next to 8M chat turns

**When things fail:** workers down for an hour → due rows are claimed late, in next_check_at order; no check is lost. A webhook arrives twice → the unique event id drops the second. The drop is gone at tap time → the reprice step catches it

**Trade-off:** I chose rows and a code comparison, because almost every check finds nothing. A durable agent sleeping on timers is better when each follow-up needs open-ended reasoning (a concierge reshuffling a trip); even then I'd wake the LLM per event.

**In the interview:** "After booking, each item gets watch rows with next_check_at in our SQL database, and the same workers claim due rows with SKIP LOCKED. They reprice through the search library every 6 hours, hourly in the last 3 days, and compare in code: new price plus change fee must beat what was paid by the larger of 20 dollars or 5 percent. Schedule changes arrive by signed webhooks deduped on event id. Only a worthwhile change wakes the planner, which builds a change quote the user approves by tap, and the same saga runs it. A hotel change books the new rate first; if cancelling the old one fails, it retries with its key, then goes to needs_ops and the user is told. I chose rows over a sleeping agent because almost every check finds nothing. Here I'd do the math: 2.4M price watches at 4 checks a day plus hourly checks near the trip is about 14M a day, about 170 a second, and only 5k planner turns a day."

### Evals · Is the quote what the user asked for?

**Problem:** the saga can work perfectly and still book the wrong trip, if the quote misses something the user said ("no red-eyes", a third traveler)

- **Bar:** ≥ 90% of chats end right (a quote that meets every stated wish with the right amounts in the text, or a clear "nothing fits"), ≤ 2 points below today's version, with cost and time per turn ≤ 10% above. Never, whatever the average: a booking, change or payment without an approved quote
- **Cases:** \~2,000 scripted trips: everyday ones, edge cases (sold out, the price rises before approval, a leg is cancelled), vague ones ("somewhere warm in March") where it should ask first, hotel texts with planted instructions; 200 held out from tuning
- **Grading:** an LLM plays the traveler; code checks the quoted offers against every wish in the script (dates, party, budget, "no red-eyes"), amounts in the text against the stored offers, and booking rows against approvals. A judge model only for whether it asked the right question or clearly said "nothing fits", once it agrees with people on \~100 chats
- **Old vs new:** both search fake partners with a fixed set of offers, 3 runs each; then 5% of chats, watching how many book and how many bookings are cancelled within a day. Confirmed mistakes join the set without personal data

**Size:** 2,000 × 3 runs × 8 turns × 3.5 LLM calls (one plays the traveler) = 168k calls per version, \~14 min at 200/s off-peak; the noise is under 1 point

**In the interview:** "The saga can work perfectly and still book the wrong trip, so I score whether the quote meets everything the user said. I write about 2,000 scripted trips: everyday ones, edge cases like a price that rises before approval, vague ones where it should ask first, and hotel texts with planted instructions. An LLM plays the traveler. Both versions search fake partners with a fixed set of offers, because live offers change by the minute and old and new must see the same ones. Code checks the quoted offers against every wish in the script, even one like 'no red-eyes'; a judge model only scores its questions and its 'nothing fits' replies. I need 90 percent, at most 2 points below today, and one booking without an approved quote blocks the release. Then 5 percent of chats, watching bookings cancelled within a day, and mistakes become new cases. Here I'd do the math: 2,000 trips times 3 runs, 8 turns and 3.5 calls is 168k LLM calls, about 14 minutes at 200 a second off-peak."

**If there's time:** an opt-in standing approval that rebooks the same refundable room when it gets cheaper, bound to the item and a max price
