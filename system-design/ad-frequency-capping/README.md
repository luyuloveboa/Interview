# Ad Frequency Capping · system design, step by step

**Company tags:** `Netflix`

> Part 2 · Design: each viewer has one record in an in-memory counter store that holds impression counts per local day for every line item, campaign, advertiser and category they have seen, so a daily cap reads one bucket and a 14-day cap sums 14; played impressions arrive as signed beacons, go through a log partitioned by viewer, and a single writer per partition applies each one exactly once; the ad server keeps the ad order tree with its caps flattened per line item in memory and does one parallel read per ad break, inside a 10 ms budget

Diagrams are Mermaid. Orange = new or changed in that step. The impression pipeline for billing and reporting works as in [Ad Click Aggregator](../ad-click-aggregator/README.md) (signed impression tokens, dedup, stream counts), and per-key counters in a shared in-memory store as in [Rate Limiter](../rate-limiter/README.md); this design focuses on what differs: counts per viewer over day and multi-day windows, checked on every ad break before the ad is chosen.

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

- POST /ad-decisions {viewer_id, device, content_id, break: slots and durations} → ads [{creative url, beacon url with signed token}] (internal, from the player or our ad stitcher)
- GET /beacons/impression?t={signed token} → 204 (the player sends it when the ad starts)
- PUT /cap-rules/{level}/{entity_id} [{max, window}] → saved; live within a minute
- GET /viewers/{viewer_id}/counts (support and debugging)

### Entities

- **Ad order** (SQL DB): advertiser (category_id) → campaign → line item (targeting, price, flight dates) → creative (video, duration)
- **cap_rule** (SQL DB): rule_id, level (line_item / campaign / advertiser / category), entity_id, max, window (calendar day, or rolling N days)
- **Impression event:** impression_id, viewer_id, line_item_id, campaign_id, advertiser_id, category_id, local_day, played_at
- **Viewer record** (counter store): viewer_id → for each key (level, entity_id), counts per local day for the last 30 days

## Part 2 · Design, step by step

### Step 0 · Baseline (high-level design)

```mermaid
flowchart LR
  ADV[Advertiser UI] -- "orders and caps" --> DB[(SQL DB: orders, caps, impressions)]
  PL[Player] -- "ad break: which ads?" --> AS[Ad server]
  AS -- "per candidate: join caps, count impressions in window" --> DB
  PL -- "impression beacon" --> BA[Beacon API]
  BA -- "insert impression row" --> DB
```

#### Step 0: works, but has problems

**Core 1 · set caps:** the advertiser UI writes advertisers, campaigns, line items and cap rules to the SQL DB

**Core 2 · check:** for each candidate line item the ad server loads the caps of the line item and its parents and runs a COUNT over the viewer's impression rows in each window

**Core 3 · count:** the player's beacon inserts one impression row

**Core 4 · change caps:** a new cap is just a new row, read on the next request

**Why start here:** the simplest thing that meets every functional requirement; then fix the problems one by one

**Problems:**

1. Counting rows: 200 candidates × 4 levels = 800 COUNT queries per ad break over a table that grows by 1.44B rows a day (\~43B rows for 30 days); far beyond 10 ms
2. Each beacon is a synchronous insert, up to 67k/s; a DB blip loses impressions, and a player retry counts one twice
3. Each request joins line item → campaign → advertiser → caps in the DB, and nothing bounds how long the check takes, so a slow DB delays the ad break

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Counter data model: one record per viewer, day buckets

```mermaid
flowchart LR
  ADV[Advertiser UI] -- "orders and caps" --> DB[(SQL DB: orders, caps)]
  PL[Player] -- "ad break: which ads?" --> AS[Ad server: evaluate caps on one record]:::new
  AS -- "caps per line item" --> DB
  AS -- "one read: viewer record" --> CS[(Counter store: viewer_id → day buckets per key)]:::new
  PL -- "impression beacon" --> BA[Beacon API]
  BA -- "add 1 to today's bucket of 4 keys" --> CS
  classDef new stroke:#f60,stroke-width:3px
  class AS,CS new
```

#### DD1 · Counts that answer daily and 14-day caps from one read

**Problem:** counting raw impression rows per candidate needs hundreds of queries over tens of billions of rows, and a daily cap and a rolling cap each need their own scan

**Changed:** keep counts, not rows: one record per viewer in a replicated in-memory store, keyed by viewer_id, holding small per-day counters for every key the viewer has seen; the ad server reads the whole record once per ad break and checks every candidate in memory

- **Keys:** an impression adds 1 to four keys: (line_item, id), (campaign, id), (advertiser, id), (category, id). All four are always counted, even without a cap today, so a cap added later already sees past impressions (requirement 4)
- **Buckets:** under each key, a short list of (local_day, count) pairs, only for days with impressions, at most the last 30 days. local_day is the date in the viewer's time zone at decision time; the ad server puts it in the signed beacon token, so the writer and the checker always agree on "today"
- **Windows:** a calendar-day cap reads today's bucket; a rolling 14-day cap sums today and the 13 days before. The oldest day drops off whole at local midnight, so "14 days" is exact to the day, not the minute, which is how such caps are usually sold
- **Check:** for each candidate the ad server looks up the cap rules on its four keys and tests count < max for each; while it fills the 4 slots of a break, it adds its own picks to the counts in memory, so one break can't break a cap by itself
- **Trim:** each write drops buckets older than 30 days and keys with no buckets left; the record has a 30-day TTL from its last write, so viewers who stop watching cost nothing
- **Store:** sharded by viewer_id, one replica per shard; one record means one network round trip however many candidates there are

**Size:** a viewer sees in 30 days \~40 line items, 30 campaigns, 20 advertisers, 10 categories ≈ 100 keys × \~20 B (8 B key + a few 3 B day pairs) ≈ 2 KB per record. 80M viewers with an impression in 30 days × 2 KB ≈ 160 GB; with one replica 320 GB per region, \~10 nodes with 64 GB and headroom. Reads: one per ad break, \~17k/s at peak; writes: one per impression, \~67k/s at peak. The 43B-row table is gone from the request path

**When things fail:** a shard's primary dies → its replica takes over; the replica may lack the last second of increments, so a few viewers can get one ad over a cap; a record is lost → that viewer's counts restart from zero (over-delivery for one viewer); DD2 adds snapshots and a log to rebuild

**Trade-off:** I chose day buckets because their size doesn't depend on the cap and daily and multi-day windows read the same data. Keeping the last M impression timestamps per key is exact to the second, but its size grows with the largest cap and it still needs the viewer's time zone for calendar days; I'd switch to it, or add hour buckets, only if we sell short windows like "1 per 30 minutes".

**In the interview:** "Each viewer has one record holding per-day counts for every line item, campaign, advertiser and category they've seen; a daily cap reads today's bucket, a 14-day cap sums 14, and the check is one read per ad break."

### Step 2 · DD2 Ingest impressions reliably: signed beacons, log, single writer

```mermaid
flowchart LR
  PL[Player: beacon queue, retries for 24 h] -- "impression + signed token" --> BC[Beacon collectors: verify token]:::new
  BC -- "append; ack once replicated" --> LOG[(Impression log, partitioned by viewer_id)]:::new
  LOG --> UP[Counter updaters: one writer per partition, dedup by impression_id]:::new
  UP --> CS[(Counter store)]
  CS -- "hourly snapshot" --> OS[(Object store)]:::new
  LOG -- "mirror into same viewer partition" --> LOG2[(Other region's log and updaters)]:::new
  LOG --> REP[Billing and reporting]
  classDef new stroke:#f60,stroke-width:3px
  class BC,LOG,UP,OS,LOG2 new
```

#### DD2 · Every played ad counted once, within seconds

**Problem:** writing the counter inside the beacon request loses impressions when the store blips, and a retried beacon counts twice; increments are not idempotent

**Changed:** beacons are appended to a durable log partitioned by viewer_id; one updater owns each partition, so each viewer's record has one writer, which applies an impression only if its id is new

- **Beacon:** the ad server signs a token per ad slot with impression_id, viewer_id, the four keys, local_day and its region; the player sends it when the ad starts, keeps it in a local queue and retries with backoff until a 2xx, for up to 24 h. Collectors check the signature and drop tokens older than 24 h, so nobody can forge impressions to inflate or reset someone's counts
- **Durable before ack:** a collector answers 204 only after the log has the event on 3 replicas; if the log is unreachable the collector returns an error and the player retries later
- **Single writer:** partitions are by viewer_id with the same hash as the store's shards (each shard owns whole partitions), so all of a viewer's impressions go to one updater in order. It reads the record, skips impression_ids it has seen, adds the counts, stores the new id list, and writes the record back in one write; no locks, because nothing else writes that record (the ad server only reads). The write is a compare-and-set on the record's version, so a stale owner still running after its partition moved fails and can't overwrite newer counts
- **Dedup:** the record keeps the impression_ids of the last 48 h, longer than the 24 h retry limit, so a late retry or a replay after a crash is a no-op
- **Offsets:** the updater commits its log offset after the record writes of a micro-batch (every 200 ms); after a crash the new owner replays from the last offset and dedup absorbs the repeats
- **Freshness:** beacon to counter is \~1 s typical, < 5 s at p99; a viewer's next ad break is \~10 min later, and ads inside the same break are covered by the ad server's in-memory picks (DD1)
- **Regions:** each region's events are mirrored into the other region's log on the same viewer_id partition, so that partition's one updater applies both regions' impressions and each region keeps a full counter store; dedup makes the two copies converge. Each region's billing and reporting take only events whose token that region signed (the token names it), from its own and mirrored events, deduped by impression_id, so a beacon retried into both regions is billed once

**Size:** 67k events/s × \~300 B ≈ 20 MB/s into the log at peak; 3 days of retention ≈ 1.44B × 3 × 300 B ≈ 1.3 TB, × 3 replicas ≈ 3.9 TB. 64 partitions → \~1k events/s each at peak. Updaters: up to 67k read-modify-writes/s ≈ 134k store operations/s across \~10 nodes, \~13k per node. Dedup ids: 36/day × 2 days × 8 B ≈ 600 B for viewers active in the last 2 days, \~50M × 600 B ≈ 30 GB more in the store

**When things fail:** an updater dies → its partitions move to another updater, which replays from the last commit; dedup makes it safe. A shard's primary dies → the replica may lack writes whose offsets were already committed, so the updaters of its partitions rewind \~1 min and replay; the ids live in the same record as the counts, so dedup skips what the replica already has. A store shard is down → only its own partitions pause (partitions map to shards), their updates wait in the log (3 days of room) and apply when it is back; other partitions keep flowing. A record or shard is lost → rebuild from the last hourly snapshot plus replay of the log since then (dedup again). Updaters lag → counts go stale and a viewer's next break may slip past a cap; lag over 60 s alerts and we add updaters (partitions move without losing order)

**Trade-off:** I chose to count at the impression, through a log with one writer per viewer, so only ads that really played count and retries are free. Counting at decision time, written by the ad server itself, is simpler and has no lag, but it counts the 10–15% of chosen ads that never play (viewer leaves, player closes), so capped line items under-deliver; I'd switch to it when the server stitches ads into the stream, where a chosen ad almost always plays.

**In the interview:** "The player retries a signed beacon until we've written it to a replicated log partitioned by viewer, one updater per partition owns each viewer's record and skips impression ids it has already applied, so every played ad counts exactly once within a few seconds."

### Step 3 · DD3 The check in the request path: ad order snapshot in memory, one parallel read

```mermaid
flowchart LR
  ADV[Advertiser UI] --> DB[(SQL DB: advertiser, campaign, line item, creative, cap rules)]:::new
  DB -- "changes every 60 s" --> SB[Snapshot builder: flatten caps per line item]:::new
  SB -- "versioned snapshot" --> OS[(Object store)]:::new
  OS --> AS[Ad server: order snapshot in memory]:::new
  PL[Player] -- "ad break" --> AS
  AS -- "one read, started at request start, 10 ms timeout" --> CS[(Counter store)]
  AS -- "ads + signed beacon tokens" --> PL
  classDef new stroke:#f60,stroke-width:3px
  class DB,SB,OS,AS new
```

#### DD3 · A cap check that fits in 10 ms and never stalls the ad break

**Problem:** walking line item → campaign → advertiser → category and loading their caps from the SQL DB on every request is slow, and a slow counter read can delay the break past its slot

**Changed:** the ad order tree is the source of truth in the SQL DB, but the ad server works from an in-memory snapshot in which every line item carries its four keys and the flattened list of cap rules from itself and all its parents; the one counter read starts at request start, in parallel with targeting, with a hard timeout

- **Ad order model:** advertiser (category_id) → campaign (dates, budget) → line item (targeting, price, flight, status) → creatives. Caps live in cap_rule rows that point at any level; a category cap applies across every advertiser in that category
- **Flatten:** the snapshot builder reads changed rows every 60 s and, for each active line item, writes {four keys, rules: [(key, max, window)]}; a line item under a campaign capped at 10 per 14 days and its own 3 per day carries both rules. Ad servers load the new version and swap it in atomically, so a request sees one consistent version; a new cap is live within \~1 min and uses counts already there, because counts are kept per key, not per rule
- **Parallel read:** viewer_id is known at request start, so the read of the viewer record (\~1 ms typical, \~5 ms p99 in-region) runs while targeting picks the \~200 candidates (\~20 ms); by the time candidates are ready, the counts usually are too
- **Evaluate:** for each candidate, sum the needed buckets and compare with each rule: \~200 candidates × \~4 rules = \~800 checks in memory, well under 1 ms
- **Timeout:** if the read hasn't answered in 10 ms, the ad server fills the break from line items with no caps and house ads only; it never waits, and it never shows a capped ad without counts. The share of such requests is a key alarm
- **Bad viewer ids:** a client sending ad requests in a loop for one viewer hits a per-viewer request limit at the edge, so one hot record can't overload a shard

**Size:** snapshot: 100k active line items × \~1 KB (keys, rules, targeting) ≈ 100 MB in each ad server's memory, rebuilt from changes every 60 s. Counter reads: \~17k/s at peak, one \~2.6 KB record each (2 KB of counts + 0.6 KB of dedup ids, ≈ 44 MB/s), small next to the updaters' \~134k operations/s. Check time: \~20 ms of targeting hides the \~1–5 ms read; evaluation < 1 ms; p99 of the cap check ≤ 10 ms by the timeout

**When things fail:** the SQL DB is down → advertisers can't edit, but ad servers keep serving from the last snapshot; a bad snapshot (too few line items, failed checks) → the builder refuses to publish and servers keep the previous version; a counter shard is slow → only requests for its viewers fall back to uncapped ads, the rest are unaffected

**Trade-off:** I chose to read raw counts and evaluate rules in the ad server, because a changed cap applies at once with no recomputation and the record stays one small read. The alternative is for updaters to keep a per-viewer "capped-out" list, which makes the check a set lookup, but every cap change or local midnight would have to recompute it for millions of viewers; I'd switch only if records grew to tens of KB per viewer.

**In the interview:** "The ad server keeps the advertiser, campaign, line item tree in memory with each line item's caps from all its parents flattened onto it, starts the single counter read in parallel with targeting, checks every candidate in memory, and on a 10 ms timeout serves only uncapped ads."
