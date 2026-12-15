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
  - server → client: ack {seq, rev, replicated_rev, epoch} · remote op {rev, author, client_id, seq, ops} · on join: snapshot + rev
  - both ways: cursor {user_id, position, selection} · join / leave
- GET /docs/{id}/ops?since=rev → ops missed while disconnected

**Below the line**

- POST /docs/{id}/share {user, role} · GET /docs/{id}/revisions

Auth: user session for HTTP; the WebSocket uses the short-lived doc_token (never in the URL, so it stays out of logs)

### Entities

**Core**

- **document**: doc_id PK, owner_id FK, title, created_at, home_region
- **doc_acl**: (doc_id, user_id) PK, role (owner / editor / viewer)
- **operation** (op log): (doc_id, rev) PK (a hot doc's item holds a short rev range from rev); author_id, client_id, client_seq, ops, created_at
- **snapshot**: (doc_id, rev) PK → S3 key of the full document at that rev (written by the doc's owner), with the client_id → last seq map

**Used by the deep dives**

- **doc_head** (DynamoDB, beside the op log): doc_id → latest_rev, snapshot_rev, epoch, failover_rev, failover_epoch
- **shard map** (etcd): \~16k shards; shard → collab server, epoch; one lease per server, not per doc
- **client_seq**: (doc_id, client_id) → last applied seq, for dedupe (in the owner's memory; saved in each snapshot)

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · create:** client → API gateway → Document service creates the doc in Document DB

**Core 2–4 · edit together:** each client opens a WebSocket to the Collaboration service. Every keystroke is sent as an operation (insert / delete at a position); the server applies it to its copy, appends it to the Op log and sends it to everyone else in the doc. Cursor moves are sent the same way

**Why start here:** the shortest path that covers all four core requirements; make it clear first, then fix problems one at a time

**Problems:**

1. Two people editing at once send positions that no longer match after the other's edit: text lands in the wrong place and copies diverge
2. With many Collaboration servers, editors of one doc can land on different servers, so nothing decides the order of its edits
3. The op log grows forever and opening a doc means replaying all of it
4. Cursor updates are chatty and point at the wrong place once text shifts
5. A dropped connection loses edits; anyone with the doc id can join; users are worldwide

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Concurrent edits: add OT

![Step 1 · DD1 Concurrent edits: add OT](diagrams/step-1.png)

#### DD1 · Concurrent edits with OT

**Problem:** Alice inserts "X" at position 5 while Bob deletes position 2. Applied as sent, Alice's insert lands one character off on Bob's screen and the copies diverge

**Added:** an OT engine in the Collaboration service; the client keeps its unacknowledged edits

- The server is the single sequencer for a doc: every accepted op gets the next revision number (rev)
- The client sends each op with base_rev, the last rev it had seen. The server transforms it against every op applied since then (Bob's delete before position 5 moves Alice's insert to 4), applies it and broadcasts it with its new rev
- The client keeps one op in flight and buffers the rest, merging buffered keystrokes into one op. Incoming ops are transformed against its pending ones, so its own typing never waits (the Jupiter model Google Docs uses)
- Cursors are positions too, so they're transformed with every op and stay on the right character
- Cost: a transform is O(ops since base_rev); a client far behind re-syncs from a snapshot (DD3)

**When things fail:** a transform bug makes copies diverge silently → every 200 revs (and on idle) the server sends (rev, hash of its copy); a client at that rev compares its confirmed state and reloads on mismatch. A background task hashes, not the ack path: one hash per 200 revs per doc, ≤ \~25k/s fleet-wide (5M ops/s ÷ 200)

**Trade-off:** I chose OT because there is already one server per doc to order edits, and documents stay compact (no per-character ids or tombstones). A CRDT (Yjs, Automerge) also works and is better for peer-to-peer or long offline editing; I'd switch if offline-first became a core requirement.

**In the interview:** "The doc's server is the single sequencer: each op carries base_rev, the server transforms it against ops since then and assigns the next rev, and clients transform incoming ops against their pending ones so typing never waits."

### Step 2 · DD2 One sequencer per doc: add WebSocket gateway, etcd

![Step 2 · DD2 One sequencer per doc: add WebSocket gateway, etcd](diagrams/step-2.png)

#### DD2 · One sequencer per document

**Problem:** OT needs one place that orders a doc's edits, but there are \~1k Collaboration servers and connections land anywhere

**Added:** WebSocket gateway, a shard map in etcd

- Each open doc is owned by one Collaboration server, which keeps it in memory and orders its edits
- hash(doc_id) picks one of \~16k shards; etcd holds shard → server, epoch plus one lease per server (lease line not drawn), not \~5M per-doc keys
- The WebSocket gateway caches the shard map (watch) and routes each doc's connections to its owner
- Size: \~1k servers × \~5k open docs (\~0.5–5 GB of state, \~5k ops/s each); one server easily handles a 100-editor doc
- Fencing: every op-log write is conditional on rev = last + 1 and on the shard epoch in doc_head being ≤ the writer's, so a server that lost its shard (GC pause) can't append once the new owner has written

**When things fail:**

- Collaboration server dies → its lease expires (\~5 s) and a controller reassigns its shards with higher epochs; the new owner loads snapshot + recent ops when clients reconnect, and clients resend unacked ops (DD5)
- etcd down → cached maps keep routing and owners keep serving; only reassignment waits

**Trade-off:** I chose an etcd shard map with epochs because it is tiny, rarely changes and gives one owner per doc. Consistent hashing in the gateways without a coordinator is simpler to run, but two servers can briefly both own a doc during membership changes; I'd use it only if edits were CRDTs, where order doesn't matter.

**In the interview:** "I hash docs into \~16k shards, keep shard → server with an epoch in etcd, and gateways route each doc's sockets to its single owner; epoch-checked op-log writes stop a stale owner after a GC pause."

### Step 3 · DD3 Storage: DynamoDB op log, owner writes snapshots to S3

![Step 3 · DD3 Storage: DynamoDB op log, owner writes snapshots to S3](diagrams/step-3.png)

#### DD3 · Durable op log and snapshots

**Problem:** \~5M ops/s must be stored in order without loss, and replaying a doc's whole history on open is too slow

**Added:** Op log in DynamoDB; Snapshot store (S3), written by the doc's owner

- Every op: apply in memory, write to the op log, only then ack and broadcast, so nobody sees an unstored op
- The write is one DynamoDB transaction: put (doc_id, rev) if absent, and update doc_head only if latest_rev = rev − 1 and epoch ≤ mine, so ordering and fencing come from the DB. Hot docs (> \~50 ops/s) batch \~10 ms of ops into one item covering a rev range, under the \~1k writes/s per partition
- Every \~1,000 ops or on idle, the owner writes the full doc from memory (with its client_id → last seq map) to S3 and records snapshot_rev in doc_head. Opening = latest snapshot + later ops
- Snapshots: \~5–8k PUTs/s at peak (5–8/s on each of \~1k owners) × 100 KB–1 MB ≈ 0.5–8 GB/s into S3; ≤ \~$3.5k/day in PUTs (691M/day × $0.005/1k)
- Size: \~1.5M ops/s average × \~300 B ≈ 40 TB/day; DynamoDB keeps \~3 days (every idle doc has a newer snapshot); S3 keeps each doc's latest few snapshots plus one a day (version history)
- Cost, the biggest bill: 5M two-item transactions/s ≈ 20M write units/s (transactions cost double) ≈ $1.08M/day on demand at peak, $0.32M/day at the 1.5M ops/s average ($0.625/M WRU), so reserved capacity, several times cheaper

**When things fail:** op-log write fails → nothing was acked; the owner reloads from the log and the client resends the same (client_id, seq). Owner dies before a snapshot → the new owner replays ≤ \~1,000 ops

**Trade-off:** I chose owner-memory snapshots because the owner holds the exact doc at a known rev: one S3 PUT, no reads. A snapshot worker reading the log is better when serializing big docs steals owner CPU; I'd split it out if snapshots hit owner p99.

**In the interview:** "Each op is a conditional DynamoDB write keyed by doc and rev before I ack it; every \~1,000 ops or on idle the owner dumps the doc from memory to S3, so opening is a snapshot plus a few ops."

### Step 4 · DD4 Cursors and presence: in the owner's memory

![Step 4 · DD4 Cursors and presence: in the owner's memory](diagrams/step-4.png)

#### DD4 · Cursors and presence

**Problem:** cursor moves happen far more often than edits; sending each one to everyone wastes bandwidth, and storing them is pointless

**Added:** nothing new: cursors and presence live in the owning Collaboration server's memory

- Cursors and selections are ephemeral: never written to the op log
- The client sends a cursor only when it moves, at most \~10/s (latest only); \~2/s each in practice ≈ \~20k/s per server
- The owner coalesces them and broadcasts every \~50–100 ms, so fan-out is per tick, not per move
- A cursor is a position at a rev and is transformed by later ops (DD1), so it doesn't drift when others type above it
- Who is here = the owner's live connections, with a heartbeat every \~10 s; a silent client is dropped after \~30 s

**When things fail:** owner fails over → presence is empty for a moment until reconnecting clients resend their cursor; editing is unaffected. Under load, cursor rate is the first thing cut

**Trade-off:** I chose the owner's memory because every editor is already connected there, losing cursors is harmless, and there's nothing extra to run. A Redis presence store with pub/sub is better when thousands of viewers watch one doc or presence shows outside the doc (doc lists); I'd add it then.

**In the interview:** "Cursors never touch storage: the owner keeps them in memory, transforms them with each op and broadcasts a coalesced batch every 50–100 ms; after a failover clients just resend their cursor."

### Step 5 · DD5 Reconnects and offline: add IndexedDB, dedupe

![Step 5 · DD5 Reconnects and offline: add IndexedDB, dedupe](diagrams/step-5.png)

#### DD5 · Reconnects and offline edits

**Problem:** networks drop and laptops close; edits typed in the meantime must not be lost or applied twice

**Added:** a local store in the client (IndexedDB); dedupe in the Collaboration service

- The client saves unacknowledged ops in IndexedDB, each with (client_id, seq)
- On reconnect it sends its last rev; the server returns the ops it missed; the client transforms its pending ops against them and resends
- The server keeps the last applied seq per client_id (after a failover, rebuilt from the snapshot's map plus later ops); a repeat is acked again, not applied. A missed op with the client's own (client_id, seq) counts as its ack
- Long offline, within the \~3 days of op log: ≤ \~1,000 missed ops are composed into one op the client transforms against once; a bigger gap (\~259k ops over 3 days) loads the latest snapshot + later ops (DD3) and resends pending ops; the server composes base_rev..head into one op off the sequencer and transforms them once. Offline longer: the client's version is saved as a copy of the doc
- Edits can still clash in meaning (both rewrote one paragraph); OT keeps the text consistent and version history lets users restore either

**When things fail:** browser data cleared before reconnecting → those edits are lost; the UI warns when edits haven't synced for a while

**Trade-off:** I chose saving a > 3-day offline version as a copy because it is rare, never silently merges stale edits, and avoids keeping ops forever. Archiving old ops to cheap storage and merging is better for offline-first products; I'd switch if many users came back after days and complained about copies.

**In the interview:** "Pending ops sit in IndexedDB with (client_id, seq); on reconnect I fetch ops since my last rev, transform and resend, and the server's per-client seq makes resends idempotent. Past three days offline, I save a copy."

### Step 6 · DD6 Access control and multi-region

![Step 6 · DD6 Access control and multi-region](diagrams/step-6.png)

#### DD6 · Access control and multi-region

**Problem:** only allowed users may open or edit a doc, even if access changes mid-session; a doc's editors can be worldwide

**Added:** doc tokens; a home region per doc

- Opening a doc checks the ACL in Document service and returns a short-lived doc token with the user's role and the doc's home region; the WebSocket gateway verifies it without calling anything
- The owner rejects viewer ops; when access is removed, Document service finds the owner (shard map) and tells it to close that connection
- Each doc has a home region where its owner runs; etcd runs per region. Remote users connect to their nearest gateway, which forwards to the home region in the token; their own typing still shows instantly, others' edits arrive \~100–200 ms later
- When most editors are elsewhere, the doc's home moves there while idle
- Op log and snapshots replicate async to a second region. Acks carry replicated_rev = highest rev acked ≥ \~1 s ago, checked by one sampled doc_head probe per server per second (\~1k reads/s, not a \~$54k/day per-doc poll), held back by the max lag of the last \~10 s + \~1 s. Clients keep acked ops in IndexedDB until replicated

**When things fail:** region loss → DNS moves clients to the second region's gateways; the new owner loads the latest replicated snapshot + ops and resumes from the last replicated rev R, bumping the epoch and recording failover_rev = R, failover_epoch; clients at last rev ≤ R resend; one with epoch < failover_epoch and last rev > R reloads at R and keeps its ops past R as a local copy to re-apply (bounded: region loss only, ≤ a few seconds of edits)

**Trade-off:** I chose one home region per doc because OT needs a single sequencer and local apply hides the extra \~100–200 ms for remote editors. Region-local CRDT writers are better when a doc's editors span continents all day; I'd switch if remote editors often complained about latency.

**In the interview:** "The doc token carries role and home region, so gateways check access without a call; each doc's sequencer runs in its home region, and clients keep acked ops until replicated_rev shows they reached the second region."
