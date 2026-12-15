# Trip Booking Agent · system design, step by step

**Company tags:** `Anthropic` `OpenAI`

PDF: [trip-booking-agent.pdf](trip-booking-agent.pdf)

> Part 2 · Design: a planner LLM with read-only search tools builds quotes whose items and total come from offer data, not model text; only the user's tap on an exact, unexpired quote (or on an opt-in rebook rule) creates a booking; deterministic booking workers run it as a saga in the SQL database we already have, re-price, authorize, hold, book and ticket, then capture, each provider call recorded before and after under an idempotency key derived from booking id and step, so a restart looks the call up by its key and never pays twice; searches are cached for minutes behind handles, and price watches and schedule changes run as scheduled rows that wake the LLM only when something changed

Related: [AI Agent Platform](../../system-design/ai-agent-platform/README.md) (generic event log, tool gateway and approvals for any agent), [Durable Answer Agent](../../system-design/durable-answer-agent/README.md) (the SQL table as queue, fenced leases and replay that this design reuses), [Support Resolution Agent](../support-resolution-agent/README.md) (refunds and account changes as gated writes) and [LLM API Gateway](../../system-design/llm-api-gateway/README.md) (model routing and quotas). This design focuses on what differs: side effects that move money across several outside partners, an approval bound to an exact price that goes stale in minutes, and follow-up work that lasts weeks after the chat ends.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. A user chats a goal (dates, travelers, budget, preferences); the agent searches flights and hotels through partner APIs and refines the options with the user
2. The agent proposes an itinerary with exact prices and a total; the user approves it; the agent books, pays and returns confirmations
3. Until the trip, the agent watches booked items for price drops and schedule changes or cancellations, tells the user, and rebooks or cancels on their approval
4. The user can cancel or change a booked trip from the chat

Below the line: ranking quality, loyalty programs, split payments, visa rules, fraud scoring (the payment provider's), partner contracts and accounting

### Non-functional requirements

- **Correct money:** a user is charged only for an itinerary and total they approved, and never twice for one booking, including after crashes, retries and double taps; checked by a daily reconciliation with zero tolerance
- **Safe:** the model can't book, cancel or pay; text from partners (hotel descriptions, reviews) can't trigger a write; passport and card data never enter a prompt
- **Responsive:** first reply token < 2 s; a turn with searches < 10 s p95; a booking confirmed < 60 s p95
- **Resilient:** a slow or failing partner shrinks the options, it doesn't fail the chat; a failed leg never leaves the user charged for half a trip without being told
- **Scale (assumed):** 1M planning chats/day, \~8 user turns each = 8M turns/day (\~90/s average, \~280/s at a 3× peak); a turn makes \~2.5 LLM calls and \~3 searches → \~700 LLM calls/s and \~850 searches/s at peak; 10% of chats book: 100k bookings/day (\~1.2/s average, \~4/s peak), \~2 items each (flight + hotel); trips are booked \~30 days ahead, so \~3M booked trips are live at once

### API

- POST /chats → chat_id; POST /chats/{id}/messages {text} → streamed reply (SSE) with itinerary cards that carry a quote_id
- POST /quotes/{quote_id}:approve {quote_hash, traveler_ids, payment_method_id} + Idempotency-Key → booking_id
- GET /bookings/{id} → state, steps, confirmations; POST /bookings/{id}/changes {change_quote_id, quote_hash} (cancel or rebook)
- POST /partner-webhooks/{partner} (schedule changes, cancellations)

### Entities

- **chat, message** (SQL DB): the conversation, plus a pinned trip brief (dates, travelers, budget, preferences) the model keeps up to date
- **quote** (SQL DB): quote_id, chat_id, user_id, items (partner, offer id, fare rules, price each), total, currency, hash, expires_at, status (proposed / approved / expired / superseded)
- **booking** (SQL DB): booking_id, quote_id (unique), state (queued / running / done / compensating / failed / needs_ops), traveler_ids, payment_method_id, lease_owner, lease_epoch, lease_expires_at, approved_total
- **booking_step** (SQL DB): (booking_id, step_no) PK, kind (reprice / authorize / hold_flight / book_hotel / ticket / capture / void / cancel / refund), idempotency_key, status (started / succeeded / failed / unknown), provider_ref, response
- **trip_item** (SQL DB): booked flight or hotel, partner confirmation code, fare rules, free-cancel deadline
- **watch** (SQL DB): watch_id, trip_item_id, kind (price / schedule), next_check_at, last_price, state
- **trip_event** (SQL DB): partner event id (unique), trip_item_id, kind (schedule change / cancellation), payload, status
- **search result** (existing Redis cache): offers for one normalized search, behind a handle, 5 to 15 min TTL

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · plan:** the chat server runs a tool-use loop: the model calls search_flights and search_hotels on partner APIs, reads the results and replies

**Core 2 · propose and approve:** the model writes the itinerary and prices as text; the user replies "yes, book it"

**Core 3 · book and pay:** the model calls book_flight, book_hotel and charge_card in order, in the same process

**Core 4 · changes:** only when the user comes back and asks; nothing watches the trip

**Why start here:** it is the demo every agent framework ships; it meets each functional requirement on a good day, then fix the problems one by one

**Problems:**

1. The model can call book or pay at any time with any arguments; "yes" doesn't say which version it approves, the price in its text may not be the real one, and injected text in a hotel description can ask it to book
2. Booking is several calls to several providers in one process; a crash or timeout halfway leaves a hold without a ticket or a charge without a booking, and a retry can charge again
3. Partner APIs are slow and flaky, every turn hits them, prices go stale between search and booking, and 200 raw offers per search flood the context
4. Watching a trip for 30 days would mean keeping an agent loop alive for weeks per trip

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Plan, then confirm an exact quote

![Step 1 · DD1 Plan, then confirm an exact quote](diagrams/step-1.png)

#### DD1 · The model proposes, only the user's tap on an exact quote books

**Problem:** writes that spend the user's money are in the same tool list as searches, and approval is a chat message that can't say what exactly was approved

**Changed:** the planner gets read tools plus propose_itinerary; a quote with a total computed by code is the only thing the user can approve; the booking workers, not the model, hold partner write and payment credentials

- **Read tools are free to call:** search_flights, search_hotels, filter_results, get_offer and update_brief have no side effects, so the planner calls them without asking; budget per turn: 8 tool calls, 40 s, 80k tokens; the same (tool, args) twice returns the earlier result with a note, a third time ends the turn with what it has
- **Quote, not prose:** propose_itinerary takes offer handles; the quote builder reads price, fare rules and cancel terms from the stored offers, sums the total in code, and sets expires_at = min(offer expiry, now + 15 min). The card the user sees is rendered from the quote row; the model's text around it can't change an item or a price
- **Approval is a tap:** Approve sends quote_id, the hash of the quote's items, total and currency, and the chosen traveler_ids and payment method; the Booking API checks that the user owns the quote, the travelers and the payment method, the traveler count matches the quote, status proposed, not expired and hash match, then in one transaction sets the quote approved and inserts the booking with those travelers and payment method (quote_id unique; a double tap or a retried POST that finds the quote already approved returns its existing booking_id instead of a 409). If the user types "book it", the model can only point to the Approve button. A cancel or rebook is a change quote (refund or penalty from the fare rules) approved the same way
- **Least privilege:** the planner's partner keys are search-only; booking workers hold the write keys and the payment provider's secret. Passport details go into a form and a vault; the planner sees traveler_ids, never the numbers
- **Prompt injection:** hotel descriptions and reviews are untrusted text inside tool results; at worst they bias a proposal the user still sees with structured prices, because the planner has no tool that writes
- **One agent:** one planner per chat; booking and watching are plain code, so there is no second agent to coordinate
- **Evaluation:** 2k scripted trip requests run against partner sandboxes with a simulated user; graders check dates, budget and stated preferences, and one hard check: zero write calls without an approved quote; in production we track approve rate, price-changed rate (DD3) and complaints per 10k bookings

**Size:** \~2 quotes per chat = 2M/day (\~70/s peak) × \~3 KB ≈ 6 GB/day, unapproved quotes deleted after 7 days; approvals 100k/day, \~4/s peak. Planner: 8 turns × 2.5 calls × \~10k input tokens ≈ 200k tokens per chat, \~85% from the prompt cache because the system prompt, tools and earlier turns are a stable prefix and the pinned brief goes last, so editing it doesn't break the cache

**When things fail:** the user approves after expiry → 409, the planner re-prices and shows a new quote (DD3). The planner proposes an offer that no longer exists → the quote builder rejects the handle and the model gets the error to search again. A malformed tool call (bad airport code, past date) fails JSON schema validation and goes back to the model; after 2 failed repairs it asks the user

**Trade-off:** I chose to keep write tools out of the model entirely and approve a hashed quote by tap, because a booking is money and a chat "yes" can't name a version. Letting the model call writes behind an approval prompt is better for open-ended tools with no fixed price; here every write maps to a quote, so the narrower gate costs nothing.

**In the interview:** "The planner only gets read tools: searches, filters and the brief, 8 calls a turn. It proposes with offer handles; code builds a quote from the stored offers, sums the total and sets an expiry of at most 15 minutes, and the card renders from that row. Approve sends the quote id and a hash of items and total; in one transaction we check owner, status, expiry and hash, mark the quote approved and insert the booking, unique on quote_id, so a double tap returns the same booking. Only booking workers hold write keys, so injected hotel text can at most bias a proposal. I chose this over writes behind an approval prompt, which fits open-ended tools with no fixed price; here every write maps to a priced quote. An expired quote gets a 409 and a fresh quote. Here I'd do the math: about 2 quotes per chat is 2M a day, about 70 a second at peak, and approvals about 4 a second, easy for one SQL primary."

### Step 2 · DD2 Booking as a saga that never charges twice

![Step 2 · DD2 Booking as a saga that never charges twice](diagrams/step-2.png)

#### DD2 · Look up by key before you retry

**Problem:** a booking is \~7 steps (2 reprices, authorize, hold, book, ticket, capture) across 3 providers; a worker can die after a provider succeeded but before we saved it, and a blind retry then holds, tickets or charges twice

**Changed:** a booking is a row plus ordered booking_step rows in the SQL database we already have; workers lease bookings with SKIP LOCKED under a fenced lease, as in the Durable Answer Agent, write each step before and after its call, and on resume ask the provider by idempotency key before doing anything again

- **Order:** reprice (read) → authorize the card for the total (a hold on the card, no charge) → hold the flight → book the hotel → ticket the flight → capture the card. The money is captured last, after everything it pays for exists, and the least reversible step (ticketing) comes after a refundable hotel, which fails more often and cancels for free; a non-refundable hotel rate is booked after ticketing instead, since the ticket can still be voided the same day
- **Key per step:** idempotency_key = booking_id:step_no:kind (for example bk_7f3:6:ticket), with no attempt number, so every retry of a step sends the same key; booking_id is unique per approved quote, so the key chain starts at the user's tap
- **Write ahead:** insert step started with the key and commit; call the provider with the key (Idempotency-Key header, or the partner's client reference field); write succeeded with provider_ref, or failed with the error. Every step write checks the lease_epoch, so a worker that lost its lease can't write, and a worker starts a provider call only if the call's timeout ends before its 30 s lease does, so a resumed worker's lookup never races a call still in flight
- **Resume:** a new worker reads the steps; for a started step with no result it first looks up the outcome: the payment provider returns the original result for a repeated key (kept 24 h) and the payment id is stored at authorize; the flight partner is queried by client reference; the hotel by our reservation reference. Found → record it and move on; definitely not found → retry with the same key
- **Unknown:** a partner with neither a key nor a lookup, or a lookup that times out 3 times → the step is unknown and the booking goes to needs_ops; we never retry or compensate blindly, and the user sees "confirming with the airline"
- **Compensation:** a 4xx (fare gone, card declined, room sold) runs the done steps' inverses newest first, each a step with its own key: void the ticket (inside the airline's same-day void window), cancel the hotel (free on a refundable rate), release the flight hold, void the authorization. Then the planner offers alternatives as a new quote
- **Reconciler:** hourly it compares the payment provider's authorizations and captures with bookings and refunds a second capture automatically (and pages); it voids authorizations with no live booking and releases partner holds older than 30 min whose booking failed or doesn't exist (never one in needs_ops, where ops may still ticket it). Target: 0 double charges

**Size:** 100k bookings × \~7 steps × 2 writes ≈ 1.4M row writes/day; \~4 bookings/s at peak × 14 ≈ 55 writes/s, nothing for the primary that already holds the chats. \~4/s × 60 s ≈ 240 bookings in flight; 6 workers across 3 zones. Partner and payment write calls: \~4/s × 5 ≈ 20/s. A worker crash costs at most one lookup per step in flight

**When things fail:** crash after the charge succeeded but before the step was saved → the new worker repeats the key, gets the same payment id back, and records it. The flight hold expires during an outage (\~20 min) → reprice and hold again as new steps with new keys, since the old key would replay the expired hold; a higher price stops the saga before ticketing and goes back to the user. Compensation fails → it is retried with its own key, then needs_ops; the card is only authorized, so the user is not charged meanwhile

**Trade-off:** I chose a step table in our SQL database and leased workers, because \~4 bookings/s and one workflow type fit it, and lookup-by-key works even where a partner keeps keys only for minutes. A workflow engine (Temporal, Step Functions) is better with many workflow types, long timers and signals; I'd switch once rebooking and group trips turn this into many flows.

**In the interview:** "A booking is a saga of step rows in our SQL database: reprice, authorize the card, hold the flight, book the hotel, ticket, and capture last, so money moves last. Workers lease bookings with SKIP LOCKED and a fenced epoch. Each step's key is booking id, step and kind, so every retry reuses it. We write started, call the provider with that key, then write the result. If a worker dies mid-call, the next one looks the outcome up by key first: found, record it; definitely not found, retry with the same key; no answer goes to needs_ops, never a blind retry. A sold-out room runs the inverses newest first. An hourly reconciler refunds any second capture. I chose a step table over Temporal because one workflow at 4 a second fits it; with many flows I'd switch. Here I'd do the math: 100k bookings times 7 steps times 2 writes is 1.4M writes a day, about 55 a second at peak, trivial for the primary."

### Step 3 · DD3 Flaky partners, stale prices, small contexts

![Step 3 · DD3 Flaky partners, stale prices, small contexts](diagrams/step-3.png)

#### DD3 · Cache the search, never the price you charge

**Problem:** partners are slow and rate-limited and charge for searches that don't book, a turn waits on the slowest one, a cached price can be wrong by booking time, and raw results overflow the context

**Changed:** a search layer (a library in the planner and watch workers, not a new service) in front of partners caches normalized searches for minutes and hands the model a short table plus a handle; the price that is charged always comes from a fresh reprice inside the saga

- **Cache:** key = origin, destination, dates, travelers, cabin (normalized); TTL 5 min for flights, 15 min for hotels; concurrent identical misses share one partner call (single-flight in process, plus a short SET NX fill lock in Redis so other instances wait for the fill instead of calling too). Popular routes make the hit rate \~50%
- **Fan out with deadlines:** a miss calls 2 to 3 partners in parallel with a 4 s timeout each; the turn uses whatever came back and says "one airline source didn't answer". A breaker per partner opens at 20% errors over 30 s; 429s honor Retry-After; each worker keeps a share of each partner's rate limit. A partner 5xx after retries reaches the model as a short error it can work around (other dates, another partner); a 400 means our arguments were wrong and is never retried as is
- **Handles keep the context small:** a search returns \~200 offers (\~40k tokens as JSON); the model sees the 10 best as compact rows (\~1.5k tokens) plus a handle, and calls filter_results(handle, nonstop, max_price) or get_offer(handle, n) for more. Past \~30k tokens of chat, older turns are summarized; the pinned trip brief keeps the constraints that matter
- **Reprice, then hold:** the saga's first step re-prices each item live (no cache); the hold returns the actual price again. Same or lower → continue and capture the lower total; higher by any amount → stop (at reprice, before authorize; at the hold, release it and void the authorization), mark the quote superseded, and the planner shows the new card "was $1,240, now $1,310"; the user approves again

**Size:** \~850 searches/s at peak, \~50% hits → \~425 misses/s × \~2.5 partners ≈ 1.1k partner calls/s. Redis: 425/s × \~600 s average TTL × \~30 KB compressed ≈ 8 GB. Look-to-book: 24M searches/day for 100k bookings is 240:1; the cache halves it, but each partner in the 2.5-way fan-out wins only \~40% of bookings, so it sees \~300:1, and a partner near its contract cap is dropped from the fan-out on routes where it rarely wins. Reprice: \~4/s × 2 items; \~8% of approvals see a higher price → \~8k bookings/day go back to the user

**When things fail:** all partners for a route are down → the planner says so and offers to watch the route; cached results still show, marked as needing a fresh price. Redis is lost → every search goes to partners until it refills; partner rate limits slow turns, nothing breaks. A cached offer has expired at the partner → the quote builder or the reprice step catches it, never the charge

**Trade-off:** I chose short-TTL caching plus a mandatory reprice, because partners limit look-to-book and most searches never book. Always searching live is better when a partner is fast, cheap and sells inventory that changes by the second; then I'd skip the cache for that partner and keep the reprice anyway.

**In the interview:** "A search library caches normalized searches in our existing Redis, 5 minutes for flights and 15 for hotels, with a fill lock so identical misses share one call. A miss fans out to 2 or 3 partners with a 4-second deadline each, and the turn uses whatever came back. The model sees the 10 best offers as compact rows plus a handle instead of 200 raw offers. The price I charge never comes from the cache: the saga's first step reprices live, and any increase stops before authorize, supersedes the quote and the user approves the new total. I chose caching plus a mandatory reprice because most searches never book; for a fast, cheap partner with second-by-second inventory I'd skip the cache. If Redis is lost, searches go to partners until it refills. Here I'd do the math: 850 searches a second at peak, half of them hits, times 2.5 partners is about 1.1k partner calls a second, and Redis holds about 8 GB."

### Step 4 · DD4 Follow-ups as scheduled rows, not a live agent

![Step 4 · DD4 Follow-ups as scheduled rows, not a live agent](diagrams/step-4.png)

#### DD4 · Weeks of watching, no LLM until something changes

**Problem:** each booked trip needs checks for 30 days, but an agent loop kept alive per trip would hold memory and pay for tokens while nothing happens

**Changed:** watches are rows with next_check_at in the same SQL database; watch workers claim due rows, compare prices in code, and only a worthwhile change wakes a planner turn that writes a change quote for the user

- **Checks:** price is watched only where a drop can be taken (refundable hotel rates, changeable fares; \~40% of items), schedule on every flight. A watch worker claims up to 100 due rows with SKIP LOCKED, re-prices through the search layer, stores last_price and sets next_check_at = now + 6 h (+ jitter), hourly in the last 3 days. A check is a read, so a crash just reruns it
- **Worthwhile rule in code:** new price + change fee < paid − max($20, 5%); one alert per watch per price bucket (unique key), so a price bouncing around doesn't spam the user
- **Schedule changes:** partner webhooks (signature checked) insert a trip event with a unique event id, which watch workers claim like due rows; partners without webhooks are polled daily. A change of > 60 min or a cancellation wakes the planner with the trip and the event
- **Act through the same gates:** the planner builds a change quote (a hotel books the new rate first, then cancels the old, so the user is never left with nothing; a flight uses the airline's exchange, which swaps the ticket in one call); the user approves it by tap in the signed-in app (a push or email link only opens the app; it can't approve by itself) and the DD2 saga runs it with new keys
- **Standing approval (opt in):** "rebook the same room, same dates, if it gets cheaper and both rates are refundable" is a rule the user approves by tap, bound to the item and a max price; it only lowers the charge and stays reversible, so when it fires the watch worker builds the change quote and inserts the booking under the rule (unique per watch and price bucket), the DD2 saga runs it, and the user is told after

**Size:** 3M live trips × \~2 items = 6M items; \~2.4M price watches at 4 checks/day, plus hourly for the \~10% in their last 3 days ≈ 8.6M + 5.8M ≈ 14M checks/day ≈ 170/s, many served by the search cache; daily schedule polls for \~20% of flights ≈ 600k/day (\~7/s). Watch table: \~5.4M rows (2.4M price + 3M flight schedule) × \~300 B ≈ 1.6 GB with an index on next_check_at. LLM: only for alerts and schedule changes, \~5k planner turns/day next to 8M chat turns

**When things fail:** watch workers down for an hour → due rows pile up and are claimed late in next_check_at order; no check is lost. A webhook arrives twice → the unique event id drops the second. The drop is gone when the user taps → the reprice step finds it and the card says so, nothing is charged

**Trade-off:** I chose rows with next_check_at and a code comparison, because almost every check finds nothing and needs no judgment. A durable agent that sleeps on timers is better when each follow-up needs open-ended reasoning (a concierge reshuffling a whole trip); even then I'd wake the LLM per event, as here, rather than keep it in a loop.

**In the interview:** "After booking, each item gets watch rows with next_check_at in our SQL database. Workers claim due rows with SKIP LOCKED, reprice through the search layer every 6 hours, hourly in the last 3 days, and compare in code: new price plus change fee must beat what was paid by the larger of 20 dollars or 5 percent. Schedule changes arrive by signed webhooks deduped on event id. Only a worthwhile drop or a big schedule change wakes the planner, which builds a change quote the user approves by tap, and the same saga runs it. I chose rows over a sleeping durable agent because almost every check finds nothing. If workers are down, rows are claimed late; if the drop is gone at tap time, the reprice catches it. Here I'd do the math: 2.4M price watches at 4 checks a day plus hourly checks near the trip is about 14M a day, about 170 a second, and only about 5k planner turns a day."
