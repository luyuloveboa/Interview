# AI Code Completion (Copilot-style) · system design, step by step

**Company tags:** `OpenAI` `Cursor`

PDF: [ai-code-completion.pdf](ai-code-completion.pdf)

> Part 2 · Design: the IDE plugin debounces, cancels and builds a 2k-token prompt from the cursor, the language server and open tabs; a Completion API in 4 regions streams the first line from a small fill-in-the-middle model; each developer sticks to one GPU replica whose prefix cache, salted per tenant, reuses \~75% of the prompt; telemetry with no code in it is batch-inserted by the API into ClickHouse

Streaming, continuous batching and the paged KV cache work as in [LLM Inference Serving](../llm-inference-serving/README.md); token checks, per-tenant limits and routing as in [LLM API Gateway](../llm-api-gateway/README.md). This design focuses on what differs: a request fires on every pause in typing, most are cancelled, an answer after the next keystroke is worthless, and consecutive requests share almost their whole prompt.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. As a developer types, the IDE shows an inline ghost-text suggestion at the cursor (the rest of the line or a short block), in many languages
2. The developer accepts it with Tab (or word by word) or rejects it by typing on or pressing Esc
3. Suggestions use the code around the cursor and related code from the developer's other files
4. Tenant admins turn completion on or off and exclude paths; we see acceptance rate by model, language and tenant

Below the line: chat and agent edits, model training and fine-tuning, filtering suggestions that match public code, seat billing, local or offline models

### Non-functional requirements

- **Fast:** ghost text shows ≤ 300 ms p95 after the developer pauses (last keystroke → first line visible); an answer that arrives after the developer typed on is dropped
- **No leaks between tenants:** a tenant's code is used only to answer that tenant's request: never stored, logged, cached for or trained on for anyone else; excluded paths are never sent; EU-pinned tenants are served only in the EU
- **Availability:** 99.9%; when completion fails the editor shows no suggestion and typing is never blocked
- **Cost:** GPUs are the bill; serve the peak with as few as the latency target allows
- **Scale (assumed):** 5M developers a day × \~1,000 requests each (after debounce) = 5B requests/day ≈ 58k/s, peak \~3× ≈ 175k/s (US and EU work hours overlap); prompt \~2k tokens, output \~20 tokens (max 64); 4 regions

### API

**Core**

- POST /v1/completions (HTTP/2, streamed) {completion_id, language, path, prompt: {header, snippets[], suffix, prefix}, max_tokens, budget_ms} + Bearer token → chunks {text}, then {finish_reason}; closing the stream cancels
- GET /v1/config → {enabled, excluded_paths[], telemetry_level} (the plugin caches it)
- PUT /v1/tenants/{id}/policy {enabled, excluded_paths[], telemetry_level} + admin token → 200 (writes the tenant row; API caches refresh within 60 s)
- POST /v1/telemetry [{event_id, completion_id, type, chars, latency_ms, ts}] → 202 (type: shown / accepted / partial / rejected / survived)

**Below the line**

- POST /v1/token · admin APIs for seats

Auth: the plugin signs in once (OAuth through the code host or the tenant's IdP) and gets a 30-minute token carrying user_id, tenant_id and region_pin

### Entities

**Core**

- **tenant** (App DB, Postgres): tenant_id PK, plan, region_pin, enabled, excluded_paths[], telemetry_level
- **seat** (App DB): (tenant_id, user_id) PK, status, model_group
- **completion request** (in memory only, never stored): completion_id, tenant_id, user_id, prompt, deadline (API's clock: received_at + budget_ms − 30 ms; the first line must be back by then)

**Used by the deep dives**

- **prefix cache** (DD3, GPU memory on each model server): hash(tenant salt, previous block hash, 16 tokens) → KV block
- **completion event** (App DB at first; ClickHouse in DD4): event_id, completion_id, tenant_id, user_hash, model_version and language (from DD4 on, read from the API's request record), type, chars, latency_ms, ts; never code text
- **request record** (DD4, ClickHouse; written by the API): completion_id, tenant_id, language, model_version, A/B group, tokens, cancelled, server latency, ts; never code text

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · suggest:** on every keystroke the plugin sends the code around the cursor (\~8k characters before and after) to the Completion API in one region. It checks the token and the tenant's policy in the App DB, calls a model server running a large general model, waits for the whole completion and returns it. The plugin shows it as ghost text if the text hasn't changed

**Core 2 · accept or reject:** Tab inserts the text; typing on or Esc hides it, all inside the plugin

**Core 3 · context:** only the current file

**Core 4 · admin and metrics:** policies are rows in the App DB; the plugin posts one telemetry row per shown, accepted or rejected suggestion to the App DB; a nightly query computes acceptance rate

**Why start here:** the shortest path that covers all four; then fix the problems one at a time

**Problems:**

1. A request per keystroke, a large model, a far region and waiting for the whole answer: 1–2 s, and most answers arrive after the user typed on
2. The current file misses types and functions defined elsewhere, so suggestions guess; a big file doesn't fit a small prompt
3. Even with DD1's small model and debounce, every request is a full 2k-token prefill on any replica: \~12.5k GPUs at peak; a burst queues and makes every suggestion late
4. Over 100k telemetry rows/s overload the App DB, and nothing says whether accepted code was kept

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Latency: debounce, cancel, stream the first line

![Step 1 · DD1 Latency: debounce, cancel, stream the first line](diagrams/step-1.png)

#### DD1 · Ghost text within 300 ms

**Problem:** developers type 5–10 characters a second; a suggestion helps only if it shows in the pause before the next keystroke and still matches the text on screen

**Changed:** the plugin debounces, cancels and reuses; the Completion API runs in 4 regions (2 US, 2 EU) behind one long-lived HTTP/2 connection per IDE and streams; model servers run a small fill-in-the-middle model and stop early

- **Debounce:** send only after 75 ms with no keystroke; after Tab, ask for the next suggestion at once
- **Type-through:** if the typed characters match the start of the suggestion on screen, the plugin trims it locally and sends nothing
- **Cancel:** a keystroke that doesn't match aborts the in-flight stream (HTTP/2 RST_STREAM); the API tells the model server, which drops the sequence from its batch at the next step and frees its KV memory. Each request carries budget_ms = 300 − time since the last keystroke (≈ 225), not a clock time, since laptop clocks drift; the API sets deadline = received_at + budget_ms − 30 ms round trip in its own clock, and a server that estimates it can't finish the first line by then (queue + prefill + \~100 ms decode) answers 429 at once. The plugin shows only the answer for its latest completion_id, and only if the text before the cursor still matches
- **Stream the first line:** the model sees the code before and after the cursor (fill-in-the-middle). Tokens stream back; the plugin shows the first line when its newline arrives, then the rest. Generation stops at the end of the block (indent back above the cursor's), at 64 tokens, or on cancel
- **Small model, near the user:** a \~7B code model trained for fill-in-the-middle decodes a token in \~8 ms in a batch. GeoDNS sends each user to the nearest of 4 regions (2 US, 2 EU; other continents go to the nearest, assumed a small share); EU-pinned tenants always go to an EU region. One HTTP/2 connection per IDE means no TLS handshake per request
- **Budget:** 75 ms debounce + 30 round trip + 5 API + 40 queue and prefill + 100 first line (\~12 tokens × 8 ms) + 5 render ≈ 255 ms, under the 300 ms p95

**Size:** about half of the 175k requests/s at peak are cancelled before they finish (assumed), so their decode is saved; type-through answers cost nothing. \~2M IDEs connected at peak (assumed) ÷ \~50k connections per API host ≈ 40 hosts over 4 regions

**When things fail:** a region is down → GeoDNS spreads its unpinned users over the other three (round trip 80–150 ms, so p95 goes over budget but suggestions still show; EU-pinned tenants move only to the other EU region, see DD3 Capacity); the developer typed on before the answer arrived → the plugin drops it silently; the API is unreachable → no ghost text, typing is unaffected

**Trade-off:** I chose a small fill-in-the-middle model with debounce and streaming because a suggestion is worthless after the next keystroke and the small model fits the budget at a fraction of the GPU cost. A larger model writes better multi-line blocks; I'd route to it only on a blank line or an explicit "more" request, where users wait longer.

**In the interview:** "A suggestion that shows after the next keystroke is useless. The plugin waits for a 75-millisecond pause, and typing that matches the suggestion on screen just trims it, no request. A keystroke that doesn't match cancels the in-flight HTTP/2 stream, and the model server drops it from its batch at the next step. Each request carries a time budget, not a clock time, since laptop clocks drift; a server that can't get the first line back in time refuses at once. I chose a small 7B fill-in-the-middle model in 4 regions because it fits the budget; a larger one writes better blocks, so I'd use it only on a blank line. Tokens stream, and the first line shows when its newline arrives. If a region is down, its users spread over the other three, slower but working; EU-pinned tenants go only to the other EU region. Here I'd do the math: 75 ms debounce, 30 round trip, 40 for queue and prefill, 12 tokens at 8 ms is about 100, plus 10 for the API and render, so about 255 ms, under the 300 p95."

### Step 2 · DD2 Context: build the prompt in the IDE within 2k tokens

![Step 2 · DD2 Context: build the prompt in the IDE within 2k tokens](diagrams/step-2.png)

#### DD2 · The right 2k tokens, without storing tenant code

**Problem:** the right completion often depends on a type or function in another file; the model gets only \~2k tokens, since more costs latency and GPUs; excluded files must never leave the laptop

**Changed:** the plugin builds the prompt locally from the cursor, the IDE's language server and open tabs; the API enforces the tenant's exclusions too

- **Budget, in priority order:** header (path, language) \~20 tokens; prefix: up to 1,000 tokens before the cursor, starting on a line boundary; suffix: up to 300 tokens after it; snippets: up to \~680 tokens. Counted with the model's tokenizer shipped in the plugin
- **Snippets:** signatures of symbols used near the cursor, from the language server (10 ms timeout); then the most similar 60-line windows from the \~20 most recent tabs, by Jaccard similarity of identifiers against the 60 lines above the cursor. Ranked and packed greedily, each as a comment with its file path
- **Order for reuse:** stable parts first: header, snippets, suffix, then the prefix ending at the cursor. Snippets and the prefix's start line are recomputed only when the cursor changes line or file, so the next keystroke's prompt just extends the last one and hits DD3's prefix cache. The model is trained in suffix-prefix-middle order, so the suffix can sit before the prefix
- **Why in the plugin:** the code and open files are already on the laptop and the IDE knows the symbols. There is no server repo index to build per branch, secure per tenant and keep fresh. The API holds the prompt only in memory; logs keep no prompt text
- **Exclusions:** GET /v1/config returns the tenant's excluded globs (secrets/\*\*, \*.env); the plugin never sends those files and offers no completions inside them. The API re-checks path and snippet paths against its cached policy (≤ 60 s old) and rejects a match
- **Clean the output:** the plugin drops a suggestion that repeats the suffix or leaves brackets unbalanced, and trims overlap with the text right of the cursor

**Size:** 2,000 tokens × \~4 characters ≈ 8 KB, \~3 KB gzipped; 175k/s × 3 KB ≈ 525 MB/s into the API fleet at peak. Tabs: 20 files × \~1k lines in windows every 10 lines ≈ 2k windows, scored in a few ms inside the 75 ms debounce

**When things fail:** the language server is slow → skip signatures this time; a huge file → only the window around the cursor; the config fetch fails → keep the cached policy, and a plugin that never had one keeps completion off (fail closed)

**Trade-off:** I chose context from the language server and open tabs, built in the plugin, because it is fast, needs no server index and keeps tenant code off our disks. A server-side embedding index of the whole repo finds code in files never opened and suits big monorepos; I'd add it if acceptance in large repos lagged, queried during the debounce so it adds no latency.

**In the interview:** "The model gets about 2k tokens, so the plugin picks them, because the code, the open files and the symbols are already on the laptop. In priority order: up to 1,000 tokens before the cursor, 300 after it, then about 680 tokens of snippets: signatures from the language server for symbols near the cursor, and the most similar 60-line windows from recent tabs by Jaccard similarity. I put stable parts first and the prefix last, and recompute snippets and the prefix's start line only when the cursor changes line, so each keystroke's prompt extends the previous one and hits the prefix cache. Nothing about the repo is stored on our side. Excluded paths never leave the IDE, and the API re-checks them. If the language server is slow, I skip signatures; if the policy can't load, completion stays off. A server-side repo index finds code in unopened files; I'd add it for big monorepos. Here I'd do the math: 2k tokens is about 8 KB, 3 KB gzipped, so 175k requests a second is about 525 MB a second at peak."

### Step 3 · DD3 GPU capacity: prefix cache, sticky routing, shed late work

![Step 3 · DD3 GPU capacity: prefix cache, sticky routing, shed late work](diagrams/step-3.png)

#### DD3 · Serve 175k/s without 12k GPUs

**Problem:** 175k requests/s × 2k tokens = 350M prompt tokens/s at peak. Consecutive requests from one developer share almost their whole prompt, but a random replica recomputes it each time; under a burst, a queued request becomes a late, useless suggestion

**Changed:** the API sends each developer to the same replica; model servers keep a prefix cache salted per tenant, batch continuously and refuse work they can't finish in time

- **Batching:** continuous batching with a paged KV cache, as in LLM Inference Serving; prefill is chunked so a long prompt doesn't stall the others' decode
- **Prefix cache:** KV blocks of 16 tokens stay in GPU memory, keyed by a hash chain: hash(tenant salt, previous block hash, block tokens). A prompt reuses every leading block that matches. With DD2's order the next keystroke misses only the last block or two; with line and snippet changes, \~75% of prompt tokens are cached on average (assumed). Least recently used blocks are evicted
- **Tenant salt:** each tenant's chain starts from its own secret, HMAC(server key, tenant_id), which the API computes and sends with each request, so two tenants with the same code never share blocks and can't probe each other's cache by timing
- **Sticky routing:** the API hashes (tenant_id, user_id) onto the consistent-hash ring of the region's replicas serving the user's model group (DD4; a new model at 1% gets its own small pool, \~47 of \~4.7k GPUs), with bounded load: past 90% busy, take the next one. A moved user misses the cache once. A per-user cap of 10 requests/s stops a broken plugin
- **Shed, don't queue:** each server estimates its wait from its queue; if queue wait + prefill + \~100 ms for the first line would pass the deadline, it answers 429 at once and the plugin shows nothing. The API never retries a completion
- **Capacity:** each region is sized for its own peak plus 30%; scale-out runs ahead of the daily curve, because a new GPU node takes minutes to load the model. If a region fails, its unpinned users spread over the other three by GeoDNS weight (\~+33% each, about the headroom); its EU-pinned users all land on the other EU region, which sheds the excess until scale-out catches up (minutes); typing is never blocked

**Size:** a 7B model needs \~14 GFLOP per prompt token; at \~400 TFLOPS achieved (FP8 H100) that is \~28k tokens/s per GPU. No cache: 350M ÷ 28k ≈ 12.5k GPUs. 75% cached: 87.5M ÷ 28k ≈ 3.1k, +15% for decode (20 tokens out vs 2k in) ≈ 3.6k, +30% headroom ≈ 4.7k over 4 regions. Cache room: KV ≈ 64 KB per token (32 layers × 8 KV heads × 128 dims × K and V × 1 B), so a 2k prompt ≈ 128 MB; \~60 GB free per GPU holds \~470 prompts. 175k/s ÷ 3.6k ≈ 49 requests/s per GPU, each developer every \~10 s, ≈ 490 developers: about everyone who typed in the last 10 s

**When things fail:** a model server dies → the ring moves its users to neighbours, which miss the cache once; in-flight requests fail and the plugin waits for the next pause. A region runs short of GPUs → shedding rises; unpinned tenants spill to other regions, pinned tenants just get fewer suggestions and are never sent outside the EU

**Trade-off:** I chose sticky routing with a per-tenant prefix cache because consecutive keystrokes share \~75% of the prompt, which cuts the fleet about 3.5×. A cache shared across tenants would hit a little more, only on common text, and isn't worth the leak risk. Dedicated GPUs per tenant isolate harder but waste capacity; I'd offer them only when a contract requires it.

**In the interview:** "GPUs are the bill, and the key fact is that the next keystroke's prompt is the last prompt plus a few tokens. So the API hashes tenant and user onto a consistent-hash ring, with bounded load, and each developer stays on one replica. That replica keeps KV blocks of 16 tokens keyed by a hash chain that starts from a per-tenant secret, so a new prompt reuses its leading blocks, but two tenants never share a block or can time each other's cache. Requests are batched continuously. A late suggestion is worthless, so a server that can't finish the first line before the deadline answers 429 right away instead of queueing. If a replica dies, its users move and miss once; pinned tenants never leave the EU. Dedicated GPUs per tenant isolate harder; I'd sell them only when a contract requires it. Here I'd do the math: 175k requests times 2k tokens is 350M tokens a second, about 12.5k GPUs at 28k tokens each; with 75% cached it's about 3.6k, 4.7k with headroom."

### Step 4 · DD4 Telemetry: acceptance rate without code

![Step 4 · DD4 Telemetry: acceptance rate without code](diagrams/step-4.png)

#### DD4 · Measure shown, accepted and kept, at 11B events a day

**Problem:** model and prompt changes ship weekly and we must know if they help: was the suggestion shown, accepted, and still there minutes later; billions of events a day, and no tenant code may leave the IDE in them

**Changed:** the plugin batches events; the API batch-inserts them into ClickHouse, which answers acceptance queries; the App DB keeps only tenants and seats

- **Events:** shown (latency, length); accepted (full or partial, chars); rejected (typed over, Esc, cursor moved); survived: at 30 s, 2 min and 10 min the plugin compares the inserted text with what is there now and reports the share of characters still present. Numbers only, never code
- **Path:** the plugin posts every 30 s or 50 events; the API adds tenant_id, buffers \~1 s and inserts one batch per host into ClickHouse. The API's own record for each request (language, tokens, cancelled, server latency) goes in the same batches with the model_version and A/B group that served it; events join it on completion_id, so an event that arrives after a rollout step still counts for the right model
- **Store:** ClickHouse (ReplacingMergeTree), partitioned by day, ordered by (tenant_id, ts, event_id), so a retried batch collapses at merge and queries count uniqExact(event_id); hourly rollups by model and language (joined on completion_id) and by tenant feed dashboards
- **A/B:** the API puts each user in a model group by hash(user_id) % 100 (seat.model_group overrides); a new model starts at 1% and widens while acceptance and survival hold, as in [AI Model Rollout](../ai-model-rollout/README.md); each group has its own replica pool and ring (DD3)
- **Privacy:** user ids are hashed per tenant; tenant admins see only rows with their tenant_id; with telemetry_level = off the plugin sends no events, so that tenant is left out of acceptance rates; events carry no code and hashed ids, so one global ClickHouse serves all regions

**Size:** \~40% of 5B requests are shown → 2B shown a day; \~3 events each ≈ 6B, plus 5B API records ≈ 11B events/day ≈ 127k/s, peak \~380k/s; × \~150 B ≈ 1.6 TB/day raw (peak \~57 MB/s, \~40 API hosts × 1 insert/s), \~160 GB/day compressed in ClickHouse, 90 days ≈ 15 TB

**When things fail:** ClickHouse unreachable → the API answers 503 and the plugin keeps up to 1k events (hours of typing), then drops the oldest; the API's own records for that window are dropped (metrics, not billing; the loss is the same for every model, so comparisons hold); a plugin crash loses its unsent batch, a small even loss across all models that doesn't bias comparisons

**Trade-off:** I chose batch inserts from the API straight into ClickHouse because a rollout needs acceptance by model within minutes, sliced by language and tenant, and the plugin already buffers through an outage. Kafka in front, as in [Telemetry Ingestion](../telemetry-ingestion/README.md), keeps every event through a long ClickHouse outage; I'd add it if these events became billing or more consumers needed them.

**In the interview:** "We judge every model and prompt change by acceptance and survival, so the plugin reports shown, accepted, partial and rejected, and at 30 seconds, 2 minutes and 10 minutes it checks how much of the accepted text is still there. Only numbers leave the IDE, never code. The plugin batches every 30 seconds; the API batch-inserts into ClickHouse once a second, with its own record of model version, A/B group, tokens and latency, joined on completion_id. event_id is in the sort key, so a retried batch collapses, and hourly rollups feed dashboards. New models start at 1% of users by hash and widen while acceptance holds. Tenant admins see only their own rows. If ClickHouse is down the API answers 503 and the plugin buffers a thousand events, then drops the oldest, since this is metrics, not billing. I'd put Kafka in front only if these became billing events. Here I'd do the math: 2B shown a day times 3 events plus 5B API records is 11B a day, about 127k a second, 1.6 TB raw."
