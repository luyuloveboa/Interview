# Recommendation System (feed ranking) · system design, step by step

**Company tags:** `Google` `Uber` `Snap` `DoorDash` `Pinterest` `LinkedIn` `Reddit` `Bloomberg` `Atlassian` `Wayfair`

PDF: [recommendation-system.pdf](recommendation-system.pdf)

> Part 2 · Design: a funnel per page: \~1,500 candidates from an in-memory ANN index plus trending and related lists, a dot-product cut to 500, a multi-task ranker on GPUs, then a diversity re-rank to 10; the ranker logs the exact features it used, so training joins those logs with later engagement and never sees a feature serving didn't have; a Flink job keeps recent actions and item counters fresh within seconds, and the app sends the last page's actions with the next request; new items get an embedding from their content at upload and a fixed share of exploration slots

The ANN index itself (HNSW, quantization, fresh segments, tombstones) works as in [Vector Database](../ai-vector-database/README.md). This design focuses on what differs: the two-stage funnel and its numbers, features that match between training and serving, fresh user signals, and cold start.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; a short-video "For You" feed):

1. Users open the app and get a personalized, ranked feed of items, 10 per page, with more as they scroll and no repeats
2. The feed reacts to what the user just did: a few skips or likes change the next page
3. New items can be recommended within minutes of upload, and new users get a reasonable first feed
4. Impressions and engagement are logged and used to retrain the models regularly

Below the line: ads, the Following tab, search, content moderation (items arrive already approved), model architecture details, creator analytics

### Non-functional requirements

- **Low latency:** feed page p99 < 200 ms on the server
- **Fresh:** an action shows on the next page; on other devices within \~5 s; a new item is servable within \~2 min of upload
- **Train = serve:** every feature a model trains on is the value serving had at that moment (no train/serve skew, no future leakage)
- **Availability:** 99.9%+; when a part is slow we return a worse feed, never an error
- **Scale (assumed):** 500M DAU × \~20 pages/day = 10B feed requests/day (\~116k/s average, \~300k/s peak); 10 items/page → 100B impressions/day; \~2 events per impression → 200B events/day (\~2.3M/s average, \~6M/s peak); 1B items in total, 100M eligible (recent and quality-filtered), 10M new per day

### API

- POST /feed {count: 10, locale, device; from DD3 also last_page_actions} → {items: [{item_id, impression_id, metadata}]}. No cursor: every page reruns the funnel and the seen filter prevents repeats
- POST /events [{client_event_id, impression_id, item_id, type (view, watch, like, share, skip), watch_ms, ts}] → 202

Below the line: "not interested" (just another event type), feed settings

Auth: OAuth token; user_id comes from the token

### Entities

**Core**

- **impression** (Event log → S3): impression_id, request_id, user_id, item_id, position, model versions, ts
- **event** (Event log → S3): client_event_id, impression_id, user_id, item_id, type, watch_ms, ts
- **user features** (Feature DB; Feature store from DD2): user_id → topic affinities, followed creators, history stats (\~4 KB)
- **item features** (same): item_id → creator, age, topics, engagement counters (\~1 KB)
- **model** (S3): ranker, plus a user tower and item tower pair from DD1, each with a version

**Used by the deep dives**

- **item embedding** (DD1, Retrieval service): item_id → 128-dim int8 vector, tower version; **related list** (DD1, feature store): item_id → 50 similar item_ids; **trending list** (DD1, feature store): (region, language) → 200 item_ids
- **feature log** (DD2, Event log → S3): request_id → user feature vector; impression_id → item feature vector
- **recent actions, seen filter** (DD3, feature store): user_id → last 100 (item_id, action, watch fraction, ts); 30 daily Bloom filters of served items

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · feed:** Feed service reads the user's features from Feature DB, takes \~1,000 candidates by SQL (popular in the user's region plus recent items in topics they liked), has Ranking service score them, drops items in the user's history as of last night, and returns the top 10 hydrated from the Item catalog

**Core 2 · react:** the app posts events; they land in the Event log and reach the features in tonight's run

**Core 3 · new items and users:** new items enter Feature DB in the nightly item dump; a new user has no features, so they get the regional popular list

**Core 4 · training:** a nightly Spark job archives events to S3, computes features and labels from them, trains the ranker and writes tomorrow's features

**Why start here:** the shortest path that covers all four; get it on the board, then fix problems one at a time

**Problems:**

1. Popular and topic lists miss most of the 100M items, and the heavy model can't afford to look at many more: we need a cheap way to find a personal 1,000 and spend the GPU time only there
2. Training features are recomputed tonight from today's tables, so a training row can contain values from after the impression, or computed differently from serving: offline gains vanish online
3. Signals are a day old: five skips in a row change nothing until tomorrow, and served items can come back
4. A new item waits up to a day to be seen, then has no engagement to rank on; a new user gets the same list as everyone else

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Two-stage funnel: retrieval, ranking, re-ranking

![Step 1 · DD1 Two-stage funnel: retrieval, ranking, re-ranking](diagrams/step-1.png)

#### DD1 · Find a personal 1,500 out of 100M, rank 500, show 10

**Problem:** the heavy ranker costs \~1 GFLOP per item; scoring all 100M items is 1e17 FLOP per request, about 670 GPU-seconds. We need a cheap first stage that sees every item, and a budget for the expensive one

**Changed:** a Retrieval service holds item embeddings in an ANN index; Feed service runs the user tower, merges several sources, cuts by a cheap score, and re-ranks; the training pipeline also trains a two-tower model

- **Two towers:** the user tower maps user features to a 128-dim vector, the item tower maps item features to one; trained on engagement so that a dot product predicts "will engage". The daily run precomputes item vectors; Feed service computes the user vector per request from the user's features (\~10 MFLOP on CPU)
- **Retrieval index:** HNSW over the 100M eligible items, int8 vectors; every node holds the whole index, so any node answers any query and there is no scatter-gather. Top 1,000 in \~5–10 ms
- **Sources, in parallel:** ANN top 1,000; items related to the user's last engaged items (300, from precomputed related lists of 50 per item, built daily by the pipeline with the same index); trending in the user's region and language (200, from the nightly run; DD3 makes it 5-min fresh). Merge, dedup, drop seen, blocked and not-allowed-in-region items: \~1,300 of the 1,500
- **Cheap cut:** score every candidate by user · item dot product, whatever its source (the Retrieval service returns vectors with ids and looks up the others by id); keep the top 500, with a small minimum per source so trending isn't starved
- **Ranker:** a multi-task model predicts p(watch > 50%), p(like), p(share), p(skip < 2 s) and watch time for each of the 500; the final score is a weighted sum, with weights set by A/B tests
- **Re-rank (Feed service):** from the top \~50, pick 10 greedily: at most one item per creator per page, a penalty for similarity to items already picked, a small freshness boost, policy rules. Every page reruns the funnel
- **Versions:** user and item vectors must come from the same training run. Each daily run builds a new index offline (a few hours) and writes it to S3 with its user tower; nodes download it and load it next to the old one; each query names its index version and Feed service uses that version's user tower, so a request never mixes towers
- **Latency budget:** features 20 ms, retrieval 40 ms, ranking 80 ms, re-rank and logging 20 ms = 160 ms, leaving 40 ms of p99 headroom

**Size:** index 100M × 128 B = 12.8 GB + HNSW links 100M × 32 × 4 B = 12.8 GB ≈ 26 GB per version, plus up to \~5 GB fresh segment (DD4): two versions ≈ 62 GB, so 96 GB nodes. \~2k queries/s per node → 300k/s needs 150 nodes, \~200 with a zone down. Ranker: 300k requests/s × 500 = 150M scores/s × 1 GFLOP = 1.5e17 FLOP/s ÷ \~150 TFLOP/s sustained per GPU = 1,000 GPUs at peak; ranking all \~1,300 would need \~2,600. User tower: 300k/s × 10 MFLOP = 3 TFLOP/s, \~60 CPU cores. Re-embedding 100M items per version takes a few minutes on a few dozen GPUs

**When things fail:** ranking misses its 80 ms → return the cut list ordered by dot product; a source times out → go on without it; a Retrieval node dies → the request goes to any other node, they are identical; everything fails → the regional trending list, cached in each Feed service instance and re-read every 5 min

**Trade-off:** I chose retrieval plus one heavy ranker, with a dot-product cut in between, because it reuses the retrieval vectors and needs no extra model. A separate light pre-ranker model is better when candidates grow past \~5k or the dot product cuts good items; I'd add it if recall of the final top 10 within the 500 dropped below \~90%.

**In the interview:** "It's a funnel. The ranker costs about a gigaflop per item, so ranking all 100M items is 670 GPU-seconds per request. Retrieval first: a two-tower model puts users and items in the same 128-dim space; item vectors sit in an HNSW index that every Retrieval node holds whole, so there's no scatter-gather. In parallel I add related items for what the user just engaged with and regional trending, about 1,300 after dedup and filters. Then I score all of them by the cheap dot product and keep 500 for a multi-task ranker on GPUs. Feed service re-ranks to 10: one item per creator, a similarity penalty, a freshness boost. Feed service runs the user tower per request, and towers are versioned, so a query never mixes them. If ranking is slow, I serve the dot-product order. I'd add a light pre-ranker if the cut started dropping good items. Here I'd do the math: 300k requests a second times 500 items is 150M scores a second, at a gigaflop each about 1,000 GPUs; ranking all 1,300 would be 2,600."

### Step 2 · DD2 Features without train/serve skew

![Step 2 · DD2 Features without train/serve skew](diagrams/step-2.png)

#### DD2 · Train on exactly what serving saw

**Problem:** features rebuilt tonight from current tables leak the future into training rows (a like counter that already includes the label) and drift from serving code; reading 500 items' features per request from Postgres is also too slow

**Changed:** Feature DB becomes a feature store (online KV for serving, timestamped tables in S3 for training); Ranking service caches item features and logs the exact values it used; training joins those logs with labels

- **One definition:** each feature is defined once; the same code writes the latest value to the online KV and a timestamped row to S3
- **Serving reads:** Feed service reads the user's features once (\~4 KB) and passes them to Ranking service; Ranking hosts keep item features of active items in memory (\~20M × 1 KB = 20 GB, 5-min TTL) and batch-read misses from the KV
- **Feature logging:** for each served item, Ranking service writes the item features it used, keyed by impression_id, and the user features once per request, keyed by request_id, to the Event log. A missing value is logged as the default the model used, so training sees it too
- **Label join:** an hourly Spark job joins hour H's feature log with events up to H + 1 h by impression_id, dedups by client_event_id, and writes training rows. Features come from before the impression and labels from after it, so the rows are point-in-time correct by construction
- **New features:** they have no log yet. Backfill with an as-of join on the timestamped tables: for an impression at time t, take the latest value whose ts ≤ t, the time it was actually available online, not when the day it covers ended. Once shipped, it is logged like the rest
- **Training and rollout:** the ranker retrains every 3 h, the towers daily; offline eval, then a 1% canary, rollback is a config flip

**Size:** feature log: 10B requests × 4 KB = 40 TB + 100B impressions × 0.5 KB (only the ranker's encoded inputs, not the raw 1 KB record) = 50 TB, \~90 TB/day raw, \~25 TB compressed; 30 days ≈ 750 TB in S3. Training keeps every engaged row and 1 in 10 of the rest, weighted back: \~30B rows/day. KV: user 500M × 4 KB = 2 TB, items 100M × 1 KB = 100 GB; reads: 300k user reads/s + item misses: 125 Ranking hosts (1,000 GPUs, 8 each) × up to 20M active items per 5-min TTL ≈ 8.3M keys/s; \~8.6M keys/s at \~200k keys/s per node ≈ 45 nodes (3 replicas, reads spread over all of them)

**When things fail:** the KV times out → defaults, logged as defaults; the model is trained with random feature dropout, so it handles them. Kafka or the hourly job lags → training is late, serving is unaffected. A bad model → the canary catches it and the rollback is a config flip

**Trade-off:** I chose logging served features over recomputing them with as-of joins because it removes skew by construction and needs no time travel for features in production. As-of joins are cheaper on storage and are needed for new features; I'd lean on them if the log's cost grew past the value of exact features.

**In the interview:** "The bug to avoid is training on features serving didn't have: tonight's like counter already includes the like you're predicting. So Ranking service logs the exact features it used for every served item, keyed by impression_id, and the user features once per request. An hourly job joins that log with the events in the following hour, deduped by client_event_id. Features come from before the impression, labels from after, so it's point-in-time correct by construction. A feature that failed to load is logged as the default the model used. New features have no log, so I backfill them with an as-of join on timestamped tables, using the time a value was available online. The ranker trains every 3 hours, then passes offline eval and a 1% canary. Ranking hosts cache item features for 5 minutes. I chose logging over pure as-of joins because it removes skew without time travel. Here I'd do the math: 10B requests at 4 KB plus 100B impressions at half a KB is about 90 TB a day raw, 25 TB compressed."

### Step 3 · DD3 Fresh user signals in seconds

![Step 3 · DD3 Fresh user signals in seconds](diagrams/step-3.png)

#### DD3 · Five skips change the next page

**Problem:** user features, and so the user vector, are a day old; a user skipping cooking videos keeps getting them, and an item served but never viewed can come back on the next page

**Changed:** a Flink job keeps recent actions, item counters and trending lists in the feature store; Feed service feeds them to the user tower, keeps a seen filter, and reads the last page's actions from the request

- **In the request:** the app sends the actions on the page it just showed (item, action, watch fraction); Feed service uses them as recent actions right away, so the next page reacts with zero lag even if the stream is behind. They are logged with the request like any other feature (DD2); Flink counts actions only from POST /events, so nothing is counted twice
- **Stream:** Flink reads the Event log, keyed by user_id: last 100 actions and 30-min topic counts, written as the full value at most every 5 s; keyed by item_id: impressions, likes, skips in the last hour and day, flushed every 60 s (Ranking's 5-min cache adds at most 5 min, fine for hourly and daily counts); every 5 min, the top 200 items per region and language from those counters. It writes values, not increments, so a restart that replays from the last checkpoint rewrites the same values, and it drops a client_event_id seen in the last 10 min (keyed state), so client retries don't inflate counts
- **Fresh user vector:** the per-request user tower (DD1) now reads these fresh features, and the related source seeds from the last 6 engaged items, so retrieval reacts, not only ranking
- **Seen filter:** at response time Feed service sets the 10 served ids in today's Bloom filter; candidates are checked against 30 daily filters, each sized at 0.03% false positives, so together they falsely drop \~1% of candidates. A retried request just gets a different page
- **Cross-device:** another device sees the change after Flink's next write, \~5 s

**Size:** 6M events/s at peak; a scrolling user makes 2–3 events per 5 s, so user writes are \~2.5M/s; item counters: \~20M active items per minute → \~330k writes/s; seen filters: 300k writes/s; \~3.1M writes/s × 3 replicas ≈ 9.4M at \~50k per node ≈ 190 nodes for writes alone; reads (DD2's \~8.6M keys/s, plus DD4's counter checks, cached a few seconds) share them, so \~300 feature-store nodes in all. Seen filters: 200 ids per day at 0.03% ≈ 17 bits each ≈ 425 B, × 30 ≈ 13 KB per user, 6.4 TB for 500M users. Storage: 2 TB user features + 1 TB recent actions (2 KB each) + 6.4 TB filters ≈ 10 TB, × 3 ≈ 30 TB, \~100 GB per node

**When things fail:** Flink lags or dies → it resumes from its checkpoint; meanwhile features age by minutes, the in-request actions still cover the current session, and an alert fires on lag > 30 s. A seen-filter write fails → a rare repeat, never an error

**Trade-off:** I chose Flink writing full values plus actions carried in the request because the session reacts instantly and the stream only has to be seconds fresh. Caching a ranked list per session saves GPU work but goes stale as the user acts; I'd cache 2–3 pages only if the GPU bill mattered more than reaction speed.

**In the interview:** "The fastest signal is in the request itself: the app sends the actions from the page it just showed, so the next page reacts with zero lag, and those actions are logged as features too. For durability and other devices, a Flink job keyed by user keeps the last 100 actions and 30-minute topic counts, writing the full value at most every 5 seconds, and keyed by item it flushes hourly and daily counters every minute. It writes values, not increments, so a replay after a crash is harmless. The per-request user tower reads these fresh features, so retrieval reacts too, not just ranking. Flink also drops retried client_event_ids. Served ids go into a daily Bloom filter, so nothing repeats; I size each at 0.03% so the 30 together drop about 1% of candidates. If Flink lags, in-request actions still cover the session. Here I'd do the math: 6M events a second at peak, folded per user every 5 seconds, is about 2.5M writes a second, plus item counters and seen filters about 3.1M, times 3 replicas about 9M, so about 190 nodes for writes alone, about 300 with reads."

### Step 4 · DD4 Cold start: new items and new users

![Step 4 · DD4 Cold start: new items and new users](diagrams/step-4.png)

#### DD4 · A new video gets a fair test; a new user gets a decent first page

**Problem:** a new item is missing from the index and the feature store until the nightly run and has no engagement, so the ranker scores it low and it never gets the impressions it needs; a new user has no history at all; takedowns must leave the feed fast

**Changed:** the Item catalog publishes new-item and takedown events to the Event log; Flink runs the item tower on them and writes their feature rows; Retrieval nodes add a fresh segment; Feed service reserves exploration slots

- **Embedding at upload:** the item tower takes content features (the catalog's video and text embedding, creator, language), not only engagement, and is trained with ID features randomly dropped, so a brand-new item gets a sensible vector. Flink computes it and publishes it to a topic every Retrieval node reads, and writes the item's feature row (creator, language, topics, age; counters at zero) to the KV, so Ranking scores it on real features
- **Fresh segment:** each node inserts new vectors into a small HNSW segment and queries it with the main index, merging results; the daily build folds in only items older than 24 h, so the segment always holds every item under 24 h (up to 2 days, 20M items). Flink embeds each new item with every live tower version, so each index version's fresh segment matches its user tower; the training pipeline ships the new item tower to Flink when the build starts, and the build also embeds the items under 24 h that exist then, seeding the new version's fresh segment, so no upload is missed. Servable \~1–2 min after upload
- **Exploration:** 1 in 20 slots goes to an item under 24 h old with fewer than 250 impressions: when an item's counter (DD3) reaches 250, Flink publishes a "graduated" flag on the topic Retrieval nodes already read. The exploration query filters inside the search, only items under 24 h without the flag, and returns the \~20 nearest to this user, so slots don't come back empty near popular new items. Feed service rechecks the counters as a backstop; overshoot is a minute or two of impressions. They join the 500, so Ranking scores and logs them like the rest, and the re-rank forces the best one into the 10 on about every other page (1 in 20 slots). After 250 impressions the counters say how it does, and it competes normally
- **New users:** the user tower falls back to context (country, language, device, time of day, optional topic picks at signup); the trending source gets more weight and the re-rank spreads topics wider. After the first page, in-request actions (DD3) take over
- **Takedowns:** the catalog's takedown event becomes a tombstone on every Retrieval node within seconds; hydration from the Item catalog drops a taken-down item that comes from related or trending lists, and the next re-ranked item takes its place

**Size:** 10M new items/day ≈ 116/s average; item tower on CPU in Flink is trivial. Exploration: 100B impressions × 5% = 5B/day vs 10M new items × 250 impressions = 2.5B, 2× slack for waste. Fresh segment: up to 20M items × (128 B + 128 B links) ≈ 5 GB per version per node

**When things fail:** Flink embedding lags → new items wait, and exploration slots fill from items a little older; a node restarts → it reloads the vectors the last daily build seeded and replays the topic from that build's start. A monitor tracks the share of new items reaching 250 impressions within 24 h

**Trade-off:** I chose content-based vectors plus a fixed exploration budget because it is simple, fair to every upload and bounded at 5% of slots. A per-item bandit (Thompson sampling on engagement) spends impressions better when uploads far outnumber slots; I'd switch if most new items never reached 250 impressions.

**In the interview:** "Cold start is two problems. For new items, the item tower uses content features, video and text embeddings plus creator and language, and is trained with IDs dropped, so a brand-new item gets a reasonable vector. Flink computes it at upload and every Retrieval node adds it to a small fresh HNSW segment, servable in a minute or two. Flink also writes its feature row, so the ranker sees real features. Then I reserve 1 slot in 20 for items under 24 hours with fewer than 250 impressions, chosen near this user's vector. At 250, Flink flags the item so the search itself skips it and the slot goes to one still untested; then it competes normally. For new users, the user tower falls back to country, language, device and signup topics, trending gets more weight, and after one page the in-request actions take over. Takedowns become tombstones within seconds. I'd move to a bandit if most items never reached 250. Here I'd do the math: 5% of 100B impressions is 5B a day; 10M new items times 250 impressions needs 2.5B, so there's 2× slack."
