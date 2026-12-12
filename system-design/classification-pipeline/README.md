# Embedding + Classification Pipeline · system design, step by step

**Company tags:** `Scale AI`

> Part 2 · Design: real-time calls and batch jobs run on separate GPU pools of the same embedding model, each batched its own way (a few ms of waiting for real-time, full length-sorted batches for jobs); a per-project classifier head labels every row and only rows it isn't sure about go to an LLM, whose answer must pass a schema check, with two providers behind circuit breakers, a result cache and a per-project budget; a job is split into 1,000-row chunks that workers lease, each committed once as its own result file, so a crash redoes one chunk and never re-pays the LLM for an answered row

Diagrams are Mermaid. Orange = new or changed in that step. Leasing shards from a database works as in [Batch Inference](../ai-batch-inference/README.md) (DD3), and provider failover with circuit breakers as in [LLM API Gateway](../llm-api-gateway/README.md) (DD2); this design focuses on what differs: two traffic shapes on one embedding model, an LLM only for hard rows, and results that are exactly one per input row.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. A customer defines a project: categories, each with a name, a description and optional examples
2. Real-time API: send up to 100 rows, get each row's category, confidence and (optionally) its embedding
3. Batch: upload a CSV of up to 10M rows, track progress, get results through the API and as a downloadable file
4. Rows the embedding classifier is unsure about are classified by an LLM

Below the line: human review of flagged rows, fine-tuning the embedding model per customer, multi-label output, images and audio

### Non-functional requirements

- **Latency:** real-time p99 < 300 ms when the classifier is confident, < 3 s when a row goes to the LLM
- **Throughput:** a 1M-row job finishes within 1 h; real-time calls never slow down because of a big job
- **Correct output:** exactly one result per input row, in input order; a row is billed once, also after crashes and retries
- **Available:** an LLM provider outage degrades results (flagged rows), it doesn't fail the API or the job
- **Cost:** LLM on \~5% of rows, capped by a per-project budget
- **Scale (assumed):** real-time 2k rows/s at peak (\~1k average); batch 500M rows/day (\~5.8k rows/s average), jobs up to 10M rows; average row \~200 tokens; \~5% of rows go to the LLM

### API

- POST /v1/projects {categories, threshold, llm_budget} → project_id
- POST /v1/classify {project_id, rows (≤ 100), include_embedding} → per row {category, confidence, source (classifier / llm / fallback), needs_review}
- POST /v1/uploads → upload_id + signed upload URL · POST /v1/jobs {project_id, upload_id, idempotency_key} → job_id
- GET /v1/jobs/{job_id} → state, rows done, LLM spend · POST /v1/jobs/{job_id}/cancel
- GET /v1/jobs/{job_id}/results?cursor= → result rows (available while the job runs) · GET /v1/jobs/{job_id}/output → signed download URL

### Entities

- **project** (SQL DB): project_id, customer_id, categories + version, classifier head version, prompt version, threshold, llm_budget
- **job** (SQL DB): job_id, project_id, (customer_id, idempotency_key) unique, input uri, pinned versions, state (validating / running / done / failed / cancelled), rows_done, output uri
- **chunk** (SQL DB): (job_id, chunk_no) PK, byte range, state (pending / leased / done), epoch, lease_until, not_before, attempts, result uri
- **chunk result file** (object store): one row per input row: row_no, category, confidence, source, needs_review, error, optional embedding
- **LLM result cache** (key-value store): (project, categories version, prompt version, hash of row text) → validated LLM answer
- **LLM spend counters** (key-value store): per project and per job, incremented as each LLM call returns

## Part 2 · Design, step by step

### Step 0 · Baseline (high-level design)

```mermaid
flowchart LR
  CL[Client] -- "classify rows, upload CSV" --> API[API servers]
  API -- "one row per call" --> EMB[Embedding model server: GPU]
  API -- "low confidence: free-text prompt" --> LLM[LLM provider]
  API -- "loop over the CSV in-process" --> DB[(SQL DB: projects, jobs, results)]
  CL -- "download results" --> API
```

#### Step 0: works, but has problems

**Core 1 · project:** categories are stored; their descriptions are embedded once as prototypes

**Core 2 · real-time:** the API embeds each row, picks the nearest category prototype, returns it

**Core 3 · batch:** the API server reads the uploaded CSV and loops over its rows the same way, writing each result row to the DB; the download is built from the DB at the end

**Core 4 · hard rows:** if the top score is low, the API asks the LLM in free text and stores what it says

**Why start here:** the simplest thing that meets every functional requirement; then fix the problems one by one

**Problems:**

1. A 10M-row job and real-time calls share the API and the GPU, so real-time p99 goes to minutes; one row per GPU call gets \~100 rows/s per GPU instead of \~1,000
2. The LLM's free text often isn't a valid category; one provider outage or slowdown stalls everything; nothing bounds the spend
3. A crash at row 600k restarts the job from zero, pays the LLM again, and can write rows twice; a retried upload starts a second job

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Separate real-time from batch, and batch the GPU

```mermaid
flowchart LR
  CL[Client] -- "POST /v1/classify" --> API[API servers]
  API -- "rows, max wait 5 ms" --> RTP[Real-time embedding pool: fixed size]:::new
  CL -- "POST /v1/jobs" --> API
  API --> DB[(SQL DB: projects, jobs, chunks)]
  W[Batch workers]:::new -- "claim work" --> DB
  W -- "full batches of 256, sorted by length" --> BP[Batch embedding pool: autoscaled]:::new
  API -- "classifier head per project, in memory" --> HEAD[Classify on CPU]:::new
  W --> HEAD
  classDef new stroke:#f60,stroke-width:3px
  class RTP,W,BP,HEAD new
```

#### DD1 · Real-time never waits behind a job, and every GPU call is a full batch

**Problem:** one pool and one queue let a big job starve real-time calls, and a GPU running one row at a time is \~90% idle

**Changed:** two deployments of the same embedding model server: a fixed real-time pool behind the API, and an autoscaled batch pool used only by batch workers; each pool batches its own way; classification moves to a small per-project head on CPU

- **Real-time pool:** the model server collects requests until it has 64 rows or 5 ms have passed, then runs one batch; a request's rows go in one call (a request of more than 64 rows runs as its own batch). Sized for peak with spare replicas, never shared with jobs
- **Batch pool:** batch workers (not the API) read rows and send full batches of 256; rows of a chunk are sorted by token length before batching, so a batch pads little, and put back in input order after. It scales on the backlog of pending chunks, 2 to 20 GPUs
- **Same model, pinned version:** both pools serve the same model version, so a row gets the same embedding either way; a new version is a new project setting, not a silent change
- **Long rows:** truncated at 512 tokens and flagged in the result; the head and the LLM see the same truncated text
- **Classifier head:** with no examples, cosine similarity to each category's description embedding; with \~20+ examples per category, a logistic-regression head trained in seconds on CPU when categories change. Heads are a few KB, cached in API servers and workers by (project, head version). Confidence is the top class's calibrated probability; below the project's threshold (default 0.8, tuned so \~5% of rows fall below) the row goes to the LLM (DD2)
- **Fair share:** a free batch worker takes its next chunk from the customer that currently holds the fewest leases, so one 10M-row job uses every worker when it runs alone but can't block a 1k-row job, and no worker idles while chunks wait

**Size:** real-time: 5 ms windows give batches of 16–64, \~500 rows/s per GPU → 2k rows/s needs 4 GPUs; we run 6 (a failure plus a deploy). Batch: full batches of 256 × 200 tokens give \~1,000 rows/s per GPU → 5.8k rows/s average needs 6 GPUs, scaled up to 20 (20k rows/s) when backlog builds. A 1M-row job is 1,000 GPU-seconds, under 2 min on 10 GPUs. At one row per call the same load would need \~20 real-time and \~58 batch GPUs

**When things fail:** a real-time GPU dies → the load balancer retries on another replica (embedding has no side effects); batch backlog spikes → batch pool scales out, real-time p99 doesn't move; real-time overload → per-customer rate limit returns 429 rather than queueing

**Trade-off:** I chose two separate pools because it makes real-time latency independent of job size with no scheduler logic. One shared pool where the server admits real-time first and fills spare slots with batch rows uses GPUs better (our real-time pool idles \~50% off-peak), as in Batch Inference; I'd switch when the real-time pool reaches tens of GPUs and its idle time costs more than the risk.

**In the interview:** "Real-time and batch use separate pools of the same embedding model: real-time waits at most 5 ms to form a batch, batch workers send full length-sorted batches of 256, and a tiny per-project head on CPU labels each row and sends only the unsure \~5% to the LLM."

### Step 2 · DD2 LLM for hard rows: validated, failover, bounded cost

```mermaid
flowchart LR
  API[API servers] -- "low-confidence rows" --> R[LLM router: budget, circuit breakers]:::new
  W[Batch workers] -- "low-confidence rows" --> R
  R -- "cache first" --> C[(LLM result cache)]:::new
  R --> PA[LLM provider A]
  R -- "on breaker open or bad output" --> PB[LLM provider B]:::new
  R --> V[Schema check: JSON, category in project set]:::new
  V -- "still invalid after B: classifier answer, needs_review" --> R
  classDef new stroke:#f60,stroke-width:3px
  class R,C,PB,V new
```

#### DD2 · Every LLM answer is a valid category, outages degrade, spend is capped

**Problem:** free text doesn't parse or names a category that doesn't exist; one provider's outage stops jobs and fails real-time calls; sending every batch row to the LLM would cost \~$240k/day

**Changed:** an LLM router in front of two providers; a fixed JSON schema checked by us; a cache keyed by row text; per-project budgets and a token quota per provider

- **Prompt:** fixed instructions + the project's categories (names, descriptions, 2 examples each) come first and are identical for every row of a project, so the provider's prompt cache serves them; the row and the classifier's top 3 guesses come last
- **Structured output:** we ask for {category, confidence, reason ≤ 30 words}, with category an enum of the project's names, using the provider's schema mode where it has one. We still validate every answer: valid JSON, category exactly one of the project's (after trimming and case folding), confidence in 0–1. Invalid → one repair retry with the error message; still invalid → provider B; still invalid → the classifier's top-1 with source = fallback and needs_review = true. Invalid rate is tracked per (provider, prompt version), alert above 1%
- **Failover:** a circuit breaker per provider on error rate and p95 latency (open 30 s), as in LLM API Gateway; traffic moves to the other provider. Real-time gives the LLM 2.5 s in total; past that it returns the classifier's answer flagged needs_review. Batch rows wait instead (DD3), because a job can afford minutes
- **Cache:** every validated answer (and a fallback after both providers gave invalid output) is stored by (project, categories version, prompt version, hash of row text) for 30 days; duplicate rows across jobs and a redone chunk never pay twice
- **Budget:** at job start a 1,000-row sample estimates how many rows will go to the LLM and the cost, shown on the job; each call's cost is added to the project's and the job's spend counters as it returns (batch and real-time alike, so chunks that are still running or waiting to retry count too), the router checks the project counter before every call, and when the budget is reached the remaining hard rows get the classifier answer flagged needs_review instead of an LLM call
- **Quota:** each provider's token quota is split 30% real-time, 70% batch; batch takes real-time's unused share, real-time never waits on batch

**Size:** batch 500M × 5% = 25M LLM calls/day ≈ 290/s; real-time \~50/s average, 100/s at peak. A call is \~1,000 input tokens (800 shared prefix + 200 row) and \~50 output; at an assumed $1 per 1M input and $4 per 1M output that's $0.0012, or $0.00048 with the prefix cached at 10% price. Batch: 25M × $0.00048 = $12k/day, \~$9.6k with 20% cache hits; real-time 4.3M calls/day ≈ $2k. Every batch row through the LLM would be 500M × $0.00048 ≈ $240k/day

**When things fail:** provider A down → breaker opens, B takes the traffic within seconds; both down → real-time returns classifier answers flagged needs_review, batch chunks back off and retry; a prompt change raises the invalid rate → alert, roll back the prompt version (it is pinned per job, so running jobs are unaffected)

**Trade-off:** I chose external providers with failover over hosting an open-weights LLM on our own GPUs, because at \~400 calls/s with daily swings paying per token is cheaper than a pool sized for peak, and two providers rarely fail together. Self-hosting gives a fixed cost, no outages we can't fix and data that stays with us; I'd switch when LLM spend passes the cost of that pool or customers require data to stay in-house.

**In the interview:** "Only rows the classifier is unsure about go to the LLM, with a cached shared prompt prefix; the answer must parse and name one of the project's categories or it gets one repair retry, then the other provider, then the classifier's guess flagged for review, and a cache and a per-project budget keep the spend near $12k/day instead of $240k."

### Step 3 · DD3 Resumable jobs, exactly one result per row

```mermaid
flowchart LR
  CL[Client] -- "upload by signed URL" --> OS[(Object store: input, chunk files, output)]:::new
  CL -- "POST /v1/jobs + idempotency key" --> API[API servers]
  API --> SPL[Validator: count rows, cut 1,000-row chunks]:::new
  SPL --> DB[(SQL DB: jobs, chunks with epoch and lease)]:::new
  W[Batch workers] -- "lease chunk, commit if epoch matches" --> DB
  W -- "read byte range, write chunk file per epoch" --> OS
  W -- "LLM answers" --> C[(LLM result cache)]
  ASM[Assembler: chunk files in order]:::new --> OS
  classDef new stroke:#f60,stroke-width:3px
  class OS,SPL,DB,ASM new
```

#### DD3 · A crash redoes one chunk, never a whole job, and never re-pays an answered row

**Problem:** one loop per job loses its place on a crash, re-pays the LLM, can write a row twice; a retried POST /jobs starts a second job

**Changed:** jobs are created idempotently, split into 1,000-row chunks that workers lease from the SQL DB (as in Batch Inference); each chunk attempt writes its own result file, and the commit picks exactly one

- **Create:** (customer_id, idempotency_key) is unique, so a retried POST returns the same job. The upload_id must belong to the caller's customer, so a job can never read another customer's file. The job pins the embedding model, head, categories and prompt versions, so a chunk redone tomorrow uses the same ones even if the customer edits categories
- **Validate and split:** one streaming pass over the CSV checks the header and the text column, counts rows and records the byte offset of every 1,000th row; each chunk is a byte range. A bad row (empty, unparsable) gets an error result, it doesn't fail the job
- **Lease:** a worker claims a pending chunk whose not_before has passed (or a leased one whose lease expired) with one UPDATE … SKIP LOCKED: state = leased, epoch + 1, lease_until = now + 2 min, renewed every 30 s. The claim picks from the customer with chunks waiting that holds the fewest current leases, oldest job first (DD1 fair share)
- **Process:** read the byte range, embed and classify (DD1), LLM for hard rows (DD2, cache first), write the chunk file to a key that includes the epoch. Commit in one transaction: chunk → done with result uri, only where epoch is still mine and state = leased; job rows_done += this chunk's only if that update matched (LLM spend was already counted per call, DD2). A retried commit that matches nothing but finds the chunk done with its own result uri counts as success, so rows_done is never added twice. A stale worker's commit matches nothing, so its file is never used (deleted by lifecycle after 7 days)
- **Per row:** row_no is the identity; it appears in exactly one committed file. LLM answers are cached as soon as each call returns, so a redone chunk pays again only for calls that were in flight at the crash. Row billing reads the committed rows_done only
- **LLM outage:** if any hard row's LLM call fails, the worker doesn't commit; it releases the chunk with not_before = now + 5 min, doubling to 1 h. Re-embedding 1,000 rows costs \~1 GPU-second and answered rows come from the cache. After 24 h the chunk commits with classifier answers flagged needs_review for the rows still unanswered
- **Poison rows:** a chunk that fails 3 times for any other reason is retried row by row; the row that keeps failing gets an error result instead of blocking the job
- **Results and output:** GET /results pages through committed chunk files in chunk order (cursor = chunk_no, row_no) and stops at the first chunk not yet committed, so results stream while the job runs and no chunk is skipped. When every chunk is done, the assembler streams the files in order into one output CSV; cancel sets the job to cancelled, workers check it at claim and renewal

**Size:** 500M rows/day ÷ 1,000 = 500k chunks/day ≈ 6 claims/s, each a one-row update: one SQL primary handles it easily. A 10M-row job is 10k chunks; a crash costs at most one chunk (\~1 GPU-second, LLM re-pay only for calls in flight). Result files: 500M × \~100 B ≈ 50 GB/day, plus 1.5 KB/row (768 dims × 2 bytes) when embeddings are asked for. LLM cache: 25M answers/day × \~200 B = 5 GB/day, 150 GB for 30 days. A 10M-row output is \~1 GB and assembles in about a minute

**When things fail:** a worker dies → its lease expires in 2 min and another worker redoes the chunk; a paused worker wakes up → its commit fails on epoch; the object store write fails → no commit, the chunk is retried; the SQL primary fails over → workers retry commits, chunk files already written are reused only if a commit points at them

**Trade-off:** I chose leased chunks with one result file per chunk over a result row per input row in a database, because 500M row writes a day would cost more than everything else, and a chunk is the unit we retry anyway. Per-row records are better when customers edit or relabel single rows after the job; I'd add a row store keyed by (job_id, row_no) when human review becomes a product.

**In the interview:** "A job is created once per idempotency key and cut into 1,000-row chunks; workers lease a chunk with an epoch, write its results to a file named by that epoch and commit only if the epoch is still theirs, and LLM answers are cached by row text, so a crash redoes one chunk without paying the LLM twice for an answered row."
