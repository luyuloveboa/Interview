# Model Evaluation Platform · system design, step by step

**Company tags:** `Anthropic`

Whiteboard (Claude artifact): https://claude.ai/artifact/46egpUTEWV3RLRzWn18Gt8 · PDF: [ai-model-evaluation.pdf](ai-model-evaluation.pdf)

> Part 2 · Design: every eval run is a versioned manifest expanded into per-sample work items; one worker pool generates and grades them, results are stored per sample, and release gates use paired statistics, not single scores

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. Researchers register eval suites: a dataset, a prompt template, sampling settings, and a grader (exact match, unit tests run as code, or a judge model with a rubric)
2. They run a suite against any model checkpoint or endpoint and get scores with error bars, down to each sample's output and grade
3. They compare two runs (a new checkpoint vs the baseline) and see which evals regressed
4. A release candidate must pass the required evals before it ships (a release gate); training jobs evaluate checkpoints automatically

Below the line: a human-rating UI, red-teaming campaigns, online A/B tests with users

### Non-functional requirements

- **Reproducible:** the same model, suite version and seed give the same result within known GPU noise; every input is versioned
- **Fast:** the full release suite (\~100 evals, \~500k samples) finishes in < \~2 h; a checkpoint subset in minutes
- **Trustworthy:** scores come with confidence intervals; a regression is flagged only when it is real, not noise
- **Efficient:** generation runs at high GPU utilization; repeated work is cached
- **Scale (assumed):** \~1k eval runs/day (most are small checkpoint subsets from training jobs) ≈ \~50M generations/day ≈ \~600/s; outputs average \~1k tokens

### API

**Core**

- POST /suites {name, dataset, template, sampling {temperature, max_tokens, n samples per prompt}, grader {type, version, config}} → suite_id@version
- POST /runs {model (checkpoint hash or endpoint), suites: [id@version], seed, release?} → run_id; GET /runs/{id} → progress, per-suite score ± CI, cost
- GET /runs/{id}/samples?suite=…&grade=fail → each sample's prompt, output, grade, grader explanation
- POST /compare {run, baseline} → compare_id (async: may launch pairwise judge items); GET /compare/{id} → progress, per-suite paired difference ± CI, flagged regressions
- POST /gates/{release}/evaluate {run_id} → pass / fail with reasons

**Below the line**

- POST /human_ratings, GET /leaderboards

Auth: SSO for researchers; training jobs use service credentials

### Entities

**Core**

- **suite**: suite_id, version, dataset (content hash), template version, sampling settings, grader (exact / regex, code tests in a sandbox, or a judge model pinned to a version; image digest + config)
- **run**: run_id, model (checkpoint hash or endpoint version), suites@versions, seed, release (only for a release run), created_at, status (expanding / running / done), manifest (all of the above, frozen)
- **sample result** (Postgres row): (run_day, run_id, suite, sample_id, i) PK, run_day = the day the run was created → output ref, grade, grader explanation, tokens

**Used by the deep dives**

- **work item** (DD1, DD3): one (run, suite, sample, i), type generate or grade; a pairwise grade item also carries its compare_id
- **compare** (DD3, DD4): compare_id → run, baseline, one pairwise verdict per (suite, sample_id, i)
- **generation cache** (DD1, a Postgres table partitioned by day): hash(model@version, prompt, sampling, seed, i) → the output's S3 content-hash path; a lookup checks the index of each of the \~30 live days
- **gate** (DD4): release → required suites, allowed regression and absolute floor per suite, baseline run

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 + 2 · run:** an eval script per suite loops over the dataset in S3, calls the model for each sample, grades the answer and writes the average score to a results table

**Core 3 + 4 · compare and gate:** people read the scores off a dashboard and decide

**Why start here:** the shortest path that covers the core flows; make it clear first, then fix problems one at a time

**Problems:**

1. Sequential and fragile: a 500k-sample suite takes days, and a crash starts it over
2. Not reproducible: datasets, prompt templates and graders change under the same name, and sampling varies, so last week's score can't be recreated
3. Graders are slow or risky: running model-written code needs a sandbox, and judge-model grading is expensive and can drift
4. Single averages hide noise: a 1-point drop may be chance, so releases are blocked on noise or ship real regressions

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Fan out to per-sample work

![Step 1 · DD1 Fan out to per-sample work](diagrams/step-1.png)

#### DD1 · 500k samples in 2 hours

**Problem:** sequential scripts take days for a release suite and restart from zero on a crash

**Changed:** the Eval API expands each run into per-sample work items on a Work queue (SQS: release runs have their own queue, which feeds their reserved replicas; the rest share a fair queue grouped by run_id, so a big run can't hold up a small one; the visibility timeout is the lease); Workers process them in parallel against the inference fleet; results are keyed rows in Postgres

- Expansion: run × suites × samples × n (sample index i, n ≥ k for pass@k) → \~500k items for a release suite; each is keyed (run, suite, sample, i), so a retry overwrites its own row: idempotent
- Workers render the prompt, call the inference fleet in large batches (reserved replicas for release runs) and write the output to S3 by content hash, pointed to by its row
- Cache: outputs keyed by hash(model@version, prompt, sampling, seed, i); re-runs, re-grades and shared prompts reuse them; unpinned endpoints and the canary suite (DD2) bypass it; its entries are partitioned by day and dropped after 30 days, like results
- Results: rows go to Postgres (partitioned by the run's creation day, so \~30 live partitions, not one per run) as items finish; progress is a count query, the sweep marks a run done once every item has a grade or infra_error, a crashed run resumes from items with no row; a nightly job exports Parquet to S3, and a day's partition is dropped after 30 days; when a gate pins a run as a baseline, its rows are copied to a small baseline table (older samples are read from the Parquet). Who resumes: a worker extends its lease while a call runs (up to a call timeout), so SQS redelivers only items whose worker died or hung, and a worker that gets one a 4th time (SQS receive count) marks it infra_error, so a run always finishes. A sweep in the Eval API restarts only runs whose expansion never completed (status expanding for over 10 min) and enqueues the keys with no row; a run waiting behind a busy fleet is left alone
- Size: release suite ≈ 500k × \~1k tokens = 500M; in < 2 h ≈ 70k tokens/s ≈ \~10 replicas (8-GPU 70B); daily \~50M generations ≈ \~80 replicas; \~1 KB row ≈ 50 GB/day, so 30 days ≈ 1.5 TB in Postgres (cache entries, \~200 B each, add \~0.3 TB); outputs \~4 KB ≈ 200 GB/day in S3

**Trade-off:** I chose the Eval API plus a queue and Postgres rows because it is one service, retries are idempotent upserts and progress is a count. A workflow engine (Temporal, Airflow) also works and is better for multi-stage pipelines with dependencies or approvals; I'd switch if runs grew such chains.

**When things fail:** a worker dies → its items' leases expire and they are retried; the inference fleet is busy → items wait in the queue and the run's ETA moves out

**In the interview:** "The Eval API expands each run into per-sample work items: run times suites times samples times n, about 500k for a release suite. Each item is keyed by run, suite, sample and index, so a retry upserts its own row. Release runs have their own queue and reserved replicas; the rest share a fair queue. Workers call the inference fleet in large batches, write the output to S3 by content hash and the row to Postgres. A sweep finishes the expansion of a run that crashed halfway, and a dead worker's leases expire so its items retry, at most 3 times. Outputs are cached by model version, prompt, sampling, seed and index. Rows drop after 30 days, except a pinned baseline; Parquet in S3 is the archive. I chose a queue plus Postgres rows over a workflow engine because it's one service with idempotent upserts; I'd switch if runs grew multi-stage chains. Here I'd do the math: 500k samples times 1k tokens is 500M tokens; in 2 hours that's about 70k tokens a second, about 10 replicas, and 50M generations a day need about 80."

### Step 2 · DD2 Reproducible: version everything

![Step 2 · DD2 Reproducible: version everything](diagrams/step-2.png)

#### DD2 · Same inputs, same score

**Problem:** the same eval name gives different scores over time, and nobody can say whether the model or the eval changed

**Changed:** suites, datasets, templates, graders and models are versioned by content; the Eval API freezes a manifest of exact versions for every run

- Content addressing: a dataset version is the hash of its contents; a grader is a container image digest + config; a template is versioned text; the model is a checkpoint hash (or an endpoint plus its deployed version). Any change makes a new version, never an in-place edit
- Manifest: a run records all of it plus the seed and sampling settings; re-running a manifest reproduces the run, and runs are compared only when everything but the model matches (DD4)
- Sampling noise: temperature 0 where the eval allows; otherwise fixed seeds and n samples per prompt with the spread reported; pass@k uses the unbiased estimator 1 − C(n−c, k)/C(n, k). GPU numerics vary with batching, so a small canary suite is re-run and differences within its known noise are tolerated
- Contamination: datasets are checked for n-gram overlap with the training corpus; release-gate suites are access-controlled and never used for training

**Trade-off:** I chose content hashes and a frozen manifest because they are cheap, make silent drift impossible and make re-runs exact. Copying every input into a self-contained bundle per run also works and is better when auditors need runs that outlive the registry; I'd switch if referenced versions kept being deleted or moved.

**When things fail:** a manifest references a version that was deleted → the run is refused; versions referenced by gates or releases are kept

**In the interview:** "I version every input by content. A dataset version is the hash of its contents, a grader is a container image digest plus config, and the model is a checkpoint hash. Each run freezes a manifest of all of it plus the seed and sampling settings, so re-running a manifest reproduces the run, and two runs are compared only when everything but the model matches. I chose hashes and a frozen manifest over copying every input into a bundle per run because they're cheap and make silent drift impossible; I'd switch to bundles if auditors needed runs to outlive the registry. For sampling noise I use temperature 0 where possible, otherwise fixed seeds with the spread reported, and a canary suite measures GPU batching noise. A manifest that references a deleted version is refused. Here I'd do the math: 1k runs a day is about 365k manifests a year, each a handful of hashes, so one small table holds them."

### Step 3 · DD3 Grading at scale

![Step 3 · DD3 Grading at scale](diagrams/step-3.png)

#### DD3 · Right grade, safely, cheaply

**Problem:** grading model-written code is unsafe, judge-model grading is costly and drifts, and slow graders must not hold up generation

**Changed:** grading is a second item type in the same Work queue, handled by the same Workers

- Hand-off: after writing the output to S3, the worker enqueues a grade item holding only the output reference and only then deletes the generate item, so after a crash in between the redelivered item finds the output and enqueues the grade; the grade lands in the same row, tied to that output hash
- Cheap graders (exact match, regex, numeric tolerance) run inline in milliseconds, with no extra item
- Code graders: the worker sends code and tests to the sandbox (microVM, no network, CPU and time limits); failing tests, a crash, cpu_limit_exceeded (5 s CPU) or time_limit_exceeded (\~20 s wall clock, catches hangs) is a fail; a worker-side timeout (30 s) or sandbox infra error is retried up to 3 times, then the item is marked infra-error
- Judge graders call a pinned judge model on a separate judge pool (a different model family) with a rubric; pairwise items (candidate vs baseline) swap positions; each judge version is calibrated on a human-labelled set
- Size: \~600 grades/s, 2–3× at peak; \~10% code at \~5 s CPU ≈ 300–900 sandbox slots; judge suites add about one generation per sample on the judge pool

**Trade-off:** I chose one worker pool with two item types because workers just make async calls (fleet, sandbox, judge), so grading needs no queue or autoscaler of its own. Separate grading pools also work and are better when grading needs different hardware or is judge-heavy; I'd switch if grade items started starving generation.

**When things fail:** the sandbox pool is short → grade items wait in the queue while generation continues; the run finishes later and no work is redone

**In the interview:** "Grading is a second item type in the same queue, handled by the same workers. After writing the output to S3, the worker enqueues a grade item holding only the output reference, and only then deletes the generate item, so a crash in between just redelivers it. Code goes to the sandbox, a microVM with no network: failing tests, a crash, the 5-second CPU limit or the 20-second wall clock is a fail, but a worker timeout or sandbox infra error retries up to 3 times, then becomes infra-error, never a model fail. Judges are pinned models from a different family on a separate pool, calibrated on human labels. I chose one pool with two item types over separate grading pools because workers just make async calls; I'd split if grading starved generation. Here I'd do the math: about 600 grades a second, 10% code at 5 CPU seconds, is about 300 sandbox slots, up to 900 at peak."

### Step 4 · DD4 Statistics and release gates

![Step 4 · DD4 Statistics and release gates](diagrams/step-4.png)

#### DD4 · Real regressions, not noise

**Problem:** a single average hides noise, so a gate either blocks on chance or ships a real regression

**Changed:** a statistics library inside the Eval API computes confidence intervals, paired comparisons and gate results on demand from the per-sample rows

- Error bars: bootstrap over prompts (a prompt's n samples averaged first); 1k samples at 70% give SE \~1.4 points, so a 1-point move is noise
- Paired comparison: candidate minus baseline per sample removes easy-vs-hard variance, so fractions of a point show
- Gate rule (non-inferiority): a suite passes if the 95% one-sided lower bound on the paired difference is above −margin (the allowed drop) and the score is above a floor. Shipping needs every suite to pass (intersection–union), so P(shipping a real ≥-margin drop) ≤ 5% with no correction; margins ≥ \~4.9× paired SE (1.645 + 3.29), or a larger n, let an unchanged model pass all \~100 suites \~95% of the time
- Release gate: required suites, allowed drops and a pinned baseline run; the baseline is re-run only on suites whose version changed since that run, so only the model differs (at worst doubling those suites' generations); result → model registry
- Missing grades: a pair counts only when both runs have a grade; if over 1% of a suite's samples ended in infra_error, the suite counts as errored, so lost samples move a score by at most \~1 point

If asked: dashboards flag drops with Benjamini-Hochberg, and suites that move across reruns more than their CI are marked flaky.

**Trade-off:** I chose an on-demand in-process library (≤ \~500k rows, seconds per bootstrap) and plain 95% bounds, since all-must-pass caps the risk; Šidák needs \~1.8× the samples. A precomputing stats service suits dashboards over thousands of runs; I'd switch if gate queries took over \~10 s.

**When things fail:** a suite in a gate errors out → the gate fails closed and names the suite; a human can override with a logged reason that expires after one release

**In the interview:** "A stats library inside the Eval API computes everything on demand from per-sample rows. Pairing candidate and baseline per sample removes easy versus hard variance, so fractions of a point show. The gate is non-inferiority: a suite passes if the 95% one-sided lower bound on the paired difference is above minus the margin and the score is above a floor. Shipping needs every suite to pass, so the chance of shipping a drop bigger than the margin is capped at 5% with no correction. I chose an in-process library over a precomputing stats service because a bootstrap over 500k rows takes seconds; I'd switch if gate queries took over 10 seconds. A suite that errors, or loses over 1% of its samples, makes the gate fail closed, with a logged override that expires after one release. Here I'd do the math: 1k samples at 70% give a standard error of about 1.4 points, so a 1-point move is noise; for an unchanged model to pass all 100 suites, margins must be about 4.9 paired standard errors."
