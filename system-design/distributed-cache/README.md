# Distributed Cache · system design, step by step

**Company tags:** `Google` `xAI` `CoreWeave`

Whiteboard (Claude artifact): https://claude.ai/artifact/QrvC8EFYFP9PJ8wiLTDsJi · PDF: [distributed-cache.pdf](distributed-cache.pdf)

> Part 2 · Design: an LRU hash map per node, sharded by consistent hashing, replicated for availability

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. Users should be able to set, get, and delete key-value pairs
2. Users should be able to configure the expiration time for key-value pairs
3. Data should be evicted according to Least Recently Used (LRU) policy

Out of scope: configuring the cache size

### Non-functional requirements

- **Highly available:** eventual consistency is acceptable
- **Low latency:** < 10 ms p99 for get, set and delete, measured at the client; a miss returns at once (the application's database refill isn't counted)
- **Scale:** up to 1 TB of data and 100k requests/s at peak
- Out of scope: durability across restarts, strong consistency, complex queries, transactions

### API

**Core** (called through a client library, over a binary protocol on persistent TCP connections)

- set(key, value, ttl_seconds?) → ok (overwrites; no ttl = default maximum TTL of 24 h, which also caps larger TTLs; the stored expiry is now + ttl × (0.9–1.0), DD4's jitter)
- get(key) → value or miss (an expired key is a miss)
- delete(key) → ok (idempotent)

**Below the line**

- Cache size settings; batch get/set (mget, pipelining) as an optimisation

Auth: the cache is internal, reached only from service VPCs with mTLS

### Entities

**Core**

- **entry**: key (≤ 250 bytes) → value (≤ 1 MB), expires_at (absolute time, always set, ≤ now + 24 h), size

**Used by the deep dives**

- **LRU list** (per node, DD1): doubly linked list of entries, most recently used at the head
- **ring** (DD2, DD3): virtual node positions → shard; shard → primary address, replicas and shard_epoch (bumped on every failover); one ring_version bumped on every change (membership or failover). Each shard's replication stream is ordered by a sequence number (DD3)

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · set / get / delete:** the application calls one Cache server, which keeps every entry in an in-memory hash map

**Core 2 · expiry:** set stores expires_at = now + ttl; get treats an expired entry as a miss

**Core 3 · LRU:** when memory is full, the server evicts the least recently used entry

**Why start here:** the shortest path that covers all three requirements; make it clear first, then fix problems one at a time

**Problems:**

1. Finding the least recently used entry by scanning is O(n), and expired entries that are never read again waste memory
2. 1 TB doesn't fit in one server's memory (capacity, not request rate, is what forces sharding)
3. One server is a single point of failure: when it dies, every request misses
4. A few very hot keys concentrate load on one node's network card and CPU, pushing p99 over 10 ms

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 One fast node: hash map + LRU list, TTL

![Step 1 · DD1 One fast node: hash map + LRU list, TTL](diagrams/step-1.png)

#### DD1 · O(1) get, set and LRU eviction

**Problem:** every get and set must be O(1), including finding what to evict, and expired entries must not pile up

**Changed:** the Cache server keeps a hash map plus a doubly linked LRU list, and expires entries two ways

- Hash map: key → node; the node holds the value, expires_at and prev / next pointers in the LRU list
- get: look up, check expiry, move the node to the head. set: insert or update, move to the head. delete: unlink and remove. All O(1)
- Eviction: before a set would exceed the memory limit, remove entries from the tail until it fits
- Expiry: lazily on access, plus a background task that samples \~20 keys every 100 ms and deletes the expired ones, repeating while > 25% of a sample has expired (how Redis does it)
- Concurrency: one lock per node, held only for the O(1) map and list update (assume \~1 µs, so \~1M ops/s), far above a shard's \~3k req/s (DD2) and even a 50k req/s hot key (DD4); I'd stripe by hash only if a profile showed contention
- Size: \~45 GB of data per 64 GB node, after pointers, hash table, \~20% fragmentation and OS headroom

**Trade-off:** I chose an exact hash map + linked list because every operation is O(1) and it's easy to reason about. Redis-style sampled LRU (evict the oldest of \~5 random keys) also works and is better with billions of tiny values, where two pointers per entry cost real memory; I'd switch if pointer overhead passed \~20% of RAM.

**When things fail:** the process restarts → the node comes back empty (durability is out of scope); clients see misses and refill from the source of truth

**In the interview:** "Each node is a hash map plus a doubly linked LRU list. Get moves the node to the head, set inserts at the head, delete unlinks, and before a set would go over the memory limit I evict from the tail. All O(1). Expiry is lazy on read, plus a Redis-style sweep that samples about 20 keys every 100 ms and repeats while more than a quarter are expired, so dead keys don't pile up. One lock per node is enough at about 3k requests a second per shard; I'd stripe it only if a profile showed contention. I chose the exact list over sampled LRU because it's simple to reason about; I'd switch if pointer overhead passed about 20% of RAM. If the process restarts, the node comes back empty and clients refill from the database. Here I'd do the math: a 64 GB node holds about 45 GB of data after pointers, the hash table, fragmentation and OS headroom."

### Step 2 · DD2 1 TB: shard with consistent hashing

![Step 2 · DD2 1 TB: shard with consistent hashing](diagrams/step-2.png)

#### DD2 · Scale to 1 TB and 100k req/s

**Problem:** 1 TB is far more than one node's memory, and keys must spread evenly so no node is overloaded

**Added:** many cache shards placed on a consistent-hash ring; a Config service holding the ring

- Size: with \~45 GB usable per node, 1 TB needs \~23 nodes; we run 32 shards for headroom (\~32 GB and \~3k req/s each)
- Consistent hashing: each shard owns \~200 virtual nodes on a hash ring; a key goes to the first virtual node clockwise from hash(key). Adding or removing a shard moves only \~1/N of the keys
- The client library caches the ring, so a request goes straight to the right shard in one hop (no proxy)
- Config service (a small controller, one leader elected through etcd, that keeps the ring in etcd and runs failover) stores the ring with a ring_version; clients watch it and pick up changes within a second
- Adding a shard: no data migration and no handoff protocol. Moved keys miss once at their new owner and refill from the source of truth; the old owner deletes the ranges it gave up in the background. Accepted gap: a set or delete sent on a stale ring within \~1 s of a change can be lost on the old owner; a lost delete can leave the old value until its TTL (≤ 24 h)

**Trade-off:** I chose client-side routing with miss-and-refill because it's one hop, no proxy tier and no migration code. A proxy tier with live key migration also works and is better with many client languages or when the database can't absorb \~1/N of keys missing at once; I'd switch if a resize visibly overloaded the source of truth. If lost writes ever mattered, a "moved" reply (old owner returns the new ring_version, the client retries once) closes the \~1 s gap.

**When things fail:** Config service unavailable → clients keep routing with their cached ring; membership changes and failovers (DD3) wait until it's back

**In the interview:** "I shard on a consistent-hash ring: each shard owns about 200 virtual nodes, and a key goes to the first one clockwise from its hash, so adding a shard moves only about 1/N of the keys. The ring lives in etcd with a ring_version; the client library watches it and routes straight to the right shard in one hop. When a shard joins I don't migrate data: moved keys miss once and refill from the database. The gap I accept is that a set or delete on a stale ring within about a second can be lost, so a stale value can live until its TTL, at most 24 hours. If etcd is down, clients keep their cached ring. I'd switch to a proxy with live migration if a resize overloaded the database. Here I'd do the math: 1 TB at 45 GB usable per node is about 23 nodes; I run 32 for headroom, about 32 GB and 3k requests a second each."

### Step 3 · DD3 High availability: replicas and failover

![Step 3 · DD3 High availability: replicas and failover](diagrams/step-3.png)

#### DD3 · Replication and failover

**Problem:** a dead shard would turn \~1/32 of requests into misses and flood the source of truth

**Changed:** each shard gets two replicas in other zones; the Config service promotes one on failure

- Writes: the primary applies a set, acks, then streams it async to the replicas in sequence order; evictions stream as deletes. A client delete waits for one replica's ack (\~1 ms; deletes are rare), so a single failure never loses one
- Reads and writes go to the primary; replicas exist only for failover, so nobody reads a lagging copy
- Failover: shards heartbeat to the Config service; after \~3 s without the primary's, it promotes the most caught-up replica (it has every acked delete) and bumps shard_epoch and ring_version. Clients switch via the ring watch
- The stream carries shard_epoch and replicas reject an older one, so a partitioned old primary can't overwrite the new one's copies; it rejoins as a replica with a fresh copy. Clients are covered by a lease: a primary that for \~2 s (shorter than the 3 s failover timeout) can neither renew it with the Config service nor get all its replicas to confirm its epoch stops serving, and a promoted replica starts serving only once \~2 s have passed since it last confirmed the old primary (no extra wait if that primary died). Before that it moves the other replica, if it is up, to the new epoch and replays the stream operations it missed from that one's buffer of recent ones (like Redis's backlog), so a delete acked in those \~2 s isn't lost. So a Config outage alone stops nothing, and a cut-off old primary can't serve a deleted value
- New replicas copy a snapshot, then follow the stream
- Cost: a failover can lose the last few hundred ms of sets; readers may see the older value until it's overwritten or expires (≤ 24 h). Across failover, a deleted key never resurrects (worse than staleness)

**Trade-off:** I chose async replication because a cache can lose a few hundred ms of writes and it keeps every set at one round trip. Synchronous or quorum sets also work and are better for data where a stale value is costly (sessions, permissions); I'd switch if a client needed read-your-writes across failover.

**When things fail:** a zone down → its shards promote replicas elsewhere; a third of the 96 nodes (32 shards × 3) is lost until replaced

**In the interview:** "Each shard gets two replicas in other zones. The primary applies a set, acks, then streams it async in sequence order, so a set stays one round trip; deletes are rare, so a client delete waits for one replica's ack, about 1 ms. After about 3 seconds without the primary's heartbeat, the Config service promotes the most caught-up replica, which has every acked delete, and bumps shard_epoch and ring_version so clients switch. Replicas reject an older epoch, so a partitioned old primary can't overwrite anything; it rejoins with a fresh copy. The cost is losing the last few hundred ms of sets, which a cache can afford, but a deleted key never comes back. I chose async over quorum sets because staleness is acceptable here; I'd switch if a client needed read-your-writes across failover. Here I'd do the math: one dead shard is about 1/32 of traffic missing; 32 shards times 3 is 96 nodes, and a zone outage loses a third of them until replaced."

### Step 4 · DD4 Hot keys and tail latency

![Step 4 · DD4 Hot keys and tail latency](diagrams/step-4.png)

#### DD4 · Hot keys and < 10 ms p99

**Problem:** a viral key can take a large share of the 100k req/s. Every request for it lands on one node: 50k req/s × 20 KB is 1 GB/s, and p99 must stay under 10 ms

**Changed:** the primary flags hot keys; clients keep them in a small near cache for a few seconds

- Detection: each primary counts accesses in a small top-K sketch and flags keys above \~2k req/s; the flag rides back on get responses. Clients piggyback their near-cache hit counts on the next get, and the flag clears only after true demand (gets + reported hits) stays under \~1k req/s for \~30 s, so it neither flaps nor sticks
- Near cache: the client library keeps flagged keys in local memory for \~1–5 s, never past expires_at (returned with the flag); a client's own set or delete clears its entry. Other clients may see the old value for those few seconds
- Size: with \~500 app hosts each refreshing a hot key every \~2 s, its shard sees \~250 req/s instead of 50k
- Hot writes (a counter updated constantly): the application splits it into k sub-keys and sums them on read
- Latency: pooled persistent connections; a \~5 ms timeout returns a miss. Miss storms: single-flight per key in the client, and TTLs shortened by a random 0–10% so keys set together don't expire together

**Trade-off:** I chose a near cache flagged by the primary because the primary already sees every request and skipping the network beats any server fix. Reading hot keys from replicas also works and is better when a few seconds of staleness on hot keys is too much (replica lag is ms); I'd switch if a product requirement (e.g. a revoked-token or price key) needs hot-key changes visible in under \~1 s.

**When things fail:** a shard overloaded anyway → timeouts return a miss quickly and the near cache absorbs repeats

**In the interview:** "A viral key lands on one node, so the primary, which already sees every request, counts accesses in a top-K sketch and flags keys above about 2k requests a second. The client library keeps that key in local memory for 1 to 5 seconds, never past expires_at, and its own set or delete clears it. The flag clears only after true demand, including reported near-cache hits, stays under 1k a second for 30 seconds, so it doesn't flap. For tail latency, connections are pooled, a 5 ms timeout returns a miss, single-flight per key stops miss storms, and TTL jitter keeps keys from expiring together. I chose the near cache over replica reads because skipping the network beats any server fix; I'd switch if hot keys had to change within a second. Here I'd do the math: 50k requests a second at 20 KB is 1 GB a second on one node; with 500 hosts refreshing every 2 seconds, it's 250 a second."
