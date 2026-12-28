# LLM Prompt Playground · system design, step by step

**Company tags:** `Anthropic` `OpenAI`

PDF: [prompt-playground.pdf](prompt-playground.pdf)

> Part 2 · Design: a version is an immutable manifest of content hashes, so versions share every unchanged part; the live draft is one row per prompt, overwritten every second with what changed since the last version; pasted documents and long outputs live once per workspace in the object store and are fetched by hash; a run is a row plus a background task on the API server that streams from the LLM gateway into a stream buffer, the browser reads it over SSE and resumes after drops, and Stop cancels the upstream call within a second

Limits and metering are the ones in [LLM API Gateway](../llm-api-gateway/README.md); the stream buffer and SSE resume work as in [Chat assistant](../chatgpt/README.md) DD1; co-editing, if asked, would use OT as in [Collaborative docs](../google-docs/README.md). This design focuses on what differs: storing many small edits of big prompts, very large prompts, and a run path the user can compare, cancel and replay.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. Write a prompt (system message, messages, model and parameters, template variables), with autosave; long documents can be pasted in (up to 2 MB)
2. Run it against one or more models, watch the output stream in, and stop a run
3. Keep a version history of each prompt: view, diff and restore any version; compare runs side by side
4. Share a prompt by link (read-only; the viewer can fork it into their own workspace)

Below the line: real-time co-editing, evaluation datasets and batch runs, executing tool calls, billing, workspace admin

### Non-functional requirements

- **No lost typing:** autosave acks in < 100 ms p99; a tab crash loses at most \~1 s of edits
- **Fast runs:** the playground adds < 100 ms before the gateway's first token; Stop ends generation (and billing) within \~1 s
- **Faithful history:** a version never changes once saved; a recorded run matches what the user saw, and says which version, model and parameters produced it
- **Efficient storage:** many small edits to a big prompt don't copy the unchanged parts
- **Private by default:** share links can't be guessed and can be revoked
- **Scale (assumed):** 1M monthly users, 100k daily; 20k editing at peak (\~5k autosaves/s); 1M versions/day; 3M model runs/day (\~35/s on average, \~150/s at peak, \~20 s each → \~3k streams open at peak); prompts: median 4 KB, 20% of versions carry a pasted document of \~200 KB on average, max 2 MB; \~20k new documents/day (the rest reuse one already pasted)

### API

- POST /prompts {fork_of: share token?} → prompt_id · GET /prompts/{id} → head version + draft row
- PUT /prompts/{id}/draft {client_id, seq, loaded (client_id, seq), base_version_id, manifest, changed small parts inline} → ack (autosave)
- POST /prompts/{id}/versions {same body as the draft PUT} → version_id (Save) · GET /prompts/{id}/versions?cursor= → versions, each with its runs' ids and previews
- POST /run-groups {group_id (made by the client with the prompt's shard prefix, so a retry gets the same runs back), version_id, or the draft PUT's body to commit the draft in the same request; variables (values ≤ 16 KB inline, larger ones as part hashes), columns: [{model, params}]} → group_id, version_id, run_ids
- GET /run-groups/{id}/stream (SSE, Last-Event-ID; a finished group replays its saved run rows, which is how compare opens old runs) · POST /runs/{id}/cancel
- POST /prompts/{id}/shares {version_id?} → link · GET /shares/{token} → prompt_id, version_id, manifest · DELETE /shares/{id} (revoke)
- Blob upload and part reads (POST /blobs:check, GET /prompts/{id}/parts/{hash}) are added in DD2

Auth: user session → user_id and the current workspace_id, which new prompts, forks and /blobs:check use; every other call checks that the prompt is in it, except reads with a share token

### Entities

IDs (prompt_id, version_id, group_id) are ULIDs with the workspace's shard as a prefix, and run_id = group_id + column number (DD3), so a route keyed by any of them goes straight to its shard

- **prompt** (Postgres, sharded by workspace_id): prompt_id, workspace_id, title, head_version_id, saved_version_id (moved only by Save)
- **prompt_version** (same shard): version_id (ULID), prompt_id, parent_version_id, author_id, manifest (JSONB: model, params, variables (a value over 16 KB as its part hash), system and messages as lists of part hashes), created_at
- **blob** (same shard): (workspace_id, sha256) PK, size, bytes inline if ≤ 16 KB else object key, committed, last_seen_at (for GC, DD2)
- **draft** (same shard, one row per prompt): prompt_id PK, base_version_id, client_id, seq, manifest (JSONB), changed small parts (path → text), updated_at
- **run** (same shard, partitioned by month of the time inside group_id, so a retry lands in the same partition): run_id, group_id, prompt_id, version_id, user_id, model, params, variables (values over 16 KB as part hashes), state (queued / running / done / cancelled / failed), output (text inline if ≤ 16 KB), output_blob_hash (object store, only for longer outputs), preview (200 chars), prompt_tokens, output_tokens; lease_owner, lease_until (lease held by the API node running it, DD3)
- **share_link** (small global table, looked up by token_hash): token_hash PK, workspace_id, prompt_id, version_id (null = latest saved), created_by, revoked_at

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · edit:** the editor keeps the prompt in a client store and PUTs the whole prompt JSON every \~1 s while typing; each save becomes a version row with a full copy

**Core 2 · run:** the API calls the LLM gateway with the org's limits and streams tokens back on the same HTTP response; the output is saved at the end

**Core 3 · history and compare:** the history panel lists version rows; compare opens two runs side by side

**Core 4 · share:** a link with the prompt_id opens it read-only

**Why start here:** the simplest design that covers the core flows; then fix the problems one by one

**Problems:**

1. Every autosave copies the whole prompt: 5k saves/s × 43 KB average ≈ 215 MB/s at peak, nearly all unchanged text, and history fills with near-identical copies; a link by prompt_id can be guessed and not revoked
2. A pasted 2 MB document rides in every save, run request and version row; the same document pasted into ten prompts is stored ten times
3. The run lives inside one HTTP request: a drop loses the output, Stop only closes the socket (the model may keep billing), one user can open 50 streams, and a crashed server leaves no record

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Versions and many small edits

![Step 1 · DD1 Versions and many small edits](diagrams/step-1.png)

#### DD1 · A version is a manifest of hashes; the draft is one row

**Problem:** users edit a few characters at a time but save often; full copies make writes and history grow with prompt size, not with what changed

**Changed:** versions are immutable manifests of content-addressed parts; the live draft is one row per prompt; a run or save turns the draft into a new version

- **Version:** a manifest (\~1 KB) of model, params, variables, and the system message and each message as a list of part hashes; a variable value over 16 KB is a part too. Each part's text is stored once as a blob keyed by (workspace_id, SHA-256). Two versions that differ in one message share every other blob
- **Draft:** every \~1 s while typing, the browser PUTs its manifest plus each small part changed since the base version; the server overwrites the row, and IndexedDB holds the draft until acked. A document over 16 KB is only a hash and is read-only, shown collapsed; to change it, the user pastes a new version (one upload, DD2). Typed text is capped at 16 KB per message; anything longer goes in as a pasted document. Each save carries client_id and an increasing seq and applies only if the base matches and the row was last written either by this tab with a lower seq, or by another tab at exactly the (client_id, seq) this tab loaded. So a lost ack does no harm (the next save has a higher seq), a repeat of the current seq just gets the ack, an older one is ignored, and a second tab gets "edited in another tab"
- **Commit:** Run or Save sends the same body (Run inside POST /run-groups). In one transaction the server inserts the inline parts as blob rows, checks every manifest hash has a row, inserts the version (parent = base), moves head_version_id and resets the draft to the new base, under the same check as a save, so of two commits from one base only the first wins
- **History and share:** a diff fetches only the parts whose hashes differ; restore first commits the current draft if it changed, so no edits are lost, then commits the old manifest as the new head. A share link is a random 128-bit token, stored as a hash, pointing to one version or to saved_version_id (moved only by Save, so no unfinished edits); revoke sets revoked_at; fork copies the manifest and blob rows, and copies each large part's object under the fork's workspace (DD2)

**Size:** 1M versions/day × (\~1 KB manifest + \~2 KB of changed parts) ≈ 3 GB/day, plus 20k new pasted documents × 200 KB ≈ 4 GB/day → \~7 GB/day instead of 1M × 43 KB ≈ 43 GB/day for full copies. Autosave: 5k saves/s × \~5 KB ≈ 25 MB/s instead of 215 MB/s, as 5k single-row updates/s across shards

**When things fail:** a save fails → the next one carries the whole draft anyway, and IndexedDB keeps it across a tab crash; a commit dies halfway → nothing is written (one transaction)

**Trade-off:** I chose content-addressed versions plus a draft row overwritten every second: any version opens in one read, parts dedup, and a save is one idempotent write with nothing to replay. An op log sends only the typed ops (assume a few hundred bytes per save: 5k × \~300 B ≈ 1.5 MB/s against 25 MB/s) and is better once real-time co-editing needs ops for OT anyway.

**In the interview:** "A version is an immutable manifest of about 1 KB: model, params, variables, and each message as a list of part hashes, with each part's text stored once as a blob keyed by workspace and SHA-256. Two versions that differ in one message share every other blob. The live draft is one row per prompt, overwritten every second with what changed since its base version; IndexedDB holds it until acked, so a tab crash loses about a second. Each save carries a client id and a rising seq: the same tab always moves forward, even after a lost ack, and a second tab is caught. Run or Save commits the draft as a new version in one transaction. I chose this over an op log, which writes fewer bytes but needs replay; I'd add ops for real-time co-editing. Here I'd do the math: 1M versions at about 3 KB plus 4 GB of new documents is about 7 GB a day, against 43 GB for full copies."

### Step 2 · DD2 Very large prompts and outputs

![Step 2 · DD2 Very large prompts and outputs](diagrams/step-2.png)

#### DD2 · A 2 MB document is uploaded once and stored once

**Problem:** pasted documents of 200 KB to 2 MB make saves, version rows and run requests huge, and the same document is stored again in every prompt that uses it

**Changed:** parts and outputs over 16 KB go to the object store, uploaded by the browser directly and deduped per workspace by hash; small ones stay inline in Postgres

- **Upload:** a pasted document becomes its own part (read-only in the editor; a new version is a new paste). The browser hashes it, asks which hashes are missing, and PUTs only those with presigned URLs; the object store checks the SHA-256. Each upload is confirmed right away by calling check again (HEAD, then insert the blob row), so pasting the same contract into another prompt uploads nothing
- **Small stays inline:** parts ≤ 16 KB (median prompt 4 KB) live in the Postgres blob row, and outputs ≤ 16 KB (average 4 KB) in the run row with a 200-character preview, so normal saves, runs and history lists never touch the object store. Parts are immutable, so the API servers running runs (DD3) cache them in memory by hash when they build the request
- **API added:** POST /blobs:check {hashes} → missing hashes and presigned upload URLs (called again after an upload, it confirms that hash) · GET /prompts/{id}/parts/{hash}?version_id= or run_id= (plus the share token for a link viewer) → bytes if inline, else a presigned GET
- **Access:** a blob is read only through a version, draft or run the caller may read (workspace member: a hash in the draft or that version; share token: only if it resolves to that version and its manifest holds the hash), never by bare hash; dedup and /blobs:check are per workspace, so nobody can probe another workspace's documents
- **GC:** versions are immutable and never deleted, so a committed blob never becomes garbage and nothing needs a mark phase over versions. Blob rows written by a commit, a fork or a run's long output are committed; rows from /blobs:check confirms start committed = false, and a commit or a run insert that references them (a run's large variables) sets it true. A weekly cron job in the API servers deletes blobs with committed = false whose last_seen_at is over 7 days old and that no draft references (a partial index finds them; drafts are one row per prompt), plus objects with no blob row (an upload never confirmed) older than 7 days. Checks, commits and confirms refresh last_seen_at, and the delete re-checks it in the same statement, so a commit in progress can't lose a blob. Objects are keyed by workspace, hash and upload id, so a re-upload never shares a key with an object being swept, and a fork copies each large object to its own workspace's key, so one workspace's sweep never deletes an object a fork still uses

**Size:** documents: 20k new/day × 200 KB ≈ 4 GB/day in the object store, against 20% × 1M versions × 200 KB ≈ 40 GB/day if every version copied its document. Outputs: 3M runs × 4 KB ≈ 12 GB/day, nearly all inline in monthly run partitions.

**When things fail:** object store slow → normal prompts carry on (their parts are inline); runs with documents wait, then fail with a clear error; an upload that never commits is swept after 7 days

**Trade-off:** I chose one object per document, deduped by hash, because it covers the common case of pasting the same document again. Content-defined chunking would store only the changed \~64 KB of an edited document; I'd add it, and allow editing in place, if users often needed to change big documents, since today each change is a fresh paste of the whole document.

**In the interview:** "Anything over 16 KB, like a pasted document, becomes its own part in the object store. The browser hashes it, asks which hashes are missing, and uploads only those with presigned URLs. Dedup is per workspace, so pasting the same contract into another prompt uploads nothing. Parts and outputs up to 16 KB stay inline in Postgres, so normal saves and runs never touch the object store. Versions never change, so a weekly job deletes only uploads no commit, run or draft has used for 7 days; the delete re-checks in the same statement, so a commit in progress can't lose a blob. If the object store is slow, normal prompts carry on. I chose one object per document over content-defined chunking because it covers pasting the same document again; I'd chunk if users often needed to edit big documents in place. Here I'd do the math: 20k new documents a day at 200 KB is 4 GB a day, against 40 GB if every version copied its document."

### Step 3 · DD3 The run path: stream, cancel, limit, record

![Step 3 · DD3 The run path: stream, cancel, limit, record](diagrams/step-3.png)

#### DD3 · Stream to the browser, stop within a second, record every run

**Problem:** a run tied to one HTTP response loses its output on a drop, can't really be stopped, has no per-user limit, and leaves no record if the server dies

**Changed:** the API server that accepts a run owns it as a background task and writes to a stream buffer, the browser reads over SSE, cancel is a flag the task checks, and the run row is the record

- **Start:** POST /run-groups returns the existing runs if the group_id already exists; otherwise it checks the user's limits in Redis (≤ 8 open streams, ≤ 60 runs/min; open streams are a per-user sorted set scored by lease expiry, so a dead node's runs stop counting), in one transaction commits a changed draft (DD1) and inserts one run row per compare column (run_id = group_id + column number; queued, lease_owner = this API node, lease_until = now + 30 s), and starts a background task per run on the same node, which calls the LLM gateway (token limits and metering are the gateway's). An overlapping retry conflicts on the draft or the primary key, looks the group up again and returns those runs
- **Stream:** each run task appends output every \~50 ms to one Redis stream per compare group, entries tagged by run_id. The browser opens one SSE connection per group; the stream entry id is the SSE event id, so after a drop one Last-Event-ID resumes every column
- **Cancel:** Stop sets a cancel flag in Redis; each API node reads the flags for all its runs every 250 ms, aborts the upstream request (the gateway stops the model and settles tokens), and writes a final cancelled event. The browser keeps the stream open until that event, so the saved output is exactly what it showed
- **Record and lease:** the run task renews the 30 s lease every 10 s in Postgres and moves the run's score in the user's Redis open-streams set to the new lease_until, and aborts if a renewal fails. At the end, one transaction writes state, output (inline or object store, DD2), preview and token counts, only if state is queued or running and lease_owner = me, so a slow task can't overwrite the reaper's failed; then the task removes the run from the open-streams set

**Size:** 150 runs/s at peak × \~20 s ≈ 3k open streams; \~50 tokens/s each ≈ 150k tokens/s through the gateway; buffer writes 3k × 20/s ≈ 60k appends/s over a few Redis shards; one API node holds \~10k SSE connections plus its share of the 3k run tasks (each mostly waiting on the network), so 2 or 3 nodes for failover; Postgres \~600 run writes/s at peak (150 inserts, 300 lease renewals, 150 final updates)

**When things fail:** SSE drops → reconnect with Last-Event-ID; an API node dies → its runs' leases expire, a reaper on the other API nodes marks the run failed (only if still queued or running with an expired lease) and saves the partial text still in the buffer (TTL 10 min); no automatic retry (it costs tokens); Redis is down → new runs are refused (limits fail closed), while running tasks keep generating and save their row at the end (the lease is in Postgres), so the browser shows the saved output on reload and Stop waits for Redis or the run's end; the gateway returns 429 → the run fails at once with its Retry-After shown

**Trade-off:** I chose SSE with a stream buffer over a WebSocket because the output is one-way, cancel is an ordinary POST, and Last-Event-ID gives resume. A WebSocket is better once the editor needs a two-way channel anyway, as with real-time co-editing.

**In the interview:** "I decouple the run from the browser but keep it on the API server. Starting a run checks limits in Redis, 8 open streams and 60 runs a minute, and inserts a run row per compare column, leased to the API node that took it, as a background task. The task calls the LLM gateway and appends output every 50 ms to a Redis stream per group; the browser reads it over SSE and resumes with Last-Event-ID. I chose SSE over a WebSocket because output is one-way. Stop sets a flag nodes read every 250 ms; the task aborts upstream and writes a final event, so the saved output matches the screen. If a node dies, its leases lapse and a reaper on another node marks the run failed with the partial text, with no retry. Here I'd do the math: 150 runs a second for 20 seconds is about 3k streams and 60k appends a second: a few Redis shards and our 2 or 3 API nodes."

**If there's time:** a virtualized viewer and a token-count web worker for big documents; render once per animation frame so four columns don't lock the page; delta-compressed versions if blob storage became the main cost
