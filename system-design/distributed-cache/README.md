# Distributed Cache · system design, step by step

Whiteboard (Claude artifact): https://claude.ai/artifact/WZ3jRcKRzbVTyockY89q1y · PDF: [distributed-cache.pdf](distributed-cache.pdf)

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
- **Low latency:** < 10 ms for get and set (p99), measured at the client
- **Scale:** up to 1 TB of data and 100k requests/s at peak
- Out of scope: durability across restarts, strong consistency, complex queries, transactions

### API

**Core** (called through a client library, over a binary protocol on persistent TCP connections)

- set(key, value, ttl_seconds?) → ok (overwrites; no ttl = default maximum TTL of 24 h, which also caps larger TTLs; the stored expiry is now + ttl × (0.9–1.0), DD4's jitter)
- get(key, allow_replica?) → value or miss (an expired key is a miss); the client library also receives expires_at. allow_replica (default off) permits replica reads up to \~0.5 s stale; keys flagged hot (DD4) may be a few seconds stale, even after a delete, whatever the option
- delete(key) → ok (idempotent)

**Below the line**

- Cache size settings; batch get/set (mget, pipelining) as an optimisation

Auth: the cache is internal, reached only from service VPCs with mTLS

### Entities

**Core**

- **entry**: key (≤ 250 bytes) → value (≤ 1 MB), expires_at (absolute time, always set, ≤ now + 24 h), size

**Used by the deep dives**

- **LRU list** (per node, DD1): doubly linked list of entries, most recently used at the head
- **ring** (DD2): virtual node positions → shard; shard → primary address, replicas (each with an in-sync flag) and shard_epoch; one ring_version bumped on every change (membership, failover or an in-sync flag)
- **shard** (DD3): primary and replicas, with a shard_epoch bumped on every failover, and a write sequence number that orders the replication stream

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
- get: look up, check expiry, move the node to the head of the list, return. set: insert or update, move to the head. delete: unlink and remove. All O(1)
- Eviction: before a set would exceed the memory limit, remove entries from the tail (least recently used) until it fits
- Expiry: lazily on access (an expired entry found by get is deleted and reported as a miss), plus a background task that samples \~20 keys each 100 ms and deletes the expired ones, repeating while over 25% of a sample has expired (how Redis does it)
- Concurrency: the keyspace is split into \~64 stripes by hash, each with its own map, list and lock, so cores work in parallel; LRU is approximate across stripes, which is fine for a cache
- Memory: \~45 GB of data per 64 GB node, after per-entry overhead (pointers, hash table), \~20% allocator fragmentation, and room for the OS and replication buffers

**Why a linked list:** it makes "move to front" and "remove the tail" O(1); a heap or sorted structure would be O(log n)

**When things fail:** the process restarts → the node comes back empty (durability is out of scope); clients see misses and refill from the source of truth

### Step 2 · DD2 1 TB: shard with consistent hashing

![Step 2 · DD2 1 TB: shard with consistent hashing](diagrams/step-2.png)

#### DD2 · Scale to 1 TB and 100k req/s

**Problem:** 1 TB is far more than one node's memory, and keys must spread evenly so no node is overloaded

**Added:** many cache shards placed on a consistent-hash ring; a Config service holding the ring

- With \~45 GB usable per node, 1 TB needs \~23 nodes; we run 32 shards for headroom (each \~32 GB and \~3k req/s, well below what one node can serve)
- Consistent hashing: each shard owns \~200 virtual nodes on a hash ring; a key goes to the first virtual node clockwise from hash(key). Adding or removing a shard moves only \~1/N of the keys
- The client library caches the ring, so a request goes straight to the right shard in one hop (no proxy, keeping latency low)
- Config service (etcd, 3–5 nodes) stores the ring with a ring_version; clients and shards watch it and pick up changes within a second
- Every request carries the client's ring_version; a shard that no longer owns the key replies "moved", and the client refreshes its ring and retries. A shard that sees a newer ring_version than its own refreshes first
- Handoff: a new owner starts serving a range only after the old owner has acknowledged the new ring_version, so no moment exists where both accept writes for a key
- Adding a shard: it takes its virtual nodes; keys that move miss once and are refilled from the source of truth (no data migration). The old owner deletes the key ranges it gave up, so stale copies can't come back if the ring changes again

**Why client-side routing:** one network hop per request; a proxy tier would add a hop and another thing to scale

**When things fail:** Config service unavailable → clients keep routing with their cached ring; membership changes and failovers (DD3) wait until it's back

### Step 3 · DD3 High availability: replicas and failover

![Step 3 · DD3 High availability: replicas and failover](diagrams/step-3.png)

#### DD3 · Replication and failover

**Problem:** a dead shard would turn \~1/32 of requests into misses and flood the source of truth

**Changed:** each shard gets two replicas in other zones; the Config service promotes one on failure

- set: applied by the primary, streamed async to replicas in (shard_epoch, sequence) order. delete waits for every in-sync replica's ack (\~1 ms; deletes are rare); a replica that can't ack or lags > 500 ms is marked out of sync, and the delete waits for that mark plus \~500 ms
- Read lease: timestamped heartbeats ride the stream; a replica serves reads only while the last one it applied is < \~500 ms old (less a clock margin), so a cut-off or lagging replica stops on its own. Out-of-sync replicas get no stream and re-copy before serving or promotion
- Reads go to the primary; allow_replica reads (in-sync replicas only) may be up to \~0.5 s stale. Replicas run the same "moved" check, and an old owner clears given-up ranges on its replicas before acking a handoff
- The primary streams its evictions as deletes (replicas don't see reads)
- Fencing: each primary holds a \~2 s lease in the Config service (etcd across 3 zones). Without it, the primary serves only while every replica has acked its stream at its epoch within \~500 ms, else steps down, so an etcd outage alone doesn't stop the cache. Requests and the stream carry shard_epoch and older epochs are rejected, so a promotion stops the old primary
- Failover: after \~3 s without primary heartbeats (its lease has expired), the Config service asks the in-sync replicas for their sequence (after which they refuse the old epoch), promotes the most caught-up, and bumps shard_epoch and ring_version. A replica ahead of the new primary re-copies. Clients switch via the ring; a stale-epoch reject makes them refresh and retry
- A failover can lose up to \~0.5 s of sets (\~2 s if the primary was partitioned): readers see the previous value until it's overwritten or expires, at most 24 h
- New replicas copy a snapshot, then follow the stream. If no in-sync replica is left, one is promoted with its data cleared: misses, never resurrected keys

**Why async sets:** a replica round trip on every set buys consistency we don't need; deletes are rarer, and a resurrected key is worse than a stale one

**When things fail:** a zone down → its shards promote replicas elsewhere; a third of the 96 nodes (32 shards × 3 copies) is lost until replaced

### Step 4 · DD4 Hot keys and tail latency

![Step 4 · DD4 Hot keys and tail latency](diagrams/step-4.png)

#### DD4 · Hot keys and < 10 ms p99

**Problem:** a viral key can take a large share of the 100k req/s. Every request for it lands on one node, whose network card and request handling saturate: 50k req/s × 20 KB is 1 GB/s. Tail latency must stay under 10 ms

**Changed:** clients keep a small near cache for hot keys and spread hot reads over replicas; reads are hedged within a budget

- Detection: each shard counts accesses per key in a small top-K sketch and flags keys above \~2k req/s; the flag rides back on responses. Replicas run the sketch too and report counts to the primary, and clients report their near-cache hits on later requests; a key is unflagged only after that combined rate stays under \~1k req/s for \~30 s, so it doesn't flap
- Near cache: the client library keeps flagged keys in local memory for \~1–5 s, never past the key's own expires_at, so most hot reads never leave the host; a client's own set or delete clears its entry
- Spreading: reads of a hot key go to the primary or either replica at random, tripling its read capacity; allowed even without allow_replica (in-sync replicas only), since hot keys already accept a few seconds of staleness; read-your-writes is not promised for them
- Hot writes (a counter updated constantly): the application can split it into k sub-keys (key#0 … key#k−1) and combine them on read
- Latency: persistent pooled connections and a per-request timeout of \~5 ms. With allow_replica, a read with no answer after \~3 ms is sent again to a replica (hedging), capped at \~5% of requests and switched off when many requests are timing out, so it can't add load to an overloaded shard
- Miss storms (after a failover or a hot key expiring): the client library collapses concurrent misses for one key into one fetch from the source (single-flight), and TTLs are shortened by a random 0–10% so keys set together don't expire together (never lengthened)

**Why a near cache:** for the hottest keys no server-side fix beats skipping the network entirely

**When things fail:** a shard overloaded anyway → timeouts return a miss quickly, the hedge budget stops retries from piling on, and the near cache absorbs repeats
