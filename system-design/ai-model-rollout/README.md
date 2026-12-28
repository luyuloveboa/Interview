# Model Rollout Platform · system design, step by step

**Company tags:** `Anthropic` `Google` `Atlassian`

Whiteboard (Claude artifact): https://claude.ai/artifact/Q41U8rLELSE8aYqqY1ZSRk · PDF: [ai-model-rollout.pdf](ai-model-rollout.pdf)

> Part 2 · Design: weights fanned out over peers, in-place swaps, sticky per-version routing, automatic canary rollback

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; no interviewer list was given):

1. Register a new model version: weights (\~100 GB to \~1 TB), serving config, offline eval report
2. Roll it out: get the weights onto thousands of GPU nodes in several regions, bring replicas up, shift traffic in steps (1% → 5% → 25% → 50% → 100%)
3. Watch online metrics and eval / safety signals; pause or roll back automatically
4. Old and new versions serve side by side during the shift; operators can pause, resume, roll back

Below the line: training, writing eval suites, autoscaling outside rollouts, LoRA adapters

### Non-functional requirements

- **Fast:** weights on every node of a region in < \~15 min; a step is gated by analysis, not by copying
- **No capacity dip:** ready replicas (both versions) never fall below forecast demand; the shift itself drops no in-flight request; at worst a follow-up turn gets a retryable error if its version's pool is saturated (DD3)
- **Safe:** the first step exposes ≤ 1% of traffic; a bad version gets no new traffic within \~1 min of detection (past 50%, traffic moves back as old replicas return, \~3 min per batch)
- **Integrity:** a node never serves a partial or corrupt shard (checksums)
- **Consistent:** a conversation stays on one version while the split moves
- **Scale (assumed):** largest model \~1 TB (\~1T params, FP8) = one replica per 8-GPU node; 2,000 nodes in 4 regions (\~500 each); \~20k requests/s at peak (\~5k/s per region), \~0.1% base error rate; 100 Gb/s NIC (\~10 GB/s) and \~30 TB NVMe (\~20 GB/s) per node; a new version every week or two

### API

**Core**

- POST /models/{model}/versions {weights_uri, serving_config, eval_report_id} → version_id
- POST /rollouts {model, version_id, steps [1, 5, 25, 50, 100], region order, gates} → rollout_id
- POST /rollouts/{id}:pause · :resume · :rollback; GET /rollouts/{id} → step, per-region status, verdicts
- Inference is unchanged: POST /v1/chat {model, conversation_id?, …}; model = "name@version" pins a version (evals, customers who need it)

**Below the line**

- GET /models/{model}/versions (history) · audit log

Auth: internal SSO; starting a rollout needs a second approver

### Entities

**Core** (Rollout DB = Postgres inside the controller)

- **model_version**: version_id PK, model, weights_uri, manifest (shards: path, size, sha256), serving_config (engine image, TP degree, max context), eval_report_id, status (registered / staged / serving / retired), retire_at (announced; pinned callers lose the version then)
- **rollout**: rollout_id PK, model, from_version, to_version, plan (steps, region order, gates), current step, state (running / paused / rolled_back / done), lease_until, lease_epoch
- **traffic_split**: (model, region) → {version: weight in basis points}, config_version (read by routers)
- **replica**: node_id PK, region, model, version, state (pulling / loading / warming / ready / draining / bad), staged_version (the next version, fully verified on NVMe, DD1)

The DD1 fan-out plan is computed per rollout and region, and each DD4 canary verdict is a log record, so neither is a core table.

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · register:** an engineer (or CI) registers a version in the Rollout controller: weights path in S3, serving config, eval report; stored in its Postgres

**Core 2 · roll out:** the controller starts replicas of the new version on spare nodes; each downloads the full weights from S3, loads them and joins the router's pool

**Core 3 · shift:** when all are up, the controller flips the router from old to new; old replicas are stopped

**Core 4 · watch:** engineers watch dashboards and roll back by hand

**Why start here:** the shortest path that covers all four; make it clear first, then fix problems one at a time

**Problems:**

1. 2,000 nodes × 1 TB = 2 PB from one bucket: hours, and a corrupt download goes unnoticed
2. Starting a full second fleet needs 2× GPUs we don't have; cold replicas are slow
3. A flip moves 100% at once and moves live conversations between versions
4. A human watching dashboards is slow and misses quiet regressions (safety, quality)

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Fast weight distribution: regional copy + peer tree

![Step 1 · DD1 Fast weight distribution: regional copy + peer tree](diagrams/step-1.png)

#### DD1 · 1 TB onto 2,000 nodes in minutes

**Problem:** 2 PB per rollout; one bucket would take hours and cost cross-region egress; every byte must be verified

**Changed:** Weights store gets a copy per region; node agents fetch shards from peers

- At registration the weights are split into \~2 GB shards (1 TB ≈ 500) with a sha256 manifest and copied once to a bucket in each region, before any rollout
- Per region the controller writes a fan-out plan: \~32 seed nodes read the regional bucket with parallel range GETs; every other node gets a parent (binary trees under the seeds)
- A node's agent pulls shard by shard from its parent's NVMe over HTTP, starting as soon as the parent has a shard, so the tree is pipelined
- Each shard is checked against the manifest before it counts; the agent sets the replica's staged_version only when all shards verify, and a node loads a new version only once it is its staged_version (a rollback reloads the old version, already verified and still on NVMe)
- Pulls run while the node still serves the old version; peer upload is capped at \~8 GB/s per node so serving traffic keeps priority; NVMe keeps both versions, so rollback needs no download

**Size:** a regional bucket serves \~160 GB/s. Per region 500 TB, only \~32 TB from the bucket (\~5 GB/s per seed); a parent's \~8 GB/s upload gives each of its 2 children \~4 GB/s, so 1 TB ≈ 250 s at \~4 GB/s, plus \~4 tree levels × \~0.5 s per shard of pipeline latency ≈ \~4.2 min total; all 500 nodes straight from the bucket ≈ 500 TB / 160 GB/s ≈ 52 min

**When things fail:** parent dead or slow → the child takes the remaining shards from the bucket; checksum mismatch → refetch from the bucket; regional bucket down → another region's copy

**Trade-off:** I chose a regional copy plus a pipelined peer tree because it reuses node NICs and NVMe, adds no service, and cuts bucket reads \~16×. A regional cache cluster or P2P system (e.g. Dragonfly) is better when many versions churn daily; I'd switch if peer serving hurt inference latency.

**In the interview:** "At registration I split the weights into about 2 GB shards with a sha256 manifest and copy them once to a bucket in each region. Per region, about 32 seed nodes read the bucket, and every other node streams shards from a parent's NVMe in a binary tree, pipelined. A shard counts only after its checksum matches, and only fully staged versions load. Pulls run while the node still serves, and NVMe keeps both versions, so rollback needs no download. If a parent dies, the child takes the remaining shards from the bucket. I chose this over a P2P system like Dragonfly because it adds no service; I'd switch if versions churned daily. Here I'd do the math: all 500 nodes straight from the bucket is 500 TB at 160 GB a second, about 52 minutes; with the tree, a parent's 8 GB a second upload feeds two children at about 4 each, so 1 TB takes about 4 minutes."

### Step 2 · DD2 Capacity during a rollout: in-place swaps, warmup

![Step 2 · DD2 Capacity during a rollout: in-place swaps, warmup](diagrams/step-2.png)

#### DD2 · Bring replicas up without losing capacity

**Problem:** a second 2,000-node fleet doesn't exist; a cold 1 TB replica takes minutes before it serves well

**Changed:** the controller swaps replicas in place, in batches, under a capacity floor; replicas warm up before they're ready

- Capacity floor: floor_replicas = ceil(forecast req/s next hour ÷ per-replica req/s × 1.05); a batch drains only if ready replicas (both versions) − batch size ≥ floor_replicas; otherwise wait. Big steps (25% → 100%) run off-peak, when demand is \~60% of peak
- The 1% canary fits in the headroom above the floor, so its nodes can drain at once, without waiting for off-peak
- Swap: the router stops sending a replica new requests; in-flight streams finish (cap 5 min; longer ones resume on another replica of the same version from prompt + tokens sent); the engine restarts with the new version from local NVMe
- Warmup: load (\~1 TB at \~20 GB/s ≈ 50 s), CUDA graphs from a compile cache (\~1 min), \~200 replayed prompts; ready only when golden prompts give the expected greedy outputs
- New replicas get a ramped share over \~2 min (their prefix cache is empty)

**Size:** assume the fleet is sized at \~1.15× forecast peak, so per region 500 − 500 ÷ 1.15 × 1.05 ≈ 43 nodes sit above the floor: the 1% canary (5 nodes) and the 5% step (25 nodes) fit even at peak. A batch takes \~5–8 min (drain ≤ 5 + load \~1 + warmup \~2); off-peak, \~30% of a region can swap at once, so 50% → 100% ≈ 2 batches ≈ \~16 min, including the wait for sticky old-version conversations to move (DD3)

**When things fail:** a replica fails readiness → retried once on another node, the node is marked bad; > 5% of a batch fails → rollout paused. Rollback skips the drain: streams are cut and resume on old replicas, which load from NVMe (\~3 min per batch)

**Trade-off:** I chose in-place batches under a capacity floor because GPUs are the scarcest resource and weights are already on NVMe, so a swap is minutes. Blue/green with a full surge is better for small models or idle capacity and gives instant rollback; I'd use it when the model fits in spare nodes.

**In the interview:** "We can't double 2,000 GPU nodes, so I swap replicas in place, in batches, under a capacity floor: forecast demand over per-replica throughput, plus 5 percent. A batch drains only if ready replicas minus the batch stay above the floor; big steps run off-peak, and the 1 percent canary fits in the headroom, so it never waits. A swap stops new requests, lets streams finish for up to 5 minutes, then restarts the engine from local NVMe. A replica is ready only after warmup and golden prompts give the expected outputs. If a replica fails readiness it's retried on another node; over 5 percent failing pauses the rollout. I chose this over blue-green because GPUs are scarce; for small models with spare nodes, blue-green gives instant rollback. Here I'd do the math: a batch is 5 to 8 minutes: drain, 50 seconds to load 1 TB at 20 GB a second, then warmup; at 30 percent a batch, 50 to 100 percent is two batches, about 16 minutes."

### Step 3 · DD3 Traffic shifting: sticky per-version routing

![Step 3 · DD3 Traffic shifting: sticky per-version routing](diagrams/step-3.png)

#### DD3 · Shift traffic, keep conversations sticky

**Problem:** move traffic in small steps, keep each conversation on one version, follow capacity

**Changed:** the router keeps a pool per version and picks one per request from the controller's split

- The controller pushes traffic_split per (model, region), in basis points, to routers (which also poll every \~5 s); higher config_version wins
- New conversation: bucket = hash(conversation_id) mod 10,000; new version if bucket < weight. Raising the weight only moves buckets from old to new; no conversation_id → hash the request id
- The router returns the version in a header; the chat backend stores it and sends it as a hint on later turns, so a conversation stays put
- Hints expire after \~30 min idle
- The split tracks capacity: the weight ≤ the new version's share of ready replicas, and a batch drains only if the old pool still fits its sticky conversations
- The last drain: after the last gate passes and the new replicas alone reach floor_replicas (DD2), the weight goes to 100% even though old replicas remain. From then on routers ignore old-version hints, so each old conversation moves on its next turn (one prefix-cache miss), and the remaining old replicas drain without the sticky check, except a small pool sized to the old version's pinned traffic (at least one replica, where streams past the 5 min cap can finish), kept until those callers move, or until the pinned version's announced retirement date at the latest
- Inside a pool the pick is unchanged; "name@version" pins bypass the split

**Size:** \~20k requests/s over \~100 routers; one hash per request

**When things fail:** controller unreachable → routers keep the last split (never default to the new version); rollback → routers ignore hints for the rolled-back version (next turn goes to old, one prefix-cache miss); follow-up turns never spill across versions: if their pool is saturated they queue ≤ 5 s there, then fail with a retryable error; new conversations shed only toward the old version, never into the canary

**Trade-off:** I chose hashing plus a version hint kept by the chat backend because routers stay stateless and every router makes the same choice. A session table (Redis) is better when clients can't carry the hint; I'd add one if many callers sent no conversation id.

**In the interview:** "The controller pushes a split per model and region, in basis points. For a new conversation the router hashes the conversation id into 10,000 buckets and picks the new version if the bucket is below the weight, so raising the weight only moves buckets from old to new. The router returns the version in a header; the chat backend stores it and sends it back as a hint, so later turns stay on one version. Once the new replicas alone cover the capacity floor, the weight goes to 100% and old conversations move on their next turn, so the last drain can't stall; pinned callers keep a small old pool. If the controller is unreachable, routers keep the last split and never default to the new version; on rollback they ignore hints for the bad version. I chose hashing plus a hint because routers stay stateless; I'd add a Redis session table if many callers sent no conversation id. Here I'd do the math: 20k requests a second over about 100 routers is about 200 each, and the cost is one hash per request, so routing adds nothing."

### Step 4 · DD4 Automated canary analysis and rollback

![Step 4 · DD4 Automated canary analysis and rollback](diagrams/step-4.png)

#### DD4 · Catch a bad version, roll back on its own

**Problem:** regressions show up as small shifts (errors, latency, refusals, safety flags); a human notices late or not at all

**Changed:** the controller compares canary vs control per step and acts on its own; metrics and safety signals carry a version label

- Gate before step 1: the offline eval and safety report on the version must pass
- Signals per (version, region): errors, TTFT / token p99, crashes, output length, refusals, safety flags, thumbs-down
- Control = old-version conversations started in the same region and window, matched by turn number (canary has only new conversations). The 1% step runs in one region first; min dwell and sample: ≥ 30 min, ≥ 90k requests
- Hard breach (errors > 2× control with z > 4, so a few unlucky errors early on can't trigger it; crash loop; safety flags up), checked continuously, not after the dwell → automatic rollback: weight to 0, swap back. Soft breach (latency, length drift, user signals) → pause and page the owner

**Size:** 1% of one region's \~5k/s = 50/s → 90k requests in 30 min; at 0.1% that's \~90 errors, so a doubling (\~180) is z ≈ 9 vs the control rate (Poisson test). The continuous check needs z > 4: a doubling of E expected errors gives z ≈ √E, so E ≥ 16, about 320 s ≈ 5 min at 0.05 errors/s; a crash loop or safety spike doesn't wait for that

**When things fail:** metrics missing → pause, never promote blind; controller crash → another takes the lease and bumps lease_epoch (state machine in Postgres); every weight change and drain first commits in a transaction that checks the epoch, so an old controller that wakes up can't raise a weight or drain a batch; past 50%, shift back as old replicas return

**Trade-off:** I chose fixed steps with canary-vs-control tests and hard thresholds because they're explainable, reuse existing metrics, and catch crashes and safety spikes within one step. A longer A/B test on quality (win rate, retention) is better for subtle changes; I'd add it as a gate if regressions slipped past canaries.

**In the interview:** "Before step one, the offline eval and safety report must pass. Then the controller compares canary against control at every step; control is old-version conversations started in the same region and window. The 1 percent step runs in one region first, with at least 30 minutes and 90k requests. A hard breach, like errors above twice control with z over 4, a crash loop or a safety spike, is checked continuously and rolls back on its own. Latency drift pauses and pages. If metrics are missing I pause and never promote blind; if the controller crashes, another takes the lease. I chose fixed steps and hard thresholds because they're explainable; for subtle quality changes I'd add a longer A/B gate. Here I'd do the math: 1 percent of 5k a second is 50 a second, 90k requests in 30 minutes; at 0.1 percent that's about 90 errors, so a doubling to 180 is about z of 9, and z over 4 needs 16 expected errors, about 5 minutes."
