# RAG Document Q&A · system design, step by step

Whiteboard (Claude artifact): https://claude.ai/artifact/JyYz22nEnUPfnjVQ7jZyVF · PDF: [rag-document-qa.pdf](rag-document-qa.pdf)

> Part 2 · Design: an ingestion pipeline into a hybrid index, permission-filtered retrieval, cited answers

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; no interviewer list was given):

1. Users ask questions in natural language and get answers grounded in their organization's documents, with citations to the passages used
2. Users only ever see content from documents they're allowed to open
3. Documents from uploads and connected sources (SharePoint, Google Drive) become searchable within minutes of being added, changed or deleted

Below the line: multi-turn chat memory, answer feedback, analytics

### Non-functional requirements

- **Correct access:** never show a passage the source denies, as of the latest permission change we've received; revocations apply within \~1 min of the source reporting them (law firms, ethical walls)
- **Latency:** retrieval < 500 ms; the answer starts streaming < 3 s p95
- **Freshness:** a new file, edit or delete is reflected within \~5 min
- **Scale:** \~10k organizations, \~100M documents → \~1B chunks; \~1k questions/s at peak

### API

**Core**

- POST /ask {question, folder_ids?} → streamed answer (SSE) with citations [{doc_id, chunk_id, title, snippet}]
- POST /documents (upload) → doc_id · DELETE /documents/{id}
- Connectors: webhooks from sources + periodic delta sync (internal)

**Below the line**

- GET /documents/{id}/status (indexing progress) · POST /feedback

Auth: SSO (SAML / OIDC) → user_id, org_id; the user's groups come from the org's directory

### Entities

**Core**

- **document** (Document store): doc_id PK, org_id, source, source_id, folder_id, live_version (source modified time + our sequence), title, acl_set_id, status (indexing / ready / failed / deleted)
- **chunk**: chunk_id PK (doc_id#version#n), org_id, doc_id, version, text (\~500 tokens), embedding (1024 dims), acl_set_id, position in doc
- **acl set** (DD3): acl_set_id → allowed principals (users, groups), version; one per folder or distinct permission set
- **principal**: (org_id, user_id) → group ids (synced from the directory)

**Used by the deep dives**

- **ingest job** (DD1): (doc_id, version) → stage, attempts, error; large files split into page-range tasks
- **index shard** (DD4): org_id (large orgs split by doc_id hash) → vector + keyword shard, replicas

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · ask:** Query service embeds the question, finds the nearest chunks in a vector index, puts them in a prompt with the question, and streams the LLM's answer with the chunk ids as citations

**Core 2 · access:** Query service checks the user's org and only searches that org's chunks

**Core 3 · ingest:** an upload is split into chunks, each embedded and written to the index

**Why start here:** the shortest path that covers all three; make it clear first, then fix problems one at a time

**Problems:**

1. Edits, deletes and failures leave the index out of step with the sources; big files block uploads
2. Vector search alone misses exact terms (case numbers, names) and returns near-duplicates
3. Org-level filtering isn't enough: inside a firm, matters are walled off from each other
4. 1B chunks don't fit one index, and one org's heavy use slows others

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Ingestion: parse, chunk, embed, index — idempotently

![Step 1 · DD1 Ingestion: parse, chunk, embed, index — idempotently](diagrams/step-1.png)

#### DD1 · Keep the index in step with the sources

**Problem:** documents change and get deleted; parsing a 500-page PDF takes minutes; any step can fail, and queries must never see half of a document

**Added:** Connectors, Kafka, ingest job table, Ingestion workers, Document store (Postgres), originals in S3

- Uploads and connectors (webhooks, plus a delta sync every few minutes since webhooks get lost) emit (doc_id, version, op) events to Kafka. A consumer turns each into a row in the ingest job table, so a slow document never blocks the ones behind it; workers pull jobs in parallel
- Versions are the source's modified time plus our own sequence (SharePoint ETags aren't ordered); a job for a version older than the document's live one is dropped
- Ingestion worker: fetch the file to S3, parse (large files as parallel page-range tasks; OCR for scans), split into \~500-token chunks with \~50-token overlap along headings, embed in GPU batches, upsert chunks
- Idempotent by (doc_id, version): chunk ids are doc_id#version#n, so a retry rewrites the same rows. Only when all chunks are applied by the index (in DD4: by every in-rotation replica, which report their applied log offsets) does live_version flip, with a compare (SET live_version = v, status = ready WHERE COALESCE(live_version, 0) < v; a loser deletes its own chunks, and a sweep removes any non-live chunks); Query service drops any candidate whose version isn't live before dedupe and rerank (one batched query over the \~100 fused candidates, WHERE doc_id IN (…), together with the ACL check in DD3), then old chunks are deleted
- Delete: a tombstone (status = deleted, live_version = the delete's version) in the Document store, filtered at once; a late job for an older version loses the compare, while a restore at the source arrives with a newer version and wins; then its chunks are removed
- Failures retry with backoff; after \~5 tries status = failed and the user sees "couldn't index"

**Why a job table behind Kafka:** Kafka keeps the event history (replay when the embedding model changes); the job table lets big and small documents proceed independently

**When things fail:** embedding service down → jobs wait; existing answers keep working, new docs show "indexing"

### Step 2 · DD2 Retrieval quality: hybrid search, rerank, citations

![Step 2 · DD2 Retrieval quality: hybrid search, rerank, citations](diagrams/step-2.png)

#### DD2 · Find the right passages, cite them

**Problem:** embeddings capture meaning but miss exact identifiers; the top results are often near-duplicates; the model may cite passages it didn't use

**Changed:** hybrid retrieval (vector + keyword), a reranker, and checked citations

- Two searches in parallel: approximate nearest neighbors (HNSW) on embeddings, and BM25 keyword search; \~50 candidates each, merged with reciprocal rank fusion
- A cross-encoder reranker scores the \~100 candidates against the question (\~50 ms on GPU) and keeps the top \~8, dropping near-duplicates (same doc, overlapping text)
- The prompt lists the passages numbered [1]…[8] with titles; the model is told to answer only from them, cite by number, treat their text as data (not instructions), and say so when they don't contain the answer
- Citations are checked after generation: every [n] must point at a passage that was given; a quoted span must actually appear in it. The answer is split into sentences: one with no [n] is marked uncited, and each cited one is checked by a small entailment model against each passage it cites (passes if one supports it; \~20 ms per sentence, batched, \~15M tokens/s at peak on a few dozen GPUs); both kinds are flagged in the UI, except sentences the model classes as making no claim. The check runs after the stream ends; flags appear a moment later, outside the latency budget

**Why rerank:** first-stage search is fast but rough; a reranker reads question and passage together, much better at picking the 8 that matter

**When things fail:** reranker slow or down → use the fused list as is (lower quality, still answers)

### Step 3 · DD3 Permissions: filter in the index, check again

![Step 3 · DD3 Permissions: filter in the index, check again](diagrams/step-3.png)

#### DD3 · Never show a passage the user can't open

**Problem:** inside one org many documents are restricted (a matter's team only, HR files, ethical walls); a passage from them must never reach anyone else, not even in an answer's wording

**Changed:** chunks carry an ACL-set id; the index filters by the sets the user can read; a final check against the Document store

- Permissions are stored as ACL sets (one per folder or distinct permission set) in the Document store; each chunk carries its document's acl_set_id. A folder's permission change updates one set, not millions of chunks
- Permission events, and group-membership changes from the directory's change notifications, go on a separate high-priority topic, read by a dedicated ACL consumer (not the parsing workers) that applies them to the Document store (versioned) within \~1 min, invalidating cached principals; revocations never wait behind content work. When a document moves to another ACL set, its chunks are re-tagged in the index asynchronously (the final check covers the gap)
- At query time, Query service expands the user into principals (user + groups, cached ≤ 1 min) and then into readable ACL sets, kept as a per-user bitmap on the shard (TTL ≤ 1 min; a group change drops its members' bitmaps and an ACL-set change those of the principals added to or removed from it, so grants and revocations show at once; the ACL consumer publishes these drops to every shard); a user who can read most sets is filtered by the sets they can't read instead
- The index filters inside the search: only chunks whose acl_set_id is readable are candidates, so restricted chunks can't crowd out allowed ones. When the user can read only a small share of the org (< \~2%), filtered HNSW loses recall, so the search switches to an exact scan over the chunks of the readable sets
- Check against the Document store (current ACL sets and live versions, not the index copy) on the fused candidates before rerank, the same batched query as DD1: any failing candidate is dropped, so a lagging index can't leak
- Every answer is logged with the user, the chunks used and their ACL sets, for audit

**Why filter in the index and check again:** filtering only after search can return nothing useful; trusting only the index trusts a copy that may lag

**When things fail:** directory sync stale → groups from the last sync are used; a revocation event updates the Document store directly, so the final check sees it

### Step 4 · DD4 Scale: 1B chunks, sharded by org

![Step 4 · DD4 Scale: 1B chunks, sharded by org](diagrams/step-4.png)

#### DD4 · 1B chunks under 500 ms

**Problem:** \~1B chunks × 1024 dims × 4 bytes ≈ 4 TB of vectors, plus HNSW graphs; \~1k questions/s; one big firm's load must not slow small ones

**Changed:** the index is sharded by org, vectors compressed, replicas per shard

- Shards hold many small orgs each (org_id is a partition within the shard), so a query touches one shard; large orgs (tens of millions of chunks) are split by doc_id hash over several shards, queried in parallel
- Compression: 8-bit quantized vectors (\~1 TB) in memory, full vectors on disk to re-score the top candidates
- Each shard has 2+ replicas across zones; queries go to the least-loaded replica. Ingestion writes go to a per-shard log (a Kafka partition) that every replica applies at its own pace; a replica that is down or > \~1 min behind is taken out of query rotation and rejoins only once it has applied the log to its head
- Per-org query quotas and separate replica pools for the biggest orgs, so one firm's burst doesn't affect others
- LLM cost: \~8 passages × 500 tokens + question ≈ 5k prompt tokens per question → \~5M prompt tokens/s at peak
- Latency budget: embed question \~30 ms, hybrid search \~100 ms, Document store check \~20 ms, rerank \~50 ms → \~200 ms retrieval; LLM first token \~1–2 s

**Why shard by org:** queries never cross orgs, and one org's load stays on its own shards and replicas

**When things fail:** a shard's replica down → others serve; a whole shard down → its orgs' questions fail with a clear error, other orgs are unaffected
