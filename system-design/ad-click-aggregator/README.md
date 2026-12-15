# Ad Click Aggregator · system design, step by step

**Company tags:** `Google` `Amazon` `Rippling` `Stripe`

Whiteboard (Claude artifact): https://claude.ai/artifact/LQCuSxNcSJXZ77obNM4bB2 · PDF: [ad-click-aggregator.pdf](ad-click-aggregator.pdf)

> Part 2 · Design: clicks stream through Kafka into per-minute counts; an hourly batch keeps them exact

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. Users can click on an ad and be redirected to the advertiser's website
2. Advertisers can query ad click metrics over time with a minimum granularity of 1 minute

Out of scope: ad targeting, ad serving, cross-device tracking, integration with offline marketing channels

### Non-functional requirements

- **Scale:** 10M active ads; \~10k clicks/s at peak
- **Fast queries:** an advertiser's metrics query answers in < 1 s
- **Fresh:** a click shows up in metrics within \~1 minute
- **Accurate and fault tolerant:** none is counted twice and a click Kafka acknowledged is never lost; one Kafka can't take goes to S3 and is still billed (advertisers are billed on these counts)
- **Fast redirect:** logging adds only a few milliseconds before the user reaches the advertiser's site (during a Kafka failover or outage: up to \~250 ms)

### API

**Core**

- GET /click/{ad_id}?impression_id=…&exp=…&sig=… → 302 Found, Location: the advertiser's URL (logs the click on the way)
- GET /ads/{ad_id}/metrics?from=&to=&granularity=1m|1h|1d → [{time, clicks}] (valid clicks, the advertiser's own ads only)

**Below the line**

- Breakdowns by country, device, campaign

Auth: the click URL carries a signed impression; metrics need an advertiser session

### Entities

**Core**

- **ad**: ad_id PK, advertiser_id, target_url
- **click** (event on Kafka from DD1, archived to S3 from DD2; a Click DB row only in Step 0): impression_id (unique per ad shown), ad_id, timestamp, IP, user agent, valid, invalid_reason
- **click counts**: (ad_id, minute) PK, clicks, invalid_clicks, version (highest wins; batch beats stream) (1 h and 1 d are summed from minutes at query time)

**Used by the deep dives**

- **raw clicks** (S3, by event hour): every click, kept for reconciliation

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · click:** the ad links to our Click service with its ad_id; the service inserts a click row in Click DB and answers 302 with the advertiser's URL

**Core 2 · metrics:** Query service runs COUNT(*) … GROUP BY minute over the click rows for that ad and time range

**Why start here:** the shortest path that covers both core requirements; make it clear first, then fix problems one at a time

**Problems:**

1. 10k inserts/s into one database, and every dashboard view counts raw rows: billions of rows a month
2. A database outage or a crash loses clicks, and nothing lets us check the counts later
3. Double clicks, retries and bots inflate the counts advertisers pay for
4. One viral ad concentrates its load on a single key

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Fresh, fast metrics: stream and pre-aggregate

![Step 1 · DD1 Fresh, fast metrics: stream and pre-aggregate](diagrams/step-1.png)

#### DD1 · Real-time aggregation

**Problem:** dashboards need per-minute counts in < 1 s, fresh within a minute; counting raw rows per query can't do that

**Added:** Kafka, Flink, an OLAP store of pre-aggregated counts

- Click service publishes each click to Kafka (keyed by impression_id), waits for the broker's ack (a few ms), then returns the 302
- Flink re-keys by ad_id and counts clicks per ad in 1-minute tumbling windows by event time: early partial counts every \~10 s, the final count when the watermark closes the window, so a click shows up within \~10–20 s
- Flink upserts (ad_id, minute) → clicks into ClickHouse (ReplacingMergeTree: the highest version wins; queries read with FINAL)
- 1-hour and 1-day points are summed from minutes at query time: 30 days is at most \~43k rows for one ad, still milliseconds

**When things fail:** Flink falls behind → metrics lag, but Kafka keeps every click and Flink catches up from its offset

**Trade-off:** I chose Flink plus a ClickHouse table of per-minute counts because event-time windows and exactly-once checkpoints come built in, and queries read small pre-aggregated rows. Spark Structured Streaming also works and is better when the team already runs Spark and a minute more lag is fine; I'd switch if running Flink cost more than the freshness is worth.

**In the interview:** "Instead of counting raw rows per query, I pre-aggregate on the stream. The Click service publishes each click to Kafka, waits for the ack, which takes a few milliseconds, then returns the 302. Flink re-keys by ad_id and counts clicks in one-minute tumbling windows by event time, with early partial counts every 10 seconds, so a click shows up in about 10 to 20 seconds. It upserts (ad, minute) rows into ClickHouse, where the highest version wins, and hours and days are summed from minutes at query time. If Flink falls behind, metrics lag, but Kafka keeps every click and Flink catches up from its offset. I chose Flink because event-time windows and exactly-once checkpoints come built in; Spark Structured Streaming is better if the team already runs Spark and a minute more lag is fine. Here I'd do the math: 30 days at one-minute grain is about 43k rows for one ad, so even a month-long query sums in milliseconds, well inside the one-second target."

### Step 2 · DD2 Accuracy: durable Kafka, hourly recount

![Step 2 · DD2 Accuracy: durable Kafka, hourly recount](diagrams/step-2.png)

#### DD2 · Accuracy and fault tolerance

**Problem:** advertisers are billed on these counts: clicks must not be lost and counts must be exactly right

**Added:** raw clicks archived to S3; an hourly Spark reconciliation job

- Kafka is the durability story: RF 3 across zones, min.insync.replicas = 2, acks=all, unclean leader election off, 7 days of retention; the 302 goes out after that ack
- No ack in \~50 ms → retry once on another partition (a broker failover stalls only its own partitions; dedup is by impression_id, not partition)
- Still no ack (Kafka down cluster-wide) → the Click service batches clicks to S3 under the raw-clicks event-hour prefix (flushed every \~100 ms) and sends the 302 after the PUT; the recount bills them. Only if S3 also fails is a click redirected and counted on a loss metric that pages
- Flink checkpoints its window state together with its Kafka offsets; after a crash it replays from the checkpoint
- Kafka Connect copies every click to S3 by event hour. Spark recounts hour H after a \~2 h grace, re-runs hours that get late files, and does a final daily recount before billing
- Row version: Flink writes the window's events seen so far (valid + invalid), so it only grows and a replay rewrites the same value; Spark writes 2^56 + run number (a minute holds ≤ \~600k events ≪ 2^56), so a recount always wins; differences are alerted on

**When things fail:** Kafka down cluster-wide → redirects slow to \~250 ms and those clicks skip live counts, but S3 keeps them for the bill; lost only if S3 fails too

**Trade-off:** I chose acks=all plus an S3 overflow because S3 and the recount already exist, so a Kafka outage delays clicks instead of losing them. An EBS fallback log per instance with a Drainer per AZ replaying into Kafka is better when outage clicks must show live; I'd switch if Kafka outages grew frequent.

**In the interview:** "Since advertisers are billed on these counts, Kafka is the durability story: replication 3 across zones, acks all, and the 302 goes out only after that ack. With no ack in about 50 ms, I retry once on another partition, since a broker failover stalls only its own partitions. If Kafka is down cluster-wide, the Click service batches clicks to S3 and redirects after the PUT, so redirects slow to about 250 ms but the click is still billed. Kafka Connect copies every click to S3 by hour, and Spark recounts each hour after a 2-hour grace, plus a daily recount before billing. Spark writes version 2 to the 56 plus its run number, so the recount always wins. I chose the S3 overflow over a per-instance fallback log because S3 and the recount already exist; I'd switch if Kafka outages grew frequent. Here I'd do the math: 10k clicks a second is at most about 600k events a minute, far below 2 to the 56, so versions never collide."

### Step 3 · DD3 No double counting: signed impressions, dedup

![Step 3 · DD3 No double counting: signed impressions, dedup](diagrams/step-3.png)

#### DD3 · Idempotent click counting

**Problem:** the same click can arrive twice (double click, browser retry, our own retry), and bots fake clicks

**Changed:** the ad server signs each impression; clicks are deduplicated on it; validity is a flag, not a drop

- When an ad is shown, the ad server (out of scope) creates a unique impression_id and signs (impression_id, ad_id, expires_at) with HMAC; the click URL carries them
- Click service checks the signature and expiry; every click is still redirected and published, with valid = false and a reason when the check fails
- Flink filters known bot user agents and data-center IPs inline, then dedups by impression_id: the first valid click counts, later repeats are marked invalid. A flagged click never claims the impression, so a bot click can't push out the real one
- Seen ids stay in Flink state for 24 h (\~1B ids × \~16–32 B ≈ 16–32 GB in RocksDB), longer than signatures live
- Bursts per IP are left to the hourly Spark recount, which applies the same dedup (reading the previous 24 h of impression_ids from S3, the same window as Flink) and wins. Counts use valid clicks; invalid ones are counted separately for review. So a bot burst can inflate live counts for up to \~3 h (hour end + \~2 h grace), never the bill (daily recount)

**When things fail:** dedup state lost → the hourly reconciliation corrects any double counts

**Trade-off:** I chose dedup in Flink state plus inline UA/IP filters because the state is checkpointed with the stream, needs no extra store, and the hourly recount catches bursts. Flagging minutes where one IP gives > 50% of clicks for a Spark re-run within \~10 min is better when advertisers act on live counts; I'd switch if stream–batch differences grew large.

**In the interview:** "The ad server signs each impression with an HMAC over impression_id, ad_id and expiry. The Click service checks it but still redirects and publishes every click, flagged invalid with a reason if it fails: a flag, not a drop. Flink filters known bot user agents and data-center IPs, then dedups by impression_id: the first valid click counts, repeats are marked invalid. Bursts from one IP I leave to the hourly Spark recount, which runs the same dedup and wins, so a burst can inflate live counts for about 3 hours but never the bill. Lost dedup state is also fixed by the recount. I chose Flink state because it's checkpointed with the stream and needs no extra store; if advertisers acted on live counts, I'd flag hot-IP minutes for a quick rerun. Here I'd do the math: 10k clicks a second for 24 hours is about 1B ids, at 16 to 32 bytes each about 16 to 32 GB in RocksDB."

### Step 4 · DD4 Scale and hot ads: spread by impression

![Step 4 · DD4 Scale and hot ads: spread by impression](diagrams/step-4.png)

#### DD4 · Scale and hot ads

**Problem:** a viral ad can take a large share of the traffic, and counting per ad funnels its clicks into one Flink task

**Changed:** stateless Click services and caches on both ends; no hot-ad machinery yet

- Sizing: one Kafka partition takes \~10 MB/s (\~20k small messages/s) and one Flink task tens of thousands of events/s, so even all 10k clicks/s on one ad fits today
- Kafka is keyed by impression_id, so a hot ad is already spread across all partitions; only its final per-ad count meets in one task
- If one ad grows 10×, salt the key (ad_id, minute, salt) and sum the salts at query time
- Click service is stateless behind a load balancer and autoscales; the redirect URL comes from a cached ad_id → URL map from the ad catalog (out of scope), which Query service also uses to check ownership
- Query service caches recent answers for a few seconds; the OLAP store has replicas

**When things fail:** a Flink task fails → the job restarts from its last checkpoint; Kafka holds the clicks meanwhile

**Trade-off:** I chose one count per ad because a single Flink task handles tens of thousands of events/s, more than today's whole peak. Salted keys or two-stage counting also work and are better once one ad exceeds a task's throughput; I'd switch when one task's lag tracks a single ad.

**In the interview:** "A viral ad could funnel its clicks into one Flink task, but today that's fine, so I add no hot-ad machinery yet. Kafka is keyed by impression_id, so a hot ad already spreads across all partitions; only its final per-ad count meets in one task. The Click service is stateless and autoscales, and the redirect URL comes from a cached ad to URL map, which the Query service also uses to check ownership. If a Flink task fails, it restarts from its last checkpoint while Kafka holds the clicks. I chose one count per ad because it's simplest; salting the key and summing salts at query time is better once one ad outgrows a task, and I'd switch when one task's lag tracks a single ad. Here I'd do the math: one partition takes about 20k small messages a second and one Flink task tens of thousands of events, so all 10k clicks a second on one ad fits today."
