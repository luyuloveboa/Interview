# Fine-tuning + LoRA Serving · system design, step by step

Whiteboard (Claude artifact): https://claude.ai/artifact/Mwj6J7xMEEopiCX1pxc9AF · PDF: [ai-lora-serving.pdf](ai-lora-serving.pdf)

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
- **adapter**: adapter_id (= model id), tenant_id, base_model + exact base version (an adapter only fits the weights it was trained on), rank, S3 key, size (\~50 MB for an 8B base at rank 16, \~300 MB for 70B), deployed?

**Used by the deep dives**

- **adapter pages** (DD1): pages of the replica's GPU memory pool holding one adapter, shared with the KV cache
- **placement** (DD2): adapter_id → the replicas expected to have it loaded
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

**Changed:** each inference replica holds one copy of the base model plus many adapters, and batches requests for different adapters together (multi-LoRA serving: S-LoRA, Punica, vLLM)

- A LoRA adapter adds two small matrices (A: d×r, B: r×d) to some layers; its output is the base output + x·A·B. Adapters are never merged into the base weights, so one base copy serves them all
- In a batch, every request runs the shared base matmuls together; a custom kernel (SGMV / BGMV) then applies each request's own A·B in one launch, gathering per-request adapter weights. Overhead \~10–20% vs the base model alone, against one deployment per adapter (≥ 100k GPUs)
- GPU memory: an 8B base takes \~16 GB on an 80 GB GPU; the rest is one paged pool shared by KV cache and adapters (S-LoRA's unified paging), so adapters of any rank take as many pages as they need; \~5 GB of it holds \~100 rank-16 adapters (\~50 MB each)
- Prefix caching is keyed by (base, adapter_id, tokens): an adapter changes the K/V values, so the same prompt under another adapter must never hit, and plain base-model requests key it by tenant too, so tenants never share cache entries or timing
- Continuous batching runs as for the base model; the scheduler limits how many distinct adapters one batch carries (\~32), since each adds a small gather cost
- Size: \~5k req/s at peak; an 8B replica on one H100 decodes \~5k tokens/s, \~10 req/s at \~500 output tokens → \~450 GPUs at peak for 8B adapters; assuming \~10% of traffic is 70B (8-GPU replicas, \~5k tokens/s each), \~250k tokens/s needs \~50 replicas (\~400 GPUs), so \~850 GPUs, \~1k with headroom, sized per base-model pool

**Why not merge adapters into the weights:** a merged model is a full copy per adapter, which is exactly the cost we are removing

**When things fail:** a replica dies → its adapters are reloaded elsewhere on demand (DD2); nothing is lost, adapters live in S3

### Step 2 · DD2 Routing and cold adapters

![Step 2 · DD2 Routing and cold adapters](diagrams/step-2.png)

#### DD2 · The adapter is already there

**Problem:** with 100k adapters and \~500 replicas, a request must land where its adapter is already loaded, and a cold adapter must load in about a second

**Changed:** an adapter-aware Router; three cache tiers on every replica (GPU slots, CPU RAM, local NVMe), backed by S3

- Placement: each adapter maps by consistent hashing to a small set of replicas of its base model (2 by default). The Router sends a request to the least-loaded replica in that set, so an adapter's traffic concentrates where it is warm
- Hot adapters: the Router measures each adapter's request rate and widens its set (more replicas) as load grows, narrowing again when it drops; a tenant with one very busy adapter can ask for a dedicated replica set
- Tiers on a replica: \~100 adapters in GPU slots, \~1k in CPU RAM (\~50 GB), \~10k on local NVMe; a miss loads S3 → NVMe (\~0.3 s for 50 MB) → CPU → GPU (\~10 ms over PCIe). Eviction is LRU at each tier; a request waits only for its own adapter, the rest of the batch keeps running
- Deploy = warm-up: POST /deployments loads the adapter into its replicas' CPU tier (that call isn't drawn) and marks the deployment ready; first calls then pay only the CPU → GPU copy
- Fairness: per-tenant rate limits at the Router and a per-tenant share in each replica's batcher, so one tenant's hot adapter can't crowd others out of shared batches
- Size: in the 8B pool, \~4.5k adapters called per hour, each on \~2 of \~450 replicas ≈ \~20 distinct adapters per replica per hour, well inside \~100 GPU-resident, so most calls are warm

**Why consistent hashing, not "any replica":** random spreading would make every replica load every adapter and thrash its slots

**When things fail:** a replica in an adapter's set dies → the ring moves its share to the next replica, which loads from NVMe or S3 (\~1 s once); the Router retries a request that had not started streaming

### Step 3 · DD3 A shared, preemptible training pool

![Step 3 · DD3 A shared, preemptible training pool](diagrams/step-3.png)

#### DD3 · Small jobs, busy GPUs

**Problem:** whole-node jobs that reload the base model each time leave GPUs idle, and a lost node loses the job

**Added:** a Training scheduler over one shared GPU pool: queue, gang placement, packing, preemption with checkpoints

- Jobs queue with a priority and a per-tenant fair share. Each job asks for a gang (1 GPU for an 8B LoRA, 8 for a 70B); the scheduler places the whole gang on one node or none (gang scheduling), so no job holds half its GPUs while waiting
- Packing: small jobs share a node, each on its own GPU(s). Base weights sit on each node's NVMe and in the host page cache as a read-only file, so a job loads them in seconds, not minutes; each job is a fresh process and its GPU is reset between tenants. The scheduler prefers nodes that already hold the job's base, keeps some whole nodes free for 8-GPU gangs, preempts small jobs to free a node when a gang has waited too long, and ages waiting jobs so none starve
- Compute: a LoRA pass costs \~4 × parameters × tokens FLOPs (no weight gradients for the base) → 8B × 30M tokens (10M × 3 epochs) ≈ 1e18 FLOPs ≈ \~40 GPU-min at \~40% of an H100's peak; a 70B job ≈ \~350 GPU-min. With \~10% of \~2k jobs/day on 70B: \~70k + \~70k GPU-min ≈ \~100 GPUs busy on average; sized for a \~2× daytime peak, the pool runs \~250 GPUs (\~30 nodes), and off-peak spare goes to low-priority jobs
- Checkpoints: every \~10 min a job writes its adapter weights + optimizer state to S3 (\~300 MB for 8B, \~2 GB for 70B), so a job survives a node failure losing ≤ 10 min; a planned preemption (a higher-priority job, a node drained for maintenance) signals the job to checkpoint first and loses almost nothing
- Progress and loss are streamed from the trainer to the Job DB every \~30 s, which is what GET /jobs shows

**Why preemptible:** it lets the pool run near full while urgent jobs still start fast; cheap checkpoints make preemption cost minutes, not the job

**When things fail:** a node dies → its jobs return to the queue and resume from their last checkpoint; a job whose own code or data fails 3 times is marked failed with its error (preemptions and node failures don't count)

### Step 4 · DD4 Data checks and tenant isolation

![Step 4 · DD4 Data checks and tenant isolation](diagrams/step-4.png)

#### DD4 · Good data in, nothing leaks out

**Problem:** bad data wastes GPU hours and fails late, and nothing yet stops one tenant's data or adapter reaching another

**Added:** a Data validator before any GPU time; per-tenant encryption and ownership checks on every path

- Validation, in two parts. On upload: schema and role checks, duplicates, and a PII and safety scan (reduces what disallowed content training can teach). On job creation, once the base model and hyperparameters are known: token counts against that model's context and a cost and time estimate the tenant sees before the job is queued. A failing dataset is rejected with row-level errors, with no GPU spent; the result is recorded on the job in the Job DB
- Encryption: each tenant's datasets, checkpoints and adapters are encrypted with that tenant's KMS key; replicas get short-lived data keys through per-tenant grants, and their NVMe cache stays encrypted. Deleting an adapter deletes its object and broadcasts a purge of every cached copy (GPU, CPU, NVMe, placement); deleting a tenant also destroys its key (crypto-shredding)
- Ownership on serving: model ids are tied to a tenant in the Job DB, cached in the Router's memory and invalidated on undeploy; the Router checks the caller's tenant owns the model before routing, and the replica checks again that the adapter it loads carries the same tenant tag, so a routing bug can't serve one tenant's adapter to another
- Training sandboxes: each job runs in its own container with no internet access: it reads only its own dataset and writes only to its tenant's S3 prefixes, plus a write-only metrics sidecar; packed jobs on one node get separate GPUs and processes
- Quality: a validation split (given, or \~5% held out) reports loss during training, so overfitting shows up before the tenant deploys

**Why validate before queueing:** most failed fine-tunes are data problems; catching them in seconds saves GPU hours and support tickets

**When things fail:** the validator is down → uploads still land in S3 but jobs stay in validating until it is back; no job skips the checks
