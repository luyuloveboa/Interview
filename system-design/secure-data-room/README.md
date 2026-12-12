# Secure Data Room · system design, step by step

**Company tags:** `Harvey`

> Part 2 · Design: files, folders and matters are one tree, and access comes from grants on any node that flow down to everything below, worked out at read time from the node's ancestors, so a listing costs a few indexed queries and a revoke is one row; files upload in resumable parts straight to a staging bucket, a worker hashes them on the server, keeps one blob per distinct content inside each firm and encrypts it under that firm's own key; every request writes a durable, hash-chained audit event before it gets an answer, and downloads stream through our servers and are re-checked every 8 MB and at least once a second, so a revoke takes effect on the next request

Diagrams are Mermaid (most Markdown viewers render them). Orange = new or changed in that step. Resumable presigned uploads, dedup that leaks nothing and freeing blobs with reference rows and a delayed sweeper work as in [Image Sharing with Deduplication](../image-sharing-dedup/README.md) (DD2), and asking AI questions over the documents with permission-filtered retrieval as in [RAG Document Q&A](../rag-document-qa/README.md); this design focuses on what differs: inherited permissions that are fast to check, per-firm encryption, and an audit trail with instant revocation.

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
- **Scale (assumed):** 5,000 firms, 500k firm users, 2M outside guests; 10M workspaces, 2B files (average 2 MB, up to 5 GB), \~4 PB before dedup; 5M uploads/day (\~58/s, \~175/s at peak); 300M permission-checked requests/day (\~3.5k/s, \~10k/s at peak), of which 50M open or download a file

### API

- POST /workspaces · POST /folders {parent_id, name} · GET /folders/{id}/children?cursor= → only items the caller may see, with the caller's role on each
- POST /uploads {folder_id, name, size} → {upload_id, part URLs} · GET /uploads/{id} → parts received, fresh URLs for the rest · POST /uploads/{id}/complete → {file_id, version}
- GET /files/{id}/content?version= (download role, Range supported) · GET /files/{id}/pages/{n} (view role: a rendered, watermarked page)
- POST /nodes/{id}/grants {principal, role, expires_at} · DELETE /grants/{id} · POST /nodes/{id}/links {role, expires_at, emails} → link URL
- GET /audit?node=&actor=&from=&to= (firm admins) · POST /audit/exports {workspace_id, from, to}

### Entities

- **node** (SQL DB, sharded by tenant_id): node_id, tenant_id, workspace_id, parent_id, kind (workspace / folder / file), name, restricted (inheritance stops here), current_version, deleted_at
- **grant** (same shard): grant_id, node_id, principal (user / group / guest / link), role (view < download < edit < manage), expires_at, created_by; indexed by node_id and by principal
- **group_member** and **wall** (same shard): user → groups; (workspace_id, user_id) excluded from a matter
- **version** (same shard): (file node_id, version) → blob_id, size, uploaded_by, state (processing / ready / blocked)
- **blob** (same shard): blob_id, content_key = HMAC(tenant secret, SHA-256 of the file), unique per tenant; data key wrapped by the tenant key; size; ref rows from versions
- **link**: link_id, SHA-256 of the token, grant_id, required emails
- **audit event** (log, then archive): event_id, tenant_id, actor, action, node, version, decision and reason, IP, at

## Part 2 · Design, step by step

### Step 0 · Baseline (high-level design)

```mermaid
flowchart LR
  CL[Client: firm user or outside guest] -- "upload whole file, list, share" --> API[API servers]
  API --> DB[(SQL DB: folders, files, ACL copied onto each file)]
  API -- "store file" --> OBJ[(Object store: files)]
  CL -- "download via presigned URL, 1 h" --> OBJ
  API -- "log lines" --> LOGS[App logs]
```

#### Step 0: works, but has problems

**Core 1 · upload:** the client POSTs the whole file to the API, which writes it to the object store and inserts a file row

**Core 2 · share:** every file has its own ACL list; sharing a folder copies the entry onto every file and folder below it, and expiry is a nightly job that deletes entries

**Core 3 · list and download:** the API reads the folder's rows, drops those whose ACL lacks the caller, and returns a presigned 1-hour URL for a download

**Core 4 · audit:** the API writes a log line per request

**Why start here:** the simplest thing that meets every functional requirement; then fix the problems one by one

**Problems:**

1. Sharing a matter folder with 50k files writes 50k ACL rows, and revoking must find and fix them all; a new file in the folder can miss a share copied a moment before; expiry lags up to a day; there is no ethical wall
2. A 5 GB upload in one request restarts from zero after a drop and runs through our servers; the same contract uploaded into 40 matters is stored 40 times; every firm's files sit under one shared key
3. Log lines can be lost or edited; a presigned URL and a login token keep working for up to an hour after a revoke

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Permission model: grants inherited at read time

```mermaid
flowchart LR
  CL[Client: firm user or outside guest] -- "list folder, open file" --> API[API servers]
  ADM[Workspace manager] -- "grant, revoke, link with expiry" --> API
  API -- "one check per listing" --> PC[Permission check: walk ancestors, match grants]:::new
  PC --> DB[(SQL DB sharded by tenant: nodes, grants, groups, walls)]:::new
  classDef new stroke:#f60,stroke-width:3px
  class PC,DB new
```

#### DD1 · Fast permission checks on any folder, with inheritance, walls and expiry

**Problem:** copied ACLs make a share or revoke cost one write per file, can drift, and don't model groups, walls, outside parties or expiry

**Changed:** a grant is one row on one node; the caller's role on any node is worked out at read time from that node's ancestors, so a share or revoke is one row and nothing is copied

- **Tree:** workspace, folders and files are nodes with parent_id, all on the firm's shard. A grant gives a principal (user, group, guest or link) a role: view < download < edit < manage (manage can share and change grants; only manage on the workspace can share outside the firm)
- **Effective role:** the highest role among unexpired grants on the node and its ancestors for the caller's principals (the user plus their groups), stopping at the nearest restricted folder, where inheritance is turned off. A wall row for (workspace, user) beats everything: no access, even through a firm-wide group
- **One file:** a recursive query walks parent_id up (≤ 20 levels, primary-key lookups) and joins grants on those node ids and the caller's principals; one round trip, \~2–5 ms
- **Listing:** all children share the same ancestors, so the folder's role is computed once; one more query reads the children with any grants of their own for the caller. A child is shown if the folder role covers it (and the child isn't restricted) or it has its own grant. That is 2 queries whatever the folder size, and a guest sees only what was shared with them
- **Outside parties:** a guest is an account with a verified email; a share link is a 128-bit random token in the URL (only its hash is stored) tied to one grant, with a required expiry (default 30 days) and optionally the recipient emails, who must enter a one-time code. Guests start at view
- **Expiry:** the check filters expires_at > now(), so a grant ends to the second with no job; a nightly job only deletes old rows. "Shared with me" reads the grant index by principal

**Size:** \~2.2B nodes (\~500 B), \~2.5B versions (\~200 B) and 200M grants ≈ 1.6 TB of rows, \~3 TB with indexes, over 32 shards ≈ 100 GB each; the biggest firms get a shard of their own. Peak 10k requests/s × \~4 indexed queries (principals, ancestors with grants, children with grants, the node) = 40k queries/s, \~1.25k per shard

**When things fail:** a shard's primary fails → a synchronous replica takes over in seconds; checks deny meanwhile (fail closed); moving a folder (within its workspace) changes one parent_id, so permissions below it follow at once with nothing to rewrite; the move runs in one transaction that locks the workspace row and rejects a new parent that lies under the moved folder, so two moves at once can never make a cycle

**Trade-off:** I chose to compute permissions at read time from the ancestors over a precomputed table of every (user, node) pair, because a share or revoke stays one row and can never be half applied. The precomputed table makes a listing one lookup, but sharing a 50k-file folder with a 200-person group writes 10M rows, and a revoke isn't done until they are deleted; I'd switch only if checks got slow on very deep or very large trees, and first try a cache keyed by a per-firm grant version that every change bumps.

**In the interview:** "A grant is one row on a folder or file, and the caller's role is the highest unexpired grant on the node or its ancestors, stopping at restricted folders and overridden by ethical walls, so a listing is two indexed queries and a share or revoke touches one row."

### Step 2 · DD2 Resumable upload, per-firm encryption, dedup inside a firm

```mermaid
flowchart LR
  CL[Client] -- "POST /uploads, then /complete" --> API[API servers]
  CL -- "PUT 8 MB parts, resumable" --> STG[(Staging bucket)]:::new
  API -- "version row + job row" --> DB[(SQL DB: nodes, versions, blobs, jobs)]:::new
  DB -- "claim job" --> WK[Ingest workers: hash, scan, encrypt]:::new
  STG --> WK
  WK -- "new data key, wrapped" --> KS[Key service: one key per firm, in HSM]:::new
  WK -- "encrypted blob, only if new" --> OBJ[(Object store: blobs)]:::new
  SW[Sweeper: zero refs for 30 days, orphan objects after 1 day]:::new --> OBJ
  classDef new stroke:#f60,stroke-width:3px
  class STG,DB,WK,KS,OBJ,SW new
```

#### DD2 · Large files resume, each firm has its own key, and duplicates are stored once

**Problem:** one-request uploads restart after a drop and load our servers; duplicates are stored many times; one shared key means no firm can be cut off or crypto-shredded alone

**Changed:** presigned part uploads to a staging bucket; an ingest worker hashes on the server, dedups within the firm and encrypts each new blob with its own data key wrapped by the firm's key

- **Upload:** POST /uploads checks edit on the folder and returns presigned PUT URLs (1 h) for 8 MB parts; files ≤ 8 MB go in one PUT, and a 5 GB file is 640 parts, 4–8 in parallel. After a drop, GET /uploads/{id} lists the parts received and gives fresh URLs for the rest. Bytes never pass through our servers. Staging is encrypted at rest by the store; finished uploads are deleted after ingest and abandoned ones after 7 days
- **Complete:** assembles the parts, then inserts the version (processing) and a job row in one transaction; workers claim jobs with SKIP LOCKED and a lease, so no separate queue is needed
- **Ingest:** the worker streams the file once: SHA-256, malware scan (an infected file goes to blocked), then looks up content_key = HMAC(firm secret, SHA-256) in the firm's blob table. A hit adds a ref row from the new version to that blob; a miss encrypts the file in 8 MB segments (AES-256-GCM, so range reads decrypt only what they need) with a fresh data key, writes the blob and stores the data key wrapped by the firm key. Then the version goes to ready
- **Dedup that leaks nothing:** the client always uploads every byte and the server hashes, so a user can't claim a hash to get a blob they never had, and can't learn that the same document sits in a matter behind a wall; dedup stays per firm, since per-firm keys make cross-firm dedup impossible anyway
- **Firm key:** it never leaves the HSM; the key service unwraps data keys only for the ingest and download roles, and logs each unwrap. A firm that leaves, or pulls its own key, makes all its blobs unreadable at once (crypto-shredding)
- **Delete:** a version's ref is removed; a blob with zero refs for 30 days is freed by the sweeper, as in Image Sharing; a legal hold on a workspace blocks deletes

**Size:** 5M uploads/day × 2 MB = 10 TB/day ≈ 0.9 Gbps on average, \~2.8 Gbps at peak, all straight to the object store. Ingest \~350 MB/s at peak: hash and encrypt at \~500 MB/s per core is under 1 core, the scan at \~50 MB/s per core is \~7 cores; a 5 GB file is ready in \~2 min. Dedup saves \~30% (the same contracts and attachments across matters): 4 PB → \~2.8 PB stored, growing 7 TB/day ≈ 2.6 PB/year

**When things fail:** a worker dies or stalls → its lease expires and another worker redoes the job (the blob lookup makes it idempotent); each attempt writes its object under the version id plus its lease id, and the final transaction (blob row, ref, version ready) commits only while that lease is still held, so a stalled worker can't overwrite or delete what the redo stored; a losing attempt deletes only its own object, and the sweeper removes objects no blob row points to after a day; two copies of the same file ingested at once → the unique content_key lets one blob win, and the other job links to it and deletes the object it wrote; the key service is down → ingest waits and files stay processing, nothing is lost; a part is corrupted → the store rejects it against its checksum header and the client resends that part

**Trade-off:** I chose server-side hashing after a full upload, deduped only inside a firm, over a client-sent hash that skips the upload when the content already exists. The client hash saves upload bandwidth, but it trusts the client and tells the uploader that a document exists somewhere they may be walled off from; I'd allow it only for a user re-uploading a file they can already see.

**In the interview:** "Files upload in 8 MB presigned parts that resume after a drop, a worker hashes them on the server and stores one blob per distinct content inside each firm, encrypted with its own data key wrapped by the firm's key in an HSM, so a firm can be crypto-shredded and dedup never reveals what exists."

### Step 3 · DD3 Audit every access, revoke at once

```mermaid
flowchart LR
  CL[Client] --> API[API servers + download pool: decrypt and stream 8 MB segments]:::new
  API -- "session check, every request and every segment" --> SES[(Session store, server-side)]:::new
  API -- "grant and wall check, every request and every segment" --> DB[(SQL DB: grants, outbox)]
  API -- "audit event, acked before the answer" --> LOG[(Audit log: append-only, 3 zones)]:::new
  DB -- "outbox: shares, revokes, uploads" --> LOG
  LOG --> AW[Audit writer]:::new
  AW -- "hourly hash-chained batches, write-once, 7 years" --> ARC[(Object store: audit archive)]:::new
  AW --> AQ[(Audit query store: by firm and day)]:::new
  classDef new stroke:#f60,stroke-width:3px
  class API,SES,LOG,AW,ARC,AQ new
```

#### DD3 · Every access leaves a record that can't be edited, and a revoke works on the next request

**Problem:** log lines can be lost or edited; a presigned URL or a signed login token outlives a revoke by up to an hour

**Changed:** opaque server-side sessions; checks read the shard primary on every request with no permission cache; downloads stream through our pool and re-check every segment and every second; audit events go to an append-only log before the answer, and are archived in hash-chained, write-once batches

- **Sessions:** a session id is looked up on every request; disabling a user or signing out a guest deletes their sessions, so the next request fails
- **Revoke:** deleting or ending the grant row is the revoke; checks read the primary (a lagging replica could miss it) and cache nothing, so the next request is denied
- **Downloads:** no presigned download URLs. The download pool unwraps the data key, then decrypts and streams 8 MB segments, re-checking the session and the permission (grants and walls) before each one and at least once a second while one is still being sent, so a revoke or a disabled account cuts a running 5 GB download within about a second even on a slow link. Responses are no-store, and there is no shared cache for files
- **View only:** the viewer gets rendered pages watermarked with the viewer's name and the time, never the original; a file already downloaded can't be recalled, which is why guests start at view
- **Audit event:** actor (user, guest or link; IP), action, node and version, bytes, decision with its reason (denied attempts too). For reads the API appends the event to the audit log and waits for the ack before answering; if the log can't take it, the request fails (fail closed). Changes write the event to an outbox row in the same transaction as the change, and a relay ships it, so a committed share is never missing
- **Tamper-evident archive:** the audit writer groups events per firm per hour into a batch in write-once storage kept 7 years; each batch holds the hash of the previous one, and a signed daily digest per firm means any edit or deletion breaks the chain. It also loads the query store, so "who opened this file" or "what did this guest see" answers in seconds, and exports a matter's trail for court

**Size:** 300M events/day × \~1 KB = 300 GB/day, \~10k/s at peak; the log keeps 7 days (\~2.1 TB, ×3 replicas). Archive: \~110 TB/year raw, \~5× compression → \~22 TB/year, \~150 TB over 7 years; the query store keeps the last year hot. Download pool: 50M opens × 2 MB = 100 TB/day ≈ 9 Gbps on average, \~28 Gbps at peak, \~15 machines at \~2 Gbps each (run 20); per-segment re-checks (session + permission) are at least one per open, \~1.7k/s at peak (50M/day ≈ 580/s × 3; most files fit in one 8 MB segment), and the once-a-second check adds at most one per open download, \~1.4k/s at peak if clients average 20 Mbps (3.5 GB/s ÷ 2.5 MB/s)

**When things fail:** the audit log is down → reads fail closed, which is why it is replicated across 3 zones; the relay is down → changes still commit and their events arrive late, never lost; the writer crashes → it resumes from its offset and drops repeats by event_id; the session store is down → requests fail closed until its replica takes over

**Trade-off:** I chose to stream downloads through our own pool and re-check every segment, over handing out short-lived presigned URLs, because no URL can outlive a revoke and we decrypt with the firm's key anyway. Presigned URLs take the bytes off our servers; I'd switch to 60-second, one-segment URLs if "immediately" could mean a minute, or if download traffic grew far beyond \~28 Gbps.

**In the interview:** "Every request checks an opaque session and the grant rows on the shard primary with no cache, downloads stream through our servers and re-check every 8 MB and every second, and each access is written to an append-only log before we answer, then archived per firm in hash-chained, write-once batches for 7 years."
