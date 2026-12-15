# Embedding + Classification Pipeline · system design, step by step

**Company tags:** `Scale AI`

PDF: [classification-pipeline.pdf](classification-pipeline.pdf)

> Part 2 · Design: real-time calls and batch jobs run on separate GPU pools of the same embedding model, each batched its own way (a few ms of waiting for real-time, full length-sorted batches for jobs); a per-project classifier head labels every row and only rows it isn't sure about go to an LLM, whose answer must pass a schema check, with two providers behind circuit breakers, a result cache and a per-project budget; a job is split into 1,000-row chunks that workers lease, each committed once as its own result file, so a crash redoes one chunk and never re-pays the LLM for an answered row

Leasing shards from a database works as in [Batch Inference](../ai-batch-inference/README.md) (DD3), and provider failover with circuit breakers as in [LLM API Gateway](../llm-api-gateway/README.md) (DD2); this design focuses on what differs: two traffic shapes on one embedding model, an LLM only for hard rows, and results that are exactly one per input row.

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
- **Throughput:** a 1M-row job finishes within 1 h (\~2 h if both LLM providers are down); real-time calls never slow down because of a big job
- **Correct output:** exactly one result per input row, in input order; a batch row is billed once, also after crashes and retries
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
- **chunk** (SQL DB): (job_id, chunk_no) PK, byte range, state (pending / leased / done), epoch, lease_until, not_before, attempts, failures, result uri
- **chunk result file** (object store): one row per input row: row_no, category, confidence, source, needs_review, error, optional embedding
- **LLM result cache** (key-value store): (project, categories version, prompt version, head version, hash of row text) → validated LLM answer
- **LLM spend counters** (key-value store): per project and per job, incremented as each LLM call returns

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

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

![Step 1 · DD1 Separate real-time from batch, and batch the GPU](diagrams/step-1.png)

#### DD1 · Real-time never waits behind a job, and every GPU call is a full batch

**Problem:** one pool and one queue let a big job starve real-time calls, and a GPU running one row at a time is \~90% idle

**Changed:** two deployments of the same embedding model server: a fixed real-time pool behind the API, and an autoscaled batch pool used only by batch workers; each pool batches its own way; classification moves to a small per-project head on CPU

- **Real-time pool:** the model server collects requests until it has 64 rows or 5 ms have passed, then runs one batch; a request's rows go in one call (a request of more than 64 rows runs as its own batch). Sized for peak with spare replicas, never shared with jobs
- **Batch pool:** batch workers (not the API) read rows and send full batches of 256; rows of a chunk are sorted by token length before batching, so a batch pads little, and put back in input order after. It scales on the backlog of pending chunks, 2 to 20 GPUs
- **Same model, pinned version:** both pools serve the same model version, so a row gets the same embedding either way; a new version is a new project setting, not a silent change
- **Long rows:** truncated at 512 tokens and flagged in the result; the head and the LLM see the same truncated text
- **Classifier head:** with no examples, cosine similarity to each category's description embedding; with \~20+ examples per category, a logistic-regression head trained in seconds on CPU when categories change. Heads are a few KB, cached in API servers and workers by (project, head version). Confidence is the top class's calibrated probability; below the project's threshold (default 0.8, tuned so \~5% of rows fall below) the row goes to the LLM (DD2)
- **Fair share:** a free batch worker takes its next chunk from the customer that currently holds the fewest leases, so one 10M-row job uses every worker when it runs alone but can't block a 1k-row job, and no worker idles while chunks wait

**Size:** real-time: multi-row requests plus the 5 ms window give batches of 16–64, \~500 rows/s per GPU → 2k rows/s needs 4 GPUs; we run 6 (a failure plus a deploy). Batch: full batches of 256 × 200 tokens give \~1,000 rows/s per GPU → 5.8k rows/s average needs 6 GPUs, scaled up to 20 (20k rows/s) when backlog builds. A 1M-row job is 1,000 GPU-seconds, under 2 min on 10 GPUs. At one row per call the same load would need \~20 real-time and \~58 batch GPUs

**When things fail:** a real-time GPU dies → the load balancer retries on another replica (embedding has no side effects); batch backlog spikes → batch pool scales out, real-time p99 doesn't move; real-time overload → per-customer rate limit returns 429 rather than queueing

**Trade-off:** I chose two separate pools because it makes real-time latency independent of job size with no scheduler logic. One shared pool where the server admits real-time first and fills spare slots with batch rows uses GPUs better (our real-time pool idles \~50% off-peak); I'd switch when the real-time pool reaches tens of GPUs and its idle time costs more than the risk.

**In the interview:** "I run two deployments of the same pinned embedding model: a fixed real-time pool behind the API and an autoscaled batch pool used only by batch workers, so jobs never slow real-time calls. Real-time collects rows until it has 64 or 5 ms pass; batch workers send full batches of 256, sorted by length so they pad little. Classification is a small per-project head on CPU, and rows below the threshold, tuned to about 5%, go to the LLM. I chose separate pools over one shared pool with real-time admitted first because it needs no scheduler logic; I'd switch when the real-time pool reaches tens of GPUs. If a real-time GPU dies, the load balancer retries elsewhere, and overload gets a 429, not a queue. Here I'd do the math: real-time gets about 500 rows a second per GPU, so 2k a second needs 4, we run 6; batch gets about 1,000, so 5.8k average needs 6, scaling to 20."

### Step 2 · DD2 LLM for hard rows: validated, failover, bounded cost

![Step 2 · DD2 LLM for hard rows: validated, failover, bounded cost](diagrams/step-2.png)

#### DD2 · Every LLM answer is a valid category, outages degrade, spend is capped

**Problem:** free text doesn't parse or names a category that doesn't exist; one provider's outage stops jobs and fails real-time calls; sending every batch row to the LLM would cost \~$240k/day

**Changed:** an LLM router in front of two providers; a fixed JSON schema checked by us; a cache keyed by row text; per-project budgets and a token quota per provider

- **Prompt:** fixed instructions + the project's categories (names, descriptions, 2 examples each) come first and are identical for every row of a project, so the provider's prompt cache serves them; the row and the classifier's top 3 guesses come last
- **Structured output:** we ask for {category, confidence, reason ≤ 30 words}, with category an enum of the project's names, using the provider's schema mode where it has one. We still validate every answer: valid JSON, category exactly one of the project's (after trimming and case folding), confidence in 0–1. A 4xx or refusal counts as invalid; only 5xx, 429 and timeouts count as an outage (failover, then backoff in DD3). Invalid → one repair retry with the error message; still invalid → provider B; still invalid → the classifier's top-1 with source = fallback and needs_review = true. Invalid rate is tracked per (provider, prompt version), alert above 1%
- **Failover:** a circuit breaker per provider on error rate and p95 latency (open 30 s), as in LLM API Gateway; traffic moves to the other provider. Real-time gives the LLM 2.5 s in total; past that it returns the classifier's answer flagged needs_review. Batch rows wait instead (DD3), because a job can afford minutes
- **Cache:** every validated answer (and a fallback after both providers gave invalid output) is stored by (project, categories version, prompt version, head version, hash of row text) for 30 days; duplicate rows across jobs and a redone chunk never pay twice
- **Budget:** at job start a 1,000-row sample estimates how many rows will go to the LLM and the cost, shown on the job; each call's cost is added to the project's and the job's spend counters as it returns (batch and real-time alike, so chunks that are still running or waiting to retry count too), the router checks the project counter before every call, and when the budget is reached the remaining hard rows get the classifier answer flagged needs_review instead of an LLM call
- **Quota:** each provider's token quota is split 30% real-time, 70% batch; batch takes real-time's unused share, real-time never waits on batch

**Size:** batch 500M × 5% = 25M LLM calls/day ≈ 290/s; real-time \~50/s average, 100/s at peak. A call is \~1,000 input tokens (800 shared prefix + 200 row) and \~50 output; at an assumed $1 per 1M input and $4 per 1M output that's $0.0012, or $0.00048 with the prefix cached at 10% price. Batch: 25M × $0.00048 = $12k/day, \~$9.6k with 20% cache hits; real-time 4.3M calls/day ≈ $2k. Every batch row through the LLM would be 500M × $0.00048 ≈ $240k/day

**When things fail:** provider A down → breaker opens, B takes the traffic within seconds; both down → real-time returns classifier answers flagged needs_review, batch chunks back off and retry; a prompt change raises the invalid rate → alert, roll back the prompt version (it is pinned per job, so running jobs are unaffected)

**Trade-off:** I chose external providers with failover over self-hosting an open-weights model, because hosted models answer the hard rows better and we run no LLM serving team. At this steady volume self-hosting a \~70B model is \~2–3× cheaper (\~$4–7k vs \~$12k/day) and keeps data in-house; I'd switch when an open model matches quality on our eval set or customers require in-house data.

**In the interview:** "Only rows the head is unsure about, about 5%, go to the LLM, through a router over two providers. The shared prefix of instructions and categories comes first, so the provider caches it. Category is a schema enum and we still validate: an invalid answer gets one repair retry, then provider B, then the classifier's top guess flagged needs_review. A circuit breaker per provider moves traffic; real-time gives the LLM 2.5 seconds total, then returns the classifier answer flagged, while batch rows wait and retry. Validated answers are cached by row hash, and spend counters stop LLM calls at the project budget. I chose hosted providers over self-hosting because they answer hard rows better and we run no serving team; I'd switch when an open model matches quality on our evals. Here I'd do the math: 500M rows times 5% is 25M calls a day, about 290 a second; at about $0.00048 per call with the prefix cached, that's about $12k a day, against $240k for every row."

### Step 3 · DD3 Resumable jobs, exactly one result per row

![Step 3 · DD3 Resumable jobs, exactly one result per row](diagrams/step-3.png)

#### DD3 · A crash redoes one chunk, never a whole job, and never re-pays an answered row

**Problem:** one loop per job loses its place on a crash, re-pays the LLM, can write a row twice; a retried POST /jobs starts a second job

**Changed:** jobs are created idempotently, split into 1,000-row chunks that workers lease from the SQL DB (as in Batch Inference); each chunk attempt writes its own result file, and the commit picks exactly one

- **Create:** (customer_id, idempotency_key) is unique, so a retried POST returns the same job. The upload_id must belong to the caller's customer, so a job can never read another customer's file. The job pins the embedding model, head, categories and prompt versions, so a chunk redone tomorrow uses the same ones even if the customer edits categories
- **Validate and split:** POST /jobs inserts one split chunk covering the whole file; a worker leases it like any chunk, makes one streaming pass that checks the header and text column and records the byte offset of every 1,000th row, and its commit inserts the 1,000-row chunks (byte ranges) and sets the job running. A bad row (empty, unparsable) gets an error result, it doesn't fail the job
- **Lease:** a worker claims a pending chunk whose not_before has passed (or a leased one whose lease expired) with one UPDATE … SKIP LOCKED: state = leased, epoch + 1, lease_until = now + 2 min, renewed every 30 s. The claim picks from the customer with chunks waiting that holds the fewest current leases, oldest job first (DD1 fair share)
- **Process:** read the byte range, embed and classify (DD1), LLM for hard rows (DD2, cache first), write the chunk file to a key that includes the epoch. Commit in one transaction: chunk → done with result uri, only where epoch is still mine and state = leased; job rows_done += this chunk's only if that update matched (LLM spend was already counted per call, DD2). A retried commit that matches nothing but finds the chunk done with its own result uri counts as success, so rows_done is never added twice. A stale worker's commit matches nothing, so its file is never used (deleted by lifecycle after 7 days). row_no appears in exactly one committed file, and billing reads committed rows_done only
- **LLM outage:** if a hard row's LLM call hits an outage on both providers (DD2), the worker doesn't commit; it releases the chunk with not_before = now + 2 min, doubling per attempt. Answered rows come from the cache, and re-embedding costs \~1 GPU-second. After 5 attempts (\~30 min–1 h) the chunk commits with classifier answers flagged needs_review for the rows still unanswered
- **Poison rows:** a chunk whose processing fails 3 times (the claim adds 1 to failures and an outage release takes it back off, so a worker crash counts too) is retried row by row; a row that keeps failing gets an error result
- **Results and output:** GET /results pages through committed chunks in order and stops at the first uncommitted one; when all are done, the assembler streams them into one output CSV. Cancel sets the job to cancelled; workers check it at claim and renewal

**Size:** 500M rows/day ÷ 1,000 = 500k chunks/day ≈ 6 claims/s, each a one-row update: one SQL primary handles it easily. A 10M-row job is 10k chunks; a crash costs at most one chunk (\~1 GPU-second, LLM re-pay only for calls in flight, since answers are cached as each call returns). Result files: 500M × \~100 B ≈ 50 GB/day

**When things fail:** a worker dies → its lease expires in 2 min and another worker redoes the chunk; a paused worker wakes up → its commit fails on epoch; the object store write fails → no commit, the chunk is retried; the SQL primary fails over → workers retry commits, chunk files already written are reused only if a commit points at them

**Trade-off:** I chose one result file per leased chunk over a database row per input row, because 500M row writes a day (\~6k/s) would need a sharded row store just for results, while a file is one write per 1,000 rows. Per-row records are better when customers relabel single rows; I'd add a (job_id, row_no) store when human review becomes a product.

**In the interview:** "A job is unique on customer and idempotency key, so a retried POST returns the same job. A first pass cuts the file into 1,000-row chunks. A worker leases a chunk for 2 minutes with SKIP LOCKED, bumping its epoch, and writes a result file keyed by that epoch. The commit marks the chunk done and adds to rows_done only if the epoch is still mine, so a stale worker's file is never used and each row is billed once. If both LLM providers are down, the chunk is released with doubling backoff; answered rows come from the cache. A chunk failing 3 times is retried row by row. I chose a file per chunk over a database row per input row because 500M rows a day is about 6k writes a second; I'd add per-row records when human review becomes a product. Here I'd do the math: 500M rows over 1,000-row chunks is 500k chunks a day, about 6 claims a second, easy for one SQL primary."
