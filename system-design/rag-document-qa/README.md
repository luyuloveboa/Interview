# RAG Document Q&A · system design, step by step

Whiteboard (Claude artifact): https://claude.ai/artifact/EtP8ad4qo6Mgfp1PDuo7jZ · PDF: [rag-document-qa.pdf](rag-document-qa.pdf)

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

- **ingest job** (DD1, Document store): (doc_id, version, op) → priority (ACL changes first), status, lease_until, attempts, error; large files split into page-range jobs (remaining-parts counter on the parent row)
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

### Step 1 · DD1 Ingestion: a job table, idempotent chunks

![Step 1 · DD1 Ingestion: a job table, idempotent chunks](diagrams/step-1.png)

#### DD1 · Keep the index in step with the sources

**Problem:** documents change and get deleted; a 500-page PDF takes minutes; any step can fail; queries must never see half a document

**Added:** Connectors, a job table in the Document store (Postgres), Ingestion workers, S3

- Uploads and connectors (webhooks + a delta sync every few minutes) insert a job row (doc_id, version, op, priority). Workers claim with FOR UPDATE SKIP LOCKED and a \~10 min lease, so a slow document blocks nothing
- Versions = source modified time + our sequence; a job older than the live version is dropped
- Worker: fetch to S3, parse (big files as page-range jobs; flip only when the parent's remaining-parts counter hits 0), \~500-token chunks, embed in GPU batches, upsert
- Idempotent by (doc_id, version): chunk ids are doc_id#version#n, so a retry rewrites the same rows. Once the index acknowledges the write, flip with a compare (WHERE live_version < v); the worker then deletes the old version's chunks; queries still drop non-live versions as a safety net
- Delete = tombstone (status = deleted, live_version = the delete's version), filtered at once; the worker then deletes all its chunks. Re-embedding = a backfill inserting a low-priority job per live document

**Size:** 10% of \~100M docs changing daily ≈ 100 jobs/s: easy for one Postgres

**When things fail:** a crashed worker's lease expires and another claims the job; after \~5 tries status = failed; embedding down → jobs wait

**Trade-off:** I chose a job table in our existing Postgres because \~100 jobs/s is trivial for it and jobs, versions and ACLs commit together. Kafka is better at 10k+ events/s or when many consumers need replay; I'd switch if job churn started hurting the Document store.

**In the interview:** "Connectors insert job rows into Postgres and workers claim them with SKIP LOCKED; versioned chunk ids make retries idempotent, and live_version flips only after the index acknowledges, so queries never see half a document."

### Step 2 · DD2 Retrieval quality: hybrid search, rerank, citations

![Step 2 · DD2 Retrieval quality: hybrid search, rerank, citations](diagrams/step-2.png)

#### DD2 · Find the right passages, cite them

**Problem:** embeddings capture meaning but miss exact identifiers; the top results are often near-duplicates; the model may cite passages it didn't use

**Changed:** hybrid retrieval (vector + keyword), a reranker, and checked citations

- Two searches in parallel: approximate nearest neighbors (HNSW) on embeddings, and BM25 keyword search; \~50 candidates each, merged with reciprocal rank fusion
- A cross-encoder reranker scores the \~100 candidates against the question (\~50 ms on GPU) and keeps the top \~8, dropping near-duplicates (same doc, overlapping text)
- The prompt lists the passages numbered [1]…[8] with titles; the model answers only from them, cites by number, treats their text as data (not instructions), and says so when they don't contain the answer
- After generation, every [n] must point at a passage that was given and a quoted span must actually appear in it; failures are flagged in the UI. Checking each sentence with an entailment model is an optional extension

**When things fail:** reranker slow or down → use the top \~8 of the fused list (lower quality, still answers)

**Trade-off:** I chose hybrid search, a reranker and a mechanical citation check because they're standard parts and keep retrieval \~210 ms. An entailment model per sentence catches claims a real citation doesn't support, better when wrong answers are costly; I'd add it if audits found such citations.

**In the interview:** "I run vector and BM25 search in parallel, fuse the results, rerank \~100 candidates down to 8, and check that every [n] exists and quoted spans match; entailment checking is an optional extension."

### Step 3 · DD3 Permissions: filter in the index, check again

![Step 3 · DD3 Permissions: filter in the index, check again](diagrams/step-3.png)

#### DD3 · Never show a passage the user can't open

**Problem:** inside one org many documents are restricted (HR files, ethical walls); their passages must never reach anyone else, even reworded

**Changed:** chunks carry an ACL-set id; the index filters by the sets the user can read; a final check against the Document store

- Permissions are ACL sets (one per folder or distinct permission set) in the Document store; each chunk carries its document's acl_set_id: a folder change updates one set, not millions of chunks
- Permission and directory group changes arrive as high-priority job rows, applied before content jobs and also invalidate the affected principal cache entries, so revocation lands within \~1 min. Chunks of a moved document are re-tagged async
- Per question, Query service expands the user into principals (user + groups, cached ≤ 1 min), then one Document store query returns the readable acl_set_ids, passed to the index as a filter, so restricted chunks can't crowd out allowed ones. If the user reads < \~2% of the org, an exact scan over those sets replaces filtered HNSW
- Final check on the fused candidates against the Document store (same batched query as DD1): failures are dropped, so a lagging index can't leak
- Every answer is logged with the user, chunks and ACL sets, for audit

**Size:** a few hundred to a few thousand set ids per user; one indexed query, \~10 ms

**When things fail:** directory sync stale → groups from the last sync are used; an ACL-set revocation still reaches the final check at once

**Trade-off:** I chose computing readable sets per query because it's one indexed query with no fan-out on changes. Per-user bitmaps cached on each shard are better when users read tens of thousands of sets; I'd switch if that lookup passed \~30 ms p95.

**In the interview:** "Each chunk carries an ACL-set id; per question I compute the user's readable sets from Postgres and pass them as the index filter, then re-check candidates against Postgres so a lagging index can't leak."

### Step 4 · DD4 Scale: 1B chunks, sharded by org

![Step 4 · DD4 Scale: 1B chunks, sharded by org](diagrams/step-4.png)

#### DD4 · 1B chunks under 500 ms

**Problem:** \~1B chunks × 1024 dims × 4 bytes ≈ 4 TB of vectors, plus HNSW graphs; \~1k questions/s; one big firm's load must not slow small ones

**Changed:** the index is sharded by org, vectors compressed, replicas per shard

- Shards hold many small orgs each (org_id is a partition within the shard), so a query touches one shard; large orgs (tens of millions of chunks) are split by doc_id hash over several shards, queried in parallel
- Compression: 8-bit quantized vectors (\~1 TB) in memory, full vectors on disk to re-score the top candidates
- Each shard has 2+ replicas across zones; the index engine replicates writes and queries go to the least-loaded replica
- Per-org query quotas and separate replica pools for the biggest orgs, so one firm's burst doesn't affect others

**Size:** retrieval ≈ embed \~30 ms + hybrid search \~100 ms + readable sets \~10 ms + Document store check \~20 ms + rerank \~50 ms ≈ 210 ms; \~5k prompt tokens per question → \~5M prompt tokens/s to the LLM at peak

**When things fail:** a shard's replica down → others serve; a whole shard down → its orgs' questions fail with a clear error, other orgs are unaffected

**Trade-off:** I chose sharding by org because queries never cross orgs and one org's load stays on its own shards. Sharding every org by chunk hash spreads load evenly and suits a few giant tenants, but every query fans out to all shards; I'd switch if most data belonged to a handful of orgs.

**In the interview:** "I shard the index by org, splitting only big orgs by doc hash, keep 8-bit vectors in memory with full ones on disk for re-scoring, and give the biggest firms their own replicas so one burst can't slow others."
