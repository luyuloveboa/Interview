# LLM Pretraining Data Pipeline · system design, step by step

**Company tags:** `xAI` `Microsoft` `Mistral AI`

Whiteboard (Claude artifact): https://claude.ai/artifact/Szi1YShBvnHv13ittAtMm2 · PDF: [ai-pretraining-data.pdf](ai-pretraining-data.pdf)

> Part 2 · Design: idempotent per-file stages on S3, MinHash dedup, versioned manifests, a stateless resumable loader

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; no interviewer list was given):

1. Turn raw web crawl, code and books (\~1 PB) into deduplicated, filtered, tokenized training shards, mixed by source weights
2. Feed a multi-thousand-GPU training job every sample in a fixed order, and resume exactly after a failure (nothing repeated or skipped)
3. Reproduce any training run's data: which documents, which code, which thresholds and weights

Below the line: tokenizer training, synthetic data, multimodal data, building eval sets

### Non-functional requirements

- **Throughput:** a full rebuild in \~1–2 days; a new crawl snapshot processed in hours
- **Deterministic:** same inputs + same code → same shards, byte for byte; resume is exact
- **Trainer never waits:** data loading < 1% of step time
- **Compliance:** PII scrubbed; takedowns excluded from the next version; lineage proves what a model saw
- **Scale (assumed):** \~10 crawl snapshots ≈ 30B pages ≈ 1 PB WARC, plus code and books; \~120 TB extracted text → \~5T unique tokens after dedup and filters; one run: 4,096 GPUs, batch = 4,096 sequences × 4,096 tokens ≈ 16.8M tokens, 15T tokens ≈ 890k steps (\~3× repetition on average)

### API

**Core**

- build_dataset(recipe: sources, thresholds, weights, tokenizer, seed) → manifest_id (pipeline CLI; writes s3://lake/manifests/<id>.json)
- run_stage(stage, input_version, code_version) (pipeline CLI)
- Trainer: Loader(manifests=[(start_sample, manifest_id)] from the run config in git, global_batch, seq_len) · state_dict() → {consumed_samples} · load_state_dict(...)

**Below the line**

- GET /lineage?doc_id= → dataset versions and runs that contain it · stage stats dashboards

Auth: internal; only the data team can write the manifests prefix

### Entities

**Core**

- **document** (Parquet rows): doc_id (hash of source + url/path + snapshot), source, url, snapshot, text, lang, scores
- **token shard** (S3): fixed-length sequences (4,096 uint32 token ids each) + a footer of per-sequence CRC32s; sha256

**Used by the deep dives**

- **stage output** (DD1): s3://lake/<stage>/<code_version>/<input_version>/part-<file_id>.parquet, written once
- **minhash signature · drop list** (DD2): 112 values per doc; doc_ids removed, per dedup version
- **recipe · manifest** (DD3): manifest_id = hash(recipe, parent versions, code versions, shards[] with counts + sha256)
- **deny list · doc index** (DD3): takedown URLs and text hashes, anti-joined by every later version; doc_id → shard per manifest, a Parquet output of each mix job, read by GET /lineage
- **loader state** (DD4): run-level consumed_samples, saved in every model checkpoint

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · build:** one Spark job reads raw files from S3, extracts text from HTML, drops exact duplicates by text hash, applies heuristics (length, language, symbol ratio), tokenizes, samples sources by fixed weights and writes token files to S3

**Core 2 · train:** each GPU's loader lists the files, shuffles them with a seed and streams through a shuffle buffer

**Core 3 · reproduce:** the run config records the S3 path

**Why start here:** the shortest path that covers all three; make it clear first, then fix problems one at a time

**Problems:**

1. A day-long job over 1 PB restarts from zero on any failure; a rerun overwrites its outputs
2. Exact hashes miss near-duplicates (templates, mirrors, pages that differ only in ads or dates)
3. Heuristics let spam, toxic text and PII through; weights are hard-coded; a path doesn't say what code or inputs made it
4. After a crash the loader restarts at a guessed point: samples repeat or get skipped; fewer GPUs changes the order

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Batch stages: per-file tasks, deterministic outputs

![Step 1 · DD1 Batch stages: per-file tasks, deterministic outputs](diagrams/step-1.png)

#### DD1 · Process 1 PB without restarting from zero

**Problem:** \~420k core-hours of work on spot machines; nodes get preempted, a few pages crash the parser, and a rerun must not redo or corrupt finished work

**Changed:** pipeline stages run as per-file tasks; each output's S3 key is a pure function of its inputs

- Task = one input file (\~1 GB WARC, \~30k pages) → \~1M tasks per stage; Spark/Ray schedules and retries them on a spot CPU fleet
- Output key = stage / code_version / input_version / part-<file_id>; a whole-object PUT is atomic, and a retry or speculative copy writes the same bytes, so tasks are idempotent
- Resume = one listing of the output prefix at job (re)start (\~1M parts ≈ 1k paged LIST calls, \~1 min) to schedule only missing parts; task retries never list; no task database
- Per-file steps (extract, language ID, heuristics, PII scrub) are fused into one pass; only dedup and the final mix (which tokenizes, per recipe) need a shuffle
- A record that crashes the parser goes to a quarantine file with the reason; a task fails only if > 1% of its records do

**Size:** 30B pages ÷ \~20 pages/s per core ≈ 1.5B core-s ≈ 420k core-hours ≈ 21 h on 20k cores; \~25 min per task

**When things fail:** a spot node lost → only its tasks rerun; driver crash → rerun, finished parts skipped; a bad release → new code_version prefix, old outputs untouched

**Trade-off:** I chose per-file tasks with deterministic S3 keys because they need no extra state store, retries are free, and Spark already schedules tasks. A workflow engine with a task table (Airflow, Flyte) is better when many teams share stages; I'd add one if listing prefixes got slow past \~10M parts.

**In the interview:** "Each pipeline stage runs as per-file tasks: one task is one 1 GB WARC of about 30k pages, so about a million tasks per stage, run by Spark on spot CPUs. The output key is stage, code version, input version and file id, and a whole-object PUT is atomic, so a retry or a speculative copy writes the same bytes. On restart, one listing of the output prefix finds the missing parts. I chose this over a workflow engine with a task table because it needs no extra state; I'd add one if many teams shared stages or listing got slow past about 10M parts. A lost spot node only reruns its tasks, and a page that crashes the parser goes to a quarantine file; a task fails only past 1% bad records. Here I'd do the math: 30B pages at about 20 pages a second per core is 420k core-hours, about 21 hours on 20k cores, which fits the one to two day rebuild."

### Step 2 · DD2 Near-dup dedup: MinHash LSH + union-find

![Step 2 · DD2 Near-dup dedup: MinHash LSH + union-find](diagrams/step-2.png)

#### DD2 · Remove near-duplicates across ~10B docs

**Problem:** web text is full of near-copies (boilerplate, mirrors, dated pages); exact hashes miss them and all pairs of \~10B docs (\~5×10¹⁹) can't be compared

**Changed:** MinHash signatures in a second pass over exact-dedup survivors (\~10B docs); an LSH shuffle job; union-find on one large-memory machine

- Exact first: URL dedup across snapshots, then a hash of normalized text
- Per doc: 5-word shingles → 112 MinHash values; P(two values match) = the docs' Jaccard similarity
- LSH: 14 bands × 8 rows; docs sharing a whole band count as duplicates, with no second check. Jaccard 0.8 → caught 92%, 0.5 → 5%
- Shuffle by (band, band hash); in each bucket emit an edge from every doc to the bucket's smallest doc id (a star, so a 1M-doc bucket is 1M edges, not 10¹²)
- Union-find over the edges with dense integer ids, set in the signature pass: the part file's start offset (a prefix sum of the input parts' row counts, read from their file footers at job start, since a listing gives only sizes) + row number, so numbering needs no shuffle; keep one doc per component (newest snapshot; ties → smallest doc_id) and write a versioned drop list, mapped back to doc_ids; later stages anti-join it, nothing is rewritten

**Size:** signatures 10B × 112 × 4 B ≈ 4.5 TB; band keys 14 × 10B = 140B rows ≈ 2.2 TB shuffle, a few hours on \~2k cores; union-find 10B ids × 8 B = 80 GB RAM; star edges ≤ 140B (≤ \~2.2 TB streamed) at \~10M/s ≤ \~4 h, typically \~1 h

**When things fail:** union-find machine dies → rerun from the edge files; a huge boilerplate bucket → star edges keep it linear

**Trade-off:** I chose MinHash LSH with single-machine union-find because it's one Spark shuffle and 10B ids fit in 80 GB. Exact-substring dedup (suffix arrays) also removes repeated paragraphs inside docs, better when boilerplate within pages matters. Band matches aren't checked again, as in FineWeb, so some pairs near 0.5 merge too; comparing real similarity before linking, as Olmo 3 does, is better when good data is scarce, at the cost of a much bigger shuffle. Past \~50B docs, or if \~4 h no longer fits, I'd partition union-find by hash(doc_id) and merge component ids in a second pass.

**In the interview:** "After exact dedup by URL and text hash, about 10B docs remain. For each doc I take 5-word shingles and 112 MinHash values, then band them 14 by 8: docs sharing a whole band count as duplicates, which catches 92% of pairs at 0.8 similarity and only 5% at 0.5. I shuffle by band hash and in each bucket emit edges from every doc to the bucket's smallest id, a star, so a million-doc bucket is a million edges, not a trillion. Union-find on one big-memory machine keeps one doc per component and writes a versioned drop list. I chose MinHash over suffix-array dedup because it's one shuffle; suffix arrays win when repeated paragraphs inside pages matter. If the union-find machine dies, I rerun from the edge files. Here I'd do the math: 10B ids at 8 bytes is 80 GB of RAM, and up to 140B edges at 10M a second is about 4 hours; past about 50B docs I'd partition union-find."

### Step 3 · DD3 Filters, mixture, versioned manifests

![Step 3 · DD3 Filters, mixture, versioned manifests](diagrams/step-3.png)

#### DD3 · Keep good, safe data; record what was built

**Problem:** heuristics keep spam, toxic text and PII; weights are hard-coded; a path doesn't say what code or inputs made it

**Changed:** score columns; a recipe; immutable manifests in S3

- Classifiers write scores, not deletions: quality and toxicity (fastText on the CPU fleet). Recipe thresholds decide what's kept, so no rerun to change one
- PII (emails, phones, IPs, keys) → placeholders in the DD1 per-file pass; blocklisted URLs and known-bad hashes dropped; eval-set 13-gram overlaps removed
- Recipe = thresholds, weights (e.g. web incl. math 75%, code 20%, books 5%), tokenizer, seed. Mix job: weight × total tokens per source (web repeats \~2.8 epochs (\~4T unique tokens), code and books \~4× (\~1T unique)); hash(seed, doc_id, copy_index) picks the shard and sort order, so repeated copies spread out (Spark order isn't fixed), tokenize, pack 4,096-token sequences
- Manifest = immutable JSON in S3 (recipe, input + code versions, shards with counts, sha256); id = content hash. The run config pins manifest ids
- Takedown: the page's URL and text hash → deny list (a doc_id changes with every snapshot), dropped from every later version; the doc index (doc_id → shard per manifest, a Parquet output of the mix job) + run configs show which runs saw it

**Size:** 15T tokens × 4 B ≈ 60 TB per mix (60k 1-GB shards); fastText: 10B docs ÷ \~1k/s per core ≈ 3k core-h

**When things fail:** classifier bug → new version, re-score, new manifest; old runs keep theirs; lifecycle never deletes referenced prefixes

**Trade-off:** I chose materializing each mix as pre-shuffled shards because the loader stays trivial and one manifest defines a run. Seeded on-the-fly mixing from per-source shards saves \~60 TB per version, better when trying many mixes; I'd switch if mix experiments became weekly, and add a catalog DB only if lineage queries became routine.

**In the interview:** "Classifiers write scores, not deletions: quality and toxicity from fastText become columns, and the recipe's thresholds decide what's kept, so changing a threshold needs no rerun. The recipe holds thresholds, weights like 75% web, 20% code and 5% books, the tokenizer and a seed. The mix job repeats each source to hit its weight, hashes seed, doc id and copy index to pick shard and order so repeats spread out, then tokenizes and packs 4,096-token sequences. Its manifest is immutable JSON in S3 whose id is its content hash, and the run config pins it. PII becomes placeholders in the per-file pass, and each mix writes a doc id to shard index, so with the run's pinned manifest I can show which runs saw a document. A classifier bug or takedown means a new manifest; old runs keep theirs. I chose materialized shards over on-the-fly mixing because the loader stays trivial; I'd switch if mix experiments became weekly. Here I'd do the math: 15T tokens at 4 bytes is 60 TB per mix, which is the price of that choice."

### Step 4 · DD4 Deterministic, resumable dataloader

![Step 4 · DD4 Deterministic, resumable dataloader](diagrams/step-4.png)

#### DD4 · Resume exactly: nothing repeated or skipped

**Problem:** across 4,096 GPUs a node fails every few hours; resume must continue at the exact sample, even on fewer nodes

**Changed:** a stateless loader: sample index → shard + offset; its state is one integer saved in the model checkpoint

- Every sequence is 4,096 tokens (16 KB) and shards are pre-shuffled, so the manifest defines one global order: sample g → shard (prefix sum of counts) + byte offset
- Step s uses samples [s·B, (s+1)·B); data-parallel rank r reads its B/D slice; tensor- and pipeline-parallel peers share their rank's slice
- State = run-level consumed_samples, saved with the model checkpoint; resume recomputes each rank's slice. B stays fixed when D changes (D must divide B; grad accumulation fills in), so the order holds
- Each node prefetches \~50 steps ahead with S3 range GETs into RAM. Each 16 KB sequence has a CRC32 in the shard's footer (fetched once per shard); every read is checked. Per-node whole-shard sha256 would mean 512 nodes each pulling every shard: \~7 GB/s to use 13 MB/s
- Phases: the run config maps sample ranges to manifests (e.g. annealing mix for the last 10%)

**Size:** 16.8M tokens × 4 B ≈ 67 MB per step; at \~5 s/step ≈ 13 MB/s for the whole job, \~130 KB per node per step

**When things fail:** a node dies → restart from the last checkpoint at its consumed_samples; S3 error → retry, never skip; CRC mismatch or short read → re-fetch, then stop loudly

**Trade-off:** I chose fixed-length pre-shuffled shards with one integer of state because resume is arithmetic and works on any number of ranks. Stateful streaming loaders (shuffle buffers, per-worker cursors) suit on-the-fly mixing of variable-length docs; I'd switch if we moved to on-the-fly mixing.

**In the interview:** "Every sequence is exactly 4,096 tokens and the shards are pre-shuffled, so the manifest defines one global order: sample g maps to a shard, plus a byte offset. Step s reads the B samples starting at s times B, and each data-parallel rank reads its slice. The only state is consumed samples, one integer saved inside each model checkpoint. If we restart on fewer nodes, the global batch stays fixed and gradient accumulation fills in, so the order holds. Each node prefetches about 50 steps and checks every sequence against a CRC in the shard footer; an S3 error is retried, never skipped, and a CRC mismatch re-fetches, then stops loudly. I chose this over stateful streaming loaders because resume works on any number of ranks; I'd switch only for on-the-fly mixing. Here I'd do the math: a step is 16.8M tokens at 4 bytes, about 67 MB, and every 5 seconds that's 13 MB a second for the whole job, so the trainer never waits."
