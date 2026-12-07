# Model Evaluation Platform · system design, step by step

Whiteboard (Claude artifact): https://claude.ai/artifact/Atcku2KX2W2nTFhsy2LfbJ · PDF: [ai-model-evaluation.pdf](ai-model-evaluation.pdf)

> Part 2 · Design: every eval run is a versioned manifest expanded into per-sample work items; generation and grading scale out separately, results are stored per sample, and release gates use paired statistics, not single scores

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
- **sample result**: (run_id, suite, sample_id, i) → output, grade, grader explanation, tokens, latency

**Used by the deep dives**

- **work item** (DD1): one (run, suite, sample, i) to generate, then grade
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

**Changed:** a Run orchestrator expands each run into work items; Generation workers process them in parallel against the inference fleet; results are stored per sample

- Expansion: run × suites × samples × n (sample index i ∈ [0, n), for pass@k with n ≥ k) → work items in the Work queue (\~500k for a release suite at n = 1, more with pass@k). Each item has a key (run, suite, sample, i), so a retried item replaces its own row in a keyed store: idempotent
- Generation workers render the prompt, call the inference fleet in large batches (eval traffic uses the batch class, or dedicated eval replicas for release runs), and write the output (to S3 under its content hash) with a pointer in its result row
- Cache: outputs are keyed by hash(model@version, prompt, sampling settings, seed, i), so the n samples of a prompt stay distinct; a re-run, a re-grade or another suite sharing prompts reuses them. Unpinned endpoint models are never cached, and canary and variance runs bypass the cache
- Results: per-item rows go to a keyed store (Postgres, partitioned by run) as they finish, so retries overwrite and a run resumes after a crash from the items not yet done; when the run finishes they are compacted to Parquet in S3 (cheap, columnar for analysis)
- Priority: release runs get their own priority class and reserved replicas; training-job checkpoints share the rest under per-team quotas
- Size: a release suite \~500k generations × \~1k output tokens ≈ 500M tokens; in < 2 h that is \~70k output tokens/s ≈ \~10 replicas of an 8-GPU 70B model at large batch. Daily \~50M generations (average run \~50k) ≈ 600/s ≈ 50B output tokens/day ≈ \~580k tokens/s, plus prefill: a shared fleet of \~80+ replicas, sized 2–3× for peaks; \~10 KB per sample row ≈ 500 GB/day raw, \~100 GB as compressed Parquet

**Why per-sample results:** debugging an eval means reading the failures; averages alone can't explain a regression

**When things fail:** a worker dies → its items' leases expire and they are retried; the inference fleet is busy → items wait in the queue, the run's ETA moves out

### Step 2 · DD2 Reproducible: version everything

![Step 2 · DD2 Reproducible: version everything](diagrams/step-2.png)

#### DD2 · Same inputs, same score

**Problem:** the same eval name gives different scores over time, and nobody can say whether the model or the eval changed

**Changed:** suites, datasets, templates, graders and models are versioned by content; every run freezes a manifest of exact versions

- Content addressing: a dataset version is the hash of its contents; a grader is a container image digest + config; a template is versioned text; the model is a checkpoint hash (or an endpoint plus its deployed version). Changing any of them makes a new version, never an in-place edit
- Manifest: a run records all of it plus the seed and sampling settings; re-running a manifest reproduces the run, and comparing runs only makes sense when everything but the model matches (DD4 checks this)
- Sampling noise: temperature 0 where the eval allows; otherwise fixed seeds and n samples per prompt, and the spread across them is reported; pass@k uses the unbiased estimator 1 − C(n−c, k)/C(n, k) per prompt (c = correct of n) before the bootstrap. GPU numerics can still vary with batch composition, so reproducibility is checked by re-running a small canary suite and tolerating differences within its known noise
- Contamination: datasets are checked for overlap with the training data (an n-gram index over the training corpus) when registered; flagged samples are excluded or reported separately
- Held-out sets: release-gate suites are access-controlled and never used for training or hyperparameter tuning

**Why content hashes, not names:** a name like "math-v2" silently drifts; a hash can't

**When things fail:** a manifest references a version that was deleted → the run is refused; versions referenced by gates or releases are kept

### Step 3 · DD3 Grading at scale

![Step 3 · DD3 Grading at scale](diagrams/step-3.png)

#### DD3 · Right grade, safely, cheaply

**Problem:** grading model-written code is unsafe, judge-model grading is costly and drifts, and slow graders hold up generation

**Added:** Grading workers on their own queue, one kind per grader type

- Hand-off: a generation worker first writes its output to S3 under its content hash, then enqueues only the reference, so a grader crash loses nothing; the grader writes the row (output ref + grade, tied to that output hash)
- Separate stage: a generated output becomes a grading item; generation never waits for grading, and each grader type scales on its own backlog
- Cheap graders (exact match, regex, numeric tolerance) run in-process in milliseconds
- Code graders run the model's code against unit tests in a sandbox (the Code Sandbox design: microVM, no network, CPU and time limits); hitting the CPU-time limit or crashing is a failing grade; a wall-clock or infrastructure timeout is a grader error and is retried, so a slow host never looks like a regression
- Judge graders call a pinned judge model with a rubric and ask for a short reason before the grade; grading is absolute against the rubric; pairwise judgments (candidate vs baseline) are separate items created at compare time that join both runs' outputs, with positions swapped and averaged (judges favour the first answer); each judge version is calibrated against a human-labelled set, is never from the same model family as the model under test (judges favour their own style), and its own noise is included in the CI; a new judge version is a new grader version (DD2)
- Grader errors (sandbox infrastructure failure, judge API error) are retried and kept apart from model failures, so infrastructure problems never look like regressions
- Size: \~600 grades/s on average, 2–3× at peak; \~10% are code grades at \~1–10 s of CPU each, so \~60–180/s × \~5 s ≈ 300–900 sandbox slots; judge grading adds roughly one more generation per sample for those suites, on its own judge replicas or API quota (a different model family), sized separately from the fleet under test

**Why a separate grading stage:** generation is GPU-bound and grading is CPU- or API-bound; coupling them leaves one waiting on the other

**When things fail:** the sandbox pool is short → grading items queue while generation continues; the run finishes later, no work is redone

### Step 4 · DD4 Statistics and release gates

![Step 4 · DD4 Statistics and release gates](diagrams/step-4.png)

#### DD4 · Real regressions, not noise

**Problem:** a single average hides noise, so a gate either blocks on chance or ships a real regression

**Added:** a Stats and release-gate service computing confidence intervals and paired comparisons from per-sample results

- Error bars: each suite's score gets a confidence interval (bootstrap over prompts, averaging a prompt's n samples first, since they are correlated); with 1k samples and a 70% pass rate, the standard error is \~1.4 points, so a 1-point move on one run is noise
- Paired comparison: candidate and baseline are scored on the same samples, so the difference is computed per sample; this removes the variance between easy and hard samples and catches real changes of a fraction of a point on large suites
- Gate rule (non-inferiority): a suite passes only if the lower end of the CI on the paired difference is above −(allowed drop) and the score is above the suite's absolute floor, so an underpowered suite can't pass a real drop and slow drift is caught; with \~100 required suites, each suite's CI level is Bonferroni-adjusted (e.g. 99.95%) and its sample count and allowed drop are set so a no-change model fails it < 0.05% of the time, keeping the whole gate's false-block rate under \~5%
- Regression flags for dashboards: significant paired drops, with Benjamini–Hochberg correction; without it, \~5 of 100 suites would flag by chance (100 × 5%) on every run
- Flaky evals: suites whose score moves across seeds or reruns more than their CI are marked flaky; a flaky required suite blocks the gate until it is fixed or an owner signs an explicit override
- Release gate: a release names required suites, allowed drops and a baseline run; the baseline model is re-run on the candidate's suite versions when the gate is evaluated (cheap, mostly cache hits), so the manifests match except for the model (DD2) and every required suite passes; the result is recorded with the model in the model registry

**Why paired tests:** the same samples on both sides make small, real changes visible with the samples we already have

**When things fail:** a suite in a gate errors out → the gate fails closed and names the suite; a human can override with a recorded reason
