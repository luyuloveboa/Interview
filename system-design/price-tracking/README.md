# Price Tracking Service (camelcamelcamel) · system design, step by step

**Company tags:** `Freshworks`

PDF: [price-tracking.pdf](price-tracking.pdf)

> Part 2 · Design: one Postgres cluster sharded by ASIN holds each product's crawl schedule, its price history and its subscriptions, so every price change is one local transaction; crawlers claim due products by priority (subscribed every 45 min, popular daily, the long tail monthly) and stay under a 3k fetches/s budget; extension prices are only a hint that moves the product to the front of the queue, so only prices we fetched ourselves reach the chart or an alert; a changed price upserts one alert job per product, and the Notifier fires armed subscriptions whose target is at or above the new price with an index range query and an outbox; history stores only changes, read with one index-only range scan

Fetching and parsing pages politely works as in [Web Crawler](../web-crawler/README.md); sending email with retries and provider failover as in [Notification System](../notification-system/README.md). This design focuses on what differs: one site with a fixed request budget and 500M items to keep fresh, prices sent in by untrusted clients, and checking millions of alert targets on each price change.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. Users should be able to see the price history of an Amazon product as a chart, on our site or in the browser extension on the product page
2. Users should be able to subscribe to a product with a target price and get an email when the price falls to or below it
3. The browser extension should send the price it sees on the product page, to keep our data fresh

Below the line: product search, other marketplaces and sellers (used, third-party offers as separate series), percent-drop or "lowest ever" alerts, accounts and login, unsubscribe links, push notifications

### Non-functional requirements

- **Fresh where it matters:** an alert goes out within 1 h of the price change for subscribed products; popular products' history is ≤ 24 h old; the long tail ≤ 30 days (sooner when an extension user reports a different price, DD2)
- **Polite to Amazon:** never more than the agreed fetch budget (assumed 3k requests/s); back off on errors
- **Trustworthy:** only prices we fetched ourselves reach the chart or an alert; a faked report can't create either
- **Fast reads:** chart < 500 ms at p99; availability over consistency: a chart may be minutes stale; alerts are at least once (a rare duplicate is fine, a missed alert is not)
- **Scale (assumed):** 500M products; 20M subscriptions from 5M users on 4M distinct products; 1M extension users × 20 product views/day = 20M chart reads and 20M price reports/day, plus 10M chart views on the site → 30M chart reads/day ≈ 350/s (\~1.5k/s peak) and \~230/s reports (\~1k/s peak); budget 3k fetches/s × 86,400 s ≈ 260M fetches/day, so a round-robin pass over 500M products takes \~2 days

### API

**Core**

- GET /products/{asin}/history?range=3m|1y|all → {points [(ts, price)], current_price, last_checked}
- POST /subscriptions {asin, target_price} → sub_id · DELETE /subscriptions/{id} · GET /me/subscriptions
- POST /price-reports {asin, price, currency, page_ts} (extension, signed-in) → 202

**Below the line**

- search, account settings, email unsubscribe

Auth: a user token on the site and in the extension; reports and requests for untracked ASINs are rate-limited per token

### Entities

**Core**

- **product** (Price DB): asin PK, title, last_price, last_crawled_at, priority, next_crawl_at, subscriber_count, views, popular
- **price_point** (Price DB): (asin, ts) PK INCLUDE price (NULL = out of stock), written only on change
- **subscription** (Price DB, on the product's shard): sub_id (contains asin), asin, user_id, target_price, armed

**Used by the deep dives**

- **user** (DD2, sharded by user_id): email, good_reports, bad_reports
- **price_report** (DD2): (asin, user_id, price, ts), only while a verify crawl is pending; product.last_verify_at
- **pending_price** (DD3, on product): a big drop waiting for a second fetch
- **alert_job, notification** (DD3): asin PK → version, lease_until; notification_id → sub_id, price, status

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · history:** the site and the extension call API service, which reads all price rows for the ASIN from Price DB and returns them for the chart

**Core 2 · alerts:** API service stores subscriptions; an hourly Alert job joins every subscription with its product's latest price and emails those at or below target

**Core 3 · prices:** the Crawler loops over all products, fetches each page from Amazon and inserts a price row; the extension's reports are inserted the same way

**Why start here:** the shortest path that covers all three; make it clear first, then fix problems one at a time

**Problems:**

1. A round-robin pass over 500M products at 3k fetches/s takes \~2 days, so a subscribed product's drop is seen days late, while most fetches go to products nobody looks at
2. Anyone can send a fake low price; it lands in the chart and fires alerts
3. Each hour the Alert job scans 20M subscriptions though few prices moved, and it emails again every hour while the price stays low
4. A row per fetch is up to 260M rows/day, \~7 TB a year, and a chart reads thousands of rows

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Crawling within Amazon's budget: priority by subscriptions and popularity

![Step 1 · DD1 Crawling within Amazon's budget: priority by subscriptions and popularity](diagrams/step-1.png)

#### DD1 · Keep 500M products fresh with 3k fetches/s

**Problem:** the budget allows \~260M fetches a day for 500M products; subscribed products need a fetch every 45 min to alert within 1 h, but most products are rarely viewed

**Changed:** Price DB is sharded by ASIN (8 shards) and the product row is the schedule: priority and next_crawl_at; Crawler workers claim due products instead of looping

- **Tiers:** priority 0 = verify or new product, 1 = has a subscriber (every 45 min), 2 = popular (daily), 3 = long tail (every 30 days); each interval is shortened by a random 0 to 10%, so tiers don't come due in waves and are never late
- **Claim:** per shard, per tier in order: SELECT asin WHERE priority = p AND next_crawl_at <= now() ORDER BY next_crawl_at LIMIT 200 FOR UPDATE SKIP LOCKED, and set next_crawl_at = now() + 10 min in the same statement. That push-out is the lease: if the worker dies, the product comes due again in 10 min. Tier 0 is capped at 300/s and at least 10% of fetches go to tiers 2–3, so nothing starves. A subscribed product that is still waiting in tier 0, 45 min after its last crawl, is claimed with tier 1
- **Result:** one transaction locks the product row; a result older than last_crawled_at is dropped (a slow duplicate); otherwise it writes the price (DD3, DD4), recomputes priority (1 if subscriber_count > 0, else 2 if popular, else 3) and sets next_crawl_at = now() + that tier's interval
- **Subscribe:** one transaction on the product's shard first runs UPDATE product SET subscriber_count = subscriber_count + 1 … RETURNING last_price, then inserts the subscription with armed = (that last_price is NULL or > target). The row lock orders it against a crawl result: either the subscription sees the new price, or the result's alert job sees the subscription, so no drop is missed. If priority > 1, priority = 1 and next_crawl_at = now(), so the product is checked within minutes. DELETE removes the row and lowers subscriber_count in one transaction. GET /me/subscriptions asks all 8 shards in parallel by a user_id index; it's a rare page
- **Popular:** API service counts chart views in memory and adds them to views every minute; a nightly loop in the Crawler sets popular on the top 40M by views (a tier-3 product that enters gets priority 2 and a next_crawl_at within the day), then halves every views count, so old views fade
- **Politeness:** each worker has a fixed rate, so the fleet totals 3k/s; on 503s or captchas a worker halves its rate and creeps back up (AIMD); a parse failure writes nothing, retries with backoff, and alerts when > 1% fail (page layout changed)

**Size:** 4M subscribed ÷ 2,700 s ≈ 1.48k/s + 40M popular ÷ 86,400 s ≈ 460/s + 456M long tail ÷ (30 × 86,400 s) ≈ 180/s ≈ 2.12k/s, leaving \~880/s for verify crawls, new products and catch-up. 2.12k result writes/s ÷ 8 shards ≈ 270/s per shard; 500M products × \~200 B = 100 GB. 3k/s × \~0.5 s per fetch = 1.5k in flight, \~15 workers

**When things fail:** a worker dies → its claimed products come due again in 10 min. Amazon throttles → rates halve, the backlog grows, and the tier order keeps subscribed products first. A shard is down → its products wait; other shards keep crawling

**Trade-off:** I chose the schedule as columns on the product row because a claim doubles as the lease, a subscription changes the priority in the same local transaction, and \~2k claims/s is easy for 8 shards. Separate queues per tier (Kafka or Redis sorted sets) are better at tens of thousands of fetches/s; I'd switch if the budget grew 10×.

**In the interview:** "We can't refresh 500M products, so I spend the budget where it matters. Each product row carries a priority and a next_crawl_at. Subscribed products come due every 45 minutes, so an alert goes out within an hour; popular ones daily; the long tail every 30 days. Workers claim due rows with SKIP LOCKED and push next_crawl_at out 10 minutes in the same statement, which is the lease: a dead worker's products just come due again. Subscribing bumps the product to tier 1 in the same local transaction and crawls it right away. Each worker runs at a fixed rate and halves it on 503s, so we never exceed the budget; under throttling the long tail slips first, but it keeps a 10% floor so it never starves. I chose columns on the product row over per-tier queues because 2k claims a second fit easily; queues win at 10× the budget. Here I'd do the math: 4M subscribed products every 45 minutes is 1.48k a second, 40M popular daily is 460, the long tail monthly is 180, so 2.12k of the 3k budget."

### Step 2 · DD2 Extension prices: a hint that triggers a verify crawl

![Step 2 · DD2 Extension prices: a hint that triggers a verify crawl](diagrams/step-2.png)

#### DD2 · Use crowd prices without trusting them

**Problem:** 1M extension users see prices on product pages all day, which could catch drops long before the next crawl; but a report can be faked, and a signed-in user may see a coupon or member price that isn't the public one

**Changed:** API service treats a report as a hint: if it differs from the last price, the product jumps to priority 0 for an immediate crawl; only the crawl writes the price

- **Check:** schema and range check, then the load balancer's per-token rate limit (1 report per 3 s). Then one primary-key read of the product on its shard. Same price → nothing is written (the view still counts for popularity, DD1). Only when the price differs, read the reporter's user row and ignore users whose bad_reports > good_reports + 10
- **Different price:** one transaction inserts a price_report (only the first 20 per pending verify are kept) and sets priority = 0, next_crawl_at = now(), only if the product's last verify crawl was > 10 min ago. So a product gets at most one verify crawl per 10 min, however many reports arrive
- **Verify:** the crawl's result is written as in DD1, so history and alerts only ever see our own fetch. It then marks pending reports: matched → good_reports += 1, the crawl still shows the old price → bad_reports += 1 on the reporter's user row (async, another shard; a lost update only skews trust slightly)
- **Unknown ASIN:** a report or chart request for a product we don't track inserts it at priority 0, only after an ASIN format check and a per-token limit, so the extension also discovers new products; a 404 from Amazon deletes the row
- **What it buys:** a popular product crawled daily is re-checked within minutes of the first user who sees a new price; the extension reads only the public buy-box price, so honest users rarely mismatch

**Size:** 20M reports/day ≈ 230/s (\~1k/s peak), each a primary-key read. If \~5% differ, 1M/day ≈ 12 verify crawls/s, well inside the \~880/s headroom; an attack is held to the 300/s tier-0 cap, so subscribed crawls never slow down

**When things fail:** a verify crawl fails → the product falls back to its normal tier; the reports wait for its next crawl. A wave of fake reports → at most one verify crawl per product per 10 min, then their senders' trust drops and their reports are ignored. API service is down → reports are lost, which is fine: they're only hints

**Trade-off:** I chose to verify every changed report with our own crawl because one fetch costs little next to a false alert, and it's immune to fake accounts. Accepting a price once several trusted users agree is better if the budget were nearly gone; I'd add it for popular products if verify crawls passed the 300/s cap.

**In the interview:** "The extension is our best freshness signal, but I never write its prices. API service compares a report with the product's last price with one key read. Same price, nothing written. Different price, it stores the report and moves the product to priority 0, so a crawler fetches it within seconds. Only that fetch writes the chart and fires alerts, so a fake can at most cost us one fetch. A product gets one verify crawl per 10 minutes however many reports arrive, and tier 0 is capped at 300 a second, so a flood can't slow subscribed crawls. The verify result scores the reporters: a report contradicted by our crawl counts against them, and repeat offenders are ignored. Coupon or member prices just fail to verify. I chose verify-by-crawl over trusting several agreeing users because fake accounts are cheap; I'd add agreement if verify crawls hit the cap. Here I'd do the math: 20M reports a day is 230 a second; if 5% differ, that's about 12 verify crawls a second against 880 spare."

### Step 3 · DD3 Alerts: evaluate on each price change, per-product job

![Step 3 · DD3 Alerts: evaluate on each price change, per-product job](diagrams/step-3.png)

#### DD3 · Fire the right subscriptions once per drop

**Problem:** few prices move each hour, so scanning 20M subscriptions is waste; a user must be told once per drop, not every hour while the price stays low; one popular product can have 500k subscribers

**Changed:** a price change upserts an alert_job in the same transaction; the Notifier replaces the hourly scan (its own small service, so a 500k-subscriber fan-out or a slow email provider never takes slots from the Crawler's fetch budget), works one product at a time with an index range query, and sends from an outbox

- **Trigger:** when a crawl result differs from last_price (and subscriber_count > 0), the same transaction updates last_price and upserts alert_job(asin) with version += 1. One job per product, so a burst of changes coalesces and the job always uses the current price
- **Fire:** the Notifier claims a job (WHERE lease_until < now() … SKIP LOCKED, setting lease_until = now() + 1 min, renewed each batch only if it is still the value it last set, else it stops), reads p = last_price, then in batches of 1k: UPDATE subscription SET armed = false WHERE sub_id IN (SELECT sub_id WHERE asin = ? AND armed AND target_price >= p LIMIT 1000) RETURNING sub_id, user_id, and inserts a notification for each (id = hash(sub_id, price_point ts)) in the same transaction. Fired rows drop out of the next batch, so no cursor is needed and a crash resumes where it stopped
- **Re-arm:** UPDATE … SET armed = true WHERE asin = ? AND NOT armed AND target_price < p / 1.05, so a later drop alerts again, but a price jittering a cent around the target doesn't. Index (asin, armed, target_price) serves both queries
- **Finish:** when both return 0 rows, DELETE the job WHERE version = the one read AND lease_until = the one it last set; if a new price arrived meanwhile, the job stays and runs again with it
- **Send:** a loop sends pending notifications to the email provider with the notification id as the dedupe key and marks them sent; a crash between send and mark resends, so delivery is at least once
- **Glitch guard:** a crawl showing a drop of more than 70% isn't committed; it is kept as pending_price, re-fetched at priority 0 a minute later and written only if confirmed, so a $0.01 page error doesn't email 500k people
- **New subscription:** armed = (last_price is NULL (out of stock or not crawled yet) or > target), with last_price read under the product row lock (DD1); if already below, the UI says so instead of alerting

**Size:** subscribed products are fetched 4M × 32/day = 128M times; \~10% see a change → 12.8M jobs/day ≈ 150/s, each 2 index probes that mostly return nothing. If \~1% of subscriptions fire a day, 200k emails/day (2M on Prime Day). A 500k-subscriber product is 500 batches × \~50 ms ≈ 25 s. Worst case to alert: 45 min crawl interval + seconds of job lag + send, under 1 h

**When things fail:** the Notifier dies mid-job → the lease expires and another instance continues; fired rows are already committed with their notifications. The email provider is down → notifications stay pending and retry, then fail over as in Notification System. A shard is down → its jobs wait; nothing is lost

**Trade-off:** I chose a per-product job and an index range query on the product's own shard because the change and its subscriptions live together, and \~150 jobs/s is light. A stream processor (Flink) holding subscriptions in memory by ASIN is better for complex rules across products or millions of changes/s; I'd switch if alerts grew beyond "price ≤ target".

**In the interview:** "Subscriptions live on their product's shard, so the transaction that records a price change also upserts one alert job for that product. The Notifier picks it up and runs an index range query: armed subscriptions on this ASIN with target at or above the new price, a thousand at a time. Each batch disarms those rows and inserts their notifications in one transaction, so a crash resumes exactly there and a user gets one alert per drop. A subscription re-arms only when the price rises 5% above its target, so a price jittering around the target doesn't spam. If another change lands mid-job, the version check reruns it with the newest price. A drop over 70% is re-fetched before it counts, so a page glitch can't email half a million people. Sends come from the outbox, at least once. I chose this over a Flink job because 150 jobs a second fit on the shard. Here I'd do the math: 4M subscribed products fetched 32 times a day with 10% changing is about 150 jobs a second; a 500k-subscriber product is 500 batches, about 25 seconds."

### Step 4 · DD4 History: change-only points, fast charts

![Step 4 · DD4 History: change-only points, fast charts](diagrams/step-4.png)

#### DD4 · Years of history, a chart in milliseconds

**Problem:** even at DD1's 183M fetches/day, a row per fetch is \~5 TB a year; a 5-year chart of a product that reprices often has tens of thousands of points; the chart must load in < 500 ms on every product page the extension user opens

**Changed:** price_point is written only when the price changes, with a covering index on (asin, ts) that includes the price; API service downsamples before sending

- **Change-only:** the crawl transaction (DD3) inserts (asin, ts, price) only when the price differs from last_price; the chart draws a step line and extends the last point to last_crawled_at, so "checked, unchanged" costs no row
- **Read:** one index-only range scan on (asin, ts), from the last point before the chart's range (the price at its left edge) to now, even for a product with tens of thousands of changes; the table is insert-only, so vacuum keeps its pages all-visible and the scan skips the heap
- **Downsample:** API service, if over 1k points, buckets them, keeping each bucket's min and max so short drops stay visible. Responses carry Cache-Control: 10 min, so a viral product is served from browsers and any CDN
- **Why Postgres:** history, product and subscriptions share the shard, so a change, its point and its alert job commit together

**Size:** \~18M changes/day (10% of 183M fetches) × \~80 B ≈ 1.4 GB/day, \~530 GB/year, \~65 GB per shard per year, vs \~5 TB/year for a row per fetch (\~10× smaller). 10 years ≈ 650 GB per shard. A 5-year chart: one index-only range scan, a few ms; 1.5k chart reads/s at peak ÷ 8 ≈ 190 per shard

**When things fail:** a shard is down → its charts fail until the standby is promoted (\~30 s); the extension just hides the overlay. History grows → at \~65 GB per shard a year, a disk alert gives months of warning to add shards

**Trade-off:** I chose change-only rows in the same Postgres because a chart is one index-only range scan, it's \~10× smaller than a row per fetch, and the price change commits with its alert job. Packing months older than 90 days into one delta-encoded row per product is better once history passes \~1 TB per shard; a time-series store (Cassandra, TimescaleDB) is better if we kept every observation or ran range analytics across products; I'd add packing first.

**In the interview:** "Most fetches see the same price, so I store a point only when it changes and draw a step line out to the last check time. Points live on the product's shard, keyed by ASIN and time, with the price included in the index, so a chart is one index-only range scan, even for a product with tens of thousands of changes. API service downsamples to a thousand points, keeping each bucket's min and max so a short drop still shows, and sets a 10-minute cache header for viral products. The point and its alert job commit together. I chose plain change-only rows because they're about 10 times smaller than a row per fetch and need no extra loop; packing old months into one row per product wins past about a terabyte per shard, and a time-series store wins if we kept every observation. Here I'd do the math: 10% of 183M fetches is 18M changes a day; at 80 bytes that's about 530 GB a year, 65 GB per shard, against 5 TB for a row per fetch."
