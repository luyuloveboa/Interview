# Ad Frequency Capping · system design, step by step

**Company tags:** `Netflix`

PDF: [ad-frequency-capping.pdf](ad-frequency-capping.pdf)

> Part 2 · Design: each viewer has one record in an in-memory counter store that holds impression counts per local day for every line item, campaign, advertiser and category they have seen, so a daily cap reads one bucket and a 14-day cap sums 14; played impressions arrive as signed beacons, go through a log partitioned by viewer, and a single writer per partition applies each one exactly once; the ad server keeps the ad order tree with its caps flattened per line item in memory and does one parallel read per ad break, inside a 10 ms budget

The impression pipeline for billing and reporting works as in [Ad Click Aggregator](../ad-click-aggregator/README.md) (signed impression tokens, dedup, stream counts), and per-key counters in a shared in-memory store as in [Rate Limiter](../rate-limiter/README.md); this design focuses on what differs: counts per viewer over day and multi-day windows, checked on every ad break before the ad is chosen.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. An advertiser sets caps (at most N impressions per viewer per window) on a line item, a campaign, an advertiser or an advertiser category; windows are a calendar day in the viewer's local time or rolling N days (up to 30)
2. When the ad server fills an ad break, it never picks an ad that would break any cap on it
3. Every ad that starts playing counts toward all caps above it, within seconds
4. A new or changed cap takes effect within a minute, using impressions already counted

Below the line: targeting, auction and pacing, budgets, billing and reporting (see Ad Click Aggregator), one identity across a viewer's devices, ads in downloaded (offline) video

### Non-functional requirements

- **Fast check:** the cap check takes ≤ 10 ms at p99 inside a 150 ms ad decision; a slow counter store never delays the ad break
- **Accurate:** a played ad is counted exactly once; impressions over a cap stay under 1% of capped impressions (two devices of one viewer in the same minute may slip one through)
- **Available:** a problem in counting or ingesting never stops ads; when unsure, the ad server leaves out capped ads rather than over-deliver
- **Scale (assumed):** 40M daily viewers, 1.5 h of video each, an ad break every 10 min (9 per day), 4 ads per break → 36 impressions per viewer per day; 1.44B impressions/day ≈ \~17k/s on average, \~67k/s at peak (4×); ad breaks are a quarter of that, \~4.2k/s average, \~17k/s peak; 100k active line items; \~200 candidate line items per ad break after targeting

### API

- POST /ad-decisions {viewer_id, device, tz, content_id, break: slots and durations} → ads [{creative url, beacon url with signed token}] (internal, from the player or our ad stitcher)
- GET /beacons/impression?t={signed token} → 204 (the player sends it when the ad starts)
- PUT /cap-rules/{level}/{entity_id} [{max, window}] → saved; live within a minute

### Entities

- **Ad order** (SQL DB): advertiser (category_id) → campaign → line item (targeting, flight dates, status) → creative (video, duration)
- **cap_rule** (SQL DB): rule_id, level (line_item / campaign / advertiser / category), entity_id, max, window (calendar day, or rolling N days), removed (a flag, not a delete), updated_at (on ad order rows too; the snapshot builder selects by it, with a 1 min overlap for late commits)
- **Impression event:** impression_id (64-bit, time in the high bits, so the 24 h and 48 h limits can be read from it), viewer_id, line_item_id, campaign_id, advertiser_id, category_id, local_day
- **Viewer record** (counter store): viewer_id → for each key (level, entity_id), counts per local day for the last 30 days; the impression_ids of the last 48 h (dedup); version (compare-and-set)

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · set caps:** the advertiser UI writes advertisers, campaigns, line items and cap rules to the SQL DB

**Core 2 · check:** for each candidate line item the ad server loads the caps of the line item and its parents and runs a COUNT over the viewer's impression rows in each window

**Core 3 · count:** the player's beacon inserts one impression row

**Core 4 · change caps:** a new cap is just a new row, read on the next request

**Why start here:** the simplest design that covers the core flows; then fix the problems one by one

**Problems:**

1. Counting rows: 200 candidates × 4 levels = 800 COUNT queries per ad break over a table that grows by 1.44B rows a day (\~43B rows for 30 days); far beyond 10 ms
2. Each beacon is a synchronous insert, up to 67k/s; a DB blip loses impressions, and a player retry counts one twice
3. Each request joins line item → campaign → advertiser → caps in the DB, and nothing bounds how long the check takes, so a slow DB delays the ad break

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Counter data model: one record per viewer, day buckets

![Step 1 · DD1 Counter data model: one record per viewer, day buckets](diagrams/step-1.png)

#### DD1 · Counts that answer daily and 14-day caps from one read

**Problem:** counting raw impression rows per candidate needs hundreds of queries over tens of billions of rows, and a daily cap and a rolling cap each need their own scan

**Changed:** keep counts, not rows: one record per viewer in a replicated in-memory store, keyed by viewer_id, holding small per-day counters for every key the viewer has seen; the ad server reads the whole record once per ad break and checks every candidate in memory

- **Keys:** an impression adds 1 to four keys: (line_item, id), (campaign, id), (advertiser, id), (category, id). All four are always counted, even without a cap today, so a cap added later already sees past impressions (requirement 4)
- **Buckets:** under each key, a short list of (local_day, count) pairs, only for days with impressions, at most the last 30 days. local_day is the date in the viewer's time zone at decision time (tz from the player, else IP geolocation); the ad server puts it in the signed beacon token, so the writer and the checker always agree on "today"
- **Windows:** a calendar-day cap reads today's bucket; a rolling 14-day cap sums today and the 13 days before. The oldest day drops off whole at local midnight, so "14 days" is exact to the day, not the minute, which is how such caps are usually sold
- **Check:** for each candidate the ad server looks up the cap rules on its four keys and tests count < max for each; while it fills the 4 slots of a break, it adds its own picks to the counts in memory, so one break can't break a cap by itself
- **Trim:** each write drops buckets older than 30 days and keys with no buckets left; the record has a 30-day TTL from its last write, so viewers who stop watching cost nothing
- **Store:** sharded by viewer_id, one replica per shard; one record means one network round trip however many candidates there are

**Size:** a viewer sees in 30 days \~40 line items, 30 campaigns, 20 advertisers, 10 categories ≈ 100 keys; a daily viewer fills \~35 (key, day) pairs a day, so \~1k pairs × 3 B + 100 keys × 8 B ≈ 4 KB, \~3 KB averaged over lighter viewers. 80M viewers with an impression in 30 days × 3 KB ≈ 240 GB; with one replica (and DD2's dedup ids) \~540 GB, \~12 nodes of 64 GB with headroom (6 primaries). Reads: one per ad break, \~17k/s at peak; writes: one per impression, \~67k/s at peak. The 43B-row table is gone from the request path

**When things fail:** a shard's primary dies → its replica takes over; the replica may lack the last second of increments, so a few viewers can get one ad over a cap; a record is lost → that viewer's counts restart from zero (over-delivery for one viewer); DD2 adds snapshots and a log to rebuild

**Trade-off:** I chose day buckets because their size doesn't depend on the cap and daily and multi-day caps read the same data. Per-impression timestamps are exact to the second but grow with the largest cap; I'd switch, or add hour buckets, only if we sold windows like "1 per 30 minutes".

**In the interview:** "I keep counts, not impression rows: one record per viewer in a sharded in-memory store. Each impression adds 1 to four keys: line item, campaign, advertiser and category, even with no cap yet, so a new cap sees history. Under each key is a short list of local-day counts for the last 30 days. A daily cap reads today's bucket; a 14-day cap sums 14 buckets. The ad server reads the whole record once per break and adds its own picks in memory, so one break can't break a cap. I chose day buckets over per-impression timestamps because size doesn't grow with the cap; I'd add hour buckets only for windows like 1 per 30 minutes. If a primary dies, the replica may lack the last second, so a few viewers get one extra ad. Here I'd do the math: about 100 keys of day counts is about 3 KB a viewer; 80M viewers is 240 GB, about 540 GB with replica and dedup ids, so 12 nodes."

### Step 2 · DD2 Ingest impressions reliably: signed beacons, log, single writer

![Step 2 · DD2 Ingest impressions reliably: signed beacons, log, single writer](diagrams/step-2.png)

#### DD2 · Every played ad counted once, within seconds

**Problem:** writing the counter inside the beacon request loses impressions when the store blips, and a retried beacon counts twice; increments are not idempotent

**Changed:** beacons are appended to a durable log partitioned by viewer_id; one updater owns each partition, so each viewer's record has one writer, which applies an impression only if its id is new

- **Beacon:** the ad server signs a token per ad slot with impression_id, viewer_id, the four keys and local_day; the player sends it when the ad starts, keeps it in a local queue and retries with backoff until a 2xx, for up to 24 h. Collectors check the signature and drop tokens older than 24 h, so nobody can forge impressions to inflate or reset someone's counts
- **Durable before ack:** a collector answers 204 only after the log has the event on 3 replicas; if the log is unreachable the collector returns an error and the player retries later
- **Single writer:** partitions are by viewer_id with the same hash as the store's shards (each shard owns whole partitions), so all of a viewer's impressions go to one updater in order. It reads the record, skips impression_ids it has seen, adds the counts, stores the new id list, and writes the record back in one write; no locks, because nothing else writes that record (the ad server only reads). The write is a compare-and-set on the record's version, so a stale owner still running after its partition moved fails and can't overwrite newer counts. A collector-side script that dedups and increments in the store would also work, but the log is needed anyway for billing and rebuilds, so the updater is just one more consumer
- **Dedup:** the record keeps the impression_ids of the last 48 h, longer than the 24 h retry limit, so a late retry or a replay after a crash is a no-op
- **Offsets:** the updater commits its log offset after the record writes of a micro-batch (every 200 ms); after a crash the new owner replays from the last offset and dedup absorbs the repeats
- **Known staleness:** a collector appends a heartbeat to each partition every \~10 s, and the updater writes the time of the last one it applied to that partition's shard. Ad servers re-read these 64 timestamps every few seconds. Collectors, log or updaters stuck → the time stops moving, so the ad server knows which viewers' counts are old (DD3)
- **Freshness:** beacon to counter is \~1 s typical, < 5 s at p99; a viewer's next ad break is \~10 min later, and ads inside the same break are covered by the ad server's in-memory picks (DD1)

**Size:** 67k events/s × \~300 B ≈ 20 MB/s into the log at peak; 3 days of retention ≈ 1.44B × 3 × 300 B ≈ 1.3 TB, × 3 replicas ≈ 3.9 TB. 64 partitions → \~1k events/s each at peak. Updaters: up to 67k read-modify-writes/s ≈ 134k store operations/s on \~6 primaries, \~22k each, well within an in-memory store. Dedup ids: 36/day × 2 days × 8 B ≈ 600 B for viewers active in the last 2 days, \~50M × 600 B ≈ 30 GB more in the store

**When things fail:** an updater dies → its partitions move to another updater, which replays from the last commit; dedup makes it safe. A shard's primary dies → the replica may lack writes whose offsets were already committed, so the updaters of its partitions rewind to before the failover minus the replication-lag alarm threshold (e.g. 5 min) and replay; the ids live in the same record as the counts, so dedup skips what the replica already has. A store shard is down → only its own partitions pause (partitions map to shards), their updates wait in the log (3 days of room) and apply when it is back; other partitions keep flowing. A record or shard is lost → rebuild from the last hourly snapshot plus replay of the log since then (dedup again). Collectors, the log or updaters lag → over 60 s alerts; over 2 min, that partition's viewers get only uncapped ads (DD3) until it catches up; we add updaters (partitions move without losing order)

**Trade-off:** I chose to count played impressions through a log with one writer per viewer, so only ads that really play count and retries are free. Counting at decision time is simpler with no lag, but counts the 10–15% of chosen ads that never play; I'd switch for server-stitched streams, where chosen ads almost always play.

**In the interview:** "I count only ads that play, through a log. The ad server signs a token per slot with the impression id and keys; the player retries the beacon for up to 24 hours, and the collector answers 204 only after the event is on 3 log replicas. The log is partitioned by viewer, so one updater owns each viewer's record: it reads it, skips impression ids seen in the last 48 hours, adds counts and writes back with a compare-and-set, so a stale owner can't overwrite. If an updater dies, the new owner replays from the last offset and dedup absorbs repeats. After a store failover, updaters rewind a few minutes and replay. I chose this over counting at decision time, which also counts the 10 to 15% of chosen ads that never play; for server-stitched streams I'd switch. Here I'd do the math: 67k events a second at 300 bytes is 20 MB a second, and updaters do about 134k store operations a second on 6 primaries."

### Step 3 · DD3 The check in the request path: ad order snapshot in memory, one parallel read

![Step 3 · DD3 The check in the request path: ad order snapshot in memory, one parallel read](diagrams/step-3.png)

#### DD3 · A cap check that fits in 10 ms and never stalls the ad break

**Problem:** walking line item → campaign → advertiser → category and loading their caps from the SQL DB on every request is slow, and a slow counter read can delay the break past its slot

**Changed:** the ad order tree is the source of truth in the SQL DB, but the ad server works from an in-memory snapshot in which every line item carries its four keys and the flattened list of cap rules from itself and all its parents; the one counter read starts at request start, in parallel with targeting, with a hard timeout

- **Ad order model:** advertiser (category_id) → campaign (dates, budget) → line item (targeting, flight, status) → creatives. Caps live in cap_rule rows that point at any level; a category cap applies across every advertiser in that category
- **Flatten:** the snapshot builder reads changed rows every 15 s and, for each active line item, writes {four keys, rules: [(key, max, window)]}; a line item under a campaign capped at 10 per 14 days and its own 3 per day carries both rules. Ad servers load the new version and swap it in atomically, so a request sees one consistent version; a new cap is live within \~1 min and uses counts already there, because counts are kept per key, not per rule
- **Parallel read:** viewer_id is known at request start, so the read of the viewer record (\~1 ms typical, \~5 ms p99 in-region) runs while targeting picks the \~200 candidates (\~20 ms); by the time candidates are ready, the counts usually are too
- **Evaluate:** for each candidate, sum the needed buckets and compare with each rule: \~200 candidates × \~4 rules = \~800 checks in memory, well under 1 ms
- **Timeout or stale counts:** if the read hasn't answered in 10 ms, or the viewer's partition is more than 2 min behind (DD2), the ad server fills the break from line items with no caps and house ads only; it never waits, and it never shows a capped ad without counts. The share of such requests is a key alarm
- **Bad viewer ids:** a client sending ad requests in a loop for one viewer hits a per-viewer request limit at the edge, so one hot record can't overload a shard

**Size:** snapshot: 100k active line items × \~1 KB (keys, rules, targeting) ≈ 100 MB in each ad server's memory, rebuilt from changes every 15 s. Counter reads: \~17k/s at peak, one \~4.6 KB record each (a daily viewer's \~4 KB of counts + 0.6 KB of dedup ids, ≈ 80 MB/s), small next to the updaters' \~134k operations/s. Check time: \~20 ms of targeting hides the \~1–5 ms read; evaluation < 1 ms; p99 of the cap check ≤ 10 ms by the timeout

**When things fail:** the SQL DB is down → advertisers can't edit, but ad servers keep serving from the last snapshot; a bad snapshot (too few line items, failed checks) → the builder refuses to publish and servers keep the previous version; a counter shard is slow → only requests for its viewers fall back to uncapped ads, the rest are unaffected

**Trade-off:** I chose to evaluate raw counts in the ad server, so a cap change applies at once with no recomputation. A per-viewer "capped-out" list makes the check a set lookup, but every cap change or local midnight recomputes millions of viewers; I'd switch only if records grew to tens of KB. I use one snapshot builder rather than each ad server polling the SQL DB, so one validated version is published and a restarted server can load it while the DB is down.

**In the interview:** "The ad server works from an in-memory snapshot of the ad order tree, where each line item carries its four keys and the cap rules flattened from itself and every parent. One builder reads changed rows every 15 seconds and publishes a validated version, so a new cap is live within a minute, and a restarted server can load it even with the DB down. The counter read runs in parallel with targeting, and checking 200 candidates is about 800 comparisons in memory. If the read takes over 10 ms, or heartbeats show those counts are over 2 minutes behind, the break gets only uncapped line items and house ads; we never wait and never show a capped ad blind. I chose raw counts over a per-viewer capped-out list because a cap change or local midnight would recompute millions of viewers; I'd switch only if records grew to tens of KB. Here I'd do the math: 100k line items at 1 KB is 100 MB per server, and 17k reads a second at peak, hidden behind 20 ms of targeting."
