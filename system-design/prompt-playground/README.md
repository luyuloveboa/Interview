# LLM Prompt Playground · system design, step by step

**Company tags:** `Anthropic` `OpenAI`

PDF: [prompt-playground.pdf](prompt-playground.pdf)

> Part 2 · Design: a version is an immutable manifest of content hashes, so versions share every unchanged part; the live draft is one row per prompt, overwritten every second with what changed since the last version; pasted documents and long outputs live once per workspace in the object store and are fetched by hash; a run is a row plus a worker that streams from the LLM gateway into a stream buffer, the browser reads it over SSE and resumes after drops, and Stop cancels the upstream call within a second

Limits, token reserve-and-settle and metering are the ones in [LLM API Gateway](../llm-api-gateway/README.md); the stream buffer and SSE resume work as in [Chat assistant](../chatgpt/README.md) DD1; real-time co-editing, if asked, would use OT as in [Collaborative docs](../google-docs/README.md). This design focuses on what differs: storing many small edits of big prompts, very large prompts, and a run path the user can compare, cancel and replay.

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
- **Scale (assumed):** 1M monthly users, 100k daily; 20k editing at peak (\~5k autosaves/s); 1M versions/day; 3M model runs/day (\~35/s on average, \~150/s at peak, \~20 s each → \~3k streams open at peak); prompts: median 4 KB, 20% of versions carry a pasted document of \~200 KB on average, max 2 MB

### API

- POST /prompts → prompt_id · GET /prompts/{id} → head version + draft row
- PUT /prompts/{id}/draft {client_id, seq, base_version_id, manifest, changed small parts inline, edit lists on large parts} → ack (autosave)
- POST /blobs:check {hashes} → missing hashes and presigned upload URLs · POST /blobs:confirm {hash} → blob row (after any upload)
- POST /prompts/{id}/versions {same body as the draft PUT} → version_id (Save) · GET /prompts/{id}/versions?cursor=
- POST /run-groups {version_id, or the draft PUT's body to commit the draft in the same request; variables (values ≤ 16 KB inline, larger ones as part hashes), columns: [{model, params}]} → group_id, run_ids
- GET /run-groups/{id}/stream (SSE, Last-Event-ID) · POST /runs/{id}/cancel · GET /runs/{id}
- GET /versions/{id}/parts/{hash} → bytes if inline, else a presigned GET (workspace member, or a share token that resolves to this version and whose manifest holds this hash) · GET /prompts/{id}/parts/{hash} → same, for a hash in the draft (workspace member only)
- POST /prompts/{id}/shares {version_id?} → link · GET /shares/{token} → manifest · DELETE /shares/{id} · POST /shares/{token}/fork

### Entities

IDs (prompt_id, version_id, group_id, run_id) are ULIDs with the workspace's shard as a prefix, so a route keyed by any of them goes straight to its shard

- **prompt** (Postgres, sharded by workspace_id): prompt_id, workspace_id, owner_id, title, head_version_id, saved_version_id (moved only by Save), deleted_at
- **prompt_version** (same shard): version_id (ULID), prompt_id, parent_version_id, author_id, manifest (JSONB: model, params, variables (a value over 16 KB as its part hash), system and messages as lists of part hashes), label, created_at
- **blob** (same shard): (workspace_id, sha256) PK, size, bytes inline if ≤ 16 KB else object key, last_seen_at
- **draft** (same shard, one row per prompt): prompt_id PK, base_version_id, client_id, seq, manifest (JSONB), changed small parts (path → text), edit lists on large parts (hash → [(offset, delete count, text)]), updated_at
- **run** (same shard, partitioned by month): run_id, group_id, prompt_id, version_id, user_id, model, params, variables (values over 16 KB as part hashes), state (queued / running / done / cancelled / failed), output (text inline if ≤ 16 KB), output_blob_hash (object store, only for longer outputs), preview (200 chars), prompt_tokens, output_tokens, ttft_ms, lease_owner, lease_until
- **share_link** (small global table, looked up by token_hash): token_hash PK, workspace_id, prompt_id, version_id (null = latest saved), created_by, revoked_at

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · edit:** the editor keeps the prompt in a client store and PUTs the whole prompt JSON every \~1 s while typing; each save becomes a version row with a full copy

**Core 2 · run:** the API calls the LLM gateway with the org's limits and streams tokens back on the same HTTP response; the output is saved at the end

**Core 3 · history and compare:** the history panel lists version rows; compare opens two runs next to each other

**Core 4 · share:** a link with the prompt_id opens it read-only

**Why start here:** the simplest thing that meets every functional requirement; then fix the problems one by one

**Problems:**

1. Every autosave copies the whole prompt: 5k saves/s × 43 KB average ≈ 215 MB/s at peak, nearly all unchanged text, and history fills with near-identical copies; a link by prompt_id can be guessed and not revoked
2. A pasted 2 MB document rides in every save, every run request and every version row; the same document pasted into ten prompts is stored ten times; the editor freezes on it
3. The run lives inside one HTTP request: a dropped connection loses the output, Stop only closes the socket (the model may keep generating and billing), one user can open 50 streams, and a crashed server leaves no record of the run

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Versions and many small edits

![Step 1 · DD1 Versions and many small edits](diagrams/step-1.png)

#### DD1 · A version is a manifest of hashes; the draft is one row

**Problem:** users edit a few characters at a time but save often; full copies make writes and history grow with prompt size, not with what changed

**Changed:** versions are immutable snapshots of pointers to content-addressed parts; the live draft is one row per prompt, overwritten every second with what changed since its base version; a run or save turns the draft into a new version

- **Version:** a manifest (\~1 KB) of model, params, variables, and the system message and each message as a list of part hashes; a variable value over 16 KB is a part too. Each part's text is stored once as a blob keyed by (workspace_id, SHA-256). Two versions that differ in one message share every other blob, so a version costs \~1 KB plus what changed, and opening any old version is one row plus its blobs, with no replay
- **Draft:** every \~1 s while typing, the browser PUTs the whole draft: its manifest plus the text of each small part changed since the base version. A document over 16 KB is only a hash: it is uploaded and confirmed at paste time (DD2), and edits inside it are kept in the draft as a short list of (offset, delete count, text) on that hash; past 16 KB of edits the browser uploads and confirms the edited document as a new part (as at paste time). The server overwrites the row, so opening a prompt is base version + draft row, and IndexedDB holds the current draft until it is acked
- **One writer:** the browser keeps one save or commit in flight, each with its client_id and an increasing seq. A save succeeds only if the row's base is the browser's base and the row's (client_id, seq) is what this tab last saw, or is this tab's own with a lower seq; a late duplicate of an older save is acked and ignored. If another tab saved in between, the check fails: "edited in another tab", reload
- **Commit:** Run or Save sends the same body as a save (Run inside POST /run-groups, so version and runs commit in one request); an edited document is first uploaded and confirmed as a new part (DD2). In one transaction the server hashes and inserts the inline parts as blob rows, checks every manifest hash has a row, inserts the version (parent = base), moves head_version_id to it and resets the draft row to the new base with no changes, under the same check as a save, so of two commits from one base only the first wins. The next save simply goes on the new base; a rerun with no changes reuses the head version
- **History and diff:** the version list is metadata only; a diff compares manifests by hash and fetches only the parts that differ. Restore = commit the draft (so unsaved edits stay in history), then commit the old manifest as the new head; the browser blocks typing until the ack and reloads
- **Share:** a link carries a random 128-bit token; only its hash is stored, pointing to one version or to "latest", which is saved_version_id (moved only by Save, never by a Run), so a link never shows unfinished edits; revoke sets revoked_at. A token grants only the version it resolves to now and the hashes in its manifest, never parent_version_id, so a viewer can't walk back to a version that held a since-removed secret. Fork copies the manifest and its blob rows into the viewer's workspace

**Size:** 1M versions/day × (\~1 KB manifest + \~2 KB of changed parts) ≈ 3 GB/day, plus 20k new pasted documents × 200 KB ≈ 4 GB/day → \~7 GB/day (\~2.6 TB/year) instead of 1M × 43 KB ≈ 43 GB/day (\~16 TB/year) for full copies. Autosave: 5k saves/s × \~5 KB (manifest + changed small parts) ≈ 25 MB/s instead of 215 MB/s, as 5k single-row updates/s across shards

**When things fail:** a save fails → the next one carries the whole draft anyway, and IndexedDB keeps it across a tab crash; a commit dies halfway → nothing of it is written (one transaction); an orphaned upload is swept by GC (DD2)

**Trade-off:** I chose content-addressed versions plus a draft row overwritten every second: any version opens in one read, parts dedup, and a save is one idempotent write with nothing to replay. An op log writes \~15× fewer bytes and is better once real-time co-editing needs ops for OT anyway; I'd add delta-compressed versions only if blob storage became the main cost.

**In the interview:** "A version is an immutable manifest of about 1 KB: model, params, variables, and each message as a list of part hashes, with each part's text stored once as a blob keyed by workspace and SHA-256. Two versions that differ in one message share every other blob, and any old version opens in one read with no replay. The live draft is one row per prompt, overwritten every second with what changed since its base version; IndexedDB holds it until acked, so a tab crash loses about a second. A client id and seq on each save drops late duplicates and catches a second tab. Run or Save commits the draft as a new version in one transaction. I chose this over an op log, which writes fewer bytes but needs replay; I'd add ops for real-time co-editing. Here I'd do the math: 1M versions at about 3 KB plus 4 GB of new documents is about 7 GB a day, against 43 GB for full copies."

### Step 2 · DD2 Very large prompts and outputs

![Step 2 · DD2 Very large prompts and outputs](diagrams/step-2.png)

#### DD2 · A 2 MB document is uploaded once and stored once

**Problem:** pasted documents of 200 KB to 2 MB make saves, version rows and run requests huge, the same document is stored again in every prompt that uses it, and the editor freezes

**Changed:** parts and outputs over 16 KB go to the object store, uploaded by the browser directly and deduped per workspace by hash; small ones stay inline in Postgres

- **Upload:** a pasted document becomes its own part. The browser hashes it, asks which hashes are missing, and PUTs only those with presigned URLs; the object store checks the SHA-256 sent with the upload, so nobody can store wrong bytes under a hash. Every upload (at paste time, commit or past 16 KB of edits) is confirmed right away (/blobs:confirm: HEAD, then insert the blob row), so pasting the same contract into another prompt uploads nothing
- **Small stays inline:** parts ≤ 16 KB (most of them; median prompt 4 KB) live in the Postgres blob row, and outputs ≤ 16 KB (average 2 KB) in the run row itself, so normal saves and runs never touch the object store and dropping an old run partition frees its outputs
- **Editor:** document blocks show collapsed (name, size, token count, first lines); opening one uses a virtualized viewer that renders only visible lines. A web worker counts tokens, so the user sees whether the prompt fits the model's context before running. Edits inside a document are kept in the draft row as a short edit list on its hash (DD1); the document is uploaded once when pasted, and again as a new part at commit or once its edits pass 16 KB
- **Run assembly:** parts are immutable, so each server that starts runs (the run service in DD3) caches them in memory by hash and builds the request from the manifest, resolving large variable values from the blob store the same way; the request to the gateway carries the full text
- **Outputs:** the run row keeps a 200-character preview and token counts, so history and compare lists load without fetching outputs; the full output is fetched when a run is opened
- **Access:** a blob is read only through a version, draft or run the caller may read (workspace member, or a share token that resolves to that version now and whose manifest holds the hash), via GET /versions/{id}/parts/{hash} (or /prompts/{id}/parts/{hash} for a hash only in the draft), never by bare hash. Dedup and /blobs:check are per workspace, so nobody can probe whether another workspace holds a document
- **GC:** weekly mark and sweep: mark every hash referenced by versions, drafts and runs, delete the rest whose last_seen_at is over 7 days old, and objects with no blob row (an upload never confirmed) once their upload is over 7 days old. /blobs:check and commits set last_seen_at on hashes they find present, and a confirm sets it on the new row, so a commit in progress can't lose a blob to a sweep. The sweep deletes a row only if its last_seen_at is still old (same statement), then the object key that row held; objects are keyed by hash plus upload id, so a re-upload of a swept document never shares a key with the object being deleted

**Size:** documents: 20k new/day × 200 KB ≈ 4 GB/day in the object store, against 20% × 1M versions × 200 KB ≈ 40 GB/day if every version copied its document. Outputs: 3M runs × 2 KB ≈ 6 GB/day, nearly all inline in monthly run partitions. Run assembly at peak: 150 runs/s × 20% with a document × 200 KB ≈ 6 MB/s, mostly cache hits. Largest request: 2 MB ≈ 500k tokens, rejected in the browser if over the chosen model's context

**When things fail:** object store slow → edits and runs of normal prompts carry on (their parts are inline); runs with documents wait, then fail with a clear error; an upload that never commits is swept after 7 days

**Trade-off:** I chose one object per document, deduped by hash, because it is simple and covers the common case of pasting the same document again. Content-defined chunking would store only the changed \~64 KB when someone edits inside a document; I'd add it if users often edited big documents in place, since each such commit now uploads the whole document.

**In the interview:** "Anything over 16 KB, like a pasted document, becomes its own part in the object store. The browser hashes it, asks which hashes are missing, and uploads only those with presigned URLs; the object store checks the SHA-256. Dedup is per workspace, so pasting the same contract into another prompt uploads nothing. Parts and outputs up to 16 KB stay inline in Postgres, so normal saves and runs never touch the object store. A weekly mark and sweep deletes unreferenced blobs older than 7 days, and commits refresh last_seen_at, so an in-progress commit can't lose a blob. If the object store is slow, normal prompts carry on. I chose one object per document over content-defined chunking because it covers pasting the same document again; I'd chunk if users often edited big documents in place. Here I'd do the math: 20k new documents a day at 200 KB is 4 GB a day, against 40 GB if every version copied its document."

### Step 3 · DD3 The run path: stream, cancel, limit, record

![Step 3 · DD3 The run path: stream, cancel, limit, record](diagrams/step-3.png)

#### DD3 · Stream to the browser, stop within a second, record every run

**Problem:** a run tied to one HTTP response loses its output on a drop, can't really be stopped, has no per-user limit, and leaves no record if the server dies

**Changed:** generation is decoupled from the browser connection: a worker owns each run and writes to a stream buffer, the browser reads over SSE, cancel is a flag the worker checks, and the run row is the record

- **Start:** POST /run-groups first checks the user's limits in Redis (≤ 8 open streams, ≤ 60 runs/min), then commits a changed draft as a version (DD1), inserts one run row per compare column (state queued, lease_owner = the chosen worker, lease_until = now + 30 s) and hands each run to that worker. Open streams are a per-user sorted set scored by lease expiry, so a dead worker's runs stop counting when their lease ends. The worker calls the LLM gateway with org, user and run_id, so token limits and metering are the gateway's. One request before the gateway call keeps the playground's share under 100 ms
- **Stream:** each worker appends output every \~50 ms to one Redis stream per compare group, entries tagged by run_id (as in the chat assistant's DD1, but one stream per group). The browser opens one SSE connection per compare group (browsers allow only \~6 HTTP/1.1 connections per host); the stream entry id is the SSE event id, so after a drop one Last-Event-ID resumes every column with only what it hasn't shown
- **Render:** the browser buffers tokens and paints once per animation frame, re-rendering only the last markdown block, so four columns at \~50 tokens/s each don't lock the page
- **Cancel:** Stop calls POST /runs/{id}/cancel, which sets a cancel flag in Redis; each worker node reads the flags for all its runs in one call every 250 ms, aborts the upstream request (closing it makes the gateway stop the model and settle the tokens used), and writes a final cancelled event with the last offset. The browser keeps the stream open until that event, so the saved output is exactly what it showed. Closing the tab doesn't cancel: the run finishes within max_tokens and is in history
- **Record:** at the end, one transaction writes state, output (inline in the run row if ≤ 16 KB, else to the object store with output_blob_hash, DD2), preview, token counts and time to first token, only if state is queued or running and lease_owner = me, so a slow worker can't overwrite the reaper's failed. While running, the worker renews the 30 s lease every 10 s under the same condition (the first renewal sets state running, each one moves the sorted-set score) and aborts if a renewal fails
- **Compare:** any runs can be opened side by side; each column shows its version, params and usage

**Size:** 150 runs/s at peak × \~20 s ≈ 3k open streams; \~50 tokens/s each ≈ 150k tokens/s through the gateway; buffer writes 3k × 20/s ≈ 60k appends/s over a few Redis shards; one SSE node holds \~10k connections, so the \~3k fit on one node; run 2–3 for failover; cancel polling is 4 calls/s per worker node; Postgres \~600 run writes/s at peak (150 inserts, 300 lease renewals, 150 final updates)

**When things fail:** SSE drops → reconnect with Last-Event-ID; a worker dies or a queued run is never picked up → its lease expires, a reaper marks the run failed only if it is still queued or running with an expired lease and saves the partial text still in the buffer (TTL 10 min), and the user reruns (no automatic retry: it costs tokens and gives different output); the gateway returns 429 → the run fails at once with its Retry-After shown; a buffer shard fails over → open streams on it end with an error and the worker records the text it holds in memory

**Trade-off:** I chose SSE with a stream buffer over a WebSocket because the output is one-way and cancel is an ordinary POST, plain HTTP passes every proxy, and Last-Event-ID gives resume. A WebSocket is better once the editor needs a two-way channel anyway, as with real-time co-editing; I'd switch to one connection for both then.

**In the interview:** "I decouple the run from the browser. Starting a run checks limits in Redis, 8 open streams and 60 runs a minute, then inserts a run row per compare column, each owned by a leased worker. The worker calls the LLM gateway and appends output every 50 ms to a Redis stream per compare group; the browser reads it over one SSE connection and resumes with Last-Event-ID. Stop sets a flag that each worker node reads every 250 ms; it aborts the upstream call, stopping billing, and writes a final event, so the saved output matches what the user saw. If a worker dies, a reaper marks the run failed and saves the partial text; no automatic retry, because it costs tokens. I chose SSE over a WebSocket because output is one-way; with co-editing I'd switch. Here I'd do the math: 150 runs a second for 20 seconds is about 3k open streams, about 60k appends a second, which fits on a few Redis shards and one SSE node."
