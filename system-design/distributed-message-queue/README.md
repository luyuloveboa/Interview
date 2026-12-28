# Distributed Message Queue · system design, step by step

**Company tags:** `Uber` `Amazon` `Google` `Confluent`

Whiteboard (Claude artifact): https://claude.ai/artifact/Mmh5czBB5JY72phdDcB6P9 · PDF: [distributed-message-queue.pdf](distributed-message-queue.pdf)

> Part 2 · Design: partitioned append-only logs, replicated with ISR, consumer groups that commit offsets

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. Producers publish messages to a topic, optionally with a key; messages with the same key go to the same partition and stay in order
2. Consumers read a topic in order per partition; consumers in a group share the partitions; each group keeps its own position (offset) and can resume or replay
3. Messages are kept for a retention period (7 days) whether or not anyone read them; keyed topics can be compacted to the latest value per key

Out of scope: exactly-once transactions across partitions, cross-region replication, schema registry, ACLs

### Non-functional requirements

- **Durability:** an acknowledged message (acks=all) survives the loss of any one broker or one availability zone
- **Availability:** a failed partition leader is replaced within \~10 s; writes continue while 2 of 3 replicas are in sync
- **Latency:** produce p99 < 50 ms with acks=all inside a region; publish → consume < 100 ms p99 for caught-up consumers
- **Delivery:** at-least-once to consumers; a producer's retries within one session never duplicate or reorder messages within a partition (idempotent producer); a resend after a producer restart can duplicate
- **Scale (assumed):** 10 GB/s ingress, 1M msgs/s (\~10 KB average); 7 days × 10 GB/s ≈ 6 PB, × 3 replicas ≈ 18 PB on disk; consumers read \~3× ingress (30 GB/s); \~20k partitions

### API

**Core** (binary protocol over long-lived TCP connections)

- Produce(topic, partition, record batch, acks, producer_id, epoch, base_seq) → base offset
- InitProducer() → producer_id, epoch (DD4)
- Fetch(topic, partition, offset, max_bytes) → record batches up to the high-watermark
- JoinGroup (group_id, member_id, topics) / Heartbeat (group_id, member_id) → assigned partitions, generation · CommitOffset(group, generation, topic, partition, offset) · FetchOffset
- Metadata(topics) → partition → leader broker (any broker answers)

**Below the line**

- CreateTopic(name, partitions, replication factor, retention, cleanup policy) · transactions · ACLs

### Entities

**Core**

- **topic**: name PK, partition count, replication factor (3), retention (7 d), cleanup policy (delete / compact)
- **partition**: (topic, id) → leader broker, replicas, ISR, leader epoch
- **record batch**: base offset, count, CRC, producer_id, epoch, base_seq, compressed records (key, value, timestamp, headers)
- **segment**: files {base_offset}.log + .index in the partition's directory, ≤ 1 GB each

**Used by the deep dives**

- **committed offset** (DD3): (group, topic, partition) → offset, plus each group's generation and members (with their topics), in a compacted internal topic
- **producer state** (DD4): (producer_id, partition) → epoch, last 5 batches' (base_seq, count, base offset)

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · produce:** the producer picks a partition (hash(key) mod partitions, or round-robin without a key), finds its broker in the metadata store, and sends the message; the broker appends it to that partition's log file and returns the offset

**Core 2 · consume:** a consumer fetches from (partition, offset), processes, and saves its next offset in the metadata store. Order holds per partition: one log, appended and read in order

**Core 3 · retention:** the broker deletes messages older than 7 days

**Why start here:** the shortest path that covers all three; make it clear first, then fix problems one at a time

**Problems:**

1. 10 GB/s and 1M msgs/s: a write and a copy per message would choke disks and CPUs
2. Each partition lives on one broker: if it dies, its data is lost and nobody decides where the partition goes
3. Consumers must split partitions, survive crashes and resume; a metadata-store write per offset commit doesn't scale
4. Producer retries create duplicates; 6 PB must be deleted on time, and keyed topics only need the latest value

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 The log: segments, page cache, zero-copy, batching

![Step 1 · DD1 The log: segments, page cache, zero-copy, batching](diagrams/step-1.png)

#### DD1 · 10 GB/s through an append-only log

**Problem:** 10 GB/s and 1M msgs/s; per-message disk writes, fsyncs and copies would choke the brokers

**Changed:** brokers store each partition as segment files; producers batch

- A partition is a directory of 1 GB segment files named by base offset; only the newest is appended to, older ones are immutable
- Each segment has a sparse offset index (an entry every \~4 KB): find a segment by name (binary search), then the index, then a short scan
- Producers wait ≤ 5 ms, put the batches for all partitions led by one broker into one request, and compress (lz4 / zstd); the broker appends the batch as is: the same bytes on disk, on the wire and to consumers
- Writes go to the page cache, with no fsync per message; durability comes from replicas (DD2)
- Consumers read from an offset; tail reads hit the page cache and go out with sendfile (zero-copy disk → socket)
- Hot key: one key stays on one partition to keep its order, so it is capped at one leader's throughput (far above the average partition's 10 GB/s ÷ 20k = 0.5 MB/s). More partitions don't help one key and salting it breaks its order, so a hot producer picks a finer key or is rate-limited

**Size:** 18 PB ÷ 192 TB per broker (12 × 16 TB HDD) ≈ 95 brokers; I run \~200 so disks stay about half full, with room to re-replicate after a broker loss; 30 GB/s of writes incl. replicas ÷ 200 ≈ 150 MB/s sequential per broker (\~1.2 Gbps in, \~2 Gbps out: 25 GbE is plenty); \~200 GB page cache per broker ≈ the last \~22 min of its writes (200 GB ÷ 150 MB/s incl. follower copies)

**When things fail:** a broker crash loses unflushed pages: on restart it truncates at the last batch with a valid CRC and refetches the rest from the leader. A consumer far behind reads cold segments sequentially from disk

**Trade-off:** I chose segments on local disk plus the page cache because sequential I/O and sendfile run at disk and network speed and add nothing. Tiered storage (old segments in S3) is better when retention is long or brokers must be replaced fast; I'd switch past \~2 weeks of retention.

**In the interview:** "Each partition is a directory of 1 GB segment files; only the newest is appended to, with a sparse offset index for lookups. Producers wait up to 5 ms, batch per broker and compress, and the broker appends the batch unchanged, so the same bytes go to disk, followers and consumers. Writes land in the page cache with no fsync per message; durability comes from replicas. Tail reads go out with sendfile, zero copy. I chose local disk plus page cache because sequential I/O runs at disk and network speed; I'd move old segments to S3 past about 2 weeks of retention. A crashed broker truncates at the last batch with a valid CRC and refetches the rest from the leader. Here I'd do the math: 18 PB fits on about 95 brokers, and I run 200 to keep disks half full; 30 GB/s of writes with replicas is 150 MB/s each, and 200 GB of page cache holds the last 22 minutes, so tail reads hit memory."

### Step 2 · DD2 Replication: leader, followers, ISR, controller

![Step 2 · DD2 Replication: leader, followers, ISR, controller](diagrams/step-2.png)

#### DD2 · Survive broker and zone loss

**Problem:** each partition sits on one broker; a crash loses data, and nobody moves leadership

**Added:** follower replicas; the metadata store becomes a Raft controller quorum

- Each partition has 3 replicas in 3 zones: one leader takes all reads and writes; followers fetch from it like consumers
- ISR (in-sync replicas) = replicas within \~10 s of the leader's end. High-watermark = the highest offset every ISR member has; consumers only read up to it
- acks=all with min.insync.replicas=2: the leader acks once every ISR member has the batch, and refuses writes if the ISR drops below 2. The controller owns the ISR: a leader can only propose dropping a follower, and acks with the smaller set only after the controller commits it, so a new leader is never one that missed an acked write
- Controller: 3 nodes run Raft over a metadata log (topics, replicas, leader, ISR, leader epoch; consumer offsets until DD3); brokers heartbeat and fetch its changes
- Leader lost → the controller picks a new leader from the ISR and bumps the leader epoch; replicas truncate to the new leader's log at that epoch. If every ISR replica is lost, the partition waits offline (no unclean election)

**Size:** replication adds 10 GB/s × 2 followers = 20 GB/s; \~20k partitions × 3 = 60k replicas ÷ 200 brokers ≈ 300 per broker; leaders spread evenly

**When things fail:** a broker dies → after \~10 s without heartbeats its partitions get new leaders; producers retry (no duplicates, DD4). A zone is lost → \~10 s later the ISR shrinks to 2, writes continue. Controller leader dies → Raft elects another in seconds

**Trade-off:** I chose leader-follower with ISR because the ack waits only for in-sync replicas (a slow follower is waited on only until it falls out of the ISR, \~10 s; rare, so p99 holds) and one controller runs every election. Raft per partition is better when no central controller is wanted; I'd switch if controller failover became the bottleneck.

**In the interview:** "Each partition has 3 replicas in 3 zones: the leader takes reads and writes, and followers fetch from it like consumers. With acks=all and a minimum of 2 in sync, the leader acks once every in-sync replica has the batch, and refuses writes below 2; consumers read only up to the high-watermark. When a leader is lost, after about 10 seconds without heartbeats the controller picks a new one from the in-sync set and bumps the leader epoch, and replicas truncate to the new leader's log. If every in-sync replica is gone, the partition waits offline rather than lose data. Losing a zone shrinks the set to 2; writes continue. I chose an in-sync set because a slow follower is dropped after about 10 seconds instead of blocking writes; I'd use Raft per partition if controller failover became the bottleneck. Here I'd do the math: replication adds 20 GB/s, and 20k partitions times 3 is 60k replicas, about 300 per broker, with leaders spread evenly."

### Step 3 · DD3 Consumer groups: offsets topic, rebalancing

![Step 3 · DD3 Consumer groups: offsets topic, rebalancing](diagrams/step-3.png)

#### DD3 · Share partitions, resume after crashes

**Problem:** consumers must split partitions, survive crashes and resume; \~12k offset commits a second would load the controller's single Raft log

**Changed:** a broker coordinates each group; offsets go to a compacted internal topic

- A group's coordinator is the leader of partition hash(group_id) mod 50 of the __consumer_offsets topic (replicated like any other)
- Members join and heartbeat; the coordinator assigns each partition to exactly one member, so order per partition holds within the group
- Each rebalance bumps the group's generation; commits carry it and the coordinator rejects a commit from an old generation, so a consumer that paused past the session timeout can't overwrite the new owner's offset; the member list and generation are written to the same offsets partition, so a new coordinator keeps them
- Rebalances are incremental: only partitions that move are paused; a restarting member keeps its partitions if it rejoins within the session timeout with the same member_id, set in its config (static membership)
- A consumer commits (group, topic, partition) → next offset after processing, every \~5 s: at-least-once; the coordinator keeps the latest in memory
- Lag = high-watermark − committed offset, per partition; alert on it

**Size:** \~3 groups (consumers read \~3× ingress, assumed one full read each) × 20k partitions ≈ 60k pairs, committed every 5 s ≈ 12k tiny writes/s ÷ 50 partition leaders ≈ 240/s each

**When things fail:** a consumer dies → after the \~45 s session timeout its partitions move and the new owner resumes from the last commit (up to \~5 s re-processed). A coordinator dies → the offsets partition's new leader replays it (offsets, generation, members) into memory

**Trade-off:** I chose a compacted offsets topic because it reuses the log, replication and elections we already have. Storing offsets in the consumer's own database is better when results go there: one transaction makes them effectively exactly-once; I'd do that for consumers writing to a DB.

**In the interview:** "A broker coordinates each group: the leader of the offsets topic partition picked by hashing the group id mod 50. The coordinator gives each partition to exactly one member, so order holds. Rebalances are incremental, so only moved partitions pause, and each bumps a generation; a commit from an old generation is rejected, so a paused consumer can't overwrite the new owner's offset. Consumers commit the next offset after processing, every 5 seconds, so delivery is at least once. Offsets go to a compacted topic because it reuses the log, replication and elections; I'd keep offsets in the consumer's own database when results go there, for effectively exactly once. If a consumer dies, after the 45-second session timeout its partitions move and the new owner resumes from the last commit, reprocessing up to 5 seconds of messages. Here I'd do the math: about 3 groups times 20k partitions is 60k pairs; committing every 5 seconds is 12k tiny writes a second, about 240 each across 50 log leaders."

### Step 4 · DD4 Idempotent producers, retention, compaction

![Step 4 · DD4 Idempotent producers, retention, compaction](diagrams/step-4.png)

#### DD4 · No duplicates from retries; delete on time

**Problem:** a retried produce whose ack was lost appends a duplicate; 6 PB must be deleted on time; keyed topics only need the latest value

**Changed:** brokers check producer sequence numbers; retention and compaction work on whole segments

- Idempotent producer: it gets a producer_id and epoch from a broker; every batch carries (producer_id, epoch, partition, base_seq)
- The leader keeps the last 5 sequences per producer and partition (≤ 5 batches in flight): a repeat isn't appended; it is acked with the original's offset, but only once the original is on every ISR member; a gap is rejected, so retries never reorder
- That state is rebuilt from the batch headers in the log, so a new leader dedups too. Exactly-once across partitions needs transactions: only if asked
- Retention: segments roll at 1 GB or 1 h, whichever comes first; a segment is deleted (unlink, cheap) once its newest message is > 7 days old; the size cap is only a safety valve, set above 7 days of data (\~90 TB/broker of 192 TB). Hitting it pages on-call
- Compaction (keyed topics): a background cleaner rewrites old segments keeping the latest value per key; offsets are kept; a null value deletes the key after \~1 day

**Size:** each broker writes \~150 MB/s × 86,400 s ≈ 13 TB/day incl. replicas, × 7 days ≈ 90 TB held; 13 TB ÷ 24 h ≈ 540 GB of expired segments deleted an hour

**When things fail:** a producer restarts → new producer_id, so a resend after restart can duplicate (at-least-once); consumers that can't tolerate that dedup by business key. Disk filling → size cap (safety valve) deletes oldest first and pages on-call

**Trade-off:** I chose broker-side sequence numbers because they cost a few bytes per batch and need no extra store. Consumer dedup by business key is better when the application resends; I'd add it for payments-like consumers.

**In the interview:** "Each producer gets an id and epoch, and every batch carries a sequence number per partition. The leader keeps the last 5 sequences per producer and partition: a repeat is acked without appending, and a gap is rejected, so retries never duplicate or reorder. A new leader rebuilds that state from the log. I chose broker-side sequences because they cost a few bytes per batch and need no extra store. A restarted producer gets a new id, so a resend after restart can duplicate; consumers like payments dedup by business key. Retention works on whole segments: they roll at 1 GB or 1 hour, and one is unlinked once its newest message is over 7 days old. A size cap is only a safety valve that pages on-call. Keyed topics are compacted to the latest value per key. Here I'd do the math: 150 MB/s per broker is about 13 TB a day, so it holds 90 TB and deletes about 540 GB an hour, as cheap unlinks."
