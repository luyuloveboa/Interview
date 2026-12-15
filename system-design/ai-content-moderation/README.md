# Content Moderation Pipeline · system design, step by step

**Company tags:** `OpenAI`

Whiteboard (Claude artifact): https://claude.ai/artifact/GhrFiKAtiTTdBxELGBLrvb · PDF: [ai-content-moderation.pdf](ai-content-moderation.pdf)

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
- Content events (Kafka): item.created, item.edited (edits also go through /check) → async scoring; view counts arrive as aggregated counters per item, emitted when they cross thresholds; reports and appeals on their own topic → Decision engine
- POST /reports {item_id, reason}; POST /appeals {item_id, decision_id, text}
- GET /review/next (reviewer tool) → item, context, suggested policy; POST /review/{task_id} {decision, policy, notes}

**Below the line**

- GET /transparency (aggregate stats), POST /policies (policy authoring)

Auth: internal service credentials; reviewers by SSO with role-based access to sensitive queues

### Entities

**Core**

- **item**: item_id, author, type, text, media (+ perceptual hashes), surface, visibility (held / visible / limited / removed), reach so far, latest scores (kept by the Decision engine)
- **policy**: policy_id, version, severity, thresholds per region and surface
- **decision**: decision_id, item_id, policy@version, source (hash, model@version + score, reviewer), action, time

**Used by the deep dives**

- **hash bank** (DD1, DD3): perceptual hashes (PDQ for images, TMK+PDQF for video) and text fingerprints of known violating content, one bank per policy, each with its action (block, or send to review)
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

- Sync tier (< 50 ms): perceptual-hash matching against banks of known child-safety and terrorist content (industry banks plus our own) and cheap text checks (spam URLs, blocked phrases); a match blocks the item before it is visible
- Video: hashing (TMK+PDQF) needs the decoded file, so it runs during transcode; the video stays invisible until checked
- Fail-safe: if the sync tier is down, media fails closed (held) and text fails open (posted, then scored async); the Post service retries /check on held items every \~5 min, then publishes or blocks; held > 1 h pages
- Async tier: every item goes to Kafka and is scored within seconds by per-policy text, image and video models; a multimodal LLM runs only on items the cheaper models find uncertain; scores go to the Decision engine (DD2)
- Size: \~30k items/s at peak; \~3k hash lookups/s against \~100M image hashes (\~3 GB, in memory, replicated not sharded); cheap models on all \~12k/s, the LLM on a few percent (\~500/s)

**When things fail:** the async tier falls behind → Kafka buffers; while lag > \~1 min the Post service creates new items as limited (followers only, not recommended) until scored

**Trade-off:** I chose a sync hash tier plus async scoring: the worst content is mostly known, hashes take milliseconds, the rest can wait seconds. Running the full ensemble synchronously also works and is better for low-volume, high-risk surfaces (ads, live titles); I'd switch there if seconds of exposure were unacceptable.

**In the interview:** "I split checking into two tiers. The sync tier matches perceptual hashes against banks of known child-safety and terrorist content in under 50 ms, and a match blocks it before it's visible. Everything else posts and goes to Kafka, where per-policy text, image and video models score it within seconds, and a multimodal LLM runs only on items the cheap models find uncertain. If the sync tier is down, media fails closed and is held, text fails open and is scored async; held items are retried every 5 minutes. If the async tier lags over a minute, new items are created limited until scored. I chose this over running the full ensemble synchronously because the worst content is mostly known and the rest can wait seconds; I'd switch for low-volume, high-risk surfaces like ads. Here I'd do the math: 30k items a second at peak, 10% media, is about 3k hash lookups a second against 100M hashes, about 3 GB, so it fits in memory on every replica."

### Step 2 · DD2 Thresholds and harm-ranked human review

![Step 2 · DD2 Thresholds and harm-ranked human review](diagrams/step-2.png)

#### DD2 · Machines decide the clear cases

**Problem:** one threshold over-removes or under-removes, and reviewers spend time on whatever arrived first

**Added:** a Decision engine with per-policy thresholds, and a human review queue ordered by expected harm

- Thresholds per policy, region and surface: above a high-precision threshold → act automatically (remove, limit reach, age-gate, warning screen); middle band → human review; below → no action. Set from labelled samples to a precision target (e.g. 95–99%), plus a recall target for severe policies; recalibrated per model change
- Enforcement: each action carries the item's visibility (visible / limited / removed); the Post service stores it on the item row; feed and ranking read it (limited = followers only, never recommended); items created limited during lag get a visible action unless the scores auto-act
- Priority: expected harm = P(violation) × severity × predicted reach, so a violent post going viral outranks a mild one with three views
- Routing by language, policy and clearance; graphic media blurred until clicked; exposure caps per shift
- Quality: a sample is double-reviewed, disagreement tracked per policy and reviewer; labels feed retraining
- Size: \~2M reviews/day × \~30 s ≈ 17k reviewer-hours/day ≈ \~2.8k reviewer-days/day at \~6 productive hours (\~4k people for 7-day coverage)

**When things fail:** the review backlog grows → the worst items still come first; low-harm tasks expire into no action (sampled for quality); severe policies never expire

**Trade-off:** I chose fixed per-policy thresholds and one harm-ranked queue because both are easy to audit, explain and tune. Learned routing (a model predicting which reviews change outcomes) also works and is better at very high volume with rich label history; I'd switch if reviewers spent over \~30% of their time on items closed as no violation.

**In the interview:** "A Decision engine applies thresholds per policy, region and surface. Above a high-precision threshold it acts automatically: remove, limit reach, age-gate or warning screen. The middle band goes to human review, below it nothing happens. Thresholds are set from labelled samples to a precision target, plus a recall target for severe policies. The review queue is ordered by expected harm, P of violation times severity times predicted reach, so a violent post going viral outranks a mild one with three views. If the backlog grows, the worst items still come first; low-harm tasks expire into no action, but severe policies never expire. I chose fixed thresholds and one harm-ranked queue over learned routing because they're easy to audit and tune; I'd switch if reviewers spent over 30% of their time on items closed as no violation. Here I'd do the math: 2M reviews a day at 30 seconds each is about 17k reviewer-hours, about 2.8k reviewer-days at 6 productive hours, so roughly 4k people for 7-day coverage."

### Step 3 · DD3 Copies and viral content

![Step 3 · DD3 Copies and viral content](diagrams/step-3.png)

#### DD3 · Catch it once, catch every copy

**Problem:** removed content returns as copies and edits, and a viral item spreads before review

**Changed:** confirmed removals feed the hash banks; the re-scan job and reach-triggered re-checks find copies already posted

- Copy matching: when a human confirms a removal, the item's perceptual hash and a text fingerprint (MinHash) join that policy's bank with a TTL (model-only removals never become blocks); crops and re-encodes still match; severe policies block on match; for others the bank match (policy, distance) rides on the item.created event to the Decision engine, which opens a review task (news reuses media)
- Copies already posted: each item's media hashes are stored with it at upload; the re-scan batch job (DD4) checks still-visible items against the bank, highest reach and most recent first, and reach re-checks catch any copy that starts spreading
- Virality: view counters trigger a re-check when reach crosses thresholds (e.g. 10k, then 100k views): re-scored with larger models and review priority raised; fast-spreading borderline items get limited distribution while waiting
- Size: \~100M PDQ hashes × 32 B ≈ 3 GB in memory with a Hamming-distance index; only confirmed removals feed it, so it grows slowly

**When things fail:** the bank's index is being rebuilt → the previous version keeps serving, with new hashes applied as an overlay

**Trade-off:** I chose the existing re-scan job and reach checks for old copies because the copies that matter are recent or spreading, and no new index is needed. A separate index of all posted media hashes (tens of billions, sharded Hamming search) also works and is better when every old copy must go within minutes; I'd switch if regulation demanded that.

**In the interview:** "When a human confirms a removal, the item's perceptual hash and a MinHash text fingerprint join that policy's bank; model-only removals never become blocks. Crops and re-encodes still match, so severe policies block re-uploads at post time, and for other policies the match rides on the event and the Decision engine opens a review task. For copies already posted, the re-scan job checks still-visible items against the bank, highest reach first. Virality is caught by view counters: crossing 10k, then 100k views triggers a re-score with bigger models. If the bank's index is being rebuilt, the old version keeps serving with new hashes as an overlay. I chose the existing re-scan job over an index of all posted media hashes because the copies that matter are recent or spreading; I'd switch if regulation demanded every old copy go within minutes. Here I'd do the math: 100M PDQ hashes at 32 bytes is about 3 GB in memory, and only confirmed removals feed it, so it grows slowly."

### Step 4 · DD4 Reports, appeals, audit and re-scans

![Step 4 · DD4 Reports, appeals, audit and re-scans](diagrams/step-4.png)

#### DD4 · Every decision explainable

**Problem:** decisions must be explainable and reversible, and policy or model changes must reach existing content

**Added:** appeals, an immutable Decision log, and re-scans

- Reports and appeals: the Post service publishes them on their own topic, read by the Decision engine directly (not through the classifiers), which attaches the item's latest scores. Deduplicated per item, they raise its priority (weighted by reporters' accuracy); most of \~10M/day close without review
- Appeals go to a different reviewer with the author's explanation; an overturn restores the item, removes our hash from the bank (industry hashes get a local exception) and becomes training data
- Decision log: every action records item, policy@version, source (hash, model@version + score, reviewer) and time, append-only; it powers notices, appeals, audits, legal reports (e.g. child safety) and transparency reports
- Re-scans: a new policy or model runs in shadow first; once enabled, and hourly as new hashes join the bank, a batch job re-checks still-visible content above a reach cutoff or newer than \~7 days, highest reach first (cheap models first)

**When things fail:** every action goes to Kafka first; a log-writer consumer appends it to the log (idempotent by decision_id). Log down → actions still apply, the writer lags and catches up (7-day retention); appeals of those actions wait

**Trade-off:** I chose sending reports and appeals straight to the Decision engine because they need a decision, not a new score, and the engine already has the scores and thresholds. Re-scoring every reported item through the ensemble also works and is better when reports often follow edits or new context; I'd add it if many upheld reports had stale scores.

**In the interview:** "Reports and appeals go on their own topic straight to the Decision engine, and it attaches the item's latest scores. Reports are deduplicated per item and raise its priority, weighted by reporters' accuracy. An appeal goes to a different reviewer; an overturn restores the item and removes our hash from the bank. Every action is logged append-only with item, policy version, source and time. Actions go to Kafka first and a log writer appends them, idempotent by decision id, so if the log is down actions still apply and the writer catches up. A new policy or model runs in shadow first, then a batch job re-checks visible content above a reach cutoff or newer than 7 days, highest reach first. I chose this over re-scoring every report through the ensemble because a report needs a decision, not a new score; I'd add re-scoring if many upheld reports had stale scores. Here I'd do the math: 10M reports a day is about 116 a second, small for the engine."
