# Google Docs · system design, step by step

**Company tags:** `Google` `Amazon` `Microsoft` `Netflix`

Whiteboard (Claude artifact): https://claude.ai/artifact/Q9civRFpPo1PBwMrBH7PeZ · PDF: [google-docs.pdf](google-docs.pdf)

> Part 2 · Design: one sequencer per doc orders every edit; clients apply their own edits instantly

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. Users should be able to create new documents
2. Multiple users should be able to edit the same document concurrently
3. Users should be able to view each other's changes in real time
4. Users should be able to see the cursor position and presence of other users

Below the line (covered in the deep dives): offline editing, sharing and permissions, version history

Out of scope: comments and suggestions, images and tables, export, search inside docs

### Non-functional requirements

- **Low latency:** your own typing shows instantly (applied locally); other people's edits appear in < 200 ms (p95, same region)
- **Convergence:** everyone ends up with exactly the same document, whatever order edits arrive in; no edit is lost
- **Durability:** an edit the server has acknowledged is never lost; if a whole region fails, the last few seconds of unreplicated edits are resent or kept as a local copy
- **High availability:** editing 99.99%; cursors and presence may degrade first
- **Scale:** 100M daily users; \~5M docs open at peak, most with 1–3 editors, up to \~100 editors on one doc; \~5M edit ops/s at peak

### API

**Core**

- POST /docs {title} → doc_id (create a doc)
- GET /docs/{id} → title, your role, doc_token (open a doc)
- WebSocket /docs/{id}/live, doc_token in the first message (edit together in real time):
  - client → server: op {client_id, seq, base_rev, ops: insert / delete at a position}
  - server → client: ack {seq, rev} · remote op {rev, author, client_id, seq, ops} · on join: snapshot + rev + your last applied seq
  - both ways: cursor {user_id, rev, position, selection} · join / leave
- GET /docs/{id}/ops?since=rev → ops missed while disconnected

**Below the line**

- POST /docs/{id}/share {user, role} · GET /docs/{id}/revisions

Auth: user session for HTTP; the WebSocket uses the short-lived doc_token (never in the URL, so it stays out of logs)

### Entities

**Core**

- **document**: doc_id PK, owner_id FK, title, created_at, home_region
- **doc_acl**: (doc_id, user_id) PK, role (owner / editor / viewer)
- **operation** (op log): (doc_id, rev) PK (a hot doc's item holds a short rev range from rev, with these fields per rev); author_id, client_id, client_seq, ops, created_at (a new owner's takeover record is a row with its epoch and no ops)
- **snapshot**: (doc_id, rev) PK → S3 key of the full document at that rev (written by the doc's owner), with the client_id → last seq map; the newest row is the one a doc opens from

**Used by the deep dives**

- **shard map** (etcd): \~16k shards; shard → collab server, epoch; one lease per server, not per doc
- **client_seq**: (doc_id, client_id) → last applied seq, for dedupe (in the owner's memory; saved in each snapshot)

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · create:** client → Document service (auth, rate limit) creates the doc in Document DB (DynamoDB: document, doc_acl and the op log are tables in this one store, all key lookups)

**Core 2–4 · edit together:** each client opens a WebSocket to the Collaboration service. Every keystroke is sent as an operation (insert / delete at a position); the server applies it to its copy, appends it to the op log table and sends it to everyone else in the doc. Cursor moves are sent the same way

**Why start here:** the shortest path that covers all four core requirements; make it clear first, then fix problems one at a time

**Problems:**

1. Two people editing at once send positions that no longer match after the other's edit: text lands in the wrong place and copies diverge; cursors are chatty and drift the same way
2. With many Collaboration servers, editors of one doc can land on different servers, so nothing decides the order of its edits
3. The op log grows forever, opening a doc means replaying all of it, and a dropped connection loses edits or applies them twice
4. Anyone with the doc id can join; laptops go offline; users are worldwide

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Concurrent edits and cursors: add OT

![Step 1 · DD1 Concurrent edits and cursors: add OT](diagrams/step-1.png)

#### DD1 · Concurrent edits and cursors with OT

**Problem:** Alice inserts "X" at position 5 while Bob deletes position 2. Applied as sent, Alice's insert lands one character off on Bob's screen and the copies diverge; cursors drift the same way and are far chattier than edits

**Added:** an OT engine in the Collaboration service; the client keeps its unacknowledged edits; cursors and presence in the server's memory

- The server is the single sequencer for a doc: every accepted op gets the next revision number (rev)
- The client sends each op with base_rev, the last rev it had seen. The server transforms it against every op applied since then (Bob's delete before position 5 moves Alice's insert to 4), applies it and broadcasts it with its new rev
- The client keeps one op in flight and buffers the rest, merging buffered keystrokes into one op. Incoming ops are transformed against its pending ones, so its own typing never waits (the Jupiter model Google Docs uses). Cost: a transform is O(ops since base_rev); a client far behind catches up and rebases its pending ops before it resends (DD3)
- Cursors are positions at a rev, so they're transformed with every later op (except the sender's own, which the position already counts) and stay on the right character. They are never stored: the client sends one only when it moves, at most \~10/s; the server coalesces them and broadcasts every \~50–100 ms. Presence is the live connections, with a \~10 s heartbeat; a client silent for \~30 s is dropped

**When things fail:** a transform bug makes copies diverge silently → every 200 revs (and on idle) the server sends (rev, hash of its copy); a client at that rev compares its confirmed state and reloads on mismatch. A background task hashes, not the ack path: ≤ \~25k/s fleet-wide (5M ops/s ÷ 200). The server fails over → presence is empty until reconnecting clients resend their cursor; under load, cursor rate is cut first

**Trade-off:** I chose OT because there is already one server per doc to order edits, and documents stay compact (no per-character ids or tombstones). A CRDT (Yjs, Automerge) also works and is better for peer-to-peer or long offline editing; I'd switch if offline-first became a core requirement.

**In the interview:** "The doc's server is its single sequencer: every accepted op gets the next rev. The client sends each op with base_rev; the server transforms it against ops applied since, so Bob's delete at 2 moves Alice's insert at 5 to 4, then assigns the rev and broadcasts. The client keeps one op in flight, buffers the rest, and transforms incoming ops against its pending ones, so its typing never waits. Cursors are positions at a rev, so they're transformed too; they never touch storage, and the server coalesces them and broadcasts every 50 to 100 ms. I chose OT over a CRDT because I already have one server per doc and docs stay compact; I'd switch if offline-first became core. The scary failure is a transform bug that silently diverges copies, so every 200 revs the server sends a hash and a client at that rev reloads on mismatch. Here I'd do the math: 5M ops a second over 200 is at most 25k hashes a second."

### Step 2 · DD2 One sequencer per doc: add WebSocket gateway, etcd

![Step 2 · DD2 One sequencer per doc: add WebSocket gateway, etcd](diagrams/step-2.png)

#### DD2 · One sequencer per document

**Problem:** OT needs one place that orders a doc's edits, but there are \~1k Collaboration servers and connections land anywhere

**Added:** WebSocket gateway, a shard map in etcd

- Each open doc is owned by one Collaboration server, which keeps it in memory and orders its edits
- hash(doc_id) picks one of \~16k shards; etcd holds shard → server, epoch plus one lease per server, not \~5M per-doc keys
- The WebSocket gateway caches the shard map (watch) and routes each doc's connections to its owner
- Size: \~1k servers × \~5k open docs (\~0.5–5 GB of state, \~5k ops/s each); one server easily handles a 100-editor doc. Sockets: assume \~2 editors per open doc → \~10M sockets, \~10k per Collaboration server; at an assumed \~100k sockets per gateway node that is \~100 gateway nodes. Fan-out: 5M ops/s × 1 to 2 other editors ≈ 5 to 10M outbound messages/s, plus acks; cursors stay cheap because they are coalesced to one broadcast per doc every 50 to 100 ms
- Fencing: an owner always writes its last rev + 1, as a put only if that (doc_id, rev) is absent. A new owner first appends a takeover record at the next rev, so a server that lost its shard (GC pause) hits an existing rev on its next put, fails and drops the doc. If the takeover put itself finds the rev taken (the old owner got one last op in), the new owner rereads the log and retries at the new end

**When things fail:**

- Collaboration server dies → its lease expires (\~5 s) and a controller (the Collaboration server holding an etcd leader lease) reassigns its shards with higher epochs; the new owner loads snapshot + recent ops and writes its takeover record when clients reconnect, and clients resend unacked ops (DD3)
- etcd down → cached maps keep routing and owners keep serving; only reassignment waits

**Trade-off:** I chose an etcd shard map with epochs because it is tiny, rarely changes and gives one owner per doc. Consistent hashing in the gateways without a coordinator is simpler to run, but two servers can briefly both own a doc during membership changes; I'd use it only if edits were CRDTs, where order doesn't matter.

**In the interview:** "OT needs one owner per doc to order its edits, across about 1k servers. I hash doc_id into about 16k shards; etcd holds shard to server plus an epoch, with one lease per server. The WebSocket gateway caches that map and routes a doc's sockets to its owner. I chose etcd with epochs over coordinator-free consistent hashing because that can briefly give a doc two owners during membership changes, which is only safe with CRDTs. If a server dies, its lease expires in about 5 seconds and its shards move with a higher epoch; clients reconnect and resend unacked ops. A stale owner after a GC pause can't append: every put needs its rev to be absent, and the new owner writes a takeover record at the next rev first. Here I'd do the math: 5M open docs over 1k servers is about 5k docs and 5k ops a second each, so a 100-editor doc is easy; at about 2 editors per doc that's 10M sockets, about 100 gateway nodes."

### Step 3 · DD3 Storage and reconnects: DynamoDB op log, owner snapshots to S3

![Step 3 · DD3 Storage and reconnects: DynamoDB op log, owner snapshots to S3](diagrams/step-3.png)

#### DD3 · Durable op log, snapshots and exactly-once resends

**Problem:** \~5M ops/s must be stored in order without loss; replaying a doc's whole history on open is too slow; a dropped connection must not lose an edit or apply it twice

**Added:** the op log table keyed (doc_id, rev) with a put-if-absent; Snapshot store (S3), written by the doc's owner; dedupe by (client_id, seq)

- Every op: apply in memory, write to the op log, only then ack and broadcast, so nobody sees an unstored op. The write is one single-item DynamoDB put of (doc_id, last rev + 1), only if absent: that orders the ops, and with DD2's takeover record it also fences. No head row is updated per op
- A doc has one write in flight; ops that queue behind it (a hot doc) go into the next item as a rev range, which keeps a 100-editor doc under the \~1k writes/s per partition. Most docs see \~1 op/s, so this saves little; the cost lever is the single-item put
- Every \~1,000 ops or on idle, the owner writes the full doc from memory (with its client_id → last seq map) to S3 and adds a snapshot row. Opening = newest snapshot + later ops
- Reconnect: the client sends its last rev and pages through the ops it missed (GET /ops?since=rev), applies them, transforms its pending ops against them and resends them with the same (client_id, seq). It holds only one op in flight plus one merged buffer, so even a gap of thousands of ops is one quick linear pass. The owner keeps the last applied seq per client (after a failover, rebuilt from the snapshot's map plus later ops), so a repeat is acked again, not applied; a missed op with the client's own seq counts as its ack
- Size: \~1.5M ops/s average × \~300 B ≈ 40 TB/day; DynamoDB keeps \~3 days (every idle doc has a newer snapshot); S3 keeps each doc's latest few snapshots plus one a day (version history). \~1.5M ops/s is an assumed average (about 30% of the 5M peak). Snapshots: 5M ops/s ÷ 1,000 ≈ 5k PUTs/s at peak, up to \~8k with idle-doc snapshots (assumed); even 8k/s all day ≈ 690M PUTs × $0.005 per 1k ≈ $3.5k/day. Cost, the biggest bill: a two-item transaction per op (op + head row) is 4 write units, ≈ 20M/s ≈ $1.08M/day on demand at peak; one put per op is 1 unit, ≈ 5M/s ≈ $270k/day at peak, and at the \~1.5M ops/s average ≈ $81k/day

**When things fail:** op-log write fails → nothing was acked; the owner reloads from the log and the client resends the same (client_id, seq). The rev already exists → another owner took the doc; this server drops it and its clients reconnect to the new owner. Owner dies before a snapshot → the new owner replays ≤ \~1,000 ops

**Trade-off:** I chose owner-memory snapshots because the owner holds the exact doc at a known rev: one S3 PUT, no reads. A snapshot worker reading the log is better when serializing big docs steals owner CPU; I'd split it out if snapshots hit owner p99.

**In the interview:** "Every op is applied in memory, written to the op log, then acked and broadcast. The write is one DynamoDB put of doc_id and my last rev plus one, only if absent: that gives ordering, and the new owner's takeover record at the next rev fences a stale one. I chose that over a transaction with a head row: just as safe, a quarter of the write units. A hot doc batches queued ops into one item. Every 1,000 ops the owner dumps the doc from memory to S3. On reconnect the client fetches what it missed, rebases its pending ops and resends them with the same client_id and seq; the owner keeps the last seq per client, so a repeat is acked, not applied twice. Here I'd do the math: a transaction per op is 20M write units a second, about 1.08M dollars a day at peak; one put per op is 5M, and at the 1.5M a second average about 81k dollars a day."

### Step 4 · DD4 Access, offline and regions: doc tokens, IndexedDB, home region

![Step 4 · DD4 Access, offline and regions: doc tokens, IndexedDB, home region](diagrams/step-4.png)

#### DD4 · Access control, offline edits and multi-region

**Problem:** only allowed users may open or edit a doc, even if access changes mid-session; laptops go offline for hours; a doc's editors can be worldwide, and a region can fail

**Added:** doc tokens; pending ops in IndexedDB; a home region per doc with an async replica

- Opening a doc checks the ACL in Document service and returns a short-lived doc token with the user's role and the doc's home region; the WebSocket gateway verifies it locally, which is enough to find the home region and reject forged tokens. The token alone doesn't grant editing: when a connection joins, the owner first registers it, then reads that user's current row in doc_acl once (so a revoke during the join either shows in the read or finds the connection to close), and rejects viewer ops
- When access changes, Document service commits doc_acl, then finds the owner (shard map) and tells it to close that connection, retrying until it answers. In case that call is lost in a crash, the owner also re-reads each open connection's row every \~10 min (10M ÷ 600 s ≈ 17k reads/s). If the user reconnects with the old token, the owner reads the new row and refuses; a new owner after a crash does the same read for every connection that joins
- Offline: the client saves pending ops in IndexedDB, each with (client_id, seq), and resends them on reconnect as in DD3, while the op log still holds the missed ops (\~3 days). Offline longer: the client's version is saved as a copy of the doc; the UI warns when edits haven't synced for a while
- Multi-region: each doc's owner runs in its home region (in the token; etcd per region), remote users' nearest gateway forwards there, and Document DB (docs, ACLs, op log) and snapshots replicate async to a second region while clients keep acked ops in IndexedDB for about a minute, far above the few seconds of replication lag the NFR allows (lag is alarmed above \~10 s)
- Size: the offline limit is the op log's \~3 days, \~120 TB at \~40 TB/day (DD3); remote editors see others' edits \~100 to 200 ms later, their own instantly

**When things fail:** region loss → failover is an explicit operator decision, so a lost link or a failed second region never stops editing in a healthy home region. It first fences the old region where it can (stops its gateways, so its owners get no ops), then DNS moves clients to the second region; a new owner loads the latest replicated snapshot + ops and writes its takeover record. Clients reload, and any of their acked ops past the owner's last seq for them (the lost few seconds) is kept as a local copy to re-apply. Risk: if the old region is alive but can't be reached to fence it, its owners may accept ops the new region never sees; that small window is the accepted cost of async replication. Browser data cleared before syncing → those edits are lost

**Trade-off:** I chose one home region per doc because OT needs a single sequencer and local apply hides the extra \~100–200 ms for remote editors. Region-local CRDT writers are better when a doc's editors span continents all day; I'd switch if remote editors often complained about latency.

**In the interview:** "Opening a doc checks the ACL and returns a short-lived doc token with the role and the home region, so the gateway checks it locally. The doc's owner also reads the current ACL row when a connection joins, so after a revoke closes the socket, reconnecting with the old token fails. Offline edits sit in IndexedDB with client_id and seq and are resent like any reconnect, as long as the op log still has the missed ops; past 3 days I save the client's version as a copy. For regions, each doc's sequencer runs in its home region, the nearest gateway forwards there, and the log replicates async to a second region. I chose one home region over region-local CRDT writers because OT needs one sequencer; I'd switch if remote editors complained. An operator decides on failover, which fences the old region first; the new owner resumes from the replica, and a client's acked ops it lacks become a local copy. Here I'd do the math: 3 days of op log at 40 TB a day is about 120 TB, and remote editors see edits 100 to 200 ms late."

**If there's time:**

- A Redis presence store, if thousands of viewers watch one doc or presence shows in doc lists
- Moving a doc's home region, while idle, to where most of its editors are
- Archiving old ops to cheap storage, so long-offline edits can merge instead of becoming a copy
