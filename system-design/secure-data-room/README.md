# Secure Data Room · system design, step by step

**Company tags:** `Harvey`

PDF: [secure-data-room.pdf](secure-data-room.pdf)

> Part 2 · Design: files, folders and matters are one tree, and access comes from grants on any node that flow down to everything below, worked out at read time from the node's ancestors, so a listing costs a few indexed queries and a revoke is one row; files upload in resumable parts straight to a staging prefix in the object store, a worker encrypts each file under a data key wrapped by that firm's own key and renders a page version for view-only access; every request commits an audit event before it gets an answer (hourly batches of them are hash-chained in write-once storage), and downloads stream through our servers and are re-checked every 8 MB and at least once a second, so a revoke takes effect on the next request

Resumable uploads work as in [Image Sharing with Deduplication](../image-sharing-dedup/README.md) (DD2), and AI questions over the documents as in [RAG Document Q&A](../rag-document-qa/README.md); this design focuses on what differs: inherited permissions that are fast to check, per-firm encryption, and an audit trail with instant revocation.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. A firm creates a workspace per matter with nested folders, and uploads files up to 5 GB with resumable, chunked upload
2. Share a workspace, folder or file with firm users, groups or outside parties as view, download or edit; a grant on a folder covers everything below it; grants and share links can expire
3. List folders and open or download files, seeing only what you may access
4. Every access (allowed or denied) and every permission change is audited; firm admins search and export the log; a revoke takes effect at once

Below the line: AI review and search over the documents, real-time co-editing, redaction, e-signature, billing

### Non-functional requirements

- **Confidential:** nobody sees a file, or learns that it exists, without a grant; firms are isolated and each firm's files are encrypted under its own key; an ethical wall keeps a lawyer out of a matter even through firm-wide groups
- **Instant revocation:** a revoke or a disabled account blocks the very next request and cuts a running download within about a second
- **Complete audit:** no access without a durable audit record (fail closed); tamper-evident; kept 7 years
- **Fast:** a permission check \~5 ms; listing a 1,000-item folder p99 < 200 ms; uploads limited by the client's link and resumed after a drop
- **Durable:** an uploaded file is never lost
- **Scale (assumed):** 5,000 firms, 500k firm users, 2M outside guests; 10M workspaces, 2B files (average 2 MB, up to 5 GB), \~4 PB; 5M uploads/day (\~58/s, \~175/s at peak); 300M permission-checked requests/day (\~3.5k/s, \~10k/s at peak), of which 50M open or download a file

### API

- POST /folders {parent_id?, name} (no parent_id → a new workspace, the root node of a matter) · GET /folders/{id}/children?cursor= → only items the caller may see, with the caller's role on each · GET /shared?cursor= → nodes granted directly to the caller or their groups (where a guest starts)
- POST /uploads {folder_id, name, size, upload_id?} → {upload_id, part URLs}; with the upload_id of a dropped upload it returns the parts received and fresh URLs for the rest · POST /uploads/{id}/complete → {file_id, version}
- GET /files/{id}/content?version= (download role, Range supported; the view role gets rendered, watermarked pages instead)
- PATCH /nodes/{id} {parent_id?, name?, restricted?} (move inside the same workspace, rename, or stop inheritance) · POST /workspaces/{id}/walls {user_id}, DELETE /workspaces/{id}/walls/{user_id} (manage role) · DELETE /nodes/{id} (sets deleted_at)
- POST /nodes/{id}/grants {principal, role, expires_at} · DELETE /grants/{id}; principal = link {emails?} → a share link URL
- GET /audit?node=&actor=&from=&to= (firm admins; the same query exports a range)

### Entities

- **node** (SQL DB, sharded by tenant_id): node_id (starts with tenant_id, as upload_id does, so any request finds its shard; a share link's URL carries the node_id), tenant_id, workspace_id, parent_id, kind (workspace / folder / file), name, restricted (inheritance stops here), current_version, deleted_at
- **upload**, **ingest job** (same shard, DD2): upload_id, folder_id, name, size; upload_id, node_id, version, lease
- **grant** (same shard): grant_id, node_id, principal (user / group / guest / link; a link is the SHA-256 of its token plus any required emails), role (view < download < edit < manage), expires_at, created_by; indexed by node_id and by principal
- **group_member** and **wall** (same shard): user → groups; (workspace_id, user_id) excluded from a matter
- **version** (same shard): (file node_id, version) → object key, page-version object key, data key wrapped by the tenant key, size, uploaded_by, state (processing / ready)
- **account** (SQL DB): user_id, tenant_id (none for guests), kind (admin / user / guest), email (verified), disabled
- **session** (SQL DB): SHA-256 of the session id, user or guest, expires_at
- **audit event** (same shard, then archive): event_id, tenant_id, actor, action, node, version, decision and reason, IP, at

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · upload:** the client POSTs the whole file to the API, which writes it to the object store and inserts a file row

**Core 2 · share:** every file has its own ACL; sharing a folder copies the entry onto everything below it; a nightly job deletes expired entries

**Core 3 · list and download:** the API reads the folder's rows, drops those whose ACL lacks the caller, and returns a presigned 1-hour URL for a download

**Core 4 · audit:** the API writes a log line per request

**Why start here:** the simplest design that covers the core flows; then fix the problems one by one

**Problems:**

1. Sharing a folder with 50k files writes 50k ACL rows, and revoking must fix them all; a new file can miss a share copied a moment before; expiry lags up to a day; there is no ethical wall
2. A 5 GB upload in one request restarts from zero after a drop and runs through our servers; every firm's files sit under one shared key
3. Log lines can be lost or edited; a presigned URL and a login token keep working for up to an hour after a revoke

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Permission model: grants inherited at read time

![Step 1 · DD1 Permission model: grants inherited at read time](diagrams/step-1.png)

#### DD1 · Fast permission checks on any folder, with inheritance, walls and expiry

**Problem:** copied ACLs make a share or revoke cost one write per file, can drift, and don't model groups, walls, outside parties or expiry

**Changed:** a grant is one row on one node; the caller's role is worked out at read time from the node's ancestors, so nothing is copied

- **Tree and role:** workspace, folders and files are nodes with parent_id, all on the firm's shard. A grant gives a principal (user, group, guest or link) a role: view < download < edit < manage. My effective role is the highest unexpired grant on the node and its ancestors for me and my groups, stopping at the nearest restricted folder. If the node or any ancestor has deleted_at, access is denied (same recursive query). A wall row for (workspace, user) beats everything, even a firm-wide group. Expiry is a filter on expires_at > now(), so a grant ends to the second with no job
- **Queries:** for one file, a recursive query walks parent_id up (≤ 20 levels) and joins grants for the caller's principals; one round trip, \~2–5 ms. A listing computes the folder's role once, then one more query reads the children with any grants of their own for the caller; a child is shown if the folder role covers it and it isn't restricted, or it has a grant of its own: 2 queries whatever the folder size, and a guest sees only what was shared with them. A guest whose grant is on a deep file can't list its ancestor folders, so they start from GET /shared: an indexed query on grant by principal (expired grants and walls filtered as usual), and the path above stays hidden. A firm user's grants are on their firm's shard; a guest can hold grants at several firms, so for a guest it runs on all 32 shards in parallel, which is fine for a start page
- **Outside parties:** a guest is an account with a verified email; a share link is a 128-bit random token (only its hash is stored, as the principal of one grant), with a required expiry and optional recipient emails who must enter a one-time code. Guests start at view, since a downloaded file can't be recalled

**Size:** \~2.2B nodes (\~500 B), \~2.5B versions (\~200 B) and 200M grants ≈ 1.6 TB of rows, \~3 TB with indexes, over 32 shards ≈ 100 GB each; the biggest firms get a shard of their own. Peak 10k requests/s × \~4 indexed queries = 40k queries/s, \~1.25k per shard

**When things fail:** a shard's primary fails → a synchronous replica takes over in seconds; checks deny meanwhile (fail closed); moving a folder changes one parent_id, so permissions below it follow at once; moves stay inside one workspace (PATCH rejects a parent in another one), so every node's workspace_id and walls stay right; to bring files into another matter the user uploads a copy there, which gets new nodes, objects and keys under that workspace_id; the move locks the workspace row and rejects a new parent under the moved folder, so two moves at once can't make a cycle

**Trade-off:** I chose read-time inheritance over a precomputed (user, node) table because a share or revoke stays one row and is never half applied. The table makes a listing one lookup, but sharing a 50k-file folder with 200 people writes 10M rows; I'd switch only if checks got slow on huge trees.

**In the interview:** "A grant is one row on one node. My role on any node is worked out at read time: the highest unexpired grant on the node or its ancestors for me and my groups, stopping at the nearest restricted folder, and a wall row for the workspace beats everything. A recursive query walks parent_id up and joins grants in one round trip. A listing computes the folder's role once, then reads the children with their own grants. That's 2 queries at any folder size. A guest granted only a deep file starts from a shared-with-me list. Moves stay inside a matter; moving to another matter is a copy, so walls always apply. I chose this over a precomputed user and node table because a share stays one row; sharing a 50k-file folder with 200 people would write 10M rows. Here I'd do the math: 10k requests a second at peak times about 4 indexed queries is 40k queries a second, about 1.25k per shard over 32 shards."

### Step 2 · DD2 Resumable upload and per-firm encryption

![Step 2 · DD2 Resumable upload and per-firm encryption](diagrams/step-2.png)

#### DD2 · Large files resume, and each firm has its own key

**Problem:** one-request uploads restart after a drop and pass through our servers; one shared key means no firm can be crypto-shredded alone

**Changed:** presigned part uploads to a staging prefix; an ingest worker encrypts each version under a fresh data key wrapped by the firm's key and renders a page version for the view role

- **Upload and complete:** POST /uploads checks edit on the folder and returns presigned PUT URLs (1 h) for 8 MB parts under a staging/ prefix; a 5 GB file is 640 parts. After a drop, POST /uploads with the same upload_id gives fresh URLs for the missing parts. Complete re-checks edit, then inserts the version (processing) and a job row in one transaction, keyed by upload_id so a retry returns the same file; workers claim jobs with SKIP LOCKED and a lease, so no queue is needed. A lifecycle rule aborts part uploads never completed after 1 day; a completed upload's staged object is deleted by the worker only after ingest, so a long key service outage loses nothing
- **Ingest:** the worker streams the file once, encrypting it in 8 MB segments (AES-256-GCM, so range reads decrypt only what they need) under a fresh data key, and renders a page version (a PDF of page images) encrypted under the same key, which is all the view role ever gets. Each attempt writes new object keys; while holding the lease it stores them and the data key wrapped by the firm key on the version, marks it ready and moves the node's current_version up to it
- **Firm key:** it never leaves the HSM; the key service unwraps data keys only for ingest and downloads. A firm that leaves, or pulls its key, makes all its files unreadable at once (crypto-shredding)
- **Delete:** DELETE sets deleted_at on the node; a cleanup cron in the workers deletes the objects of every version under it 30 days later, and deletes objects that no version points to (from attempts that never committed) after a day

**Size:** 5M uploads/day × 2 MB = 10 TB/day ≈ 0.9 Gbps on average, \~2.8 Gbps at peak, all straight to the object store. Ingest \~350 MB/s at peak: encrypting at \~500 MB/s per core is under 1 core; page rendering is the heavier CPU work, so we add workers for it. Storage: \~4 PB plus page versions, growing 10 TB/day ≈ 3.6 PB/year

**When things fail:** a worker dies → its lease expires and another redoes the job; an attempt commits only while holding the lease, and the cleanup cron removes the dead attempt's objects; the key service is down → files stay processing, nothing is lost

**Trade-off:** I chose presigned part uploads straight to the object store over streaming uploads through our servers, because \~2.8 Gbps at peak never touches our servers and a drop resumes only the missing parts. Streaming through our servers would encrypt on the way in with no plaintext staging copy; I'd switch if a firm required that plaintext never sit in the object store, even for a day.

**In the interview:** "An upload gets presigned URLs for 8 MB parts under a staging prefix; after a drop it resumes only the missing parts. Complete inserts the version and a job row in one transaction. An ingest worker streams the file once, encrypting 8 MB segments under a fresh data key wrapped by the firm's key in the HSM, and renders a page version under the same key for view-only access. If a firm leaves, destroying its key makes all its files unreadable. I chose presigned parts over streaming through our servers because uploads skip our network and resume cleanly; I'd stream only if plaintext could never sit in staging. If a worker dies, its lease expires and another redoes the job; if the key service is down, files stay processing and nothing is lost. Here I'd do the math: 175 uploads a second at 2 MB is 350 MB a second, under one core to encrypt, and storage grows 10 TB a day, about 3.6 PB a year."

### Step 3 · DD3 Audit every access, revoke at once

![Step 3 · DD3 Audit every access, revoke at once](diagrams/step-3.png)

#### DD3 · Every access leaves a record that can't be edited, and a revoke works on the next request

**Problem:** log lines can be lost or edited; a presigned URL or a signed login token outlives a revoke by up to an hour

**Changed:** sessions in the SQL DB; primary reads with no permission cache; downloads stream through a download role of the API servers with re-checks; audit events are rows in the tenant shard's audit table, committed before the answer, and the workers archive them in hash-chained, write-once batches in the object store

- **Sessions and revoke:** a session id is looked up in the session table on every request; disabling a user sets disabled on their account and deletes their sessions. Deleting or ending the grant row is the revoke; checks read the primary (a lagging replica could miss it) and cache nothing, so the next request is denied
- **Downloads:** no presigned download URLs. The download servers unwrap the data key, then decrypt and stream 8 MB segments, re-checking session and permission before each one and at least once a second, so a revoke cuts a running 5 GB download within about a second. The view role gets only the page version, streamed the same way, and the servers stamp the viewer's email and the time on each page as it goes out; that can't stop screenshots, only trace them
- **Audit event:** actor, action, node, decision and reason (denied attempts too); one event per request (an open, a listing, a change), plus one when a mid-download re-check denies, while a passing re-check writes nothing. The event is an insert into the tenant shard's audit table, committed before the answer: a read inserts it before answering, a change inserts it in the change's own transaction, so a committed share is never missing. If the insert fails the request fails (fail closed); the check already needs that shard primary, so this adds no new way to fail
- **Tamper-evident archive:** a batcher in the workers drains rows older than an hour, grouped per firm per hour, into a write-once prefix of the object store kept 7 years, and deletes the rows after 7 days; each batch holds the hash of the previous one, and a signed daily digest per firm means any edit or deletion breaks the chain. Admin search and court exports scan a firm's batches for the time range, plus the shard's table for the hours not yet archived (up to the last two). Until a row is archived (≤ 2 h), the app's DB role can insert and read audit rows but not change or delete them (only the batcher's role deletes, after archiving), so only a DB admin could alter one

**Size:** 300M events/day × \~1 KB = 300 GB/day, \~10k/s at peak ÷ 32 shards ≈ 310 inserts/s per shard; 7 days kept on the shards ≈ 2.1 TB ÷ 32 ≈ 66 GB per shard, next to \~100 GB of rows. Archive: \~110 TB/year raw, \~5× compression → \~22 TB/year, \~150 TB over 7 years; about 4.4 GB per firm-year on average, small enough to scan. Downloads: 50M opens × 2 MB = 100 TB/day ≈ 9 Gbps on average, \~28 Gbps at peak, \~15 servers at \~2 Gbps each (run 20); re-checks \~1.7k/s at peak plus one a second per open download; session lookups add one primary-key read per request, 10k/s at peak

**When things fail:** a shard primary is down → requests on it fail closed anyway, and the synchronous replica takes over in seconds with every committed event; the batcher crashes → it redoes the hour from the rows still on the shard and drops repeats by event_id

**Trade-off:** I chose streaming downloads with per-segment re-checks over short-lived presigned URLs, because no URL can outlive a revoke and we decrypt with the firm's key anyway. Presigned URLs take bytes off our servers; I'd switch to 60-second, one-segment URLs if "immediately" could mean a minute, or traffic grew far beyond \~28 Gbps.

**In the interview:** "Sessions are opaque ids looked up in the database every time, and checks read grants on the shard primary with no cache, so a revoke works on the next request. No presigned download URLs: the download servers decrypt and stream 8 MB segments and re-check the session and grants before each segment and at least once a second, so a revoke cuts a running 5 GB download within about a second. For audit, each request inserts its event into the tenant shard's audit table before answering, and a change does it in its own transaction; if the insert fails, the request fails closed. The workers archive hourly batches per firm, each holding the previous batch's hash, write-once for 7 years. I chose streaming over short presigned URLs because no URL can outlive a revoke. Here I'd do the math: 50M opens a day at 2 MB is 100 TB a day, about 28 Gbps at peak, so about 15 servers at 2 Gbps."

**If there's time:** a malware scan in the ingest pass (an infected version is blocked); a legal hold that blocks deletes; a query store for faster audit search
