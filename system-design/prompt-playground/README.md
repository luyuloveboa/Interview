# LLM Prompt Playground · system design, step by step

**Company tags:** `Anthropic` `OpenAI`

> Part 2 · Design: a version is an immutable manifest of content hashes, so versions share every unchanged part; the live draft is the last version plus a small op log autosaved every second; pasted documents and long outputs live once per workspace in the object store and are fetched by hash; a run is a row plus a worker that streams from the LLM gateway into a stream buffer, the browser reads it over SSE and resumes after drops, and Stop cancels the upstream call within a second

Diagrams are Mermaid. Orange = new or changed in that step. Limits, token reserve-and-settle and metering are the ones in [LLM API Gateway](../llm-api-gateway/README.md); the stream buffer and SSE resume work as in [Chat assistant](../chatgpt/README.md) DD1; real-time co-editing, if asked, would use OT as in [Collaborative docs](../google-docs/README.md). This design focuses on what differs: storing many small edits of big prompts, very large prompts, and a run path the user can compare, cancel and replay.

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

- POST /prompts → prompt_id · GET /prompts/{id} → head version + draft (base version, ops since)
- POST /prompts/{id}/draft/ops {client_id, base_version_id, seq, ops} → ack (autosave)
- POST /blobs:check {hashes} → missing hashes and presigned upload URLs · POST /blobs:confirm {hash} → blob row (after a paste-time upload)
- POST /prompts/{id}/versions {base_version_id, up_to_seq, manifest, changed small parts inline} → version_id (Save) · GET /prompts/{id}/versions?cursor=
- POST /run-groups {version_id, or base_version_id + up_to_seq + manifest + changed small parts inline to commit the draft in the same request; variables (values ≤ 16 KB inline, larger ones as part hashes), columns: [{model, params}]} → group_id, run_ids
- GET /run-groups/{id}/stream (SSE, Last-Event-ID) · POST /runs/{id}/cancel · GET /runs/{id}
- GET /versions/{id}/parts/{hash} → bytes if inline, else a presigned GET (workspace member, or a share token that resolves to this version and whose manifest holds this hash)
- POST /prompts/{id}/shares {version_id?} → link · GET /shares/{token} → manifest · DELETE /shares/{id} · POST /shares/{token}/fork

### Entities

IDs (prompt_id, version_id, group_id, run_id) are ULIDs with the workspace's shard as a prefix, so a route keyed by any of them goes straight to its shard

- **prompt** (Postgres, sharded by workspace_id): prompt_id, workspace_id, owner_id, title, head_version_id, saved_version_id (moved only by Save), draft_base_version_id, draft_seq, draft_client_id, deleted_at
- **prompt_version** (same shard): version_id (ULID), prompt_id, parent_version_id, author_id, manifest (JSONB: model, params, variables (a value over 16 KB as its part hash), system and messages as lists of part hashes), label, created_at
- **blob** (same shard): (workspace_id, sha256) PK, size, bytes inline if ≤ 16 KB else object key, last_seen_at
- **draft_op** (same shard): (prompt_id, seq) PK, client_id, ops (part path, offset, delete count, inserted text or part hash)
- **run** (same shard, partitioned by month): run_id, group_id, prompt_id, version_id, user_id, model, params, variables (values over 16 KB as part hashes), state (queued / running / done / cancelled / failed), output (text inline if ≤ 16 KB), output_blob_hash (object store, only for longer outputs), preview (200 chars), prompt_tokens, output_tokens, ttft_ms, lease_owner, lease_until
- **share_link** (small global table, looked up by token_hash): token_hash PK, workspace_id, prompt_id, version_id (null = latest saved), created_by, revoked_at

## Part 2 · Design, step by step

### Step 0 · Baseline (high-level design)

```mermaid
flowchart LR
  FE[Browser SPA: editor, run panel, history] -- "autosave whole prompt JSON" --> API[API servers]
  API --> PG[(Postgres: prompts, versions, runs)]
  FE -- "run: one long HTTP response" --> API
  API -- "stream" --> GW[LLM gateway]
  GW --> M[Model APIs]
  V[Viewer] -- "/p/prompt_id" --> API
```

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

```mermaid
flowchart LR
  FE[Browser: editor + IndexedDB queue of unacked ops]:::new -- "autosave: small ops every 1 s" --> API[API servers]
  API -- "append (prompt_id, seq)" --> OPS[(Postgres: draft_op)]:::new
  FE -- "Run or Save: manifest of part hashes" --> API
  API -- "insert immutable version" --> PG[(Postgres: prompt, prompt_version, blob)]:::new
  V[Viewer with share token] -- "read-only, fork" --> API
  API -- "token hash → version" --> SH[(Postgres: share_link)]:::new
  classDef new stroke:#f60,stroke-width:3px
  class FE,OPS,PG,SH new
```

#### DD1 · A version is a manifest of hashes; the draft is a short op log

**Problem:** users edit a few characters at a time but save often; full copies make writes and history grow with prompt size, not with what changed

**Changed:** versions are immutable snapshots of pointers to content-addressed parts; the live draft is the last version plus a log of small ops; a run or save folds the draft into a new version

- **Version:** a manifest (\~1 KB) of model, params, variables, and the system message and each message as a list of part hashes; a variable value over 16 KB (say a pasted {{document}}) is a part too, stored by hash. Each part's text is stored once as a blob keyed by (workspace_id, SHA-256). Two versions that differ in one message share every other blob, so a version costs \~1 KB plus what changed, and opening any old version is one row plus its blobs, with no replay
- **Draft:** while typing, the browser batches edits every \~1 s into ops (part path, offset, delete count, inserted text) and appends them as draft_op (prompt_id, seq). A paste over 16 KB is hashed and uploaded at once (/blobs:check, DD2), kept in IndexedDB until then; the browser then calls /blobs:confirm, the server HEADs the object and inserts its blob row (last_seen_at = now), and only then does its op insert the part's hash, so the op and the later commit reference a real row; edits inside it stay small ops. Postgres never rewrites the big text. Opening a prompt = base version + replay its ops
- **Commit:** Run or Save sends {base_version_id, up_to_seq, manifest} with the bytes of the small parts its ops changed inline (the browser knows which, from the ops); Run sends this in POST /run-groups, so the version and the runs are committed in one request with no /blobs:check round trip. Large parts were already uploaded and confirmed at paste time; only a document edited in place is uploaded and confirmed as a new part first (DD2). In one transaction the server re-hashes the inline bytes and inserts their blob rows (a duplicate only bumps last_seen_at), checks every hash in the manifest has a blob row, inserts the version (parent = base), and moves draft_base from base to it only if draft_base still equals base, draft_seq ≤ up_to_seq, and draft_client_id is the committer's or no op was appended since base (compare-and-set), so of two commits from one base only the first wins, and a stale tab can't commit over ops another tab appended; a failed check returns the same "edited in another tab" conflict. up_to_seq is the browser's own last op seq, unacked ops included (their bytes are already in the manifest); the commit sets draft_seq = up_to_seq (and draft_client_id) and deletes ops ≤ up_to_seq, and a late op from that client with seq ≤ draft_seq is acked and dropped, never applied. On the ack the browser drops ops ≤ up_to_seq from IndexedDB and resends only later ops (typed during the commit) with the new base, so they replay on the new version once. After 200 ops without a commit, the browser commits a hidden autosave version so replay stays short. A rerun with no changes reuses the head version
- **One writer:** an append is a conditional update of the prompt row: it succeeds only if base_version_id = draft_base and seq = draft_seq + 1 (and sets draft_client_id), so a stale second tab (old base or old seq, other client_id) gets a conflict and reloads ("edited in another tab"), on an append or a commit (Commit's compare-and-set); the committing tab's own ops ≤ up_to_seq are dropped, and later ones are resent with the new base (Commit). The same (client_id, seq) resent after a crash is acked, not applied twice. Unacked ops wait in IndexedDB and are resent on reconnect
- **History and diff:** the version list is metadata only; diffing two versions compares manifests by hash, fetches only the parts that differ and diffs them in the browser; restore = first commit the current draft as a version (so unsaved edits stay in history), then commit the old manifest as the new head with up_to_seq = the browser's last op seq (as in Commit, with the same compare-and-set), which clears every op; the browser blocks typing until the ack and reloads from the restored version, so no op replays at the wrong offsets
- **Share:** a link carries a random 128-bit token; only its hash is stored, pointing to one version or to "latest", which is saved_version_id: the last version saved with Save, never a Run or hidden autosave version, so a link never shows unfinished edits; revoke sets revoked_at. A token grants only the version it resolves to now and the hashes in that version's manifest; the viewer never gets parent_version_id, so it can't walk back to earlier versions that held a since-removed secret. Fork copies the manifest and the blob rows it references into the viewer's workspace (a server-side object copy for big parts), so the fork doesn't depend on the original

**Size:** 1M versions/day × (\~1 KB manifest + \~2 KB of changed parts) ≈ 3 GB/day, plus 20k new pasted documents × 200 KB ≈ 4 GB/day → \~7 GB/day (\~2.6 TB/year) instead of 1M × 43 KB ≈ 43 GB/day (\~16 TB/year) for full copies. Autosave: 5k op batches/s × \~300 B ≈ 1.5 MB/s instead of 215 MB/s; Postgres sees 5k small inserts/s across workspace shards

**When things fail:** an autosave write fails → the ops stay in IndexedDB and are resent, so at most \~1 s of typing is ever unacked; a commit dies halfway → nothing of it is written, because blob rows and the version are written in one transaction; a document uploaded for it that nothing references is removed by GC (DD2)

**Trade-off:** I chose content-addressed snapshots for versions and ops only for the live draft: any version opens in one read, dedup comes for free, and keystroke writes stay tiny. Storing each version as a delta from the previous one is smaller still, but opening an old version replays the chain; I'd add delta compression only if blob storage became the main cost.

**In the interview:** "A version is an immutable 1 KB manifest of content hashes, so versions share every unchanged part; the draft is the last version plus a short op log autosaved every second, folded into a new version on Run or Save."

### Step 2 · DD2 Very large prompts and outputs

```mermaid
flowchart LR
  FE[Browser: collapsed document blocks, virtualized viewer, token count in a worker]:::new -- "hashes, which are missing?" --> API[API servers]
  FE -- "presigned PUT, missing parts only" --> OBJ[(Object store: parts and outputs over 16 KB)]:::new
  API --> PG[(Postgres: manifests, small blobs, runs with small outputs)]
  RS[API servers, run path: in-memory cache of parts by hash]:::new -- "assemble request" --> OBJ
  RS -- "long outputs" --> OBJ
  GC[Blob GC: mark and sweep]:::new --> PG
  GC --> OBJ
  classDef new stroke:#f60,stroke-width:3px
  class FE,OBJ,RS,GC new
```

#### DD2 · A 2 MB document is uploaded once and stored once

**Problem:** pasted documents of 200 KB to 2 MB make saves, version rows and run requests huge, the same document is stored again in every prompt that uses it, and the editor freezes

**Changed:** parts and outputs over 16 KB go to the object store, uploaded by the browser directly and deduped per workspace by hash; small ones stay inline in Postgres

- **Upload:** a pasted document becomes its own part. The browser hashes it, asks which hashes are missing, and PUTs only those with presigned URLs; the object store checks the SHA-256 sent with the upload, so nobody can store wrong bytes under a hash. A paste-time upload is confirmed right away (/blobs:confirm: HEAD, then insert the blob row), so pasting the same contract into another prompt uploads nothing
- **Small stays inline:** parts ≤ 16 KB (most of them; median prompt 4 KB) live in the Postgres blob row, and outputs ≤ 16 KB (average 2 KB) in the run row itself, so normal saves and runs never touch the object store and dropping an old run partition frees its outputs
- **Editor:** document blocks show collapsed (name, size, token count, first lines); opening one uses a virtualized viewer that renders only visible lines. A web worker counts tokens, so the user sees whether the prompt fits the model's context before running. Edits inside a document are ordinary draft ops (DD1); the document is uploaded once when pasted, and an edited document is uploaded again as a new part at commit
- **Run assembly:** parts are immutable, so each server that starts runs (the run service in DD3) caches them in memory by hash and builds the request from the manifest, resolving large variable values from the blob store the same way; the request to the gateway carries the full text
- **Outputs:** the run row keeps a 200-character preview and token counts, so history and compare lists load without fetching outputs; the full output is fetched when a run is opened
- **Access:** a blob is read only through a version, draft or run the caller may read (workspace member, or a share token that resolves to that version now and whose manifest holds the hash), via GET /versions/{id}/parts/{hash}, never by bare hash. Dedup and /blobs:check are per workspace, so nobody can probe whether another workspace holds a document
- **GC:** weekly mark and sweep: mark every hash referenced by versions, drafts and runs, delete the rest whose last_seen_at is over 7 days old, and objects with no blob row (an upload never confirmed) once their upload is over 7 days old. /blobs:check and commits set last_seen_at on hashes they find present, and a paste-time confirm sets it on the new row, so a commit in progress can't lose a blob to a sweep

**Size:** documents: 20k new/day × 200 KB ≈ 4 GB/day in the object store, against 20% × 1M versions × 200 KB ≈ 40 GB/day if every version copied its document. Outputs: 3M runs × 2 KB ≈ 6 GB/day, nearly all inline in monthly run partitions. Run assembly at peak: 150 runs/s × 20% with a document × 200 KB ≈ 6 MB/s, mostly cache hits. Largest request: 2 MB ≈ 500k tokens, rejected in the browser if over the chosen model's context

**When things fail:** object store slow → edits and runs of normal prompts carry on (their parts are inline); runs with documents wait, then fail with a clear error; an upload that never commits is swept after 7 days

**Trade-off:** I chose one object per document, deduped by hash, because it is simple and covers the common case of pasting the same document again. Content-defined chunking would store only the changed \~64 KB when someone edits inside a document; I'd add it if users often edited big documents in place, since each such commit now uploads the whole document.

**In the interview:** "Anything over 16 KB is uploaded straight from the browser to the object store under its hash, once per workspace; Postgres keeps only manifests, small parts, and runs with their small outputs, and a weekly mark-and-sweep removes what no version or run uses."

### Step 3 · DD3 The run path: stream, cancel, limit, record

```mermaid
flowchart LR
  FE[Browser: run panel, one SSE stream per compare group]:::new -- "POST /run-groups" --> RS[Run service: limits, workers, SSE]:::new
  RS -- "per-user concurrency and runs/min" --> R[(Redis: limits, cancel flags, stream buffer)]:::new
  RS -- "stream, org limits and metering" --> GW[LLM gateway]
  GW --> M[Model APIs]
  RS -- "chunks every 50 ms" --> R
  R -- "SSE, resume with Last-Event-ID" --> FE
  FE -- "POST /runs/id/cancel" --> RS
  RS -- "run row, output, usage" --> PG[(Postgres: runs)]
  classDef new stroke:#f60,stroke-width:3px
  class FE,RS,R new
```

#### DD3 · Stream to the browser, stop within a second, record every run

**Problem:** a run tied to one HTTP response loses its output on a drop, can't really be stopped, has no per-user limit, and leaves no record if the server dies

**Changed:** generation is decoupled from the browser connection: a worker owns each run and writes to a stream buffer, the browser reads over SSE, cancel is a flag the worker checks, and the run row is the record

- **Start:** POST /run-groups commits a changed draft as a version (DD1) and, in the same request, inserts one run row per compare column (state queued, version_id, model, params, variables, lease_owner = the chosen worker, lease_until = now + 30 s), checks the user's limits in Redis (≤ 8 open streams, ≤ 60 runs/min), and hands each run to that worker on the run service. Open streams are a per-user sorted set of run_ids scored by lease expiry, counting only unexpired entries, so a dead worker's runs stop counting when their lease ends. The worker calls the LLM gateway with the workspace's org, user and run_id, so token limits, spend and metering are the gateway's (reserve and settle). A Run is one request before the gateway call, which keeps the playground's share under 100 ms
- **Stream:** each worker appends output every \~50 ms to one Redis stream per compare group, entries tagged by run_id (as in the chat assistant's DD1, but one stream per group). The browser opens one SSE connection per compare group (browsers allow only \~6 HTTP/1.1 connections per host); the stream entry id is the SSE event id, so after a drop one Last-Event-ID resumes every column with only what it hasn't shown
- **Render:** the browser buffers tokens and paints once per animation frame, re-rendering only the last markdown block, so four columns at \~50 tokens/s each don't lock the page
- **Cancel:** Stop calls POST /runs/{id}/cancel, which sets a cancel flag in Redis; each worker node reads the flags for all its runs in one call every 250 ms, aborts the upstream request (closing it makes the gateway stop the model and settle the tokens used), and writes a final cancelled event with the last offset. The browser keeps the stream open until that event, so the saved output is exactly what it showed. Closing the tab doesn't cancel: the run finishes within max_tokens and is in history
- **Record:** at the end, one transaction writes state, output (inline in the run row if ≤ 16 KB, else to the object store with output_blob_hash, DD2), preview, token counts and time to first token, only if state is queued or running and lease_owner = me, so a slow worker can't overwrite the reaper's failed. While running, the worker renews lease_until to now + 30 s every 10 s with the same condition (its first renewal also sets state running) and moves the run's sorted-set score; if a renewal fails or can't land before the lease ends, it aborts the upstream request and stops
- **Compare:** any runs can be opened side by side (same version across models, or two versions on one model); each column shows its version, params and usage, and "rerun" starts a new group from the same manifest

**Size:** 150 runs/s at peak × \~20 s ≈ 3k open streams; \~50 tokens/s each ≈ 150k tokens/s through the gateway; buffer writes 3k × 20/s ≈ 60k appends/s over a few Redis shards; one SSE node holds \~10k connections, so the \~3k fit on one node; run 2–3 for failover; cancel polling is 4 calls/s per worker node; Postgres \~600 run writes/s at peak (150 inserts, 300 lease renewals, 150 final updates)

**When things fail:** SSE drops → reconnect with Last-Event-ID; a worker dies or a queued run is never picked up → its lease expires, a reaper marks the run failed only if it is still queued or running with an expired lease and saves the partial text still in the buffer (TTL 10 min), and the user reruns (no automatic retry: it costs tokens and gives different output); the gateway returns 429 → the run fails at once with its Retry-After shown; a buffer shard fails over → open streams on it end with an error and the worker records the text it holds in memory

**Trade-off:** I chose SSE with a stream buffer over a WebSocket because the output is one-way and cancel is an ordinary POST, plain HTTP passes every proxy, and Last-Event-ID gives resume. A WebSocket is better once the editor needs a two-way channel anyway, as with real-time co-editing; I'd switch to one connection for both then.

**In the interview:** "Each run is a row and a worker that streams from the LLM gateway into its compare group's Redis stream under a 30 s lease; the browser reads one SSE stream per compare group and resumes with one Last-Event-ID, Stop sets a flag the worker checks every 250 ms and closes the upstream so generation and billing stop, and the row records output, usage and state."
