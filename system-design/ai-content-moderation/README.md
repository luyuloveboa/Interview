# Content Moderation Pipeline · system design, step by step

Whiteboard (Claude artifact): https://claude.ai/artifact/1cVTj5VY28WTq87mrAPwNE · PDF: [ai-content-moderation.pdf](ai-content-moderation.pdf)

> Part 2 · Design: cheap hash and rule checks block known-bad content before it posts; an async classifier ensemble scores everything else; a decision engine auto-acts on confident cases and sends the rest to human review ordered by expected harm; every decision is logged and appealable

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. Every new post, comment, image and video is checked against the content policies (hate, harassment, nudity, violence, spam, child safety, terrorism) before or shortly after it is published
2. Clear violations are acted on automatically (remove, limit reach, age-gate, warning screen); unclear ones go to human reviewers
3. Users can report content and appeal decisions on their own content
4. When a policy or model changes, recent and widely seen content can be re-checked

Below the line: account-level enforcement (bans, integrity signals), ads review, legal-request workflows, the reviewer hiring and training program

### Non-functional requirements

- **Fast where it matters:** known-illegal content (child safety, terrorism) is blocked before it is visible (< 100 ms added to posting); everything else is scored within seconds
- **Accurate:** per policy, high precision for automatic removals (wrong removals hurt users and trust) and high recall for severe harms
- **Harm-first:** human attention goes to what would hurt the most people soonest, not to what was reported first
- **Accountable:** every decision is explainable, auditable and appealable; reviewers are protected from overexposure
- **Scale (assumed):** \~1B new items/day ≈ 12k/s (\~30k/s peak), \~10% images or video; \~10M user reports/day; \~2M human reviews/day

### API

**Core (internal)**

- POST /check {item_id, author, type, text, media_urls, surface} → sync verdict: allow | block (+ policy) | hold (media still being hashed) (DD1)
- Content events (Kafka): item.created, item.edited (edits also go through /check) → async scoring; view counts arrive as aggregated counters per item, emitted when they cross thresholds
- POST /reports {item_id, reason}; POST /appeals {item_id, decision_id, text}
- GET /review/next (reviewer tool) → item, context, suggested policy; POST /review/{task_id} {decision, policy, notes}

**Below the line**

- GET /transparency (aggregate stats), POST /policies (policy authoring)

Auth: internal service credentials; reviewers by SSO with role-based access to sensitive queues

### Entities

**Core**

- **item**: item_id, author, type, text, media, surface, visibility (held / visible / limited / removed), reach so far
- **policy**: policy_id, version, severity, thresholds per region and surface
- **decision**: decision_id, item_id, policy@version, source (hash, model@version + score, reviewer), action, time

**Used by the deep dives**

- **hash bank** (DD1, DD3): perceptual hashes (PDQ for images, TMK+PDQF for video) and text fingerprints of known violating content, one bank per policy, each with its action (block, or send to review)
- **media hash index** (DD3): hashes of all posted media, to find copies already posted
- **review task** (DD2): item, suspected policy, priority (expected harm), queue (language, policy, sensitivity), assignee
- **report** (DD4): item_id, reporter, reason; deduplicated per item
- **appeal** (DD4): decision_id, author's text, second reviewer, outcome

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 + 2 · check:** the Post service calls one Classifier API synchronously on every new item; above a fixed score the item is removed

**Core 3 · reports:** user reports land in a shared queue that reviewers work through in order of arrival

**Core 4 · changes:** a new model only applies to new content

**Why start here:** the shortest path that meets the core requirements; make it clear first, then fix problems one at a time

**Problems:**

1. One synchronous model on the posting path: big models are too slow to run there, cheap ones miss nuance, and a classifier outage blocks posting
2. One score threshold either removes too much or too little, and a first-come queue spends reviewers on trivial reports while severe ones wait
3. Removed content comes straight back as copies and slight edits, and a viral post reaches millions before anyone looks
4. No record of why something was removed, no appeal path, and no way to re-check old content when a policy changes

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Two tiers: block known-bad, score the rest

![Step 1 · DD1 Two tiers: block known-bad, score the rest](diagrams/step-1.png)

#### DD1 · Fast block, thorough score

**Problem:** a single synchronous classifier is too slow for good models and too risky to sit on the posting path

**Changed:** a fast synchronous tier for what must never appear, and an asynchronous ensemble for everything else

- Sync tier (< 50 ms lookup at post time): perceptual-hash matching against hash banks of known child-safety and terrorist content (industry banks plus our own), exact and near matches, and cheap text checks (known spam URLs, blocked phrases). Images are hashed on upload; video hashing (TMK+PDQF) needs the whole file decoded, so it runs during upload and transcode and the video stays invisible until its hash is checked. A match blocks the item before it is visible
- Fail-safe: if the sync tier is down, media fails closed (held invisible until checked) and text fails open (posted, then scored async); hash matching runs on redundant replicas, so this is rare
- Async tier: every item is published as an event to Kafka and scored within seconds by an ensemble: text classifiers per policy and language, image and video models (video sampled into key frames), and a multimodal LLM for nuanced cases (sarcasm, context, coded language), which runs only on items the cheaper models find uncertain, since it costs far more per item
- Each model returns a score per policy; results go to the Decision engine (DD2)
- Size: \~30k items/s at peak through the sync tier's text checks; only \~10% are media, so \~3k hash lookups/s against \~100M image hashes (\~3 GB, fits in memory; replicated for QPS and availability, not sharded); video banks are sized separately (TMK signatures are far larger, so frame-level PDQF hashes are indexed and TMK verifies matches); the async tier runs cheap models on all \~12k/s and the LLM on a few percent, \~500/s

**Why two tiers:** the worst content must never be seen even once, and it is mostly known; everything else can afford seconds for a better decision

**When things fail:** the async tier falls behind → Kafka buffers; new items get limited distribution (followers only, not recommended) until scored

### Step 2 · DD2 Thresholds and harm-ranked human review

![Step 2 · DD2 Thresholds and harm-ranked human review](diagrams/step-2.png)

#### DD2 · Machines decide the clear cases

**Problem:** one threshold over-removes or under-removes, and reviewers spend time on whatever arrived first

**Added:** a Decision engine with per-policy thresholds, and a human review queue ordered by expected harm

- Thresholds per policy (and region, surface): above a high-precision threshold → act automatically (remove, limit reach, age-gate, warning screen); in a middle band → human review; below → no action. The upper threshold is set from a stratified labelled sample per region, language and surface (prevalence differs, so precision does too) to keep automatic removals above the policy's precision target (e.g. 95–99%); the lower edge of the review band is set from a recall target for severe policies; both are recalibrated after every model change
- Enforcement: the Decision engine publishes each action (remove, limit, age-gate, restore) to the event stream; the Post service consumes it and updates the item's visibility
- Priority: each review task's score is expected harm = P(violation) × severity × predicted reach (views per hour so far, followers, surface). A violent post going viral outranks a mild one with three views, whatever arrived first
- Routing: tasks go to reviewers by language, policy expertise and clearance (child-safety queues need specialists); each task shows context (thread, author history) and blurs graphic media until clicked
- Wellbeing: caps on graphic content per shift, rotation between queues, mandatory breaks
- Quality: a sample of decisions is double-reviewed; disagreement rates per policy and reviewer are tracked, and labels feed model retraining
- Size: \~10M reports/day are deduplicated per item and triaged by the same score, so most close without review; \~2M reviews/day at \~30 s each (video takes longer) ≈ \~17k reviewer-hours/day ≈ \~2.8k reviewers on shift each day at \~6 productive hours, \~4k people for 7-day coverage

**Why expected harm, not FIFO:** reviewer time is the scarce resource; spending it where harm is largest prevents the most damage

**When things fail:** the review backlog grows → priorities still hold (the worst items first), and low-harm tasks expire into no action with sampling for quality; severe policies (child safety, terrorism) never expire

### Step 3 · DD3 Copies and viral content

![Step 3 · DD3 Copies and viral content](diagrams/step-3.png)

#### DD3 · Catch it once, catch every copy

**Problem:** removed content returns as copies and edits, and a viral item spreads before review

**Changed:** actioned items feed the hash banks; fast-spreading items are re-scored and escalated

- Copy matching: when a human confirms a removal, the item's perceptual hash (PDQ for images, TMK+PDQF for video) and a text fingerprint (MinHash) are added to that policy's bank with a time-to-live, so model false positives never become blocks; copies of model-only removals are caught by the classifiers scoring them like any new item. Crops, filters and re-encodes still match within a distance threshold. Severe policies block on match; others send every match to review, since the same image can be reused in news or counter-speech
- Cluster action: copies already posted are found in a separate media hash index of all posted media (tens of billions of hashes, sharded Hamming search), and the decision is applied automatically only for severe policies; on other policies every match (exact or near) goes to review, since news or counter-speech often reuses the same media
- Virality: the view counter stream raises an item's re-check when its reach crosses thresholds (e.g. 10k, then 100k views): it is re-scored with larger models and its review priority rises with its predicted reach; very fast-spreading borderline items can get temporarily limited distribution while waiting for review
- New accounts and new content types start with tighter distribution limits until they build history
- Size: an image bank of \~100M PDQ hashes × 32 B ≈ 3 GB, held in memory with a nearest-neighbour index (e.g. multi-index hashing on Hamming distance); only confirmed removals feed it, so it grows slowly

**Why hashes, not re-running classifiers on copies:** a hash match is milliseconds and near-exact; once a human has decided, copies should get the same decision, not a new probabilistic one

**When things fail:** the hash index is being rebuilt → the previous version keeps serving; new hashes are applied as an overlay until the rebuild finishes

### Step 4 · DD4 Reports, appeals, audit and re-scans

![Step 4 · DD4 Reports, appeals, audit and re-scans](diagrams/step-4.png)

#### DD4 · Every decision explainable

**Problem:** decisions must be explainable and reversible, and policy or model changes must reach existing content

**Added:** reports and appeals flows, an immutable Decision log, and re-scans

- Reports and appeals ride the same event stream; the ensemble passes them through with the item's scores to the Decision engine, which turns appeals into tasks for a different reviewer
- Reports are deduplicated per item: many reports raise the item's priority (weighted by reporters' past accuracy), they don't create many tasks
- Appeals go to a different reviewer than the original decision, with the author's explanation; overturned decisions restore the item and the copies its cluster action removed, remove our hash from the bank (industry-bank hashes get a local exception instead), and become training data. A user report on an auto-actioned item of their own routes to appeal, and reporters are told the outcome
- Decision log: every action records item, policy@version, source (hash match, model@version + score, reviewer id) and time, append-only. It powers user notices ("removed for X"), appeals, audits, legal requests and transparency reports
- Re-scans: a new policy or model version runs in shadow first (scores without acting, compared with current decisions); once enabled, a batch job on dedicated batch capacity re-scores still-visible content above a reach cutoff or newer than \~7 days (cheap models first, the LLM only on uncertain items), highest reach first, then most recent; 30 days of everything would be \~30B items, about a month of the async tier
- Severe cases (child safety) are reported to the authorities as the law requires, with evidence preserved under restricted access

**Why log the model and policy versions:** "why was this removed?" must be answerable months later, after both have changed

**When things fail:** the decision log is unavailable → each action and its record are written durably first (Kafka), applied right away, and copied to the log when it recovers, so blocking is never delayed
