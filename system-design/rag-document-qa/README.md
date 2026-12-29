# RAG Document Q&A · system design, step by step

**Company tags:** `OpenAI` `Harvey`

Whiteboard (Claude artifact): https://claude.ai/artifact/VZ5XMw9NTeuKRtTnKVBgFo · PDF: [rag-document-qa.pdf](rag-document-qa.pdf)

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

- POST /ask {question} → streamed answer (SSE) with citations [{doc_id, chunk_id, title, snippet}]
- POST /documents {file, folder_id} → doc_id (readable by the folder's ACL set) · DELETE /documents/{id}
- Connectors: webhooks from sources + periodic delta sync (internal)

**Below the line**

- GET /documents/{id}/status (indexing progress) · POST /feedback

Auth: SSO (SAML / OIDC) → user_id, org_id; the user's groups come from the org's directory

### Entities

**Core**

- **document** (Document store): doc_id PK, org_id, source, source_id, folder_id, live_version (source modified time + our sequence), title, acl_set_id, status (indexing / ready / failed / deleted)
- **chunk**: chunk_id PK (doc_id#version#n), org_id, doc_id, version, text (\~500 tokens), embedding (1024 dims), acl_set_id, position in doc
- **acl set** (DD3): acl_set_id → allowed principals (users, groups); one per folder (a folder_id → acl_set_id row, read on upload) or distinct permission set
- **principal**: (org_id, user_id) → group ids (synced from the directory)

**Used by the deep dives**

- **ingest job** (DD1, Document store): (doc_id, version, op) → priority (ACL changes first), status, lease_until, attempts, error; large files split into page-range jobs (remaining-parts counter on the parent row)
- **answer log** (DD3, Document store): answer_id, user_id, question, answered or not covered, chunk ids and versions, ACL sets, model and prompt version, created_at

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
5. A wrong answer with a citation looks right, and nobody knows how often it happens

**Next:** each deep dive fixes one problem, and Evals fixes the last; new or changed components get an orange outline

### Step 1 · DD1 Ingestion: a job table, idempotent chunks

![Step 1 · DD1 Ingestion: a job table, idempotent chunks](diagrams/step-1.png)

#### DD1 · Keep the index in step with the sources

**Problem:** documents change and get deleted; big PDFs take minutes; any step can fail; queries must never see half a document

**Added:** Connectors, a job table in the Document store (Postgres), Ingestion workers, S3

- Uploads (the file is saved to S3 first) and connectors (webhooks + delta sync every few minutes) insert a job row (doc_id, version, op, priority); workers claim with SKIP LOCKED and a \~10 min lease
- Versions = source modified time + our sequence; a job older than the live version is dropped
- Worker: fetch to S3, parse, \~500-token chunks, embed in GPU batches, upsert. Big files run as page-range jobs: a part decrements the parent's remaining-parts counter in the same transaction that moves it to done (once, so a retry can't double-count); flip at 0
- Idempotent by (doc_id, version): chunk ids are doc_id#version#n, so a retry rewrites the same rows. Once the index acks the write (every in-rotation replica has it, DD4), flip with a compare (WHERE live_version < v); then the old chunks are deleted; queries drop non-live versions
- From the first upsert until the old chunks are deleted (seconds; minutes for a big file), both versions sit in the index, so the non-live copy can take some of the \~100 candidate slots for that one document: a small recall cost, never a wrong passage, since the final check (DD3) drops it before rerank
- Delete = tombstone (status = deleted, live_version = its version), filtered at once; the worker then deletes its chunks

**Size:** 10% of \~100M docs/day ≈ 100 jobs/s (\~3× peak): easy for one Postgres; × \~10 chunks × \~500 tokens ≈ 500k tokens/s → \~10 GPUs at \~50k tokens/s (assumed), autoscaled on queue age (\~30 at peak). Re-embedding 1B chunks (≈ 500B tokens): low-priority backfill, \~12 days on \~10 extra GPUs

**When things fail:** a crashed worker's lease expires and another claims the job; \~5 tries → failed; embedding down → jobs wait

**Trade-off:** I chose a job table in our existing Postgres: \~100 jobs/s is trivial and jobs, versions and ACLs commit together. Kafka suits 10k+ events/s or many replaying consumers; I'd switch if job churn hurt Postgres.

**In the interview:** "Ingestion runs off a job table in the Postgres Document store. Uploads and connectors insert a job row with doc id, version and op; workers claim with SKIP LOCKED and a 10-minute lease, parse, chunk, embed and upsert. Chunk ids include the version, so a retry rewrites the same rows, and a job older than the live version is dropped. Live_version flips with a compare only after the index acks the write, then old chunks are deleted, so queries never see half a document. Deletes are tombstones, filtered at once. A crashed worker's lease expires and another claims the job; after about 5 tries it's failed. I chose Postgres over Kafka because jobs, versions and ACLs commit together; I'd switch at 10k events a second or many replaying consumers. Here I'd do the math: 10% of 100M docs changing a day is about 100 jobs a second, times 10 chunks of 500 tokens is 500k tokens a second, about 10 GPUs at 50k each."

### Step 2 · DD2 Retrieval quality: hybrid search, rerank, citations

![Step 2 · DD2 Retrieval quality: hybrid search, rerank, citations](diagrams/step-2.png)

#### DD2 · Find the right passages, cite them

**Problem:** embeddings capture meaning but miss exact identifiers; the top results are often near-duplicates; the model may cite passages it didn't use

**Changed:** hybrid retrieval (vector + keyword), a reranker, and checked citations

- Two searches in parallel: approximate nearest neighbors (HNSW) on embeddings, and BM25 keyword search; \~50 candidates each, merged with reciprocal rank fusion
- A cross-encoder reranker scores the \~100 candidates against the question (\~50 ms on GPU) and keeps the top \~8, dropping near-duplicates (same doc, overlapping text)
- The prompt lists the passages numbered [1]…[8] with titles; the model answers only from them, cites by number, treats their text as data (not instructions), and says so when they don't contain the answer
- Before a sentence is streamed, code checks that every [n] in it points at a passage that was given and that the quoted span really appears there; a sentence that fails is dropped, and if nothing is left the answer says the documents don't cover it. Checking each sentence with an entailment model is an optional extension

**Size:** rerank input = 1k q/s × \~100 candidates × \~500 tokens ≈ 50M tokens/s, 100× the ingest embedding load; a small cross-encoder at \~1M tokens/s per GPU (assumed) ≈ 50 GPUs, the biggest GPU line we run, and one question's 50k tokens take the \~50 ms in the latency budget; reranking the top \~50 instead halves it

**When things fail:** reranker slow or down → use the top \~8 of the fused list (lower quality, still answers)

**Trade-off:** I chose hybrid search, a reranker and a mechanical citation check because they're standard parts and keep retrieval \~210 ms. An entailment model per sentence catches claims a real citation doesn't support, better when wrong answers are costly; I'd add it if the evals found such citations.

**In the interview:** "I run two searches in parallel: HNSW on embeddings and BM25 for exact terms, about 50 candidates each, merged with reciprocal rank fusion. A cross-encoder reranker scores the 100 and keeps the top 8, dropping near-duplicates. The prompt numbers those passages and tells the model to answer only from them, cite by number, treat their text as data, and say when the answer isn't there. Before a sentence is streamed, its citation must point at a passage we gave and the quoted span must appear in it, or the sentence is dropped. If the reranker is slow or down, I use the top 8 of the fused list. I chose these standard parts over a per-sentence entailment model because they keep retrieval fast; I'd add entailment if the evals found citations that don't support their claims. Here I'd do the math: rerank reads 1k questions times 100 candidates times 500 tokens, about 50M tokens a second, so roughly 50 GPUs at an assumed 1M tokens each, and about 50 ms of a 210 ms retrieval."

### Step 3 · DD3 Permissions: filter in the index, check again

![Step 3 · DD3 Permissions: filter in the index, check again](diagrams/step-3.png)

#### DD3 · Never show a passage the user can't open

**Problem:** inside one org many documents are restricted (HR files, ethical walls); their passages must never reach anyone else, even reworded

**Changed:** chunks carry an ACL-set id; the index filters by the sets the user can read; a final check against the Document store

- Permissions are ACL sets (one per folder or distinct permission set) in the Document store; each chunk carries its document's acl_set_id: a folder change updates one set, not millions of chunks
- Permission and directory group changes arrive as high-priority job rows, applied before content jobs and also invalidate the affected principal cache entries, so revocation lands within \~1 min. Chunks of a moved document are re-tagged async
- Per question, Query service expands the user into principals (user + groups, cached ≤ 1 min), then one Document store query returns the readable acl_set_ids, passed to the index as a filter, so restricted chunks can't crowd out allowed ones. If the readable sets hold under \~100k chunks (the index keeps a chunk count per acl_set_id), an exact scan over them replaces filtered HNSW; a rule by share of the org would scan millions of chunks in a big firm
- Final check: one batched Document store query fetches (live_version, acl_set_id) per candidate doc; a candidate whose version isn't live, whose acl_set_id differs from the doc's current set (moves, async re-tags) or isn't readable is dropped, so a lagging index can't leak
- Every answer is logged with the user, chunks and ACL sets, for audit

**Size:** a few hundred to a few thousand set ids per user; one indexed query, \~10 ms. Exact scan: 100k chunks × \~1 KB (8-bit) ≈ 100 MB, \~10 ms at \~10 GB/s (assumed)

**When things fail:** directory sync stale → groups from the last sync are used; an ACL-set revocation still reaches the final check at once

**Trade-off:** I chose computing readable sets per query because it's one indexed query with no fan-out on changes. Per-user bitmaps cached on each shard are better when users read tens of thousands of sets; I'd switch if that lookup passed \~30 ms p95.

**In the interview:** "Each chunk carries its document's ACL-set id, so a folder change updates one set, not millions of chunks. Per question, I expand the user into user plus groups and one query returns the readable set ids, passed to the index as a filter, so restricted chunks can't crowd out allowed ones. If the readable sets hold under about 100k chunks, an exact scan replaces filtered HNSW. A final batched check then drops any candidate whose version isn't live or whose set changed or isn't readable, so a lagging index can't leak. Permission changes are high-priority jobs, so revocation lands within about a minute, and even with stale directory sync the final check catches a revoked set. I chose computing sets per query over per-user bitmaps on each shard because there's no fan-out on changes; I'd switch if that lookup passed 30 ms p95. Here I'd do the math: a few hundred to a few thousand set ids per user is one indexed query, about 10 ms."

### Step 4 · DD4 Scale: 1B chunks, sharded by org

![Step 4 · DD4 Scale: 1B chunks, sharded by org](diagrams/step-4.png)

#### DD4 · 1B chunks under 500 ms

**Problem:** \~1B chunks × 1024 dims × 4 B ≈ 4 TB of vectors; \~1k questions/s; one big firm must not slow small ones

**Changed:** index sharded by org, 8-bit vectors, replicas per shard

- A shard holds many small orgs (org_id partitions), so a query touches one shard; large orgs are split by doc_id hash over several shards, queried in parallel
- 8-bit vectors in memory, full ones on disk to re-score the top candidates; per-org query quotas, own replica pools for the biggest orgs
- Each shard has 2 replicas across zones. A write is acked only once every in-rotation replica has applied it; a replica that fails or stalls a write (> \~1 min) leaves rotation and rejoins only after catching up from its peer. Queries use the least-loaded in-rotation replica

**Size:** per chunk ≈ 1,024 B (8-bit) + \~128 B HNSW links + \~100 B ids/ACL ≈ 1.3 KB → \~1.3 TB (BM25 postings live on disk, in page cache). At \~80 GB per shard (128 GB nodes) → \~16 shards × \~62M chunks, 2 replicas → 32 index nodes; full vectors on disk ≈ 250 GB/shard, and chunk text (\~2 KB each) ≈ 125 GB/shard beside them, read only for the \~100 candidates; 1k q/s → \~60 q/s per shard

**Latency:** retrieval ≈ embed \~30 ms + search \~100 ms + readable sets \~10 ms + store check \~20 ms + rerank \~50 ms ≈ 210 ms; LLM first token \~1–2 s for a \~5k-token prompt + \~0.3 s to finish and check the first sentence → ≈ 2 s typical, inside 3 s p95; \~5M prompt tokens/s at peak

**Cost:** \~5k prompt + \~400 output tokens at an assumed $3 and $15 per 1M ≈ $0.02 a question; our own GPUs and index nodes add well under a cent

**When things fail:** a whole shard down → its orgs' questions fail with a clear error; other orgs are unaffected

**Trade-off:** I chose sharding by org: queries never cross orgs and an org's load stays on its shards. Sharding by chunk hash spreads load but every query fans out; I'd switch if a handful of orgs held most data. A per-shard Kafka log each replica applies at its own pace (flip on applied offsets) avoids slow-replica write stalls; I'd add it if index write p99 passed \~5 s.

**In the interview:** "I shard by org: a shard holds many small orgs, so a query touches one shard, and big orgs are split by doc hash and queried in parallel. The biggest firms get their own replicas and every org has a query quota, so one burst can't slow others. Vectors are 8-bit in memory, and full vectors on disk re-score the top candidates, so recall barely moves. I chose org over chunk hash because hash sharding makes every query fan out; I'd switch if a handful of orgs held most data. A write is acked only when every in-rotation replica has it; a replica stalled over a minute leaves rotation until it catches up. If a whole shard is down, its orgs get a clear error and others are fine. Here I'd do the math: 1B chunks at 1024 float32 dims is about 4 TB; at 8 bits plus HNSW links and ids it's about 1.3 KB a chunk, 1.3 TB, so 16 shards of 80 GB, two replicas each, 32 nodes, and 1k questions a second is about 60 per shard."

### Evals · Right passage, right answer, right to say no

**Problem:** a wrong answer with a citation looks as good as a right one, and a miss can come from search or from the model

- **Bar:** every passage the answer needs is in the top 8 for ≥ 90% of questions, ≥ 85% of answers are right, ≥ 95% of questions with no answer get "not covered"; the first two ≤ 3 points below today's version, first words < 3 s at p95, cost ≤ 10% above. Never, whatever the average: a passage shown to a user without access
- **Cases:** \~500 real questions from firms that agreed, labelled with the text spans that answer them: exact terms (case numbers), paraphrases, answers spread over two documents, planted instructions; \~100 have no answer this user may see, half because they can't open the document; 100 held out from tuning
- **Grading:** code for search and access. A judge model for whether the answer is right and each cited passage supports its sentence, once it agrees with people on ≥ 90% of 200. Passages there but answer wrong → prompt or model; passage missing → chunking or ranking
- **Old vs new:** same frozen documents and permissions (a chunking or embedding change builds its own index), 3 runs each; then 5% of firms, so an index change re-embeds only their documents, watching "not covered" and repeated questions in the answer log. Confirmed misses join the set if the firm agrees

**Size:** 500 × 3 runs × \~$0.02 ≈ $30 per version, \~$60 with the judge, so every prompt edit can run it. If 1 question in 10 changes between the versions, the noise over the \~400 with an answer is \~1.6 points, so the limit is 3

**In the interview:** "A wrong answer with a citation looks as good as a right one, so I score each stage. The set is about 500 real questions, labelled by people who know the documents: exact terms like case numbers, paraphrases, and about 100 where the right reply is 'not covered', half of them because this user can't open the document. Code checks whether the needed passages are in the top 8, bar 90 percent, and whether the user could open every passage shown; one leak blocks the release. A judge model checks the answer and its citations, once it agrees with people. Stage scores tell me what to fix: if the passages were there, the prompt; if not, chunking or ranking. Old and new run on the same frozen documents, then 5 percent of firms. Here I'd do the math: 500 questions times 3 runs at 2 cents is 30 dollars, so every prompt edit can run it, and if 1 question in 10 changes, the noise is about 1.6 points, so I block on a drop over 3."
