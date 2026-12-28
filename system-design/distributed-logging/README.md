# Distributed Logging System · system design, step by step

**Company tags:** `Amazon` `Google` `DoorDash` `Goldman Sachs`

PDF: [distributed-logging.pdf](distributed-logging.pdf)

> Part 2 · Design: an agent on every host buffers on disk and ships batches through Kafka; ingesters build compressed chunks per label stream, with a bloom filter of their words, and write them to S3 every 15 minutes; only labels are indexed, so a search finds the chunks by labels and time and scans them in parallel; S3 lifecycle rules move old blocks to Glacier; every layer has per-tenant limits

Kafka in front of storage, per-tenant limits and blocks in S3 work as in [Metrics Monitoring](../metrics-monitoring/README.md). This design focuses on what differs: a log line is free text, not a number, so the hard part is keyword search over petabytes without paying to index every word.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. Services on many hosts emit logs; an agent collects and ships them, and no line is lost during a short backend outage
2. Engineers search logs by service, time range, level, fields and keyword, newest first, and new lines are searchable within seconds
3. Logs are kept 1 year in total: searchable for 30 days, then archived and searchable on request (hours)

Below the line: alerting on log patterns (a consumer of the same Kafka, as in [Metrics Monitoring](../metrics-monitoring/README.md)), live tail, log-to-metrics, PII redaction, traces

### Non-functional requirements

- **Fresh:** a line is searchable ≤ 10 s after it is written, at p99
- **Fast search:** a 1-hour search on one service returns in a few seconds; longer ranges may take longer but show progress
- **Durable:** a line acknowledged by the backend is never lost, except lines refused by a documented tenant limit (counted in a metric the tenant sees); lines still on a host survive a backend outage of a day or more
- **Cheap at PB scale:** storage cost dominates, so most bytes sit compressed in object storage
- **Fair:** one tenant's spike, label explosion or huge query must not slow anyone else
- **Scale (assumed):** 200k hosts × 25 lines/s = 5M lines/s average, 10M/s peak; × 500 B = 2.5 GB/s raw (5 GB/s peak) → \~216 TB raw/day (432B lines); compressed \~10× → \~22 TB/day, \~650 TB for 30 days, \~7.2 PB for the next 335 days; 500 tenants (teams), \~2k services; \~20 searches/s at peak

### API

**Core**

- POST /v1/logs (zstd batch) [{labels {service, env, region, level}, ts, line, host, line_id}] → 202 once Kafka has it; 429 + Retry-After when over the tenant's limit
- GET /v1/search?q={service="checkout", level="error"} \|= "timeout" \| json \| status >= 500 &start=&end=&limit=1000&cursor=&confirm= → lines [{ts, labels, line}], partial flag, bytes scanned; or only the estimated bytes when it needs confirming (DD4)
- POST /v1/archive-searches {q, start, end, confirm?} → block count and cost, or job_id once confirmed · GET /v1/archive-searches/{id} → status, results link

**Below the line**

- live tail (WebSocket) · alert rules on patterns · PUT /v1/tenants/{id}/limits (admin)

Auth: an API key per tenant for agents; user session for search

### Entities

**Core**

- **log line**: ts, labels, text, line_id = (host, file_id, byte offset), set by the agent; file_id is a random id the agent gives each file when it first sees it
- **stream** (Index DB): stream_id = hash(tenant + sorted labels); labels come from a short fixed list (service, env, region, level)
- **chunk** (S3): one stream's lines for ≤ 15 min, compressed, with a bloom filter of its words
- **chunk ref** (Index DB): (tenant, stream_id, day) + sort key min_ts#block_key → max_ts (two chunks of one stream can start at the same time, so the block key keeps both), byte ranges of chunk and bloom

**Used by the deep dives**

- **block** (DD2, S3): one ingester's chunks for one 15-min window and one retention class, one object
- **archive job** (DD3, Index DB): job_id → tenant, query, range, block list (a file in S3), blocks done (advanced only once their matches are in S3), status, lease_until, results link
- **rates** (DD4, Index DB): gateway → offered rate per tenant; hot stream → rate per shard, N, largest N of the last 15 min
- **tenant limits** (DD4, Index DB): tenant → bytes/s, lines/s, max streams, retention class, query share

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · collect:** services write log files; an agent on each host tails them and posts batches to the Ingest service, which parses them and writes every line into Elasticsearch

**Core 2 · search:** the UI sends a query to the Query service, which runs it on Elasticsearch: a full-text index finds any word fast

**Core 3 · retain:** indices older than 30 days are snapshotted to S3 and deleted; a snapshot is restored on request

**Why start here:** the shortest path that covers all three; make it clear first, then fix problems one at a time

**Problems:**

1. When Elasticsearch is slow or a burst arrives, the Ingest service and the agents drop lines; 200k agents retrying at once make it worse
2. Indexing every word of 5M lines/s costs about as much disk as the logs themselves, on SSD, plus a replica: 30 days is \~13 PB of SSD
3. A year of data, \~7 PB, needs a cheap tier, per-team retention, and a way to search it without restoring whole indices by hand
4. 500 teams share everything: one bad deploy logging 50×, a user_id label or a 30-day regex slows search for everyone

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Collection and ingest: agent buffer, Kafka

![Step 1 · DD1 Collection and ingest: agent buffer, Kafka](diagrams/step-1.png)

#### DD1 · Never lose a line, never block the app

**Problem:** the storage layer is sometimes slow or down, and bursts come after deploys or outages; lines must not be lost, the app must never wait on logging, and 200k agents must not stampede the backend

**Added:** Kafka between the Ingest gateway and storage; a disk buffer and backoff in the agent; an Indexer that consumes Kafka

- **Agent:** tails files and follows rotation by inode; joins multi-line stack traces; parses ts and level; adds labels from host metadata; sets line_id = (host, file_id, byte offset), with file_id a random id kept in its checkpoint, because inodes are reused after rotation deletes a file; sends a zstd batch every 1 s or 1 MB, and advances its checkpoint only after a 202
- **Never block the app:** the app only writes a file; the agent copies unsent lines into a local disk buffer capped at 2 GB, so rotation can't delete them. Full → drop DEBUG first, then the oldest, and count the dropped lines in a metric it sends first. CPU and memory are capped by a cgroup
- **Backpressure:** the gateway answers 429 with Retry-After when the tenant is over its limit (DD4) or Kafka is slow; agents back off exponentially with jitter, so a recovery doesn't become a stampede
- **Gateway:** checks the API key and batch size; a ts more than 10 min ahead or 7 days old is replaced by the receive time; produces with acks=all, min in-sync replicas 2, idempotent producer; answers 202 only after Kafka acks
- **Indexer:** bulk-indexes with document id = line_id, so a replayed line overwrites itself, and commits Kafka offsets only after the bulk call succeeds

**Size:** 5 GB/s raw at peak, \~5× smaller compressed in Kafka → 1 GB/s; \~300 partitions at \~3.3 MB/s each; 24 h at 0.5 GB/s average = 43 TB, \~130 TB with RF 3; \~50 gateways at \~100 MB/s raw each; one host makes 25 × 500 B = 12.5 KB/s, so 2 GB buffers \~44 h

**When things fail:**

- Storage slow or down → lines wait in Kafka up to 24 h; search lags, nothing is lost
- Kafka or the gateways down → agents buffer on disk for \~44 h and retry
- A 202 is lost → the agent resends the same line_ids; the duplicate is removed (here by document id, in DD2 when results merge)
- A host dies → only lines not yet sent are lost, normally \~1 s

**Trade-off:** I chose Kafka because it absorbs bursts, replays after any consumer crash, and lets later consumers (alerting, archive) read the same data. Agents writing straight to replicated ingesters (classic Loki) is simpler with one less system to run; I'd skip Kafka below \~100 MB/s, where a burst fits in ingester memory.

**In the interview:** "The agent tails files and gives each line an id: host, a random id per file, and byte offset. It ships a compressed batch every second and moves its checkpoint only after a 202. The app never waits: unsent lines go to a 2 GB disk buffer, and if that fills, DEBUG lines go first and the drops are counted. The gateway answers 202 only after Kafka has the batch on two in-sync replicas, and 429 when a tenant is over its limit or Kafka is slow, so agents back off with jitter. I chose Kafka over writing straight to ingesters because it absorbs bursts and holds lines 24 hours if storage fails; under 100 MB a second I'd skip it. If Kafka is down, lines wait on the hosts. A lost 202 means a resend with the same line ids, so duplicates can be dropped. Here I'd do the math: 200k hosts at 25 lines of 500 bytes is 2.5 GB a second, 5 at peak, about 1 GB a second compressed in Kafka, and 12.5 KB a second per host means 2 GB buffers about 44 hours."

### Step 2 · DD2 Indexing: labels only, scan chunks with blooms

![Step 2 · DD2 Indexing: labels only, scan chunks with blooms](diagrams/step-2.png)

#### DD2 · Search in seconds without indexing every word

**Problem:** a full inverted index is about the size of the raw logs: 30 days × 216 TB = 6.5 PB, \~13 PB of SSD with a replica, and most of those bytes are never searched

**Changed:** Elasticsearch and the Indexer are replaced by Ingesters that build compressed chunks per stream, a block store in S3, and an Index DB that holds only labels and chunk refs; the Query service scans chunks

- **Streams:** a few labels with few values (tenant, service, env, region, level) define a stream, \~120k in all. Host, trace_id and user_id stay in the line: as labels they would make millions of tiny streams
- **Partitioning:** the gateway keys Kafka by hash(tenant, stream), so one ingester gets all of a stream's lines and builds large chunks; a search reads few of them (DD4 splits hot streams)
- **Ingester:** appends each line to its stream's open chunk in memory (and writes a new stream's row when it first sees it), compresses \~10×, and adds the line's words to the chunk's bloom filter. Every 15 min it cuts all its chunks and writes them, with their blooms, as one S3 object (a block); then it writes the chunk refs; then it commits its Kafka offsets. A late line just widens its chunk's min_ts; the chunk gets a ref for each day it spans
- **Search:** the Query service keeps the whole stream table in memory (120k × \~100 B ≈ 12 MB, refreshed every 5 s) and maps labels → streams → chunk refs that overlap the range, splits the work into 1-hour pieces and runs them on stateless workers, newest first, stopping at the limit (1,000 lines). For a whole-word keyword it reads the bloom first and fetches the chunk (an S3 range read) only if the word may be there; substring and regex filters scan the chunks; then it decompresses, matches, and parses JSON or logfmt for field filters (schema on read). Lines newer than the last flush come from the memory of the ingesters that own those streams' partitions (for a hot stream, every shard owner at its largest N of the last 15 min)
- **Duplicates:** results are merged by ts, and a repeated line_id (agent resend, ingester replay) is dropped

**Size:** a big service (1% of traffic) writes 25 MB/s raw → 1 hour = 90 GB raw, 9 GB in S3; at \~0.5 GB/s raw per core that is 180 core-seconds, \~2 s on 100 cores. A rare word (a trace_id): blooms are \~10% of a chunk, so it reads \~0.9 GB of blooms plus the few chunks that may match (\~1% false positives). An average chunk is 2.5 GB/s ÷ 120k streams × 900 s ≈ 19 MB raw, \~1.9 MB compressed; 120k × 96 windows ≈ 11.5M chunk refs/day, \~133 writes/s. 100 ingesters (3 partitions each) hold 15 min of 50 MB/s at peak ≈ 4.5 GB compressed each. 30 days: \~650 TB in S3 instead of \~13 PB of SSD

**When things fail:**

- An ingester dies → its partitions move to another, which replays from the last commit: ≤ 15 min, \~3 GB per partition, about a minute; meanwhile results say "partial"
- A crash after the chunk refs but before the commit → the replay writes a second copy; the duplicate line_ids are dropped at read
- A crash after the S3 write but before the refs → the block is never referenced, and lifecycle deletes it

**Trade-off:** I chose a label index plus chunk scans because it stores \~20× fewer bytes on \~4× cheaper storage, needs no indexing CPU, and most searches are one service over a short range or stop early. A full inverted index is better when most searches are rare words across all services over weeks (security investigations); I'd add one only for that slice, such as 7 days of audit logs.

**In the interview:** "I don't index words, only labels. A stream is a small label set, like tenant, service, env, region and level, about 120k streams. Host and trace_id stay in the line, or we'd get millions of tiny streams. Kafka is keyed by stream, so one ingester builds each stream's chunks: it compresses them about 10 times, keeps a bloom filter of their words, and every 15 minutes writes all of them as one block in S3, then the refs, then commits offsets. A search maps labels to chunk refs in the time range, scans hourly pieces in parallel, newest first, stopping at 1,000 lines, checking blooms first. Recent lines come from ingester memory, and duplicate line ids from resends or replays are dropped when results merge. I'd add a full index only for audit-style rare-word searches. Here I'd do the math: a big service writes 25 MB a second, so an hour is 90 GB raw, 180 core-seconds at half a GB per core, about 2 seconds on 100 cores; and 30 days is 650 TB in S3 instead of 13 PB of SSD."

### Step 3 · DD3 Tiered storage and retention: S3, then Glacier

![Step 3 · DD3 Tiered storage and retention: S3, then Glacier](diagrams/step-3.png)

#### DD3 · Thirty days hot, a year cold, at a sane cost

**Problem:** a year is \~7.2 PB beyond the hot 30 days, \~$166k/month in S3 Standard; teams want different retention; per-object storage fees punish millions of small objects; expired data must really disappear, chunks and index alike

**Changed:** ingesters write one block per retention class; S3 lifecycle rules per class prefix move blocks to Glacier and later delete them; chunk refs expire with a TTL; the Query service runs archive searches as restore jobs

- **Tiers:** ingester memory (last 15 min) → S3 Standard (hot, searchable in seconds) → S3 Glacier Flexible Retrieval (cold, hours to restore) → deleted
- **Retention classes:** e.g. 7 days hot only; 30 days hot, 1 year in total (the default); 90 days hot, 1 year in total. Each tenant has one; the ingester writes a block per class under a prefix {class}/{day}/, so one lifecycle rule per class does all moving and deleting. A class change applies to new data
- **Why blocks, not chunk objects:** 11.5M objects a day would pay a fee per lifecycle transition and Glacier's per-object overhead; 100 ingesters × 96 windows × 3 classes ≈ 29k objects a day, \~750 MB each
- **Index:** chunk refs carry a DynamoDB TTL equal to their class's full retention, so they stay to find archived blocks and then vanish for free; search ignores refs older than the class's hot window
- **Archive search:** the Query service maps the query to chunk refs and collects their distinct blocks. Once the user confirms the block count and cost, a job asks Glacier to restore them (standard: 3–5 h; the copy stays 2 days), then scans them with the same code as hot search, writes results to S3 and notifies the user. Restores are capped per tenant

**Size:** hot 30 × 21.6 TB ≈ 650 TB × \~$0.023/GB-month ≈ $15k/month; archive 335 × 21.6 TB ≈ 7.2 PB × \~$0.0036 ≈ $26k/month instead of \~$166k; index 11.5M refs × \~200 B ≈ 2.3 GB/day, \~840 GB for a year. Restores work per block, and a block holds every tenant's lines on that ingester: one service (\~60 streams on up to 60 ingesters) for one day is up to 60 × 96 ≈ 5.8k blocks ≈ 4.3 TB, \~$43 at \~$0.01/GB; one hour ≈ 240 blocks, \~$2

**When things fail:** a restore fails or its copy expires before the scan → the job re-requests only the missing blocks; the instance running a job dies → another takes the job row when its lease expires and scans the blocks left; a ref whose block is gone (expired early, or a race at the boundary) → the scan skips it and marks the result partial

**Trade-off:** I chose S3 Standard then Glacier Flexible Retrieval with lifecycle rules because no service has to move data and the archive costs \~6× less. Glacier Deep Archive (\~$7k/month, 12–48 h restores) is better when the archive is only for compliance and almost never read; a columnar store (ClickHouse) is better if users run analytics, like group by field, over months.

**In the interview:** "There are three tiers: the last 15 minutes in ingester memory, 30 days in S3 Standard, then Glacier for the rest of the year, then gone. Tenants pick a retention class, and each ingester writes a separate block per class under a class prefix, so S3 lifecycle rules do all the moving and deleting; no service of ours copies data. I write blocks, not chunk objects: 11.5 million objects a day would pay per-object fees, 29 thousand don't. Chunk refs carry a DynamoDB TTL equal to the full retention, so they can still find archived blocks, then disappear. An archive search maps the query to blocks, restores them in 3 to 5 hours, scans them with the same code, and notifies the user; it shows the cost first. If a restored copy expires, the job re-requests just those blocks. Here I'd do the math: 22 TB a day compressed is 650 TB hot, about 15 thousand dollars a month, and 7.2 PB in Glacier, about 26 thousand instead of 166 thousand in S3 Standard."

### Step 4 · DD4 Multi-tenant fairness: limits at every layer

![Step 4 · DD4 Multi-tenant fairness: limits at every layer](diagrams/step-4.png)

#### DD4 · One team can't hurt the others

**Problem:** 500 tenants share every part. A bad deploy logging 50× fills partitions; one huge stream overloads one partition and one ingester; a user_id label makes millions of streams; a 30-day regex over every service can take all the query workers

**Changed:** the gateway rate-limits per tenant and splits hot streams; ingesters cap streams per tenant; the Query service queues work per tenant and limits scans; limits live in the Index DB

- **Ingest rate:** each tenant has bytes/s and lines/s limits (default 50 MB/s raw), cached by gateways. Each of \~50 gateways enforces a local token bucket per tenant. Agents keep connections to one gateway, so a tenant is not spread evenly: every 10 s each gateway writes one Index DB item with its per-tenant offered rates and reads the others', and sizes a tenant's bucket to limit × its share of that tenant's traffic (at least 0.1% of the limit, so a first batch isn't refused). Over → 429; the agents buffer on the tenant's own hosts (DD1), so the spike's cost stays with the tenant who caused it
- **Hot streams:** a stream above \~5 MB/s raw is split into N = ceil(rate ÷ 5 MB/s) shards: partition = hash(tenant, stream, hash(host) mod N). Every 10 s each ingester writes to the Index DB the rate of each stream over \~2.5 MB/s and of every shard of a split stream; gateways read that list every 10 s and set N = ceil(sum over the stream's shards ÷ 5 MB/s), shrinking N only once each shard is under \~2.5 MB/s, so a split stream doesn't flap back; they write N back to the list, which keeps the largest of the last 15 min for searches; if two gateways disagree for a moment, a host's lines land in two shards, which only makes extra chunks, and search already merges many chunks per stream
- **Cardinality:** labels are the fixed four (service, env, region, level); any other key in a batch's labels is moved into the line; values ≤ 128 chars, else 400. Each ingester caps a tenant's active streams at its share of the tenant's limit (e.g. 10k ÷ 100 ingesters, ×2 for uneven hashing); lines for new streams over the cap are dropped and counted in a refused-lines metric the tenant sees
- **Query fairness:** the Query service splits each query into 1-hour pieces and puts them in per-tenant queues; workers take from tenants in turn, so a tenant with 10k pieces waits behind itself; one tenant uses at most 25% of workers. Before running, it estimates bytes from the chunk refs: over 1 TB raw needs confirmation; 5-minute timeout; work stops if the client leaves

**Size:** 50 MB/s ÷ 50 gateways = 1 MB/s per gateway per tenant when evenly spread; rate sharing is 50 items of \~10 KB (500 tenants × \~20 B) every 10 s, 5 writes/s and 250 reads/s. A big service's 50 MB/s peak stream → 10 shards of 5 MB/s raw, \~1 MB/s compressed, well under a 3.3 MB/s partition. \~20 searches/s averaging \~25 GB raw scanned (most stop early, a few scan hours) ÷ 0.5 GB/s per core ≈ 1,000 worker cores, 500 GB/s of scan; a tenant's 25% is 125 GB/s, so a 1 TB query takes \~8 s

**When things fail:** a gateway dies → its agents reconnect to others, and shares are recomputed from the rates every 10 s, so limits hold; the Index DB unreachable → gateways keep the last shares; workers saturated → queue wait grows for the heaviest tenants first, and a tenant whose queue passes its cap gets 429 on new searches

**Trade-off:** I chose local token buckets per gateway, resized every 10 s from shared rates, because the hot path needs no shared store and the error lasts at most 10 s. A global counter (Redis) checked per batch is better when tenants are billed on exact limits; I'd add priority for queries from on-call incidents if fair turns delayed them.

**In the interview:** "Every shared layer gets a per-tenant limit. Each gateway enforces a tenant's bytes-per-second limit with a local token bucket, resized every 10 seconds from rates gateways share through the Index DB. I chose that over Redis counters because the hot path needs no shared store; exact billing would need them. Over it is a 429, and agents buffer on that tenant's own hosts, so a bad deploy hurts only its team. A huge stream is split by host hash into 5 MB a second shards; the count follows the ingesters' rates and shrinks only at half load, so it doesn't flap. Labels are a fixed four, other keys go into the line, and ingesters cap streams per tenant, so a user_id can't make millions; refused lines are counted for the tenant. Queries are split into hourly pieces and queued per tenant; one tenant gets at most a quarter of the workers. Here I'd do the math: a 50 MB stream becomes 10 shards; 20 searches a second averaging 25 GB is 1,000 cores at half a GB each, so a tenant's quarter scans a terabyte in about 8 seconds."
