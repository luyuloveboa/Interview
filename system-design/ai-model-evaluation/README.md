# Model Evaluation Platform · system design, step by step

Whiteboard (Claude artifact): https://claude.ai/artifact/FzWrAR1FfahNUmAqhwELqt · PDF: [ai-model-evaluation.pdf](ai-model-evaluation.pdf)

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
- POST /runs {model (checkpoint hash or endpoint), suites: [id@version], seed} → run_id; GET /runs/{id} → progress, per-suite score ± CI, cost
- GET /runs/{id}/samples?suite=…&grade=fail → each sample's prompt, output, grade, grader explanation
- POST /compare {run, baseline} → compare_id (async: may launch pairwise judge items); GET /compare/{id} → per-suite paired difference ± CI, flagged regressions
- POST /gates/{release}/evaluate {run_id} → pass / fail with reasons

**Below the line**

- POST /human_ratings, GET /leaderboards

Auth: SSO for researchers; training jobs use service credentials

### Entities

**Core**

- **suite**: suite_id, version, dataset (content hash), template version, sampling settings, grader (image digest + config)
- **run**: run_id, model (checkpoint hash or endpoint version), suites@versions, seed, status, manifest (all of the above, frozen)
- **sample result** (Postgres row): (run_id, suite, sample_id, i) → output ref, grade, grader explanation, tokens, latency

**Used by the deep dives**

- **work item** (DD1, DD3): one (run, suite, sample, i), type generate or grade
- **generation cache** (DD1): hash(model@version, prompt, sampling, seed, i) → output
- **grader** (DD3): exact / regex, code tests in a sandbox, or a judge model pinned to a version
- **gate** (DD4): release → required suites, allowed regression and absolute floor per suite, baseline run

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 + 2 · run:** an eval script per suite loops over the dataset in S3, calls the model for each sample, grades the answer and writes the average score to a results table

**Core 3 + 4 · compare and gate:** people read the scores off a dashboard and decide

**Why start here:** the shortest path that meets the core requirements; make it clear first, then fix problems one at a time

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

**Changed:** the Eval API expands each run into per-sample work items on a Work queue; Workers process them in parallel against the inference fleet; results are keyed rows in Postgres

- Expansion: run × suites × samples × n (sample index i, n ≥ k for pass@k) → \~500k items for a release suite; each is keyed (run, suite, sample, i), so a retry overwrites its own row: idempotent
- Workers render the prompt, call the inference fleet in large batches (reserved replicas for release runs) and write the output to S3 by content hash, pointed to by its row
- Cache: outputs keyed by hash(model@version, prompt, sampling, seed, i); re-runs, re-grades and shared prompts reuse them; unpinned endpoints bypass it
- Results: rows go to Postgres (partitioned by run) as items finish; progress is a count query, a crashed run resumes from items with no row; a nightly job exports Parquet to S3
- Size: release suite ≈ 500k × \~1k tokens = 500M; in < 2 h ≈ 70k tokens/s ≈ \~10 replicas (8-GPU 70B); daily \~50M generations ≈ \~80 replicas; \~1 KB row ≈ 50 GB/day in Postgres; outputs \~4 KB ≈ 200 GB/day in S3

**Trade-off:** I chose the Eval API plus a queue and Postgres rows because it is one service, retries are idempotent upserts and progress is a count. A workflow engine (Temporal, Airflow) also works and is better for multi-stage pipelines with dependencies or approvals; I'd switch if runs grew such chains.

**When things fail:** a worker dies → its items' leases expire and they are retried; the inference fleet is busy → items wait in the queue and the run's ETA moves out

**In the interview:** "The Eval API fans each run out into per-sample work items keyed by run, suite, sample and index; workers upsert results into Postgres, so a crash resumes where it stopped and progress is just a count."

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

**In the interview:** "Every input is addressed by content hash and each run freezes a manifest, so the same manifest reproduces the score, and a comparison is valid only when the model is the only difference."

### Step 3 · DD3 Grading at scale

![Step 3 · DD3 Grading at scale](diagrams/step-3.png)

#### DD3 · Right grade, safely, cheaply

**Problem:** grading model-written code is unsafe, judge-model grading is costly and drifts, and slow graders must not hold up generation

**Changed:** grading is a second item type in the same Work queue, handled by the same Workers

- Hand-off: after writing the output to S3, the worker enqueues a grade item holding only the output reference, so a crash loses nothing; the grade lands in the same row, tied to that output hash
- Cheap graders (exact match, regex, numeric tolerance) run inline in milliseconds, with no extra item
- Code graders: the worker sends code and tests to the sandbox (microVM, no network, CPU and time limits); failing tests, a program crash or cpu_limit_exceeded (5 s CPU) is a fail; a worker-side timeout (30 s, ≥ 5× the CPU limit) or sandbox infra error is retried
- Judge graders call a pinned judge model on a separate judge pool (a different model family) with a rubric; pairwise items (candidate vs baseline) swap positions; each judge version is calibrated on a human-labelled set
- Size: \~600 grades/s, 2–3× at peak; \~10% code at \~5 s CPU ≈ 300–900 sandbox slots; judge suites add about one generation per sample on the judge pool

**Trade-off:** I chose one worker pool with two item types because workers just make async calls (fleet, sandbox, judge), so one queue and one autoscaler suffice. Separate grading pools also work and are better when grading needs different hardware or is judge-heavy; I'd switch if grade items started starving generation.

**When things fail:** the sandbox pool is short → grade items wait in the queue while generation continues; the run finishes later and no work is redone

**In the interview:** "Grading is a second item type in the same queue: the worker enqueues a grade item pointing at the stored output; code goes to the sandbox, judge calls to a separate pool, and infra errors retry rather than fail."

### Step 4 · DD4 Statistics and release gates

![Step 4 · DD4 Statistics and release gates](diagrams/step-4.png)

#### DD4 · Real regressions, not noise

**Problem:** a single average hides noise, so a gate either blocks on chance or ships a real regression

**Changed:** a statistics library inside the Eval API computes confidence intervals, paired comparisons and gate results on demand from the per-sample rows

- Error bars: bootstrap over prompts (averaging a prompt's n samples first); with 1k samples at 70% pass rate the standard error is \~1.4 points, so a 1-point move on one run is noise
- Paired comparison: candidate and baseline are differenced per sample, removing easy-vs-hard variance, so fractions of a point become visible
- Gate rule (non-inferiority): a suite passes only if the CI's lower end on the paired difference is above −margin (the allowed drop) and the score is above a floor; Šidák (99.95% one-sided lower bounds, α = 1 − 0.95^(1/100) ≈ 0.05%) keeps the chance of passing a real ≥-margin drop on any suite ≤ 5%; each margin is ≥ \~6.6× its paired SE (3.29 + 3.29), or n is raised, so an unchanged model passes all \~100 suites \~95% of the time
- Dashboards flag significant drops with Benjamini–Hochberg; suites that move across reruns more than their CI are marked flaky and block until fixed or overridden
- Release gate: names required suites, allowed drops and a baseline; the baseline is re-run only on suites whose version changed since its last run (budget ≤ 2× those suites' generations), so manifests differ only in the model; the result is recorded in the model registry

**Trade-off:** I chose an in-process library computing on demand because a suite is at most \~500k rows and a bootstrap takes seconds. A separate stats service with precomputed results also works and is better for dashboards over thousands of runs; I'd switch if compare or gate queries took over \~10 s.

**When things fail:** a suite in a gate errors out → the gate fails closed and names the suite; a human can override with a logged reason that expires after one release

**In the interview:** "A stats library in the Eval API computes paired per-sample CIs against a re-run baseline. A suite passes if its 99.95% lower bound beats −margin; margins ≥ \~6.6× SE let an unchanged model pass."
