# Fine-tuning + LoRA Serving · system design, step by step

**Company tags:** `OpenAI` `Two Sigma`

Whiteboard (Claude artifact): https://claude.ai/artifact/5LjDVR8Qafs8AujFxvwoA4 · PDF: [ai-lora-serving.pdf](ai-lora-serving.pdf)

> Part 2 · Design: tenants train LoRA adapters on a shared, preemptible GPU pool; thousands of adapters are served from shared base-model replicas, batched together, with adapter-aware routing and tiered adapter caches

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. Tenants upload a training dataset (JSONL chat examples) and start a fine-tuning job: base model, LoRA rank, epochs; they see status, progress and training loss
2. When a job finishes, its LoRA adapter can be deployed and called through the normal inference API, by model name (ft:<base>:<tenant>:<id>)
3. Many tenants each own many adapters: thousands are deployed per base model, most rarely called

Below the line: full-parameter fine-tuning, RLHF / DPO, managed evaluation suites, data labeling, merging adapters

### Non-functional requirements

- **Isolated:** a tenant's data and adapters are never visible to, or used for, another tenant
- **Fast to serve:** calling an adapter costs about the same as the base model (latency within \~10–20%); a cold adapter's first token in < \~2 s
- **Cheap:** idle adapters cost storage, not GPUs; training GPUs stay busy
- **Training turnaround:** a job starts within minutes and finishes in under an hour for typical datasets
- **Scale (assumed):** mostly 8B base models (1 GPU per replica) plus some 70B (8 GPUs); \~100k adapters stored, \~5k called in any hour; \~5k inference req/s at peak; \~2k training jobs/day, \~10M tokens × 3 epochs each

### API

**Core**

- POST /files {purpose: fine-tune} → file_id (upload via presigned URL)
- POST /fine_tuning/jobs {base_model, training_file, validation_file?, hyperparameters {rank, epochs, learning_rate}} → job_id; GET /fine_tuning/jobs/{id} → status, progress, loss, cost; POST …/cancel
- POST /deployments {model: ft:…} → ready when callable (DD2); DELETE to undeploy
- POST /v1/chat/completions {model: "ft:llama-8b:acme:abc123", messages} (the normal inference API)

**Below the line**

- POST /fine_tuning/jobs/{id}/evaluate, GET /models (list)

Auth: tenant API keys; every model id is checked against its owner on every call

### Entities

**Core**

- **dataset**: file_id, tenant_id, S3 key (encrypted), rows, tokens, validation report
- **job**: job_id, tenant_id, base_model, hyperparameters, status (validating / queued / running / succeeded / failed / cancelled), progress, latest checkpoint
- **adapter**: adapter_id (= model id), tenant_id, base_model + exact base version (an adapter only fits the weights it was trained on), rank, S3 key, size (\~50–80 MB for an 8B base at rank 16; all linear layers ≈ 80 MB; \~300 MB for 70B), deployed?

**Used by the deep dives**

- **adapter pages** (DD1): pages of the replica's GPU memory pool holding one adapter, shared with the KV cache
- **placement** (DD2): adapter_id → its 2 replicas on the hash ring (computed, not stored)
- **checkpoint** (DD3): adapter weights + optimizer state (fp32 Adam moments) at step n, in S3
- **tenant key** (DD4): the KMS key that encrypts that tenant's datasets and adapters

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · train:** the Fine-tune API stores the dataset in S3 and a job row in the Job DB, then launches one GPU node per job (Kubernetes); the trainer loads the base model, trains a LoRA adapter (base weights frozen, only small low-rank matrices learned) and writes it to the Adapter store (S3)

**Core 2 + 3 · serve:** deploying an adapter starts its own inference deployment (base model + that adapter merged); the Inference gateway maps the model name to it

**Why start here:** the shortest path that meets the core requirements; make it clear first, then fix problems one at a time

**Problems:**

1. One deployment per adapter: 100k adapters × ≥ 1 GPU is impossible, and most of them sit idle
2. Routing a call to an adapter nobody has loaded means a cold start of minutes (load the base model, merge the adapter)
3. Each job waits for a whole node and reloads the base model; small jobs leave GPUs idle, and a crashed node loses the job
4. Bad data fails jobs late (after GPU time is spent), and nothing ensures one tenant's adapter or data can't reach another

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Many adapters on one base model

![Step 1 · DD1 Many adapters on one base model](diagrams/step-1.png)

#### DD1 · ~100 adapters per GPU, one base copy

**Problem:** one GPU deployment per adapter can't scale to 100k adapters, most of them idle

**Changed:** each replica holds one base model copy plus many adapters and batches requests for different adapters together (multi-LoRA: S-LoRA, vLLM)

- A LoRA adapter adds two small matrices (A: d×r, B: r×d) to some layers; output = base output + x·A·B. Adapters are never merged into the base, so one base copy serves them all
- In a batch the shared base matmuls run together; an SGMV / BGMV kernel applies each request's own A·B in one launch. Overhead \~10–20% vs the base model alone
- GPU memory: an 8B base takes \~16 GB of 80 GB; the rest is one paged pool shared by KV cache and adapters; \~5 GB holds \~60–100 rank-16 adapters (\~50–80 MB each)
- Prefix cache key = (base, adapter_id, tenant, tokens): another adapter changes K/V, and tenants never share entries or timing
- Size: \~5k req/s peak; an 8B replica on one H100 serves \~10 req/s → \~450 GPUs; \~10% of traffic on 70B (8-GPU replicas) ≈ \~400 GPUs → \~1k GPUs with headroom

**When things fail:** a replica dies → its adapters are reloaded elsewhere on demand (DD2); nothing is lost, adapters live in S3

**Trade-off:** I chose multi-LoRA batching (built into vLLM) because 100k adapters then cost storage, not GPUs, for \~10–20% overhead. A merged deployment per adapter is better when one adapter has steady traffic filling whole replicas and needs base-model latency; I'd do that for adapters above \~1 replica of sustained load.

**In the interview:** "One base copy per replica serves \~100 adapters batched together with a multi-LoRA kernel, as in vLLM: \~10–20% overhead instead of a GPU per adapter. Prefix cache keys include adapter and tenant."

### Step 2 · DD2 Routing and cold adapters

![Step 2 · DD2 Routing and cold adapters](diagrams/step-2.png)

#### DD2 · The adapter is already there

**Problem:** with 100k adapters and \~500 replicas, a request must land where its adapter is loaded, and a cold adapter must load in about a second

**Changed:** an adapter-aware Router; two cache tiers on each replica (GPU slots, host RAM), with S3 behind

- Placement: consistent hashing maps each adapter to 2 replicas of its base; the Router picks the less-loaded one, spilling to any replica only when both are saturated
- Tiers: \~100 adapters in GPU slots, \~1k in host RAM (\~50–80 GB), LRU at each; a miss loads S3 → RAM (\~0.5–1 s for 50–80 MB) → GPU (\~10 ms over PCIe). Only the request that needs it waits; the batch keeps running
- Deploy = warm-up: POST /deployments loads the adapter into its 2 replicas' RAM and marks it ready
- Fairness: per-tenant rate limits at the Router and a per-tenant share in each replica's batcher
- Size: working set ≈ \~4.5k 8B adapters called per hour × 2 replicas ÷ \~450 ≈ \~20 per replica, well inside \~100 GPU slots, so most calls are warm; deploys add \~85/hour (2k jobs/day) × 2 ÷ 450 ≈ 0.4 warm-ups per replica per hour

**When things fail:** a replica dies → its adapters' other replica keeps serving them warm; the ring's next live replica becomes their new second one and loads each from S3 on first use (\~1 s); the Router retries a request that had not started streaming

**Trade-off:** I chose 2 hashed replicas + spill: the Router stays stateless, adapters stay warm, and spill absorbs a hot adapter. Load-aware placement that widens a hot adapter's set (or dedicated replicas) is better when a few adapters carry a large share of traffic; I'd add it if spill makes replicas thrash their GPU slots.

**In the interview:** "Each adapter hashes to two replicas; the Router picks the less-loaded one and spills anywhere only when both are full. Replicas keep \~100 adapters on GPU and \~1k in RAM, so a cold load from S3 is about a second."

### Step 3 · DD3 A shared, preemptible training pool

![Step 3 · DD3 A shared, preemptible training pool](diagrams/step-3.png)

#### DD3 · Small jobs, busy GPUs

**Problem:** whole-node jobs that reload the base model each time leave GPUs idle, and a lost node loses the job

**Changed:** one shared training pool on Kubernetes with Kueue (queueing, gang admission, fair share, preemption); jobs checkpoint

- Queueing: Kueue admits jobs by priority and per-tenant fair share, each as a whole gang (1 GPU for 8B, 8 for 70B) or not at all; without Kueue, a priority + fair-share query on the Job DB picks the next job
- Packing: small jobs share a node, each on its own GPU(s); base weights sit read-only on each node's local disk, so a job loads them in seconds; each job is a fresh process and its GPU is reset between tenants
- Compute: LoRA ≈ 4 × params × tokens FLOPs → 8B × 30M tokens ≈ 1e18 ≈ \~40 GPU-min at \~40% of H100 peak; 70B ≈ \~350 GPU-min. \~2k jobs/day, \~10% on 70B → \~100 GPUs busy on average; \~250 GPUs (\~30 nodes) for a \~2× peak
- Checkpoints: every \~10 min, adapter + optimizer state to S3 (\~300 MB for 8B, \~2 GB for 70B), so a node failure loses ≤ 10 min; a preemption checkpoints first

**When things fail:** a node dies → the job is rescheduled and resumes from its last checkpoint; a job that fails 3 times on its own code or data is marked failed (preemptions don't count)

**Trade-off:** I chose Kueue on our Kubernetes because it already does gang admission, quotas, fair share and preemption, so there is no scheduler to build. A custom scheduler is better at thousands of GPUs, when many base models no longer fit on every node's disk, or jobs need tight topology-aware packing; I'd build one if Kueue leaves over \~20% of GPUs idle.

**In the interview:** "Training runs on one shared Kubernetes pool with Kueue for priority, fair share, gang admission and preemption. Jobs checkpoint every \~10 minutes, so a preemption or a lost node costs minutes, not the job."

### Step 4 · DD4 Data checks and tenant isolation

![Step 4 · DD4 Data checks and tenant isolation](diagrams/step-4.png)

#### DD4 · Good data in, nothing leaks out

**Problem:** bad data wastes GPU hours and fails late, and nothing yet stops one tenant's data or adapter reaching another

**Changed:** an async validation step in the Fine-tune API before any GPU time; per-tenant encryption and ownership checks on every path

- Validation (a background task in the Fine-tune API): on upload, schema and role checks, duplicates, a PII and safety scan; on job creation, token counts against the base model's context and a cost and time estimate. Failures return row-level errors and are recorded on the job; nothing is queued unchecked
- Encryption: each tenant's datasets, checkpoints and adapters use that tenant's KMS key; replicas get short-lived data keys through per-tenant grants. Deleting an adapter purges it from S3, GPU and RAM. Deleting a tenant: mark its models deleted (Router cache dropped), evict them and its cached data keys from every replica; once live replicas ack (a late one is restarted, wiping memory), destroy its key (crypto-shredding)
- Ownership: model id → tenant in the Job DB, cached in the Router; the Router checks the caller owns the model, and the replica checks the adapter's tenant tag again
- Training sandboxes: own container, no internet, only its dataset and its tenant's S3 prefix

**When things fail:** a validation task crashes → the job stays in validating and the task is retried (idempotent by file_id); no job skips the checks

**Trade-off:** I chose validation as an async step in the Fine-tune API: at \~2k jobs/day the checks are cheap CPU work with the same data access. A separate validator service is better when scans get heavy (large files, GPU safety classifiers) and need their own scaling; I'd split it out if validation starts slowing the API.

**In the interview:** "Validation runs as an async step in the Fine-tune API before a job is queued, so bad data fails in minutes with row errors, not after GPU hours. Isolation is per-tenant KMS keys plus owner checks at Router and replica."
