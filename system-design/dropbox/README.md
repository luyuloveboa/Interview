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

- POST /files {name, parent_id, size, chunk_hashes} · POST /files/{id}/versions {chunk_hashes, based_on_version} → version (new file or new version)
- POST /files/{id}/versions/{v}/upload-urls {chunk hashes} → presigned PUTs for the next \~100 missing chunks · POST …/complete
- GET /files/{id} → metadata · GET /files/{id}/versions/{v} → ordered chunk hashes and sizes
- GET /files/{id}/versions/{v}/download-urls?chunks= → signed URLs, \~100 at a time
- POST /files/{id}/shares {user_ids, role} (the first share creates the item's namespace, DD5) · GET /shared-with-me?cursor=
- GET /changes?cursors= → changes, new cursors (sync) · WebSocket /notifications
- GET /namespaces → the user's member namespaces and mount paths · GET /namespaces/{id}/files?cursor= → live files (file_id, path, latest_version), paged, plus the seq the listing started at (first sync, or after a cursor reset)

**Below the line**

- PATCH /files/{id} {name?, parent_id?} · DELETE /files/{id} (rename, move, delete; each appends a change-log entry)

Auth: user session on every call; upload and download URLs are short-lived and signed

### Entities

**Core**

- **file**: file_id PK, namespace_id (containing namespace), parent_id, name, latest_version, updated_at, deleted_at, status (pending / live); UNIQUE (namespace_id, parent_id, name) for live files
- **file_version**: (file_id, version) PK → ordered chunk refs (namespace_id, hash), based_on_version, last ref batch, status (uploading / committed)
- **namespace**: namespace_id PK, owner_id (every user has a root namespace), next_seq (DD3)
- **share**: (file_id, user_id) PK, role (Step 0; namespace members in DD5)

**Used by the deep dives**

- **chunk**: (namespace_id, hash) PK → S3 key, size, ref_count, state (pending / stored), created_at, unreferenced_since (indexed); the namespace that uploaded it keeps it, even after a share (DD5)
- **change log**: (namespace_id, seq) PK → file_id, op, version, target namespace_id (for added / removed / moved); **file location** (key-value, sharded by file_id): file_id → namespace_id
- **member**: (namespace_id, user_id) PK, role, mount path; a copy keyed (user_id, namespace_id). A root namespace's only member is its owner; DD5 adds shared ones
- **device state** (on the device): last seq per namespace; per file: file_id → local path, synced version, chunk hashes

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · upload:** client → API gateway → File service, which receives the bytes, stores them in S3 and the metadata (name, size, owner, S3 key) in Metadata DB

**Core 2 · download:** File service checks access, reads the metadata and streams the bytes back from S3

**Core 3 · share:** File service adds a share row (file, user, role); "shared with me" lists the rows for a user

**Core 4 · sync:** each device polls every minute for files changed since its last check and downloads them

**Why start here:** the shortest path that covers all four core requirements; make it clear first, then fix problems one at a time

**Problems:**

1. A 50 GB file streamed through our servers ties them up for hours, and a dropped connection starts over from zero
2. Downloads are slow far from our region, and every byte passes through File service
3. Polling every minute notices changes late and wastes requests across \~250M devices
4. Changing a few bytes of a 1 GB file re-uploads the whole file
5. Shared files must stay in sync for everyone, and access checks and "shared with me" must stay correct and fast

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Large files: chunked uploads straight to S3

![Step 1 · DD1 Large files: chunked uploads straight to S3](diagrams/step-1.png)

#### DD1 · Large files: chunked, resumable, straight to S3

**Problem:** files up to 50 GB; our servers shouldn't carry the bytes, and an interrupted upload must resume

**Added:** chunked uploads straight to S3 with presigned URLs; Chunk GC job

- The client splits the file into \~8 MB chunks and hashes each; POST /files (or /versions) sends the hash list; the version stays `uploading`
- upload-urls returns presigned PUTs for the next \~100 chunks the server doesn't have; after a crash the same call returns only what's still missing. Each URL is for one key, \~15 min, and carries the chunk's SHA-256, so S3 rejects corrupted bytes
- Before signing, File service adds a pending chunk row (unique S3 key, unreferenced_since set) ON CONFLICT DO NOTHING; S3's event marks it stored
- /complete adds a reference to each chunk in batches of \~500 (the version records the last batch, so retries don't double-count): UPDATE … ref_count + 1, clear unreferenced_since WHERE state = 'stored' (S3 HEAD if no event yet). A batch with any hash not updated rolls back and returns it as missing (the version keeps its last good batch), so no version references a pending or deleted chunk. The last batch commits the version; a new file goes live and is logged there
- Size: 50 GB is \~6,400 chunks, uploaded 4–8 at a time

**Trade-off:** I chose presigned direct-to-S3 uploads because bandwidth and durability become S3's problem and resuming is just "which hashes are missing?". Proxying through upload servers also works and is better when bytes must be inspected or encrypted inline (virus scan, our own keys); I'd switch if compliance required that.

**When things fail:**

- Network drops → retry that one chunk. Upload abandoned → a sweeper marks versions `uploading` for \~7 days as abandoned and decrements the refs of their committed batches, so Chunk GC deletes chunks left unreferenced

**In the interview:** "The client cuts the file into about 8 MB chunks, hashes each one, and uploads straight to S3 with presigned URLs, so our servers never carry the bytes. I chose that over proxying through upload servers because bandwidth and durability become S3's problem and resuming is just asking which hashes the server still lacks; I'd switch to a proxy if compliance needed inline virus scans or our own keys. Each URL is for one key, lasts about 15 minutes and carries the chunk's SHA-256, so S3 rejects corrupted bytes. Complete adds references in batches of about 500, only to stored chunks; a batch with a missing hash rolls back and returns it. A dropped connection retries one chunk, and a sweeper abandons versions stuck uploading for 7 days and drops their refs. Here I'd do the math: 50 GB is about 6,400 chunks, sent 4 to 8 at a time, at about 100 URLs per call, so about 64 calls."

### Step 2 · DD2 Fast transfers anywhere: add edge network

![Step 2 · DD2 Fast transfers anywhere: add edge network](diagrams/step-2.png)

#### DD2 · Fast transfers anywhere

**Problem:** users all over the world move large files; one region is far away for most of them

**Added:** edge network: CloudFront for downloads, S3 Transfer Acceleration for uploads

- download-urls names a version and the chunks wanted, and returns signed CDN URLs (one chunk each, short expiry, \~100 per call), so a resume never mixes versions
- The client downloads 4–8 chunks in parallel, resumes with HTTP range requests, checks each chunk's hash and reassembles the file
- Uploads enter the nearest edge, then cross the provider's backbone to the bucket
- Chunks of popular shared files stay cached at the edge
- Size: one 8 MB chunk per request keeps retries cheap; a few parallel streams fill most home links

**Trade-off:** I chose managed CloudFront + Transfer Acceleration because they sign URLs natively and add no servers of ours. Our own edge proxies or multi-region buckets also work and are better when we need custom edge logic or must cut CDN cost at very large scale; I'd switch if CDN spend dominated.

**When things fail:**

- An edge is down → the client retries through another edge, or straight from S3
- A corrupted chunk fails its hash check and is downloaded again

**In the interview:** "Downloads go through CloudFront and uploads through S3 Transfer Acceleration, so a user far from our region enters the nearest edge and rides the provider's backbone. Download-urls names a version and the chunks wanted and returns about 100 short-lived signed URLs, one per chunk, so a resume never mixes versions. The client pulls 4 to 8 chunks in parallel, resumes with range requests, checks each hash and reassembles. I chose managed CloudFront because it signs URLs natively and adds no servers of ours; I'd switch to our own edge proxies or multi-region buckets if CDN spend dominated or we needed custom edge logic. If an edge is down, the client retries through another edge or straight from S3, and a corrupted chunk fails its hash and is fetched again. Here I'd do the math: one 8 MB chunk per request keeps a retry cheap, a few parallel streams fill most home links, and a 50 GB file becomes about 6,400 small, independent requests."

### Step 3 · DD3 Sync: change log + push hints

![Step 3 · DD3 Sync: change log + push hints](diagrams/step-3.png)

#### DD3 · Sync across devices

**Problem:** a change on one device should show on the user's other devices within seconds, without \~250M devices polling

**Added:** change log per namespace; Notification service (WebSocket); pub/sub in the Registry (Redis)

- A namespace is a root of files (a user's own; later each shared item, DD5); Metadata DB is sharded by namespace_id
- Every metadata change appends (namespace_id, seq) → file, op, version in the same transaction, seq from the namespace's next_seq row
- The client keeps a cursor per namespace; sync = GET /changes?cursors=…, then fetch changed files' missing chunks
- Push: each device keeps a WebSocket to a Notification node, which subscribes in Redis to its devices' namespaces. After commit, File service publishes "namespace changed (seq)"; nodes forward it
- Conflicts: /complete's last transaction compare-and-sets latest_version (= based_on_version) and UNIQUE (namespace_id, parent_id, name) holds; the loser becomes "name (conflicted copy, Laptop)"
- Size: \~250M connections at \~1M per node → \~300 nodes; log kept \~30 days (\~650 GB); an older cursor gets "reset" and re-lists. Commits serialize on the namespace's next_seq row (\~2–5 ms → \~200–500/s per namespace, far above any real folder; accepted ceiling)

**Trade-off:** I chose publish-after-commit on one small Redis cluster instead of Kafka because a lost hint only delays sync and the cursor is the truth. CDC → Kafka also works and is better when other consumers need every change in order (search, audit); I'd switch when such a consumer appears.

**When things fail:**

- Crash between commit and publish, or a dropped message → hint lost; devices also call /changes on (re)connect and hourly. Notification service down → devices poll every \~5–10 min; a shard primary fails → its sync standby takes over

**In the interview:** "Every namespace gets its own change log: each metadata change appends seq, file, op and version in the same transaction, and devices keep a cursor per namespace and call changes to catch up. Each device also holds a WebSocket to a Notification node subscribed in Redis to its namespaces; after commit, File service publishes 'namespace changed'. I chose publish after commit on small Redis over CDC into Kafka because a lost hint only delays sync and the cursor is the truth; I'd switch when a consumer like search or audit needs every change in order. If we crash before publishing, devices still call changes on reconnect and hourly, and poll every 5 to 10 minutes if Notification is down. Conflicts are a compare-and-set on latest_version; the loser becomes a conflicted copy. Here I'd do the math: 250M connections at 1M per node is about 300 nodes; 30 days of log is about 650 GB; and commits serialize at 200 to 500 a second per namespace, far above any real folder."

### Step 4 · DD4 Upload only what changed

![Step 4 · DD4 Upload only what changed](diagrams/step-4.png)

#### DD4 · Upload only what changed

**Problem:** editing a small part of a large file shouldn't re-upload all of it, and the same content is often uploaded again

**Changed:** File service dedups chunks per namespace; Chunk GC uses reference counts

- A file version is an ordered list of chunk hashes. After a change the client re-hashes and uploads only chunks the server doesn't have; the new version reuses the rest
- Content-defined chunking (boundaries from a rolling hash, min \~2 MB / avg \~8 MB / max \~16 MB) keeps most chunks unchanged even when bytes are inserted near the start; a 50 GB file is \~3,200–25,000 chunks (avg \~6,400)
- Dedup is per namespace, (namespace, hash): dedup across users would let someone test whether another user has a given file
- Old versions keep their chunk lists (cheap history); after 30 days a cleanup drops them and lowers ref counts
- New chunk rows start with unreferenced_since set; when ref_count drops to 0, that transaction sets it again; GC reads only that index and deletes after a 30-day grace, re-checking ref_count = 0 under the row lock /complete also takes
- Size: \~1 EB in 8 MB chunks is \~125B rows, far too many for a mark-and-sweep scan

**Trade-off:** I chose ref counts with a 30-day grace and S3 versioning because GC touches only candidates and a counting bug has weeks to surface. A per-reference index with mark-and-sweep audits also works and is better for proving no live chunk is ever freed; I'd add it if a ref-count bug ever did.

**When things fail:** a ref-count bug frees a live chunk → the grace period and S3 versioning (deleted objects kept a few more days) let us restore it

**In the interview:** "A file version is an ordered list of chunk hashes, so after an edit the client re-hashes and uploads only chunks the server doesn't have. Boundaries come from a rolling hash, min 2 MB, average 8, max 16, so inserting bytes near the start leaves most chunks unchanged. Dedup is per namespace, because global dedup would let someone test whether another user has a given file. For GC I chose ref counts over mark and sweep: when a count hits zero, that transaction sets unreferenced_since, GC reads only that index and deletes after a 30-day grace, re-checking zero under the row lock complete also takes. Old versions keep their chunk lists for 30 days, then cleanup lowers their counts. If a ref-count bug frees a live chunk, the grace period and S3 versioning let us restore it, and then I'd add mark-and-sweep audits. Here I'd do the math: about 1 EB in 8 MB chunks is about 125B rows, far too many to scan, so GC touches only candidates."

### Step 5 · DD5 Sharing and access control

![Step 5 · DD5 Sharing and access control](diagrams/step-5.png)

#### DD5 · Sharing and access control

**Problem:** shared files must reach exactly the right people and stay in sync for all of them; "shared with me" must be fast, and access must be revocable

**Changed:** a shared file or folder becomes its own namespace; members are stored both ways

- Sharing creates a namespace (own log, whole subtree) with member rows (namespace_id, user_id, role, mount path)
- A Share move job moves the item's file rows file by file: mark it moving (commits get a retryable error), copy its rows, flip its location, log "moved to namespace X" so devices keep local copies
- Chunks never move: they stay in the namespace that uploaded them, and moved versions keep referencing them by (namespace, hash). New uploads dedup within the shared namespace
- The same job relays an outbox: the recipient's shard gets a reverse row (user_id, namespace_id) for "shared with me" and "namespace added" in their log; unsharing logs "removed"
- Size: a company folder may have \~60k members; hints are coalesced per device and jittered over a few seconds; /changes reads from a replica whose max seq for the namespace (one index lookup) has reached the hint's seq, else the primary, so one edit doesn't send \~60k reads to it
- File service checks membership for reads, the editor role for writes

**Trade-off:** I chose leaving chunks where they were uploaded because sharing then moves only metadata and GC stays plain ref counts. Moving chunk ownership into the shared namespace also works and is better when a namespace must be billed or deleted as a unit; I'd switch if per-namespace storage accounting became a requirement.

**When things fail:** revoked mid-download → the current URL works until it expires (minutes), so revoking takes effect quickly; new URLs are refused. The move job crashes → it resumes from the last moved file and re-scans unrelayed outbox rows, so the recipient still gets the reverse row

**In the interview:** "Sharing turns the item into its own namespace with its own change log and member rows. A Share move job moves the file rows one by one: it marks a file moving, so commits get a retryable error, copies the rows, flips the location and logs 'moved' so devices keep their local copies. Chunks never move; moved versions keep pointing at the namespace that uploaded them. I chose that over moving chunk ownership because sharing then moves only metadata and GC stays plain ref counts; I'd switch if a namespace had to be billed or deleted as a unit. The job also relays an outbox that gives the recipient a reverse row for 'shared with me'; after a crash it resumes from the last moved file. Revoking refuses new URLs, and current ones expire within minutes. Here I'd do the math: a company folder can have 60k members, so hints are coalesced and jittered, and changes reads a caught-up replica, so one edit doesn't send 60k reads to the primary."
