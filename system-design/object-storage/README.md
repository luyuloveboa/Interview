# Object Storage (S3) · system design, step by step

**Company tags:** `Amazon` `JPMorgan Chase`

PDF: [object-storage.pdf](object-storage.pdf)

> Part 2 · Design: object metadata lives in key-range shards, each a Raft group, so LIST is one sorted scan and a 200 on PUT is visible to the next GET; bytes are appended into 1 GB extents, kept as 3 copies while open, then erasure-coded 8+4 across 3 AZs; multipart parts are stitched at complete without copying a byte; deletes queue their dead chunks in the same transaction, and compaction rewrites extents that are mostly dead

Raft per shard, leader leases and splits work as in [Distributed KV Store](../distributed-kv-store/README.md), but here the shards are key ranges, not hash ranges, because LIST needs keys in order. This design focuses on what differs: metadata apart from bytes, cheap durable placement of 100 PB, objects of any size up to 5 TB, and getting space back from immutable data.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. Users can create buckets; bucket names are globally unique
2. Users can PUT, GET (whole or a byte range) and DELETE objects of any size up to 5 TB
3. Users can list the objects in a bucket by prefix, 1,000 at a time, with "/" folders rolled up
4. Users can turn on versioning per bucket: overwrites and deletes keep the old versions

Below the line: access policies and ACLs, presigned URLs, lifecycle rules beyond expiry, cross-region replication, storage classes, server-side encryption keys, copy object, event notifications

### Non-functional requirements

- **Durability:** 99.999999999% (11 nines) a year per object; an acked PUT survives the loss of a whole AZ
- **Availability:** 99.99% for GET and PUT; a node or AZ down slows requests, never fails them
- **Strong consistency:** after a PUT or DELETE returns, every GET and LIST sees it (read-after-write)
- **Fast:** first byte of a small GET < 100 ms; large objects stream at the client's bandwidth
- **Scale (assumed):** 100 PB stored in \~100B objects (\~1 MB average, most far smaller); \~10k PUT/s average (\~30k peak) × \~200 KB ≈ 2 GB/s ingest (\~170 TB/day), \~6 GB/s peak; \~40k GET/s average (\~120k peak) × \~200 KB ≈ 25 GB/s at peak; \~2k LIST/s

### API

**Core**

- PUT /{bucket} → 200, or 409 if the name is taken
- PUT /{bucket}/{key} (body ≤ 5 GB, Content-MD5) → ETag, version_id
- GET /{bucket}/{key}?versionId= (Range header) → bytes, ETag
- DELETE /{bucket}/{key}?versionId= → 204 (a delete marker if versioned and no versionId)
- GET /{bucket}?prefix=&delimiter=/&max-keys=1000&continuation-token= → keys, common prefixes, next token
- PUT /{bucket}?versioning {on} → 200
- Multipart: POST /{bucket}/{key}?uploads → upload_id · PUT ?uploadId=&partNumber=N → ETag · POST ?uploadId= {[(N, ETag)]} → ETag, version_id · DELETE ?uploadId= (abort)

**Below the line**

- lifecycle · policies · list uploads and versions

Auth: every request is signed with the caller's secret key (HMAC); the API service checks the signature and the bucket policy

### Entities

**Core**

- **bucket** (Metadata DB): bucket_name PK, bucket_id, owner, versioning (off / on), expiry rule, created_at
- **object version** (Metadata DB): (bucket_id, key, version_id) PK, size, etag, data location (multipart: upload_id and part sizes), delete_marker, created_at; the newest version of a key is the current one

**Used by the deep dives**

- **extent** (DD2, Metadata store): extent_id → state (open / sealed / encoded), sealed_at, nodes or fragments, length, dead_bytes
- **upload, part** (DD3, Metadata store, the key's range): (bucket_id, key, upload_id) → state, version_id, created_at; (upload_id, part_number) → size, md5, chunks, created_at; after complete, the part rows are the object's chunk list
- **gc row** (DD4, Metadata store, same range as the version): chunk refs of a removed version or part, or the upload_id of a removed multipart version or aborted upload, waiting to be counted dead

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · buckets:** the API service inserts the bucket row only if the name is free, else 409

**Core 2 · PUT, GET, DELETE:** PUT streams the bytes to 3 data nodes, one per AZ, picked by hashing a new object id; each writes one file and fsyncs; then the object version row (with the 3 nodes) is committed and the client gets 200. The row is the commit point: data is written first and never changed, so a reader sees either the old version or the whole new one. GET reads the newest row, then the file from any copy. DELETE removes the row

**Core 3 · LIST:** SELECT key … WHERE bucket_id = ? AND key LIKE 'prefix%' AND key > token ORDER BY key LIMIT 1000, on the (bucket_id, key) index

**Core 4 · versioning:** a versioned bucket keeps old rows and a DELETE adds a delete marker; an unversioned one replaces them

**Why start here:** the simplest path that covers all four and is already strongly consistent; then fix the problems one at a time

**Problems:**

1. 100B rows (\~30 TB) and 30k writes/s at peak don't fit one database, and LIST must still read keys in order under any prefix
2. Three full copies of 100 PB is 300 PB of disk; 100B small files choke the data nodes' file systems; dead disks and flipped bits go unnoticed
3. A 5 TB object in one PUT takes \~14 h at 100 MB/s and starts over if the connection drops
4. DELETE and overwrite remove rows but leave the bytes; a crash between the write and the commit leaves bytes nobody points to

**Next:** each deep dive fixes one problem; new or changed parts get an orange outline

### Step 1 · DD1 Metadata: key-range shards, Raft per range

![Step 1 · DD1 Metadata: key-range shards, Raft per range](diagrams/step-1.png)

#### DD1 · 100B rows, strong reads, LIST at scale

**Problem:** 100B object rows (\~30 TB) and 30k writes/s at peak are too much for one database; LIST must return keys in order under any prefix, 1,000 at a time, and see a PUT that just returned

**Changed:** the Metadata DB becomes a range-sharded Metadata store: rows sorted by (bucket_id, key, version_id), cut into \~50 GB ranges, each a Raft group of 3 replicas, one per AZ; the API service caches the range map and calls each range's leader directly

- **Row order:** version_id is a timestamp the range leader assigns at commit, max(its clock, the range's last version_id + 1), so a new leader with a slow clock can't go backwards; it is stored descending, so a key's newest version sorts first and the last commit wins, even if that upload started earlier
- **Strong reads:** PUT commits on the leader (2 of 3 replicas on disk); GET and LIST read the leader under its lease (as in Distributed KV Store), so the next GET or LIST after a 200 sees it
- **LIST(prefix, delimiter, token):** seek to max(prefix, token) and scan in order; keep each key's first row unless it is a delete marker, then seek to the next key, skipping its old versions. With delimiter "/", a key with another "/" after the prefix becomes one common prefix (photos/2026/), and the scan jumps past all of it (the prefix with its last byte + 1), so a folder of 1M objects costs one seek. At a range's end it continues in the next; it stops at 1,000; the token is where the scan stopped: just after the last key, or past the last common prefix
- **Splits and hot keys:** a range over \~50 GB, or too busy, splits at a middle key, and the new half's leader moves to a quieter node. Keys that only grow (timestamps) all hit the tail range, so splits can't spread them: each range takes \~3.5k writes/s, beyond that it answers 503 Slow Down and the SDK backs off; we tell heavy writers to start keys with a short hash
- **Buckets:** a small table (millions of rows) in one Raft group, cached in the API service for at most 5 s; create inserts only if the name is free. Turning versioning on waits one cache TTL before returning 200, so no API server still treats the bucket as unversioned and removes old versions

**Size:** 100B × \~300 B ≈ 30 TB ÷ 50 GB ≈ 600 ranges, × 3 replicas = 1,800 on \~60 SSD nodes (30 each, \~1.5 TB); peak 30k writes/s ÷ 600 ≈ 50 per range and 120k GETs/s ≈ 200 per range on average; a LIST page reads \~1,000 rows ≈ 300 KB, a few ms

**When things fail:** a range leader dies → a new one is elected in 1–2 s and only that range's requests retry; a stale range map → the node answers "wrong range" and the API service refreshes it

**Trade-off:** I chose range sharding over hash sharding because LIST by prefix is a core requirement: a prefix is one sorted scan, while hashing would ask every shard and merge. Hash sharding is better when keys arrive in order and nobody lists; I'd add an automatic hash prefix per bucket if tail-range throttling became common.

**In the interview:** "Metadata and bytes are separate, and metadata is the commit point. Rows are sorted by bucket, key and version, cut into ranges of about 50 GB, and each range is a Raft group of 3, one per AZ. Reads and writes go to the range leader, so after a PUT returns, the next GET or LIST sees it. LIST seeks to the prefix and scans in order, keeps each key's newest version, skips delete markers, and with a delimiter it rolls a folder into one common prefix and jumps past it, so a folder of a million objects costs one seek. The page token is where the scan stopped. Ranges split by size or load; keys that only grow, like timestamps, all hit the tail range, so each range is capped at about 3.5k writes a second and returns Slow Down beyond that. I chose ranges over hashing because hashing would make every LIST ask every shard. Here I'd do the math: 100B rows at 300 bytes is 30 TB, about 600 ranges, so 30k writes a second is only 50 per range."

### Step 2 · DD2 Durability: extents, 3 copies, then 8+4 erasure coding

![Step 2 · DD2 Durability: extents, 3 copies, then 8+4 erasure coding](diagrams/step-2.png)

#### DD2 · 11 nines without paying for 3 copies

**Problem:** three full copies of 100 PB is 300 PB of disk; 100B small files choke data node file systems; disks die every day and bits flip silently, and we promise 11 nines

**Changed:** objects are appended into 1 GB extents, kept as 3 copies while open and erasure-coded once sealed; a new Cluster manager tracks nodes, places extents and repairs them

- **Append:** the API service appends a blob (header naming its owner: bucket_id and key, plus upload_id and part number for a part, since version_id doesn't exist until commit; the bytes; a CRC32C) to an open extent. The extent's primary node picks the offset, forwards to 2 replicas in the other AZs, and acks once all 3 have fsynced; then the version row commits with chunk = (extent_id, offset, length). Objects over 64 MB are cut into 64 MB chunks, appended to different extents in parallel
- **Seal and encode:** an extent seals at 1 GB, or when a replica fails (at the last acked offset; the writer opens a new extent). The Cluster manager then encodes it Reed-Solomon 8+4: the 8 data fragments are the extent's 128 MB pieces as they are, plus 4 parity, on 12 nodes, 4 per AZ, then deletes the 3 copies after a 1 h grace; a not-found read refreshes the cached extent map entry. Any 8 rebuild it, so it survives a whole AZ or any 4 disks
- **Read:** chunk → extent map (in the Metadata store, cached by the API service) → the data fragment holding that offset, one node read; open extents read from any copy. Every read checks the CRC. Node down or CRC bad → a data node holding another fragment of the stripe reads the same range from 8 fragments, decodes it and returns only the requested bytes, and the bad fragment is reported; the API service still sees 1× the object bytes
- **Repair:** data nodes heartbeat every 5 s; a dead disk, or a node silent for 10 min (longer than a reboot), → the Cluster manager rebuilds each lost fragment from 8 others on a new node in the same AZ, many nodes in parallel. Each node scrubs (reads and checks) all its data every 2 weeks
- **Cluster manager:** stateless workers, one leader by a lease row in the Metadata store, which also holds node health and free space (a few hundred rows); it picks nodes for new extents by free space and AZ. The extent map itself lives in the Metadata store (\~125M extents × \~200 B ≈ 25 GB)

**Size:** extents under the 50% dead threshold (DD4) keep their garbage, assume 20% of stored bytes, so 100 PB of live data is 125 PB stored; × 1.5 ≈ 190 PB raw vs 375 PB with 3 copies; 20 TB disks kept \~75% full (room for open extents, compaction copies, repair, growth) hold 15 TB each → \~12,500 vs 25,000 disks, \~520 nodes of 24 disks. Disk writes: 2 GB/s × 3 copies + 2 GB/s × 1.5 encoded = 9 GB/s, \~17 MB/s per node. Repairing a disk with 15 TB reads 8 × 15 = 120 TB; in \~4 h that's \~8 GB/s, \~16 MB/s per node. Loss needs 5 of one stripe's 12 disks dead within one 4 h window: at 1% disk failures a year that is \~2e-20 per stripe-year, far past 11 nines (1e-11), so the real risks are correlated: AZs, bad firmware, silent corruption; hence 4 per AZ, CRCs and scrubbing

**When things fail:** a data node dies mid-append → the extent seals and the write retries on a new one; the client sees only latency. A whole AZ down → sealed data decodes from the 8 fragments in the other two AZs, so a third of GETs cost 8 fragment reads (\~8 GB/s × 8 ≈ 65 GB/s extra at peak, node to node, since a data node decodes), and data nodes keep that headroom; with no spare fragment left, one more lost disk makes a stripe unreadable until the AZ returns, not lost. New extents keep 3 copies in the two healthy AZs until it's back. The Cluster manager leader dies → another worker takes the lease in seconds; reads never need it

**Trade-off:** I chose 3 copies while open, then 8+4 coding, because writes stay a fast 3-way append and the bulk of the data costs 1.5× instead of 3×. Plain 3 copies is better for a small or very hot store: no encode work, and a lost disk is rebuilt from one copy, not 8 fragments; I'd keep hot buckets replicated if degraded reads hurt their latency.

**In the interview:** "Small objects are appended into 1 GB extents instead of one file each, so data nodes handle large sequential files. An open extent has 3 copies, one per AZ, and a PUT acks once all 3 have fsynced, then the metadata commits. When an extent seals, the Cluster manager erasure-codes it 8 plus 4: the 8 data fragments are the bytes as they are, so a small GET is still one disk read, and 4 parity fragments; 4 per AZ, so any 8 rebuild it and we survive losing an AZ. CRCs on every read and a two-week scrub catch silent corruption; a dead disk is rebuilt from 8 fragments on many nodes in parallel. I chose this over plain 3 copies because at 100 PB disk is the main cost. Here I'd do the math: 100 PB live is 125 stored with garbage, at 1.5× about 190 PB; at 75% full on 20 TB disks that's 12,500 disks instead of 25,000, and losing data needs 5 of 12 disks dead within one 4-hour repair window, about 2e-20 a year, so correlated failures are the real risk."

### Step 3 · DD3 Large objects: multipart upload

![Step 3 · DD3 Large objects: multipart upload](diagrams/step-3.png)

#### DD3 · 5 TB objects, in parallel and resumable

**Problem:** a 5 TB object over one connection at \~100 MB/s takes \~14 h, a dropped connection restarts it, and a single PUT is capped at 5 GB

**Changed:** multipart upload: the API service takes parts in parallel; the Metadata store keeps an upload row and part rows in the object key's range; complete stitches the parts without copying bytes

- **Start:** POST ?uploads → upload_id and an upload row (state = open), stored in the key's range so complete is a one-range transaction
- **Parts:** PUT ?uploadId=&partNumber=N (1–10,000; 5 MB–5 GB, the last may be smaller) appends bytes into extents like any PUT (DD2), then, in one transaction on the key's range, writes the part row (size, md5, chunks) only if the upload row is still open, and returns ETag = md5; otherwise 404 NoSuchUpload and the appended bytes are orphans (DD4). Clients send many parts at once and retry only a failed one; sending part N again replaces its row, and the old chunks go to GC (DD4). A late retry after complete or abort can't touch the object's parts
- **Complete:** POST ?uploadId= with [(N, ETag)] runs one transaction on the key's range: the upload is open, every listed part exists with that ETag, all but the last are ≥ 5 MB. It writes the version row (size = sum, ETag = md5 of the part md5s + "-count", plus each part's size so a range can find its part) and sets the upload to completed with that version_id; the listed part rows stay as the object's chunk list (the version row's data location = upload_id); unlisted parts go to GC. A retried complete finds completed and returns the same version
- **Read:** GET with a Range finds the part by binary search over the part sizes (10k × 8 B = 80 KB in the row), then reads only its chunks. During the upload, GET returns the previous version, because complete is atomic
- **Abandoned:** DELETE ?uploadId=, or a daily sweep after 7 days with no new part, aborts an upload only if its row is still open, so a late abort can't delete a completed object's parts; aborted parts go to GC. Two uploads to the same key each complete into their own version; the last commit wins (DD1)

**Size:** 5 TB ÷ 10,000 parts → the biggest objects need parts ≥ 500 MB; 50 parts in flight at 100 MB/s = 5 GB/s → 5 TB in \~17 min instead of \~14 h. API service: each byte goes in once and out once, and NICs are full duplex: peak 6 GB/s PUT + 25 GB/s GET ≈ 31 GB/s each way ÷ \~3 GB/s per 25 Gb/s server ≈ 10 servers, \~15 with headroom

**When things fail:** a part fails → the client retries that part only; an API server dies mid-part → no part row was written, so the client retries and the partial bytes are orphans (DD4); complete times out → the client retries it and gets the same version

**Trade-off:** I chose client-driven parts stitched at complete because the client knows what it has sent, retries are per part, parts upload in parallel, and no byte is copied. A single resumable session that continues from an offset is simpler for browsers and one-stream clients; I'd offer it as a thin layer over multipart.

**In the interview:** "Big objects use multipart upload. Start returns an upload id and writes an upload row in the key's metadata range. Each part, up to 10,000 of them, is appended into extents like any PUT, gets a part row with its md5, and returns that as its ETag. The client sends many parts in parallel and retries only the one that failed; sending a part again replaces it. Complete is one transaction on that range: it checks every listed part and ETag, writes the version row with the part sizes, and marks the upload completed, so a retry returns the same version and a reader sees the old version or the whole new one, never half. No bytes are copied. Unlisted, replaced and abandoned parts go to garbage collection, and a sweep aborts open uploads idle for 7 days. I chose this over a single resumable stream because parts run in parallel. Here I'd do the math: 5 TB over 10,000 parts means 500 MB parts; one stream at 100 MB a second takes 14 hours, 50 parts in parallel about 17 minutes."

### Step 4 · DD4 Deletes and garbage collection

![Step 4 · DD4 Deletes and garbage collection](diagrams/step-4.png)

#### DD4 · Get space back from immutable extents, never lose live data

**Problem:** DELETE and overwrite only change metadata, so the bytes stay in extents; replaced and aborted parts and crashed PUTs leave bytes nobody points to; extents never change in place, so space comes back only by rewriting them

**Changed:** every removed version writes its chunk refs as a gc row in the same transaction; the Cluster manager counts dead bytes per extent and compacts extents that are mostly dead

- **Versioning:** in a versioned bucket PUT adds a version, DELETE adds a delete marker (GET → 404, LIST hides the key), and DELETE ?versionId= removes that version. In an unversioned bucket PUT and DELETE remove the key's older versions. Whatever removes a version, part or upload writes a gc row in the same range and transaction, so a crash can't lose track of it; removing a multipart version or aborting an upload writes one gc row naming the upload_id, not one per part
- **Counting:** a GC worker in the Cluster manager reads gc rows, adds their lengths to each extent's dead_bytes, then deletes the gc rows; an upload_id gc row is expanded in batches of parts (count each part's chunks dead, delete its part row), and the gc row goes last, so a crash just resumes the expansion; a crash in between can count twice, which only starts compaction a bit early (it re-checks every blob), and the monthly recount corrects it
- **Uploads in flight:** a large PUT or part appends chunks for minutes before its row commits, so to compaction they look like orphans. Two rules keep them safe: only extents sealed more than 24 h ago are compacted, and the range leader refuses to commit a PUT or part whose first append is over 12 h old (the client retries). So by the time an extent can be compacted, each of its blobs either has its row or never will; the 12 h gap covers clock skew
- **Compaction:** an extent sealed over 24 h ago and ≥ 50% dead is read blob by blob; each blob's header names its owner (key, or upload and part), and it's kept only if one of that key's version rows, or that part row, still points at this (extent, offset). Live blobs are appended to a new extent, then each owner row is moved to the new spot only if it still points at the old one; a lost race (just deleted) leaves the copy dead. The old extent is deleted after a 1 h grace, so a GET that read metadata just before still finds its bytes
- **Orphans:** a crash after the append but before the commit leaves a blob no row points to; it's never counted dead, but the same "still referenced?" check drops it whenever its extent is compacted, and a monthly pass recounts each extent's live bytes from the metadata so orphan-heavy extents get compacted too
- **Expiry:** a daily scan per bucket with a rule (expire after N days, old versions after N days) deletes through the same path

**Size:** assume \~30% of written bytes are later deleted or overwritten: 2 GB/s × 30% ≈ 0.6 GB/s to reclaim; at ≥ 50% dead, compaction copies at most one live byte per byte freed, so ≤ 0.6 GB/s, \~1.2 MB/s per node. It reads \~1.2 extents/s; each holds \~5k blobs (1 GB ÷ 200 KB), so \~6k "still referenced?" reads/s, \~5% of peak GET load. Waiting 24 h holds back about a day of garbage: 0.6 GB/s × 86,400 s ≈ 50 TB, 0.05% of the store

**When things fail:** the GC worker is down → dead bytes wait and disks fill a bit faster; nothing is lost and an alert fires on the gc backlog. Compaction crashes midway → the old extent is still referenced and intact; it reruns, and the half-written copies are dead bytes for a later pass

**Trade-off:** I chose a gc row in the delete's own transaction plus a "still referenced?" check at compaction because a delete stays one metadata write, and with the 24 h wait compaction can never drop live data. Reference counts per chunk are better when chunks are shared (dedup, copy without copying bytes); I'd add them if we deduplicated data.

**In the interview:** "Data is immutable, so DELETE and overwrite only change metadata; a versioned bucket gets a delete marker and keeps old versions. Whatever removes a version or part writes a gc row in the same transaction, so a crash can't lose track of it. A GC worker turns gc rows into per-extent dead bytes. When an extent is half dead, compaction reads it blob by blob; each blob's header names its key, or its upload and part, and it's copied only if a row there still points here. The row moves only if it still points at the old spot. The old extent waits an hour for in-flight reads. Orphans from crashed PUTs fail the same check. An upload still in flight has no row yet, so I only compact extents sealed over 24 hours ago, and a PUT must commit within 12. I skip reference counts because nothing is shared; with dedup I'd switch. Here I'd do the math: if 30% of 2 GB a second is later deleted, we reclaim and copy at most 0.6 GB a second, plus 6k metadata checks a second, 5% of peak GETs."
