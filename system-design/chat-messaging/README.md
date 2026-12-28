# Chat / Instant Messaging · system design, step by step

**Company tags:** `Anthropic` `OpenAI` `Databricks`

Whiteboard (Claude artifact): https://claude.ai/artifact/R1RAR3sXMo5k1S3n2cnTdb · PDF: [chat-messaging.pdf](chat-messaging.pdf)

> Part 2 · Design: WebSocket gateways routed via Redis, one message store ordered by a per-conversation seq, sync by cursor

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. Users can send 1:1 and group messages (groups up to \~500 members)
2. Online recipients get messages in real time
3. Offline recipients get them on reconnect, plus a push notification
4. Messages in a conversation show in the same order on every device
5. Senders see delivered and read receipts
6. A user can be signed in on several devices (phone, laptop, web) that stay in sync

Out of scope: media (uploaded to object storage, sent as a link), end-to-end encryption, typing and last seen, search, calls

### Non-functional requirements

- **Low latency:** online-to-online delivery < 200 ms p95 in a region
- **Durability:** a message acked to the sender is never lost; each device shows it exactly once, in the conversation's order
- **Availability:** 99.99% for send and receive; a failure may delay a conversation's messages, never reorder them
- **Scale (assumed):** 500M DAU; 50B messages/day (\~580k/s average, \~1.5M/s peak); \~40% of users online at peak × \~1.25 devices ≈ 250M open sockets; \~4 recipient devices per message on average (most chats are 1:1) → \~6M deliveries/s at peak; \~300 bytes per message ≈ 15 TB/day; history kept on the server

### API

**Core** (WebSocket frames, after wss://chat/ws with an auth token and device_id)

- send {client_msg_id, conversation_id, body} → ack {client_msg_id, seq, ts}
- server → client: message {conversation_id, seq, sender, body, ts} · receipt {conversation_id, user_id, delivered | read, up_to_seq}
- delivered / read {conversation_id, up_to_seq}
- sync {cursors: [{conversation_id, seq}]} → newer messages per conversation (paged) and the user's own read_seq

**HTTPS**

- POST /conversations {member_ids} · POST /conversations/{id}/members · DELETE /conversations/{id}/members/{user_id} (both bump member_version)
- GET /conversations/{id}/messages?before_seq=&limit=50 (older history)
- POST /devices {push_token, platform}
- GET /conversations/{id}/receipts → each member's delivered_seq and read_seq (chats ≤ \~32), or with ?seq= {delivered, read} counts (bigger groups, DD4)

Auth: token → user_id, device_id

### Entities

**Core**

- **message**: (conversation_id, seq) PK, client_msg_id, sender_id, body, created_at
- **conversation**: conversation_id, type (1:1 / group), head_seq, member_version; a 1:1 id = hash of both user ids, so it exists once
- **member**: (conversation_id, user_id), delivered_seq, read_seq; GSI on user_id (the user's conversation list, used by sync)
- **device**: (user_id, device_id), platform, push_token

**Used by the deep dives**

- **route** (Redis, DD1): route:{user_id} → {device_id: gateway_id}, plus tok:{device_id} → push_token for every registered device (DD3); gw:{id} liveness key, TTL 10 s
- **dedup row** (DD2): (conversation_id, client_msg_id) → seq, same partition, TTL 7 days
- **head cache** (Redis, DD3): head:{conversation_id} → head_seq; **member list cache** (Redis, DD4): members:{conversation_id}:{member_version} → user_ids

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · send:** each device keeps a WebSocket to a Chat server; a message is written to the Message DB (partition = conversation_id, sorted by time), then acked to the sender

**Core 2 · receive:** a recipient connected to the same server gets it pushed at once; others fetch messages newer than their last timestamp when they connect

**Core 3 · groups, receipts:** a group is a conversation with a member list; delivered / read events are stored and forwarded the same way

**Why start here:** the shortest path that covers the core requirements; make it clear first, then fix problems one at a time

**Problems:**

1. \~250M sockets sit on \~1,250 servers; a server can't find the recipient's server, so most messages wait for the next fetch
2. Timestamps from many servers don't give one order, retries create duplicates, and "newer than T" can skip a late write
3. Offline phones never learn a message arrived; a user's phone, laptop and web must each get every message
4. One message to a 500-member group means \~250 live deliveries and up to 1,000 receipts

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Connections: gateways + Redis routes

![Step 1 · DD1 Connections: gateways + Redis routes](diagrams/step-1.png)

#### DD1 · Reach the recipient's socket

**Problem:** a message must reach whichever of \~1,250 servers holds each recipient device within 200 ms; deploys and crashes must not lose messages

**Changed:** Chat servers split into WebSocket gateways (sockets only) and a stateless Chat service; routes in Redis

- Devices connect through an L4 load balancer to any gateway; the token is checked once; a heartbeat every \~30 s keeps mobile NAT open and finds dead sockets
- On connect the gateway sets route:{user_id}[device_id] = gateway_id; on disconnect it compare-and-deletes it (only if it still holds this gateway_id, so a fast reconnect survives); each gateway refreshes gw:{id} (TTL 10 s)
- Send: gateway → Chat service → Message store → read recipients' routes → one RPC per gateway with its device ids → sockets; the ack goes out after the RPCs answer or after \~100 ms, so a crash mid fan-out means no ack and the client resends (DD2 makes the resend safe and repeats the fan-out); a gateway that doesn't answer in time gets its devices a push (DD3), handed to APNs / FCM before the ack, so a crash after the ack loses nothing
- A route to a dead gateway (gw key expired) is skipped and compare-and-deleted; that device catches up at its next sync (DD3)
- Gateways keep nothing that matters: a lost socket only means "sync on reconnect"; logic deploys no longer drop sockets

**Size:** 250M sockets ÷ \~200k per gateway (\~20 KB each ≈ 4 GB) ≈ 1,250 gateways, run \~2,000 for zone loss and deploys; \~6M route reads/s at peak, batched per message, on a \~100-shard Redis cluster

**When things fail:** Chat service dies before the ack → the client resends and the fan-out runs again; a gateway dies → its \~200k devices reconnect with jittered backoff over \~30 s and sync; a Redis shard fails over → each gateway re-registers its own sockets on that shard when it sees the failover

**Trade-off:** I chose a Redis route table plus direct RPC because it's one batched lookup per message and needs no new system. Pub/sub (each gateway subscribes for its users) is better when many services push to users; I'd switch if presence and typing needed the same fan-out.

**In the interview:** "I split the chat servers into WebSocket gateways that only hold sockets and a stateless Chat service. On connect a gateway records in Redis which gateway holds that device; on disconnect it compare-and-deletes, so a fast reconnect survives. To deliver, Chat service stores the message, reads the recipients' routes in one batch, sends one RPC per gateway and acks after they answer or after about 100 ms, so a crash mid fan-out means no ack and a resend. A route to a dead gateway, whose 10 second liveness key expired, is skipped; its devices reconnect with jittered backoff over about 30 seconds and sync. I chose a Redis route table over pub/sub because it's one batched lookup and no new system; I'd switch if presence and typing needed the same fan-out. Here I'd do the math: 250M sockets at about 200k per gateway, about 20 KB each, is 1,250 gateways, so I run about 2,000; route reads peak near 6M a second on about 100 Redis shards."

### Step 2 · DD2 Ordering: per-conversation seq, dedup

![Step 2 · DD2 Ordering: per-conversation seq, dedup](diagrams/step-2.png)

#### DD2 · Same order everywhere, no duplicates

**Problem:** every device must show a conversation in the same order; flaky networks make clients resend; nothing may be lost or shown twice

**Changed:** the Message store keeps a head row and dedup rows per conversation partition; seq replaces timestamps

- Chat service reads head_seq and makes one conditional write in that partition (e.g. DynamoDB transaction): message at seq = head + 1, dedup row for client_msg_id, head = seq; only if the head is unchanged and no dedup row exists. Conflict → reread, retry. Seqs have no gaps: a device that sees 12 knows 11 exists
- The client tags each message with a client_msg_id (UUID) and resends until acked, up to 7 days (the dedup TTL); a resend hits the dedup row and gets the original seq back
- Delivery is at least once (socket and sync may both deliver); devices insert by (conversation_id, seq), so a repeat is a no-op
- A device keeps a cursor per conversation; seeing 15 when it has 12, it fetches seq > 12. The sender shows "pending" until the ack's seq places it

**Size:** \~1.5M writes/s at peak, one 3-item conditional write each; a busy group sends ≤ \~10/s, so conflicts are rare and no partition is hot; 15 TB/day ≈ 5.5 PB/year before replication

**When things fail:** Chat service dies after the write, before the ack → the resend returns the stored seq and repeats the head raise and fan-out (devices drop the repeat by seq); the write fails → nothing is stored (atomic), the client resends

**Trade-off:** I chose a gap-free seq per conversation because order only matters inside a conversation and sync becomes one range read. Snowflake-style time ids avoid the read-before-write and suit channels with thousands of messages/s; I'd switch if write conflicts appeared.

**In the interview:** "Order only matters inside a conversation, so each one has a gap-free seq instead of timestamps. Chat service reads the head and makes one conditional write in that partition: the message at head plus one, a dedup row for the client_msg_id, and the new head, only if the head is unchanged and no dedup row exists. The client resends until acked, so if Chat service dies after the write but before the ack, the resend hits the dedup row, gets the original seq and repeats the fan-out. Delivery is at least once, and devices insert by conversation and seq, so a repeat is a no-op. I chose this over Snowflake-style time ids because sync becomes one range read; I'd switch if write conflicts appeared. Here I'd do the math: 1.5M writes a second at peak, one 3-item write each, but a busy group sends at most 10 a second, so conflicts are rare."

### Step 3 · DD3 Offline + multi-device: cursor sync, push

![Step 3 · DD3 Offline + multi-device: cursor sync, push](diagrams/step-3.png)

#### DD3 · Catch up offline devices, notify them

**Problem:** phones are often offline; each of a user's devices must get every message once; offline phones need a notification

**Changed:** sync by device cursors against heads cached in Redis; Chat service sends pushes through APNs / FCM

- After each commit, before it reads routes for fan-out and before the ack, Chat service raises head:{conversation_id} in Redis (max-only, also on a dedup resend). No ack until the raise succeeds: a crash or a shard that doesn't answer means an error, and the client's resend raises it on the dedup path. A device that registered its route before the route read gets the message live; one that registers later syncs after the raise. The raise always writes back the max, even when it changes nothing (a resend), so it is replicated; each Redis shard runs two replicas, and the raise waits for one of them to confirm it (Redis WAIT 1, about 1 ms; WAIT covers only this connection's writes); a timeout counts as a failed raise. A missing head key falls back to conversation.head_seq in the store and is refilled with a max-only update
- On connect the gateway registers the route first, then the device sends its cursors; Chat service reads the user's member rows by user_id (no cursor yet, e.g. a new device or a new group → start at head − 50; older history comes from GET …/messages?before_seq), MGETs the heads, returns every conversation's read_seq and, per conversation with head > cursor, returns seq > cursor oldest-first, 50 per page, plus a "more" flag
- Every device in route:{user_id} gets each message, the sender's other devices too; read_seq goes to them, live or in the sync answer, so badges clear everywhere
- Devices with no live socket (a tok field with no route field), or on a gateway that didn't answer in time → Chat service takes their push_token from the same route read and calls APNs / FCM with collapse id = conversation_id, badge = unread. A client treats any push as 'sync now'; for a gateway that timed out the push is silent and always sent, whatever the group size (DD4). Push is a hint: sync on open or reconnect guarantees delivery. POST /devices writes the token to both the device row and route:{user_id}; a missing route key is rebuilt from the device rows

**Size:** \~10 reconnects per user per day ≈ 58k syncs/s avg, \~150k at peak × \~50 conversations ≈ 7.5M pipelined head reads/s (MGET on head:{conversation_id}) + \~1.5M head writes/s, each waiting \~1 ms for one of its shard's two replicas (three copies per shard; cheap, since heads are small keys); ≈ 9M head ops/s at an assumed \~100k ops/s per shard ≈ 90 more shards, so the Redis cluster grows from \~100 to \~200 shards; push tokens add an assumed \~1B registered devices × \~200 B ≈ 200 GB, \~1 GB per shard; \~30% of \~6M deliveries/s to offline devices ≈ 2M APNs / FCM calls/s at peak (the collapse id keeps one notification per conversation on the phone; it doesn't cut our call rate)

**When things fail:** a raise fails → no ack, the client resends and the dedup path raises it; a Redis shard fails over → sends to that shard's conversations error while the failover runs (about the cluster's node timeout, \~5-15 s) and are resent, delayed but never reordered; WAIT 1 makes a lost raise rare (it is lost only if the replica that confirmed it is not the one promoted), and a head left behind only delays that conversation's sync until its next send raises the head past it; one replica dies → the other confirms, nothing pauses; a push is lost → the message shows at next open

**Trade-off:** I chose device-held cursors against cached heads because it needs no per-device server state or extra write per delivery. A per-device inbox of pending ids is better for thin clients without local storage; I'd switch if most sessions were storage-less web.

**In the interview:** "Each device keeps a cursor per conversation. After each commit, before reading routes and before the ack, Chat service raises the conversation's head in Redis with a max-only update, so a device gets the message live or syncs after the raise. There is no ack until the raise succeeds; if Redis fails, the client resends and the dedup path raises it. Each raise waits for one of its shard's two replicas, so a failover almost never loses one, and one dead replica stops nothing. On connect, Chat service reads the user's member rows, MGETs the heads and returns messages newer than each cursor, 50 per page; a new device starts at head minus 50. Offline devices get an APNs or FCM push, which the client treats as sync now. I chose device cursors over a per-device inbox because the server keeps no per-device state; I'd switch for storage-less web clients. Here I'd do the math: 150k syncs a second at peak times 50 conversations is 7.5M head reads a second."

### Step 4 · DD4 Groups: fan-out per gateway, receipt cursors

![Step 4 · DD4 Groups: fan-out per gateway, receipt cursors](diagrams/step-4.png)

#### DD4 · 500-member groups and their receipts

**Problem:** a 500-member group message goes to \~250 online devices; per-message receipts would be \~1,000 events

**Changed:** member lists cached; fan-out batched per gateway; receipts are per-member cursors

- Stored once, never copied per member. Member lists are cached keyed by member_version, which the head row read on every send (DD2) carries, so a removed member is never sent to
- One pipelined HGETALL of members' routes, grouped by gateway → \~250 RPCs in parallel; offline members get a push from Chat service; groups > \~100 show notifications only for mentions and the first unread, but devices on a gateway that timed out always get a silent sync-now push (DD3)
- Receipts: "delivered / read up to N" raises delivered_seq / read_seq in the member row; the Chat service batches them per (group, member) for 2 s; one write covers every older message
- Groups ≤ \~32 forward receipts live to the sender, and a sender's device that was offline asks GET …/receipts when it opens the chat; bigger groups show read counts on demand (GET …/receipts?seq=), computed from the members' read_seq

**Size:** a busy 500-member group at 1 msg/s → \~250 socket sends/s, ≤ 500 ÷ 2 s ≈ 250 cursor writes/s on its partition; overall at most a delivered and a read cursor write per recipient per message, one when both land in the same 2 s (read implies delivered): \~6M deliveries/s ÷ \~1.25 devices ≈ 4.8M recipients/s, so ≤ \~10M small member-row writes/s at peak before the 2 s batch folds busy groups, several times DD2's 1.5M message writes/s, so the store is sized for receipts too

**When things fail:** a gateway that doesn't answer within \~100 ms → its devices get a silent push whatever the group size, and the client treats any push as 'sync now'; member cache lost → reload by member_version; an instance dies → ≤ 2 s of receipts lost, covered by the member's next one (cursors are cumulative)

**Trade-off:** I chose one stored copy plus a route lookup per member because groups cap at 500 and most deliveries go to live sockets. Pub/sub per group (gateways subscribe for their members) is better for channels with tens of thousands of members; I'd switch if the cap rose past a few thousand.

**In the interview:** "A group message is stored once, never copied per member. Member lists are cached by member_version from the head row, so a removed member is never sent to. Chat service reads all members' routes in one pipeline, groups them by gateway and sends the RPCs in parallel. Receipts are per-member cursors batched for 2 seconds, so one write covers every older message. Groups up to 32 forward receipts live; bigger ones fetch read counts on demand, computed from the cursors. A gateway that doesn't answer within 100 ms gets its devices a silent sync-now push, even in big groups that notify only on mentions. A dead instance loses at most 2 seconds of receipts, which the next cumulative cursor covers. I chose one stored copy plus route lookups over pub/sub per group because groups cap at 500; I'd switch past a few thousand members. Here I'd do the math: a busy 500-member group at one message a second is about 250 socket sends and at most 250 cursor writes a second; fleet-wide receipts reach about 10M small writes a second, so they, not messages, size the store."
