# Distributed Key-Value Store · system design, step by step

**Company tags:** `NVIDIA` `Snowflake` `xAI`

Whiteboard (Claude artifact): https://claude.ai/artifact/SSgY6sHdm286oHeMY8KgWE · PDF: [distributed-kv-store.pdf](distributed-kv-store.pdf)

> Part 2 · Design: hash-range shards, one Raft group per shard across 3 AZs, an LSM engine on every node

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. Clients can put a value under a key (create or overwrite)
2. Clients can get the latest value of a key
3. Clients can delete a key
- Optionally, a conditional put / delete (only if the version still matches)

Out of scope: range scans, multi-key transactions, secondary indexes, multi-region replication

### Non-functional requirements

- **Low latency:** p99 < 10 ms for get and put inside one region
- **Durability:** an acknowledged write survives the loss of any one node or one whole AZ
- **Availability:** 99.99%; keeps serving reads and writes with one AZ down
- **Consistency:** a get returns the latest acknowledged put (linearizable per key; chosen in DD2)
- **Scale (assumed):** 100 TB of data before replication; keys \~100 B, values \~1 KB → \~100 billion keys; 1M ops/s at peak, 80% get / 20% put or delete (\~200k writes/s); 3 AZs in one region; nodes with NVMe SSDs

### API

**Core**

- get(key) → {value, version} or NOT_FOUND
- put(key, value, if_version?, request_id?) → version
- delete(key, if_version?) → ok
- Errors: NOT_LEADER / WRONG_SHARD (with a hint), so the client refreshes and retries

**Below the line**

- scan(start, end), TTL, batch writes

Limits: key ≤ 256 B, value ≤ 1 MB; binary RPC (gRPC) from a client library; auth by mTLS per application

### Entities

**Core**

- **record**: key → value, version (the Raft log index of its last write), tombstone flag for deletes
- **shard**: shard_id, hash range [start, end), replicas (node, AZ), leader hint, epoch
- **node**: node_id, AZ, status (up / down, set from heartbeats in DD4)

**Used by the deep dives**

- **Raft log entry** (DD2): shard_id, term, index, op (put / delete), key, value, request_id?
- **SSTable** (DD3): immutable sorted file of key → value blocks, a block index and a bloom filter

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · put / delete:** the client library computes hash(key) mod N over a fixed node list and sends the write to that storage node, which appends it to a log on disk and updates an in-memory hash map (key → log offset)

**Core 2 · get:** the same node looks the key up in its hash map and reads the value from the log

**Why start here:** the shortest path that covers get, put and delete; make it clear first, then fix problems one at a time

**Problems:**

1. hash mod N: adding one node moves almost every key, and a hot or large part of the key space can't be split off
2. One copy per key: a dead disk or AZ loses data, and nothing says which copy is right if we add more
3. The in-memory index of \~100 billion keys (key + offset ≈ 108 B) needs \~10 TB of RAM (\~100 GB per node), and a restart replays the whole log
4. Nobody notices a dead node or replaces its data; clients keep calling it

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Partitioning: hash-range shards + a shard map

![Step 1 · DD1 Partitioning: hash-range shards + a shard map](diagrams/step-1.png)

#### DD1 · Split 100 TB across nodes

**Problem:** spread 100 TB over \~100 nodes so adding or removing a node moves only a small part of the data

**Added:** fixed-size hash-range shards and a Metadata service (a small controller, one leader elected through etcd, that keeps the shard map in etcd and runs failure detection, moves and leader balancing)

- key → 64-bit hash → the shard whose range contains it; hashing spreads hot prefixes (user:1, user:2…) evenly
- Start with \~10k shards of \~10 GB; a shard over \~20 GB (or too hot) splits at the midpoint of its range: a split entry in the shard's log (its Raft log from DD2) makes every replica split at that same index, then the map updates; no data moves
- Rebalancing moves whole shards while writes go on: the new node loads a snapshot and catches up from the shard's log (from DD2: it joins the Raft group as a learner, and once caught up a membership change adds it and removes the old replica), then the map entry flips and the old copy is deleted. A new node takes \~1% of the shards, not \~all keys
- The client library caches the map (\~1 MB) and calls nodes directly, no proxy hop. Each entry has an epoch; a node rejects a stale one with WRONG_SHARD and the client refetches

**Size:** 100 TB / 10 GB = 10k shards; ×3 replicas (DD2) = 30k ÷ \~100 nodes ≈ 300 per node; moving one: 10 GB ÷ \~100 MB/s ≈ 100 s

**When things fail:** Metadata service down → clients use their cached map and reads and writes go on; only splits and moves pause

**Trade-off:** I chose hash-range shards with a map in etcd because we never scan, hashing avoids hot ranges, and a shard is a simple unit to split and move. Range shards on raw keys are better when range scans are needed; I'd switch if scans became a requirement.

**In the interview:** "I hash each key into fixed-size hash-range shards of about 10 GB. The client library caches the shard map from etcd and calls nodes directly. Adding a node moves whole shards, about 1% of the data, not almost every key like hash mod N. A new copy catches up from the shard's log before the map flips, so no acked write is lost. A shard over 20 GB, or too hot, splits at its midpoint through a split entry in its log, so no data moves. A node rejects a stale map epoch with WRONG_SHARD and the client refetches. If etcd is down, clients use their cached map; only splits and moves pause. I chose hash ranges over raw key ranges because we never scan; I'd switch if scans became a requirement. Here I'd do the math: 100 TB over 10 GB is 10k shards, times 3 replicas is 30k, about 300 on each of 100 nodes, and moving one at 100 MB a second takes about 100 seconds."

### Step 2 · DD2 Replication: one Raft group per shard

![Step 2 · DD2 Replication: one Raft group per shard](diagrams/step-2.png)

#### DD2 · Three copies, one truth

**Problem:** keep 3 copies of every shard so an acked write survives a node or AZ loss, and every get sees the latest write

**Changed:** every shard is a Raft group of 3 replicas, one per AZ; the leader serves gets and puts

- put / delete → the shard's leader appends it to its Raft log and sends it to both followers; committed once 2 of 3 have it on disk (fsync, batched), then applied and acked. A delete is a tombstone write
- get → the leader answers from its own data while it holds a leader lease: 0.9 s from when its last acked heartbeat was sent, on a monotonic clock, shorter than the ≥1 s election timeout minus clock drift. A read costs no extra round trip and is never stale
- version = the write's Raft log index; a conditional put checks the leader's latest log entry for the key, pending ones included; split children start at the parent's index, so versions never go back. Retry after a lost ack: a plain put repeated after a lost ack can overwrite a write made in between; a client that cares sends a request id, written in the shard's Raft log with the put and kept a few minutes, so a new leader knows it too, or uses if_version; a retried conditional put that sees a version mismatch returns 'outcome unknown' (its first try may have applied), and the client re-gets the key to decide; equal values can't prove the write was ours
- The Metadata service spreads leaders evenly (each node leads \~1/3 of its shards). One hot key can't be split: its shard's leader moves to a lightly loaded node (before handing off, the old leader stops serving lease reads, so it can't return a stale value while the new one commits); past one leader's capacity the application caches it. Nodes coalesce Raft heartbeats per node pair, and all shards on a node share one batched WAL fsync

**Size:** write ≈ cross-AZ round trip \~1 ms + fsync \~1 ms ≈ 2 ms (\~5 ms p99 with batching); \~1M ops/s / 100 nodes ≈ 10k client ops/s led per node; 200k writes/s × 3 / 100 ≈ 6k writes/s applied per node

**When things fail:** one follower down or slow → the other two still commit; leader down → DD4

**Trade-off:** I chose Raft per shard because it gives linearizable gets with no conflict resolution: no vector clocks, siblings or read repair. Leaderless quorums (N=3, R=W=2) are better when writes must stay available through partitions or multi-region; I'd switch if a 1–2 s per-shard failover pause broke an SLA.

**In the interview:** "Every shard is a Raft group of 3 replicas, one per AZ. A put goes to the leader and commits once 2 of 3 have it on disk; a delete is a tombstone write. The leader serves gets under a 0.9 second lease from its last acked heartbeat, shorter than the minimum 1 second election timeout, so a read is one hop and never stale. The version is the Raft log index, so conditional puts check it and versions never go back. A slow follower doesn't block commits. I chose Raft over leaderless quorums because it's linearizable with no vector clocks or read repair; I'd switch if a 1 to 2 second failover pause per shard broke an SLA. Here I'd do the math: a write is about 1 ms cross-AZ plus 1 ms fsync, about 2 ms and 5 ms p99 with batching, under our 10 ms target; 200k writes a second times 3 over 100 nodes is about 6k writes per node."

### Step 3 · DD3 Storage engine: an LSM tree per node

![Step 3 · DD3 Storage engine: an LSM tree per node](diagrams/step-3.png)

#### DD3 · Fast writes, ~1 disk read per get

**Problem:** \~3B keys and \~3 TB per node; writes must be cheap, and a get must stay under 10 ms without an index of every key in RAM

**Changed:** each storage node runs one LSM engine (RocksDB-style) for all its shards; keys are prefixed by hash(key)

- Write: the Raft log is the write-ahead log; the op goes into a memtable (sorted, \~128 MB); a full memtable is flushed as an immutable SSTable
- Get: memtable, then SSTables newest first; a bloom filter per file (10 bits/key, \~1% false positives) skips files without the key, so most gets read ≤ 1 data block
- Leveled compaction merges files into levels each 10× larger, dropping overwritten values and old tombstones; it's rate-limited so it doesn't hurt p99
- Index blocks and bloom filters stay in RAM; a block cache keeps hot data
- The hash prefix makes a shard (a hash range) one contiguous key range: a split is just a new boundary, a move streams its key range into new SSTables that the target ingests, a drop is one range delete. The cost: key order is lost, so the store serves point get / put / delete only, no ordered range scans by key (out of scope); a client needing them keeps its own index

**Size:** RAM per node: blooms 3B keys × 10 bits ≈ 4 GB + index 3 TB / 16 KB blocks ≈ 190M entries × \~40 B (assumed per entry) ≈ 8 GB, vs \~100 GB per node in Step 0; writes 6k/s × 1 KB × \~15 write amp ≈ 90 MB/s of disk per node; gets: 800k/s ÷ 100 nodes ≈ 8k block reads/s per node (minus block-cache hits), far under an NVMe drive's 100k+ IOPS (assumed)

**When things fail:** crash → replay the Raft log after the last flushed index; a block fails its checksum → the replica is rebuilt from a peer (DD4)

**Trade-off:** I chose an LSM because writes become sequential, compression cuts space, and bloom filters keep gets to about one disk read. A B-tree (InnoDB-style) is better for read-mostly data needing very steady latency; I'd switch if compaction stalls showed up in p99.

**In the interview:** "Each node runs one RocksDB-style LSM. The Raft log is the write-ahead log; writes go to a memtable that flushes to sorted SSTables, and rate-limited leveled compaction merges them. A get checks the memtable, then files newest first, and a bloom filter per file skips files without the key, so most gets read one data block. Keys are prefixed by their hash, so a shard is one contiguous range that splits or drops cheaply; the cost is no ordered scans, which are out of scope. On a crash I replay the Raft log after the last flush. I chose an LSM over a B-tree because writes become sequential; I'd switch if compaction stalls showed in p99. Here I'd do the math: 3B keys per node is about 4 GB of blooms plus 8 GB of index, versus 100 GB in Step 0, and 6k writes a second at 15 times write amplification is about 90 MB a second."

### Step 4 · DD4 Failures: re-election, re-replication, scrub

![Step 4 · DD4 Failures: re-election, re-replication, scrub](diagrams/step-4.png)

#### DD4 · Survive node and AZ failures

**Problem:** nodes crash, disks fail, a whole AZ can go down; we must keep serving and get back to 3 copies without an operator

**Changed:** Raft re-elects leaders; the Metadata service watches heartbeats and replaces lost replicas

- Leader dies → followers miss heartbeats; after a randomized 1–2 s timeout one is elected. Followers don't vote while they still honor the old leader, and its 0.9 s lease ends before any new leader exists; a new leader serves reads only after it commits a no-op entry in its term, so no stale read. Clients get NOT_LEADER with a hint and retry
- Every node heartbeats the Metadata service each second. Silent > 5 min (longer than a restart) → down: each of its shards gets a new replica in the same AZ (snapshot + log catch-up), then the dead one is removed
- A restarted node needs no hinted handoff: a lagging replica catches up from the leader's log, or a snapshot if the log was truncated
- Anti-entropy: Raft keeps replicas identical, so a weekly scrub only compares per-shard checksums at the same log index; a mismatch rebuilds that replica

**Size:** a dead node holds \~3 TB; \~30 nodes in its AZ each pull shards from the surviving replicas in the other AZs at \~100 MB/s: 3 TB ÷ (30 × 100 MB/s = 3 GB/s) ≈ 1,000 s ≈ 17 min, after the 5 min wait

**When things fail:** a whole AZ down → every shard still has 2 of 3, so reads and writes go on; we wait for the AZ rather than squeeze 3 copies into 2 AZs

**Trade-off:** I chose Raft re-election plus re-replication from the Metadata service because the Raft log already handles catch-up and repair. Gossip failure detection (Cassandra) is better without a central service; I'd switch if heartbeats from thousands of nodes overloaded etcd.

**In the interview:** "Raft handles a dead leader: after a randomized 1 to 2 second timeout a follower is elected. The old leader's 0.9 second lease ends first, and the new leader serves reads only after committing a no-op in its term, so there's no stale read; clients get NOT_LEADER with a hint and retry. The Metadata service handles a dead node: a node silent over 5 minutes, longer than a restart, is declared down, and each of its shards gets a new replica in the same AZ. A restarted node just catches up from the log. If a whole AZ goes down, every shard still has 2 of 3, so we keep serving and wait. I chose this over gossip because Raft already does catch-up; I'd switch if heartbeats from thousands of nodes overloaded etcd. Here I'd do the math: a dead node holds about 3 TB; about 30 nodes pulling at 100 MB a second each restore it in about 17 minutes."
