# Dropbox · system design, step by step

**Company tags:** `Harvey` `Databricks`

Whiteboard (Claude artifact): https://claude.ai/artifact/Ht4agu3u74qFAv1ih96tpp · PDF: [dropbox.pdf](dropbox.pdf)

> Part 2 · Design: bytes go straight to S3 in chunks; a change log per namespace keeps devices in sync

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. Users should be able to upload a file from any device
2. Users should be able to download a file from any device
3. Users should be able to share a file with other users and view the files shared with them
4. Users can automatically sync files across devices

Out of scope: editing files, viewing files without downloading them

### Non-functional requirements

- **Availability over consistency:** a change may take a few seconds to show on other devices, but every device ends up with the same files
- **Fast sync:** a change reaches the other online devices (the owner's and those it's shared with) within seconds
- **Large files:** up to 50 GB; an interrupted upload or download resumes where it stopped
- **Durability:** once an upload is confirmed, the file is never lost
- **Scale:** 500M users, 100M daily users; \~200M uploads/day (\~2.5k/s), most small; exabytes stored

### API

**Core**

- POST /files {name, parent_id, size, chunk_hashes, file_id?, based_on_version?} → file_id, version (no file_id = new file; with it = new version of that file)
- POST /files/{id}/versions/{v}/upload-urls {chunk hashes} → presigned PUTs for the next \~100 missing chunks · POST …/complete
- GET /files/{id}/versions/{v}?chunks= → ordered chunk hashes and sizes, plus signed download URLs for the requested chunks, \~100 at a time
- POST /files/{id}/shares {user_ids, role} (the first share creates the item's namespace, DD4) · DELETE /files/{id}/shares/{user_id} (unshare, DD4)
- GET /changes?cursors= → changes, new cursors (sync) · WebSocket /notifications
- GET /namespaces → the user's member namespaces and mount paths (their root plus everything shared with them, so this is also "shared with me") · GET /namespaces/{id}/files?cursor= → live files (file_id, path, latest_version), paged, plus the seq the listing started at (first sync, or after a cursor reset)

**Below the line**

- PATCH /files/{id} {name?, parent_id?} · DELETE /files/{id} (rename, move, delete; each appends a change-log entry)

Auth: user session on every call; upload and download URLs are short-lived and signed

### Entities

**Core**

- **file**: file_id PK, namespace_id (containing namespace), parent_id, name, latest_version, updated_at, deleted_at, status (pending / live); UNIQUE (namespace_id, parent_id, name) for live files
- **file_version**: (file_id, version) PK → ordered chunk refs (namespace_id, hash), based_on_version, last ref batch, status (uploading / committed / abandoned, DD3)
- **namespace**: namespace_id PK, owner_id (every user has a root namespace), next_seq (DD2)
- **member**: (namespace_id, user_id) PK, role, mount path; a copy keyed (user_id, namespace_id). A root namespace's only member is its owner; DD4 adds shared ones

**Used by the deep dives**

- **chunk**: (namespace_id, hash) PK → S3 key (namespace_id/hash/random part, new for each chunk row), size, ref_count, state (pending / stored), unreferenced_since (indexed); the namespace that uploaded it keeps it, even after a share (DD4)
- **change log**: (namespace_id, seq) PK → file_id, op, version, target namespace_id (for added / removed / moved); **file location** (Metadata DB table, sharded by file_id): file_id → namespace_id
- **outbox** (Metadata DB, on the writing shard, DD4): outbox_id PK, target shard key, payload (a recipient's reverse member row), relayed_at
- **device state** (on the device): last seq per namespace; per file: file_id → local path, synced version, chunk hashes

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · upload:** client → API gateway → File service, which receives the bytes, stores them in S3 and the metadata (name, size, owner, S3 key) in Metadata DB

**Core 2 · download:** File service checks access, reads the metadata and streams the bytes back from S3

**Core 3 · share:** File service adds a share row (file, user, role); "shared with me" lists the rows for a user (a Step 0 stand-in; DD4 replaces it with namespace member rows)

**Core 4 · sync:** each device polls every minute for files changed since its last check and downloads them

**Why start here:** the shortest path that covers all four core requirements; make it clear first, then fix problems one at a time

**Problems:**

1. A 50 GB file streamed through our servers ties them up for hours, a dropped connection starts over from zero, and transfers are slow far from our region
2. Polling every minute notices changes late and wastes requests across \~250M devices
3. Changing a few bytes of a 1 GB file re-uploads the whole file
4. Shared files must stay in sync for everyone, and access checks and "shared with me" must stay correct and fast

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Large files: chunked uploads straight to S3, through the edge

![Step 1 · DD1 Large files: chunked uploads straight to S3, through the edge](diagrams/step-1.png)

#### DD1 · Large files: chunked, resumable, straight to S3, fast anywhere

**Problem:** files up to 50 GB; our servers shouldn't carry the bytes, an interrupted transfer must resume, and one region is far away for most users

**Added:** chunked uploads straight to S3 with presigned URLs; an edge network (CloudFront for downloads, S3 Transfer Acceleration for uploads)

- The client splits the file into content-defined chunks averaging \~8 MB (DD3) and hashes each; POST /files sends the hash list; the version stays `uploading`
- upload-urls returns presigned PUTs for the next \~100 chunks the server doesn't have; after a crash the same call returns only what's still missing. Each URL is for one key, \~15 min, and carries the chunk's SHA-256, so S3 rejects corrupted bytes. Before signing, File service adds a pending chunk row ON CONFLICT DO NOTHING; S3's event notification (via SQS) tells File service, which marks it stored
- /complete commits the version only when every chunk is stored and returns any that aren't as missing; a new file goes live and is logged there (adding chunk references and cleaning up abandoned uploads: DD3)
- Edge: uploads enter the nearest edge and cross the provider's backbone. GET …/versions/{v}?chunks= names a version and the chunks wanted and returns signed CloudFront URLs (one chunk each, short expiry, \~100 per call), so a resume never mixes versions; the client pulls 4–8 chunks in parallel and checks each hash
- Size: 50 GB ÷ 8 MB ≈ 6,400 chunks on average ÷ \~100 URLs per call ≈ 64 upload-urls calls, moved 4 to 8 chunks at a time; one 8 MB chunk per request keeps a retry cheap

**Trade-off:** I chose presigned direct-to-S3 transfers through a managed edge because bandwidth and durability become S3's problem, resuming is just "which hashes are missing?", and we run no servers in the byte path. Proxying through our own upload servers is better when bytes must be inspected or encrypted inline (virus scan, our own keys); I'd switch if compliance required that.

**When things fail:**

- Network drops → retry that one chunk; an edge is down → retry through another edge or straight from S3; a corrupted download fails its hash check and is fetched again

**In the interview:** "The client cuts the file into about 8 MB chunks, hashes each one, and uploads straight to S3 with presigned URLs, entering the nearest edge through Transfer Acceleration, so our servers never carry the bytes. Downloads are signed CloudFront URLs, one per chunk of a named version, pulled 4 to 8 at a time and hash-checked. I chose that over proxying through our own upload servers because bandwidth and durability become S3's problem and resuming is just asking which hashes the server still lacks; I'd switch to a proxy if compliance needed inline virus scans or our own keys. Each upload URL carries the chunk's SHA-256, so S3 rejects corrupted bytes. Complete commits the version only when every chunk is stored, and returns any that are missing. A dropped connection retries one chunk, and a dead edge falls back to another edge or S3. Here I'd do the math: 50 GB is about 6,400 chunks, at about 100 URLs per call, so about 64 calls."

### Step 2 · DD2 Sync: change log + push hints

![Step 2 · DD2 Sync: change log + push hints](diagrams/step-2.png)

#### DD2 · Sync across devices

**Problem:** a change on one device should show on the user's other devices within seconds, without \~250M devices polling

**Added:** change log per namespace; Notification service (WebSocket); pub/sub in the Registry (Redis)

- A namespace is a root of files (a user's own; later each shared item, DD4); Metadata DB is sharded by namespace_id
- Every metadata change appends (namespace_id, seq) → file, op, version in the same transaction, seq from the namespace's next_seq row
- The client keeps a cursor per namespace; sync = GET /changes?cursors=…, then fetch changed files' missing chunks
- Push: each device keeps a WebSocket to a Notification node, which subscribes in Redis to its devices' namespaces. After commit, File service publishes "namespace changed (seq)"; nodes forward it
- Conflicts: /complete's last transaction compare-and-sets latest_version (= based_on_version) and UNIQUE (namespace_id, parent_id, name) holds; the loser becomes "name (conflicted copy, Laptop)"
- Size: \~250M connections at \~1M per node → \~300 nodes; log kept \~30 days: 2.5k/s × 86,400 × 30 ≈ 6.5B entries × \~100 B (assumed) ≈ 650 GB; an older cursor gets "reset" and re-lists. Redis: \~300 nodes × \~1M devices × 1 to 3 namespaces ≈ 300M+ subscriptions × \~100 B ≈ 30+ GB, so sharded pub/sub over \~10 shards. Commits serialize on the namespace's next_seq row (\~2–5 ms → \~200–500/s per namespace, far above any real folder; accepted ceiling)

**Trade-off:** I chose publish-after-commit on Redis instead of Kafka because a lost hint only delays sync and the cursor is the truth. CDC → Kafka also works and is better when other consumers need every change in order (search, audit); I'd switch when such a consumer appears.

**When things fail:**

- Crash between commit and publish, or a dropped message → hint lost; devices also call /changes on (re)connect and hourly. Notification service down → devices poll every \~5–10 min; a shard primary fails → its sync standby takes over

**In the interview:** "Every namespace gets its own change log: each metadata change appends seq, file, op and version in the same transaction, and devices keep a cursor per namespace and call changes to catch up. Each device also holds a WebSocket to a Notification node subscribed in Redis to its namespaces; after commit, File service publishes 'namespace changed'. I chose publish after commit on Redis over CDC into Kafka because a lost hint only delays sync and the cursor is the truth; I'd switch when a consumer like search or audit needs every change in order. If we crash before publishing, devices still call changes on reconnect and hourly, and poll every 5 to 10 minutes if Notification is down. Conflicts are a compare-and-set on latest_version; the loser becomes a conflicted copy. Here I'd do the math: 250M connections at 1M per node is about 300 nodes; 30 days of log is about 650 GB; and commits serialize at 200 to 500 a second per namespace, far above any real folder."

### Step 3 · DD3 Upload only what changed

![Step 3 · DD3 Upload only what changed](diagrams/step-3.png)

#### DD3 · Upload only what changed

**Problem:** editing a small part of a large file shouldn't re-upload all of it, and the same content is often uploaded again

**Changed:** File service dedups chunks per namespace and gets a chunk GC task that uses reference counts

- A file version is an ordered list of chunk hashes. After a change the client re-hashes and uploads only chunks the server doesn't have; the new version reuses the rest
- Content-defined chunking (boundaries from a rolling hash, min \~2 MB / avg \~8 MB / max \~16 MB) keeps most chunks unchanged even when bytes are inserted near the start
- Dedup is per namespace, (namespace, hash): dedup across users would let someone test whether another user has a given file
- Old versions keep their chunk lists (cheap history); after 30 days a cleanup drops them and lowers ref counts
- /complete adds a reference to each chunk in batches of \~500 (the version records the last batch, so retries don't double-count): ref_count + 1 and clear unreferenced_since WHERE state = 'stored'. A batch with any hash not updated rolls back and returns it as missing, so no version references a pending or deleted chunk
- New chunk rows start with unreferenced_since set; when ref_count drops to 0, that transaction sets it again; the GC task reads only that index and deletes after a 30-day grace (the row's delete commits first, then a plain S3 delete, which versioning can undo; a crash in between only leaks one unused object, cheap enough to ignore; each chunk row has its own S3 key, so a chunk uploaded again meanwhile is never hit), re-checking ref_count = 0 under the row lock /complete also takes
- Size: \~1 EB in 8 MB chunks is \~125B rows, far too many for a mark-and-sweep scan; a 50 GB file's \~6,400 chunks are \~13 batches of 500

**Trade-off:** I chose ref counts with a 30-day grace and S3 versioning because GC touches only candidates and a counting bug has weeks to surface. A per-reference index with mark-and-sweep audits also works and is better for proving no live chunk is ever freed; I'd add it if a ref-count bug ever did.

**When things fail:** a ref-count bug frees a live chunk → the grace period and S3 versioning (deleted objects kept a few more days) let us restore it. Upload abandoned → the GC task marks versions `uploading` for \~7 days as abandoned and decrements the refs of their committed batches; every /complete transaction checks that the version is still `uploading`, so an abandoned one can't be committed later

**In the interview:** "A file version is an ordered list of chunk hashes, so after an edit the client re-hashes and uploads only chunks the server doesn't have. Rolling-hash boundaries keep most chunks unchanged when bytes are inserted near the start. Dedup is per namespace, because global dedup would let someone test whether another user has a given file. For GC I chose ref counts over mark and sweep. Complete adds references in batches, only to stored chunks, and a batch with a missing hash rolls back. When a count hits zero, that transaction sets unreferenced_since; GC reads only that index and deletes after a 30-day grace, re-checking zero under the row lock. Uploads abandoned for 7 days give their refs back. If a ref-count bug frees a live chunk, the grace period and S3 versioning let us restore it, and then I'd add mark-and-sweep audits. Here I'd do the math: about 1 EB in 8 MB chunks is about 125B rows, far too many to scan, so GC touches only candidates."

### Step 4 · DD4 Sharing and access control

![Step 4 · DD4 Sharing and access control](diagrams/step-4.png)

#### DD4 · Sharing and access control

**Problem:** shared files must reach exactly the right people and stay in sync for all of them; "shared with me" must be fast, and access must be revocable

**Changed:** a shared file or folder becomes its own namespace; members are stored both ways; a share task in File service moves the rows

- Sharing creates a namespace (own log, whole subtree) with member rows (namespace_id, user_id, role, mount path), on the shard of the namespace it is cut from (its id encodes the shard)
- The share task moves the item file by file, one local transaction each (same shard): set the file row's namespace_id and log "moved to namespace X", so devices keep local copies; then it updates the file's location row (a stale one still leads to the same shard). A commit racing the move waits on the file row's lock
- Chunks never move: they stay in the namespace that uploaded them, and moved versions keep referencing them by (namespace, hash). Because the new namespace lives on the same shard, every later ref change on those chunks (a new version reusing one, or old-version cleanup) is a local transaction. New uploads dedup within the shared namespace. So upload-urls first matches the new hash list against the base version's own chunk refs, then against (file's namespace, hash): a small edit to a shared file uploads only the changed chunk
- File service's outbox relay applies each outbox row once on its target shard (it records the outbox row id there). A share's rows (written with its member rows) wait until the move finishes, then give each recipient's shard a reverse row (user_id, namespace_id) for "shared with me" and "namespace added" in their log ("removed" on unshare)
- File service checks membership for reads, the editor role for writes
- Size: a company folder may have \~60k members; one edit is still one log entry and one Redis publish, and members of a company folder are active users, assumed to hold about 2.5 connected devices each (250M connections ÷ 100M daily users), so \~150k devices call /changes on one shard. In namespaces with more than \~1k members (an assumed cutoff), devices wait a random 0 to 10 s after a hint (edits in that window share one call) → \~15k small indexed reads/s for this folder; in smaller ones they call /changes at once. Reads are served from the shard's sync standby; a read that hasn't reached the hint's seq goes to the primary

**Trade-off:** I chose leaving chunks where they were uploaded because sharing then moves only metadata; the cost is that a big shared tree stays on its owner's shard. Moving chunk ownership into the shared namespace also works and is better when a namespace must be billed or deleted as a unit; I'd switch if per-namespace storage accounting became a requirement.

**When things fail:** revoked mid-download → the current URL works until it expires (minutes), so revoking takes effect quickly; new URLs are refused. The share task crashes → it resumes from the last moved file and re-scans unrelayed outbox rows, so the recipient still gets the reverse row

**In the interview:** "Sharing turns the item into its own namespace with member rows stored both ways. A task in File service moves one file per transaction: it sets the file's namespace and logs 'moved', so devices keep local copies. Chunks never move; moved versions keep pointing at the namespace that uploaded them. I chose that over moving chunk ownership because sharing moves only metadata; I'd switch if a namespace had to be billed or deleted as a unit. When the move finishes, an outbox relay gives each recipient a reverse row for 'shared with me'. Chunk refs stay local because the new namespace lives on the same shard. Revoking refuses new URLs. Here I'd do the math: a folder with 60k members costs one log entry and one publish per edit, but its members have about 2.5 connected devices each, so about 150k devices then call changes; jittered over 10 seconds that is about 15k small reads a second, served from the sync standby."
