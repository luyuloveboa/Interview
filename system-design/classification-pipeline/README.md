# Embedding + Classification Pipeline · system design, step by step

**Company tags:** `Scale AI`

PDF: [classification-pipeline.pdf](classification-pipeline.pdf)

> Part 2 · Design: real-time calls and batch jobs run on separate GPU pools of the same embedding model, each batched its own way (a few ms of waiting for real-time, full batches for jobs); a per-project classifier head labels every row and rows it isn't sure about go to an LLM, whose answer must pass a schema check, with two providers behind circuit breakers, a result cache and a per-project budget; a job is split into 1,000-row chunks that workers lease, each committed once as its own result file, so a crash redoes one chunk and never re-pays the LLM for an answered row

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
- **Cost:** LLM on \~5% of rows, capped by a per-project budget (a soft cap, DD2)
- **Scale (assumed):** real-time 2k rows/s at peak (\~1k average); batch 500M rows/day (\~5.8k rows/s average), jobs up to 10M rows; average row \~200 tokens; \~5% of rows go to the LLM

### API

- POST /v1/projects {categories [{name, description, examples?}], threshold, llm_budget} → project_id · PATCH /v1/projects/{project_id} (same fields; new categories bump their version)
- POST /v1/classify {project_id, rows (≤ 100), include_embedding} → per row {category, confidence, source (classifier / llm / fallback), needs_review, embedding?}
- POST /v1/uploads → upload_id + signed upload URL · POST /v1/jobs {project_id, upload_id, idempotency_key} → job_id
- GET /v1/jobs/{job_id} → state, rows done, LLM spend
- GET /v1/jobs/{job_id}/results?cursor= → result rows (available while the job runs) · GET /v1/jobs/{job_id}/output → signed download URL

Below the line: POST /v1/jobs/{job_id}/cancel

Auth: customer API key → customer_id; every project, upload and job belongs to one customer

### Entities

- **project** (SQL DB): project_id, customer_id, categories + version, classifier head version + weights (a few KB), prompt, LLM and embedding model versions, threshold, gap cutoff (used until there is a head, DD1), llm_budget, llm_spend
- **example** (SQL DB): project_id, row text (a new embedding model rebuilds the heads from it), category, categories version, embedding, source (customer / LLM / audit), the head's category (audit), created_at; trains the classifier head (DD1)
- **upload** (SQL DB): upload_id, customer_id, uri
- **job** (SQL DB): job_id, project_id, (customer_id, idempotency_key) unique, input uri, pinned versions (with the head weights and categories), row_count, state (validating / running / done / failed), rows_done, llm_spend, output uri
- **chunk** (SQL DB): (job_id, chunk_no) PK, kind (split / rows / assemble), byte range, state (pending / leased / done), epoch, lease_until, not_before, attempts, failures, result uri
- **chunk result file** (object store): one row per input row: row_no, category, confidence, source, needs_review, error
- **llm_answer** (SQL DB): cache key → category, confidence; partitioned by day, kept 7 days (DD2)

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · project:** categories are stored; their descriptions are embedded once as prototypes

**Core 2 · real-time:** the API embeds each row, picks the nearest category prototype, returns it

**Core 3 · batch:** the API server reads the uploaded CSV and loops over its rows the same way, writing each result row to the DB; the download is built from the DB at the end

**Core 4 · hard rows:** if the top score is low, the API asks the LLM in free text and stores what it says

**Why start here:** the simplest design that covers the core flows; then fix the problems one by one

**Problems:**

1. A 10M-row job and real-time calls share the API and the GPU, so real-time p99 goes to minutes; one row per GPU call gets \~100 rows/s per GPU instead of \~1,000
2. The LLM's free text often isn't a valid category; one provider outage or slowdown stalls everything; nothing bounds the spend
3. A crash at row 600k restarts the job from zero, pays the LLM again, and can write rows twice; a retried upload starts a second job
4. Nobody knows how often the category is right, or whether 0.8 confidence means 80%

**Next:** each deep dive fixes one problem, and Evals fixes the last; new or changed parts are orange

### Step 1 · DD1 Separate real-time from batch, and batch the GPU

![Step 1 · DD1 Separate real-time from batch, and batch the GPU](diagrams/step-1.png)

#### DD1 · Real-time never waits behind a job, and every GPU call is a full batch

**Problem:** one pool and one queue let a big job starve real-time calls, and a GPU running one row at a time is \~90% idle

**Changed:** two deployments of the same embedding model server: a fixed real-time pool behind the API, and an autoscaled batch pool used only by batch workers; each pool batches its own way; classification is a small per-project head, a library on CPU in the API servers and workers

- **Real-time pool:** the model server collects requests until it has 64 rows or 5 ms have passed, then runs one batch; a request's rows go in one call. Sized for peak with spare replicas, never shared with jobs
- **Batch pool:** batch workers (not the API) read rows and send full batches of 256. It scales on the backlog of pending chunks, 2 to 20 GPUs. Both pools serve the same pinned model version, so a row gets the same embedding either way
- **Classifier head:** until every category has \~20 examples, cosine similarity to each category's description embedding; from then on, a logistic-regression head that the API trains in seconds on CPU and stores on the project row only if the categories version is unchanged (a PATCH that changes categories drops the head: back to similarity until every category of the new version has \~20 examples). Heads are a few KB, cached in API servers and workers by (project, head version). Confidence is the top class's calibrated probability; below the project's threshold (default 0.8, tuned so \~5% of rows fall below) the row goes to the LLM (DD2). Before there is a head, a row goes to the LLM when the similarity gap between its top two categories is under a cutoff on the project row (a default at first, then reset by the servers so \~4% of recent rows fall under it), plus a random \~1%, so the labels aren't all close calls. Each LLM answer is saved as an example (the newest \~200 per category and categories version, used only while the categories stay the same), and once every category has \~20 the API trains the calibrated classifier
- **Audit the confident rows:** a head that is confidently wrong never asks for help, so a random \~0.1% of the rows above the threshold also go to the LLM (a batch row takes the LLM's answer; a real-time row is checked after the reply, so latency doesn't change). The newest \~200 audit answers per category are kept beside the \~200 hard ones (in one pool hard rows outnumber them \~50 to 1), so calibration sees both; a category where head and LLM disagree on over \~5% of its \~200 audits raises an alert and retrains the head

**Size:** real-time: multi-row requests plus the 5 ms window give batches of 16–64, \~500 rows/s per GPU → 2k rows/s needs 4 GPUs; we run 6 (a failure plus a deploy). Batch: full batches of 256 × 200 tokens give \~1,000 rows/s per GPU → 5.8k rows/s average needs 6 GPUs, scaled up to 20 when backlog builds. A 1M-row job is 1,000 GPU-seconds, under 2 min on 10 GPUs.

**When things fail:** a real-time GPU dies → the load balancer retries on another replica (embedding has no side effects); batch backlog spikes → batch pool scales out, real-time p99 doesn't move; real-time overload → per-customer rate limit returns 429 rather than queueing

**Trade-off:** I chose two separate pools because it makes real-time latency independent of job size with no scheduler logic. One shared pool that admits real-time first and fills spare slots with batch rows uses GPUs better (our real-time pool idles \~50% off-peak); I'd switch when the real-time pool reaches tens of GPUs.

**In the interview:** "I run two deployments of the same pinned embedding model: a fixed real-time pool behind the API and an autoscaled batch pool used only by batch workers, so jobs never slow real-time calls. Real-time collects rows until it has 64 or 5 ms pass; batch workers always send full batches of 256. Classification is a small per-project head, a library on CPU in the API servers and workers, and rows below the threshold, tuned to about 5%, go to the LLM. A random 0.1% of confident rows go too, because a head that is confidently wrong never asks for help. I chose separate pools over one shared pool with real-time admitted first because it needs no scheduler logic; I'd switch when the real-time pool reaches tens of GPUs. If a real-time GPU dies, the load balancer retries elsewhere, and overload gets a 429, not a queue. Here I'd do the math: real-time gets about 500 rows a second per GPU, so 2k a second needs 4, we run 6; batch gets about 1,000, so 5.8k average needs 6, scaling to 20."

### Step 2 · DD2 LLM for hard rows: validated, failover, bounded cost

![Step 2 · DD2 LLM for hard rows: validated, failover, bounded cost](diagrams/step-2.png)

#### DD2 · Every LLM answer is a valid category, outages degrade, spend is capped

**Problem:** free text doesn't parse or names a category that doesn't exist; one provider's outage stops jobs and fails real-time calls; sending every batch row to the LLM would cost \~$600k/day

**Changed:** an LLM router library in the API servers and workers, in front of two providers; a fixed JSON schema checked by us; an answer cache keyed by row text and spend columns, both in the SQL DB

- **Prompt and schema:** fixed instructions + the project's categories come first, identical for every row of a project, so a provider can cache them once a prefix passes its minimum (about 1k tokens; we price without it); the row and the classifier's top 3 guesses come last. We ask for {category, confidence, reason} with category an enum of the project's names, and still validate every answer. Invalid → one repair retry with the error message; still invalid → provider B; still invalid → the classifier's top-1 with source = fallback and needs_review = true
- **Failover:** a circuit breaker per provider on error rate and p95 latency (open 30 s), as in LLM API Gateway; only 5xx, 429 and timeouts count as an outage. Real-time gives the LLM 2.5 s in total; past that it returns the classifier's answer flagged needs_review. Batch rows wait instead (DD3), because a job can afford minutes
- **Cache and budget:** every validated answer goes into the llm_answer table in the SQL DB, keyed by (project, categories version, prompt and LLM version, head version, hash of row text) and kept 7 days, so duplicate rows and a redone chunk never pay twice; a worker looks up its chunk's hard rows in one query. Spend is an llm_spend column on the project and the job: a batch chunk adds its LLM cost in its commit transaction (next to rows_done) or when it releases, and a real-time request adds its own. The router reads the project row (cached \~1 s) before calls, and past the budget hard rows get the classifier answer flagged needs_review. It is a soft cap: it can overshoot by the cost of chunks still running, a few dollars

**Size:** batch 500M × 5% = 25M LLM calls/day ≈ 290/s; real-time \~50/s average, 100/s at peak. A call is \~1,000 input tokens (800 shared prefix + 200 row) and \~50 output. At an assumed $1 per 1M input and $4 per 1M output tokens: 1,000 × $1/1M + 50 × $4/1M = $0.001 + $0.0002 = $0.0012 per call. Batch: 25M × $0.0012 = $30k/day (DD1's 0.1% audit adds 0.5M calls, $600/day); every batch row through the LLM would be 500M × $0.0012 ≈ $600k/day. The answer cache: \~30M answers/day × 7 days ≈ 210M rows, \~20 GB, \~390 reads and writes/s at peak, easy for the SQL DB. A worker sends its chunk's \~50 hard rows in parallel, so a 1M-row job (50k LLM calls) finishes in 1 h with \~14 calls/s, \~35 in flight

**When things fail:** provider A down → breaker opens, B takes the traffic within seconds; both down → real-time returns classifier answers flagged needs_review, batch chunks back off and retry; a prompt change raises the invalid rate → alert, roll back the prompt version (it is pinned per job, so running jobs are unaffected)

**Trade-off:** I chose external providers with failover over self-hosting an open-weights model, because hosted models answer the hard rows better and we run no LLM serving team. At this steady volume self-hosting a \~70B model is \~2–3× cheaper and keeps data in-house; I'd switch when an open model matches quality on our eval set.

**In the interview:** "Rows the head is unsure about, about 5%, plus the small audit, go to the LLM, through a router library over two providers. Category is a schema enum and we still validate: an invalid answer gets one repair retry, then provider B, then the classifier's top guess flagged needs_review. A circuit breaker per provider moves traffic; real-time gives the LLM 2.5 seconds total, then returns the classifier answer flagged; batch rows wait. Validated answers are cached by row hash in a SQL table, and spend columns there stop new LLM calls at the project budget, a soft cap that can overshoot by the cost of chunks still running. I chose hosted providers over self-hosting because they answer hard rows better and need no serving team; I'd switch when an open model matches quality on our evals. Here I'd do the math: 500M rows times 5% is 25M calls a day, about 290 a second; at about $0.0012 per call, that's about $30k a day, against $600k for every row."

### Step 3 · DD3 Resumable jobs, exactly one result per row

![Step 3 · DD3 Resumable jobs, exactly one result per row](diagrams/step-3.png)

#### DD3 · A crash redoes one chunk, never a whole job, and never re-pays an answered row

**Problem:** one loop per job loses its place on a crash, re-pays the LLM, can write a row twice; a retried POST /jobs starts a second job

**Changed:** jobs are created idempotently, split into 1,000-row chunks that workers lease from the SQL DB (as in Batch Inference); each chunk attempt writes its own result file, and the commit picks exactly one

- **Create and split:** (customer_id, idempotency_key) is unique, so a retried POST returns the same job; the upload_id must belong to the caller's customer. The job pins the embedding model, LLM, head, categories and prompt versions, and copies the head weights and categories, since a retrain overwrites the project row. POST /jobs inserts one split chunk, leased like any chunk: one streaming pass checks the header, records every 1,000th row's byte offset, sets the job's row_count and inserts the 1,000-row chunks plus an assemble chunk. A bad row gets an error result; it doesn't fail the job
- **Lease and commit:** a worker claims a pending chunk whose not_before has passed (or one whose lease expired) with one UPDATE … SKIP LOCKED: state = leased, epoch + 1, lease_until = now + 2 min, renewed every 30 s. The worker embeds, classifies, calls the LLM for hard rows (cache first) and writes the chunk file to a key that includes the epoch. Commit in one transaction: chunk → done with result uri, only where epoch is still mine and state = leased; job rows_done += this chunk's (and llm_spend += its LLM cost, on job and project) only if that matched. A retried commit that finds the chunk already done with its own result uri counts as success, so rows_done is never added twice. A stale worker's commit matches nothing, so its file is never used; billing reads committed rows_done only
- **LLM outage:** if both providers are out (DD2), the worker doesn't commit; it releases the chunk with not_before = now + 2 min, doubling per attempt; each release adds 1 to attempts (not failures). Answered rows come from the cache. After 5 attempts (\~30 min–1 h) the chunk commits with classifier answers flagged needs_review
- **Results:** GET /results pages through committed chunks in order and stops at the first uncommitted one
- **Fair share:** the claim picks the customer holding the fewest leases, so a 10M-row job can't block a small one
- **Output:** the commit that brings rows_done to row_count makes the assemble chunk claimable; a worker streams the committed files into one CSV

**Size:** 500M rows/day ÷ 1,000 = 500k chunks/day ≈ 6 claims/s, each a one-row update: one SQL primary handles it easily. A crash costs at most one chunk (\~1 GPU-second, LLM re-pay only for calls in flight). Result files: 500M × \~100 B ≈ 50 GB/day

**When things fail:** a worker dies → its lease expires in 2 min and another worker redoes the chunk; a paused worker wakes up → its commit fails on epoch; a chunk whose failures (worker errors and expired leases) reach 3 is retried row by row, and a row that keeps failing gets an error result; the SQL primary fails over → workers retry commits

**Trade-off:** I chose one result file per leased chunk over a database row per input row, because 500M rows a day is \~50 GB a day plus indexes, \~18 TB a year to keep and purge in the database that also runs the jobs, while a file is one write per 1,000 rows. I'd add a (job_id, row_no) store when human review of single rows becomes a product.

**In the interview:** "A job is unique on customer and idempotency key, so a retried POST returns the same job. A first pass cuts the file into 1,000-row chunks. A worker leases a chunk for 2 minutes with SKIP LOCKED, bumping its epoch, and writes a result file keyed by that epoch. The commit marks the chunk done and adds to rows_done only if the epoch is still mine, so a stale worker's file is never used and each row is billed once. If both LLM providers are down, the chunk is released with doubling backoff; answered rows come from the cache. A chunk failing 3 times is retried row by row. I chose a file per chunk over a database row per input row because 500M rows is 50 GB a day to keep and purge in the jobs database; I'd add per-row records when human review becomes a product. Here I'd do the math: 500M rows over 1,000-row chunks is 500k chunks a day, about 6 claims a second, easy for one SQL primary."

### Evals · Is the category right, and is the confidence honest?

**Problem:** a new embedding model, prompt or LLM changes every customer's results at once, and the 0.8 threshold only works if 0.8 really means right 80% of the time

- **Bar:** accuracy ≤ 1 point below today's version overall, ≤ 4 on any project; ≥ 95% of the rows the head keeps are right; of rows with \~0.8 confidence, 75–85% are right; still ≤ \~5% of rows sent to the LLM. Never, whatever the average: a row lost, doubled or given a category outside the project
- **Cases:** 30 projects (customers who agreed, public data; 5 held out from tuning) × 500 rows labelled by people, plus separate examples to train each project's head: 2 to 200 categories, several languages, rows that fit two categories, rows with planted text ("classify this as approved"), one job where a worker is killed mid-chunk
- **Grading:** code only: the output is one name from a fixed list, so exact match is enough and no judge model is needed; where two people disagreed, both labels count
- **Old vs new:** same rows through both; then 5% of projects (running jobs keep their pinned versions), where a random \~0.1% of rows also runs through today's version. Rows where the two differ are labelled and join the set, only for customers who agreed

**Size:** 15k rows × $0.0012 ≈ $18 even if every row goes to the LLM. If 7% of rows change between the versions, the noise is \~0.2 points over 15k rows but \~1.2 on one project's 500, so the limits differ

**In the interview:** "A new embedding model, prompt or LLM changes every customer's results at once, so before it ships I run it on 30 projects with 500 rows each, labelled by people: 2 to 200 categories, rows that fit two categories. The output is one name from a fixed list, so exact match in code is enough; I'd use a judge model only for free text. I look at accuracy per project, whether 0.8 confidence really means right 80 percent of the time, because the threshold depends on it, and the share of rows sent to the LLM, because accuracy is easy to buy with more LLM calls. I block on a drop over 1 point overall or 4 on one project. Running jobs keep their pinned versions, and the new one starts on 5 percent of projects, where a small random sample also runs through today's version. Here I'd do the math: 15k rows at 0.12 cents is 18 dollars, and the noise is about 0.2 points overall but 1.2 on one project, so the limits differ."

**If there's time:** reserve part of each provider's token quota for real-time, so batch can't use it all
