# Vector Database · system design, step by step

**Company tags:** `OpenAI`

Whiteboard (Claude artifact): https://claude.ai/artifact/E9Z4oK1fCTZqdtST22zJ2Y · PDF: [ai-vector-database.pdf](ai-vector-database.pdf)

> Part 2 · Design: IVF-PQ segments on sharded index nodes, a Kafka write log, small mutable segments for freshness, filter bitmaps

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; no interviewer list was given):

1. Tenants upsert and delete vectors (id, a 768–1536-dim embedding, metadata) in their collections
2. Tenants query the top-k nearest vectors (cosine, dot or L2) with optional metadata filters (=, IN, range, AND / OR)
3. A tenant only ever reads its own collections

Below the line: keyword / hybrid search, computing embeddings, cross-region replication, billing

### Non-functional requirements

- **Latency:** query p99 < 50 ms (top 10, with a filter); upsert acknowledged < 100 ms p99
- **Freshness:** an upsert or delete shows in queries within \~2 s
- **Quality:** recall@10 ≥ 0.95 against exact search
- **Durability and availability:** no acknowledged write is lost; queries 99.9%+
- **Isolation:** one tenant's load can't push others past their latency target
- **Scale (assumed):** 1–10B vectors, \~1024 dims average, float32 → 4 KB each, \~40 TB raw at 10B; \~100k tenants (most < 1M vectors, the largest \~1B); \~20k queries/s and \~50k upserts/s at peak

### API

**Core**

- PUT /collections/{c}/vectors {vectors: [{id, values[], metadata}]} → {offsets: {shard: offset}} (upsert, ≤ 1,000 per batch)
- POST /collections/{c}/delete {ids[] | filter} → {offsets} (filter on indexed fields; each shard resolves it, DD4)
- POST /collections/{c}/query {vector, top_k, filter?, min_offsets?} → {results: [{id, score, metadata}], partial}

**Below the line**

- POST /collections {dims, metric, indexed_fields} · GET /collections/{c}/stats

Auth: API key → tenant_id; every collection belongs to one tenant

### Entities

**Core**

- **tenant** (Metadata DB, Postgres): tenant_id PK, api_key hash, quotas (queries/s, writes/s, vectors)
- **collection** (Metadata DB): collection_id PK, tenant_id, dims, metric, indexed metadata fields, nprobe, rerank_depth, recall_checked_at (DD1)
- **vector** (inside segments): (collection_id, id) key, id unique per collection, values (768–1536 floats), metadata (indexed fields as columns), seq (log epoch, offset; a move to a new log raises the epoch, DD4)

**Used by the deep dives**

- **shard** (DD2, Metadata DB): shard_id → Kafka partition + log epoch, replica nodes, seal leader (lease); collection → shard(s); during a move (DD4) also new_shards, writes_paused
- **segment** (DD3, S3): IVF centroids, PQ codebook and codes, full vectors, metadata columns + bitmaps, sorted (collection_id, id) → row map; one (dims, metric) per segment; per-shard **manifest**: live segments, delete bitmaps, log position (epoch, offset)

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · write:** client → Vector API (checks the API key in the Metadata DB) → Index node, which appends the upsert or delete to a local write-ahead log and inserts the vector into an in-memory HNSW graph (deletes are marked)

**Core 2 · query:** the Index node searches HNSW for the nearest \~100, drops those failing the metadata filter, returns the top k

**Core 3 · isolation:** every vector is stored under (tenant, collection); the API only searches collections of the key's tenant

**Why start here:** the shortest path that covers all three; make it clear first, then fix problems one at a time

**Problems:**

1. 10B × 4 KB ≈ 40 TB of floats, plus the graph: far too much RAM
2. One machine: no room, no failover, limited queries/s
3. HNSW slows down under constant inserts and deletes; rebuilding it takes hours, so new vectors wait
4. A selective filter leaves fewer than k results; a big tenant slows everyone

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 ANN index: IVF-PQ in RAM, full vectors on SSD

![Step 1 · DD1 ANN index: IVF-PQ in RAM, full vectors on SSD](diagrams/step-1.png)

#### DD1 · Fit 10B vectors in memory, keep recall

**Problem:** 10B × 1024 dims × 4 B ≈ 40 TB; HNSW in RAM needs all of it plus \~1.3 TB of graph links per copy; p99 < 50 ms at recall@10 ≥ 0.95

**Options:** HNSW in RAM (best recall and latency, most memory); DiskANN (graph on SSD, harder to update); IVF-PQ (chosen): compressed codes in RAM, full vectors on SSD

**Changed:** the Index node stores vectors as IVF-PQ

- IVF: k-means on a sample gives \~16k centroids per 50M vectors; each vector joins the list of its nearest centroid
- PQ: each vector is cut into dims/8 pieces of 8 dims, each coded as 1 byte → 128 B at 1024 dims (32× smaller)
- Query: find the nearest \~64 centroids with a small HNSW over them (< 1 ms; comparing all 16k would read 67 MB), scan their lists (\~200k codes, 26 MB) with lookup tables (\~5 ms on one core), keep the best \~200
- Re-rank those 200 with full vectors read from local NVMe (200 × 4 KB in parallel ≈ 1–2 ms), return the top k
- Weekly, per collection, one API instance (the one whose conditional update moves recall_checked_at forward a week) coordinates a check: it sends \~1k of the collection's own vectors as one batched query (one pass over the data), each excluding itself, to one replica of every shard; each replica scans its own full vectors on local NVMe at low priority and returns its exact top 10, merged like any search: recall@10 < 0.95 → raise nprobe / rerank_depth; > 0.98 with p99 headroom → lower them. Both live on the collection row; the API sends them with each query

**Size:** 10B × (128 B code + 8 B id) ≈ 1.4 TB RAM per copy (vs \~41 TB for HNSW); 40 TB of full vectors on NVMe; the weekly recall check reads each shard's full vectors once, 50M × 4 KB = 200 GB, \~7 min at 500 MB/s

**When things fail:** recall drifts as new data moves away from the centroids → retrain at compaction (DD3); slow SSD → re-rank fewer, slightly lower recall

**Trade-off:** I chose IVF-PQ with SSD re-ranking because it needs \~30× less RAM, scan cost is predictable and segments are easy to rebuild. HNSW in RAM also works and is better for small collections (< \~50M vectors) or p99 < 10 ms; I'd offer it if a tier needed that.

**In the interview:** "40 TB of float vectors won't fit in RAM, so I store each shard as IVF-PQ. K-means gives about 16k centroids per 50M vectors, and product quantization cuts each 1024-dim vector to 128 bytes, 32 times smaller. A query finds the nearest 64 centroids through a small graph over them, scans their lists with lookup tables, keeps the best 200, and re-ranks those with full vectors from local NVMe. I chose this over HNSW in RAM because it needs about 30 times less memory and segments are easy to rebuild; HNSW is better for collections under about 50M or a p99 under 10 ms. Recall drifts as new data moves away from the centroids, so compaction retrains them, and a weekly check sends 1k of the collection's own vectors to one replica per shard for an exact scan of its local disk, then tunes lists probed and re-rank depth. A slow SSD means re-ranking fewer. Here I'd do the math: 10B times 136 bytes of code and id is about 1.4 TB of RAM per copy, versus about 41 TB for HNSW."

### Step 2 · DD2 Scale: shards, scatter-gather, replicas from a log

![Step 2 · DD2 Scale: shards, scatter-gather, replicas from a log](diagrams/step-2.png)

#### DD2 · Spread the index over many machines

**Problem:** 1.4 TB of codes and 40 TB of vectors need many machines; \~20k queries/s; losing a node must lose no data and stop no queries

**Added:** Write log (Kafka); the Vector API becomes a Router; the Metadata DB holds the shard map

- Shards hold ≤ \~50M vectors: small collections with the same (dims, metric) share a shard by placement only; bigger ones are split over several by hash(id)
- Writes: the Router appends each upsert or delete to the shard's Kafka partition (acks=all, min.insync.replicas=2) and returns {shard: offset}; 3 replicas in 3 zones consume it, so they apply the same writes in the same order
- Query: the Router finds the collection's shards (map cached from Postgres for \~5 s), sends to one replica of each, each returns its top k, the Router merges them
- Tail latency: no answer by \~15 ms (p95) → send the same request to another replica; past the deadline, return partial results, flagged

**Size:** 10B / 50M = 200 shards; a node with 256 GB RAM + 8 TB NVMe holds \~20 (\~140 GB codes, \~4 TB vectors) → \~10 nodes per copy, \~30 with 3 replicas. CPU: assume most queries hit 1 shard (most tenants < 1M vectors), so 20k/s × \~5 ms (DD1) ≈ 100 cores across 30 nodes; a query on a 1B-vector collection hits 20 shards (\~100 core-ms), which is why the largest tenants get dedicated nodes (DD4). Kafka keeps 6 h: a replay starts at the manifest's offset, at most \~10 min old (DD3), so 6 h covers a stalled sealer for hours; 50k upserts/s × 4 KB × 21,600 s ≈ 4.3 TB per copy, \~13 TB at replication factor 3

**When things fail:** replica down → health checks drop it, the Router uses the others; its replacement loads segments (DD3) and replays the log from the manifest's offset; Kafka keeps 6 h, and an alert fires if a shard's last seal is over 1 h old

**Trade-off:** I chose a Kafka partition per shard because replicas stay identical without our own replication protocol and the offset gives read-your-writes. Primary-backup replication inside the Index nodes also works and avoids Kafka, better at small scale; I'd switch if running Kafka cost more than it saved.

**In the interview:** "I split the index into shards of at most 50M vectors: small collections share a shard, big ones are split by hash of id. The Router appends every upsert and delete to that shard's Kafka partition and returns the offset, and 3 replicas in 3 zones consume it, so they apply the same writes in the same order. I chose a Kafka partition per shard because replicas stay identical without our own replication protocol, and the offset gives read-your-writes; primary-backup inside the index nodes avoids Kafka and is better at small scale. A query goes to one replica per shard and the Router merges the top k; no answer by about 15 ms sends a hedge to another replica, and past the deadline I return flagged partial results. A dead replica's replacement loads segments and replays the log from the manifest offset. Here I'd do the math: 10B over 50M is 200 shards; a 256 GB node holds about 20, so 10 nodes per copy, 30 with 3 replicas."

### Step 3 · DD3 Fresh writes and deletes: segments, tombstones

![Step 3 · DD3 Fresh writes and deletes: segments, tombstones](diagrams/step-3.png)

#### DD3 · New vectors in seconds, deletes that stay deleted

**Problem:** new vectors must be searchable in seconds, but IVF-PQ needs trained centroids; deletes and overwrites must stop showing within \~2 s and never come back

**Changed:** each shard = a small mutable segment + immutable IVF-PQ segments in S3; tombstones; compaction

- Each replica inserts consumed writes into a mutable segment, a small in-memory HNSW searched alongside the sealed ones: visible \~1 s after the write
- Every \~10 min one replica (lease in the Metadata DB) seals it into IVF-PQ in S3 and writes a manifest (segments + log offset) with a conditional put over the version it started from, so a sealer that lost its lease can't replace a newer one; the others download it
- Delete = a tombstone in the log carrying (collection_id, id), so a shared shard never hits another collection's row; replicas find it in each segment's sorted (collection_id, id) → row map and set its delete bit. Upsert = tombstone + insert
- The lease holder also compacts: merges small segments, rewrites any > \~20% deleted, retrains centroids, then, if the files it replaces are still in the latest manifest, swaps the new ones in with the same conditional put, keeping segments and deletes added meanwhile
- On a manifest swap, replicas drop mutable-segment rows with seq ≤ its offset and re-apply tombstones with seq > it: no deleted row returns
- Read-your-writes: a query with min_offsets waits until each shard has applied its offset

**Size:** 50k writes/s / 200 shards = 250/s per shard; 10 min ≈ 150k vectors ≈ 0.6 GB per shard, \~12 GB per node

**When things fail:** sealer dies mid-build → the lease moves, the seal is redone from the log; replica restart → load segments, replay from the manifest's offset

**Trade-off:** I chose a small mutable HNSW plus immutable IVF-PQ segments because writes stay cheap, sealed segments never change and recovery is a download. Updating one HNSW in place also works and is better for small collections with few deletes; I'd use it if seals and compactions cost too much CPU.

**In the interview:** "IVF-PQ needs trained centroids, so new writes can't go into it directly. Each replica inserts consumed writes into a small in-memory HNSW, searched next to the sealed segments, so a write is visible in about a second. Every 10 minutes one replica holding a lease seals it into IVF-PQ in S3 and writes a manifest with the log offset, unless a newer one exists. A delete is a tombstone keyed by collection and id that sets a delete bit through each segment's id to row map. On a manifest swap, replicas drop mutable rows at or below its offset and re-apply newer tombstones, so no deleted row comes back. I chose this over one HNSW updated in place because sealed segments never change; in place is better for small collections with few deletes. If the sealer dies mid-build, the lease moves and the seal is redone from the log. Here I'd do the math: 50k writes a second over 200 shards is 250 per shard, so 10 minutes is about 0.6 GB per shard."

### Step 4 · DD4 Filtered search and multi-tenancy

![Step 4 · DD4 Filtered search and multi-tenancy](diagrams/step-4.png)

#### DD4 · Filters that still return k, tenants isolated

**Problem:** a filter like lang = 'de' AND year ≥ 2024 may keep 0.1% of a shard: post-filtering the top 200 returns nothing; one tenant slows its neighbors

**Changed:** metadata bitmaps per segment, filtering during the scan, tenant partitions, quotas in the Router

- Each segment keeps an inverted index on indexed fields (value → roaring bitmap of rows); a range is the OR of the bitmaps of the values in it, with high-cardinality numbers bucketed (e.g. by day) and the edge buckets checked per row; a filter becomes one bitmap, ANDed with the delete bitmap
- Pre-filter in the scan: IVF skips codes whose bit is 0 and probes more lists until it has \~200 candidates
- Very selective (< \~1%) → skip IVF, scan the matching PQ codes, then re-rank; in the mutable HNSW, brute-force the matching rows (< \~1.5k at < 1%): k results whenever k exist
- Shared shards: the Router checks that the collection belongs to the API key's tenant (else 404), then adds collection_id = X to every shard request; past \~5M vectors a collection gets its own segments; past 50M it moves to its own shards. The old shard's lease holder (DD3) runs the move; if it dies, the next holder continues from the shard map. The new replicas load its rows from the shared segments and tail the old partition (its writes only) until caught up. Then the shard map marks its writes paused (Routers answer 503, retry). After one cache TTL plus the write timeout (\~6 s) every Router has seen that and no append is in flight, so once the new shards reach the old partition's last offset and have sealed everything up to it, the map flips to them. Their own log has a higher epoch, so every row and tombstone from the old log counts as older than any new write, and after the flip a replica whose manifest still has the old epoch replays the new log from its start. Another TTL later a filter tombstone removes it from the old shard
- Delete by filter: the Router logs one tombstone (filter AND collection_id = X) per shard; replicas delete matching rows with seq < its offset (bitmaps + mutable rows); re-applied on manifest swap like id tombstones
- Per-tenant query and write quotas in the Router (429 when exceeded); the largest tenants get dedicated nodes

**Size:** a 50M-row bitmap is ≤ \~6.3 MB; exact scan of 500k codes = 64 MB ≈ 12 ms on one core (\~5 GB/s)

**When things fail:** filter on a non-indexed field → rejected (declare fields at collection creation); tenant over quota → 429, others unaffected

**Trade-off:** I chose bitmaps applied during the scan with an exact fallback because results always reach k and no separate index is needed. Post-filtering with over-fetch also works and is better when filters keep most rows; I'd switch if nearly all filters matched > 50% of rows.

**In the interview:** "A filter like lang equals de and year at least 2024 may keep 0.1 percent of a shard, so post-filtering the top 200 returns nothing. Each segment keeps an inverted index from value to roaring bitmap; the filter becomes one bitmap, ANDed with the delete bitmap, and the IVF scan skips rows whose bit is 0 and probes more lists until it has 200 candidates. Under about 1 percent I skip IVF, scan the matching codes exactly and re-rank, so I return k whenever k exist. Post-filtering with over-fetch is better only if nearly all filters match over half the rows. For tenants, the Router checks the collection belongs to the key's tenant, then adds the collection filter; past 5M vectors a collection gets its own segments, past 50M its own shards. Per-tenant quotas return 429, and the largest tenants get dedicated nodes. Here I'd do the math: a 50M-row bitmap is about 6 MB, and an exact scan of 500k codes is 64 MB, about 12 ms on one core."
