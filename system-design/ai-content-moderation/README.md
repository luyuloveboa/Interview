# Content Moderation Pipeline · system design, step by step

**Company tags:** `OpenAI`

Whiteboard (Claude artifact): https://claude.ai/artifact/GhrFiKAtiTTdBxELGBLrvb · PDF: [ai-content-moderation.pdf](ai-content-moderation.pdf)

> Part 2 · Design: cheap hash and rule checks block known-bad content and copies of confirmed removals before it posts; an async classifier ensemble scores everything else; a decision engine auto-acts on confident cases and sends the rest to human review ordered by expected harm; every decision is logged before it applies and is appealable, and re-scans reach old and spreading content

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. Every new post, comment, image and video is checked against the content policies (hate, harassment, nudity, violence, spam, child safety, terrorism) before or shortly after it is published
2. Clear violations are acted on automatically (remove, limit reach, age-gate, warning screen); unclear ones go to human reviewers
3. Users can report content and appeal decisions on their own content
4. When a policy or model changes, recent and widely seen content can be re-checked

Below the line: account-level enforcement (bans, integrity signals), ads review, legal-request workflows, the reviewer hiring and training program

### Non-functional requirements

- **Fast where it matters:** known-illegal content (child safety, terrorism) is blocked before it is visible (< 100 ms added for text and images; video is hashed during transcode, which already comes before it is visible); everything else is scored within seconds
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

- **item**: item_id, author, type, text, media (+ perceptual hashes), surface, visibility (held, or one entry per policy, plus a lag limit: visible / age-gated / warning / limited / removed; all apply together), reach so far, reports so far (deduplicated by reporter), latest scores + scored_at, human_decided (per policy: the version + content hash a reviewer has ruled on; an edit changes the hash, so automation applies again) (all on the Post service's item row; scores arrive on the Decision engine's events)
- **policy**: policy_id, version, severity, thresholds per region and surface
- **decision**: decision_id, item_id, policy@version, source (hash, model@version + score, reviewer), action, time

**Used by the deep dives**

- **hash bank** (DD1, DD3): perceptual hashes (PDQ for images, TMK+PDQF for video) and text fingerprints of known violating content, one bank per policy, each with its action (block, or send to review)
- **review task** (DD2): item, suspected policy, priority (expected harm), queue (language, policy, sensitivity; appeals have their own), assignee
- **appeal** (DD3): decision_id, author's text, second reviewer, outcome

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 + 2 · check:** the Post service calls one Classifier API synchronously on every new item; above a fixed score the item is removed

**Core 3 · reports:** user reports land in a shared queue that reviewers work through in order of arrival

**Core 4 · changes:** a new model only applies to new content

**Why start here:** the shortest path that covers the core flows; make it clear first, then fix problems one at a time

**Problems:**

1. One synchronous model on the posting path: big models are too slow to run there, cheap ones miss nuance, and a classifier outage blocks posting; removed content comes straight back as copies and slight edits
2. One score threshold either removes too much or too little, and a first-come queue spends reviewers on trivial reports while severe ones wait
3. No record of why something was removed, no appeal path, no way to re-check old content when a policy changes, and a viral post reaches millions before anyone looks

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Two tiers: block known-bad, score the rest

![Step 1 · DD1 Two tiers: block known-bad, score the rest](diagrams/step-1.png)

#### DD1 · Fast block, thorough score

**Problem:** a single synchronous classifier is too slow for good models and too risky to sit on the posting path, and removed content returns as copies and edits

**Changed:** a fast synchronous tier for what must never appear, fed by confirmed removals, and an asynchronous ensemble for everything else

- Sync tier (< 50 ms): perceptual-hash matching against banks of known child-safety and terrorist content (industry banks plus our own) and cheap text checks (spam URLs, blocked phrases); a match blocks the item before it is visible
- Video: hashing (TMK+PDQF) needs the decoded file, so it runs during transcode; the video stays invisible until checked
- Fail-safe: if the sync tier is down, media fails closed (held) and text fails open (posted, then scored async within seconds: we accept that a known severe text copy can be briefly visible during a sync-tier outage rather than block all posting); the Post service retries /check on held items every \~5 min, then publishes or blocks; held > 1 h pages
- Async tier: every item goes to Kafka and is scored within seconds by per-policy text, image and video models; a multimodal LLM runs only on items the cheaper models find uncertain; scores go to the Decision engine (DD2)
- Copies: when a human confirms a removal, the item's perceptual hash and a text fingerprint (MinHash) join that policy's bank (model-only removals never become blocks); crops and re-encodes still match. Severe policies block on match; for others the match (policy, distance) rides on the item.created event to the Decision engine, which opens a review task (news reuses media)
- Size: \~30k items/s at peak; \~3k hash lookups/s against \~100M image hashes × 32 B ≈ 3 GB, in memory with a Hamming-distance index, replicated not sharded; only confirmed removals feed it, so it grows slowly; cheap models on all \~12k/s, the LLM on a few percent (\~500/s)

**When things fail:** the async tier falls behind → Kafka buffers; while lag > \~1 min the Post service creates new items as limited (followers only, not recommended) until scored. The bank's index is being rebuilt → the previous version keeps serving, with new hashes applied as an overlay

**Trade-off:** I chose a sync hash tier plus async scoring: the worst content is mostly known, hashes take milliseconds, the rest can wait seconds. Running the full ensemble synchronously also works and is better for low-volume, high-risk surfaces (ads, live titles); I'd switch there if seconds of exposure were unacceptable.

**In the interview:** "I split checking into two tiers. The sync tier matches perceptual hashes against banks of known child-safety and terrorist content in under 50 ms, and a match blocks it before it's visible. When a human confirms a removal, its hash and a MinHash text fingerprint join that policy's bank, so crops and re-uploads match too; model-only removals never become blocks. Everything else posts and goes to Kafka, where per-policy models score it within seconds. If the sync tier is down, media fails closed and is held, text fails open and is scored async, so a known severe text copy can show briefly rather than block all posting. I chose this over running the full ensemble synchronously because the worst content is mostly known and the rest can wait seconds. Here I'd do the math: 30k items a second at peak, 10% media, is about 3k hash lookups a second against 100M hashes of 32 bytes, about 3 GB, so it fits in memory on every replica."

### Step 2 · DD2 Thresholds and harm-ranked human review

![Step 2 · DD2 Thresholds and harm-ranked human review](diagrams/step-2.png)

#### DD2 · Machines decide the clear cases

**Problem:** one threshold over-removes or under-removes, and reviewers spend time on whatever arrived first

**Added:** a Decision engine with per-policy thresholds, and a human review queue ordered by expected harm

- Thresholds per policy, region and surface: above a high-precision threshold → act automatically (remove, limit reach, age-gate, warning screen); middle band → human review; below → no action. Set from labelled samples to a precision target (e.g. 95–99%), plus a recall target for severe policies; recalibrated per model change
- Enforcement: each action carries its policy and the item's visibility under it (visible / age-gated / warning / limited / removed), and every scoring result, action or none, carries the latest scores with their scored_at; the Post service stores both on the item row, the scores only if scored_at is newer than the stored one, so a late older event can't overwrite newer scores; feed and ranking read it (limited = followers only, never recommended); the limit set on items created during lag is its own entry, not tied to a policy, and the first scoring result clears it
- Priority: expected harm = P(violation) × severity × predicted reach, so a violent post going viral outranks a mild one with three views
- Routing by language, policy and clearance; graphic media blurred until clicked; exposure caps per shift; reviewer labels feed retraining
- Size: \~2M reviews/day × \~30 s ≈ 17k reviewer-hours/day; at an assumed \~6 productive hours a shift that is \~2.8k shifts a day, and with 5-day weeks (× 7/5) about 4k reviewers, which is why thresholds must keep the middle band to \~2M of 1B items a day

**When things fail:** the review backlog grows → the worst items still come first; low-harm tasks expire into no action (sampled for quality); severe policies never expire

**Trade-off:** I chose fixed per-policy thresholds and one harm-ranked queue because both are easy to audit, explain and tune. Learned routing (a model predicting which reviews change outcomes) also works and is better at very high volume with rich label history; I'd switch if reviewers spent over \~30% of their time on items closed as no violation.

**In the interview:** "A Decision engine applies thresholds per policy, region and surface. Above a high-precision threshold it acts automatically: remove, limit reach, age-gate or warning screen. The middle band goes to human review, below it nothing happens. Thresholds are set from labelled samples to a precision target, plus a recall target for severe policies. The review queue is ordered by expected harm, P of violation times severity times predicted reach, so a violent post going viral outranks a mild one with three views. If the backlog grows, the worst items still come first; low-harm tasks expire into no action, but severe policies never expire. I chose fixed thresholds and one harm-ranked queue over learned routing because they're easy to audit and tune; I'd switch if reviewers spent over 30% of their time on items closed as no violation. Here I'd do the math: 2M reviews a day at 30 seconds each is about 17k reviewer-hours; at 6 productive hours a shift and 5-day weeks that's about 4k reviewers."

### Step 3 · DD3 Reports, appeals, audit and re-scans

![Step 3 · DD3 Reports, appeals, audit and re-scans](diagrams/step-3.png)

#### DD3 · Every decision explainable, and old or spreading content re-checked

**Problem:** decisions must be explainable and reversible, policy or model changes must reach existing content, and a viral item spreads before review

**Added:** appeals, an append-only Decision log written by the Decision engine, re-scans, and reach-triggered re-checks

- Reports and appeals: the Post service publishes them on their own topic with the item's latest scores and reach from its item row, read by the Decision engine directly (not through the classifiers). Reports are deduplicated per item and raise its priority (weighted by reporters' accuracy); most of \~10M/day close without review. An appeal goes to its own queue (oldest first, never expires; its reach is 0, so harm order would starve it) and a different reviewer, with the author's explanation; an overturn restores the item, removes our hash from the bank and becomes training data
- Human verdicts stick: a review or appeal decision is saved on the item row as human_decided (one entry per policy), and every event about the item carries it to the Decision engine. For that policy version and unchanged content, automation can only open a new review task, never act on the item: the Decision engine checks the field, and the Post service ignores an automated action that breaks the rule. So a restored post that goes viral isn't removed again by a re-score
- Decision log: before it publishes an action, the Decision engine appends the decision (item, policy@version, source: hash, model@version + score or reviewer, time) keyed by decision_id (derived from the event being decided), so a retry after a crash writes the same row once; sync-tier blocks reach it as events on Kafka and are logged the same way; the Post service writes each item event (blocks included) in the same transaction as the item row, to an outbox table relayed to Kafka, so a crash can't leave a block unlogged; it powers notices, appeals, audits, legal reports (e.g. child safety) and transparency reports
- Re-scans: a new policy or model runs in shadow first; once enabled, a low-priority batch job in the ensemble runs only the changed policy's model over still-visible content above a reach cutoff (e.g. ≥ 1k views) or newer than \~24 h, highest reach first.
- Size: a model re-scan covers \~1B items from the last day plus older high-reach ones (assumed a small share); the fleet handles the 30k/s peak while average load is 12k/s, so about 18k/s is spare at average load and less near the daily peak; at an assumed \~12k/s of spare capacity it finishes in about a day (1B ÷ 12k/s ≈ 23 h)
- Virality: view counters trigger a re-check when reach crosses thresholds (e.g. 10k, then 100k views): re-scored with larger models and review priority raised; fast-spreading borderline items get limited distribution while waiting

**When things fail:** the Decision log is down → the engine stops acting rather than act without a record; events wait in Kafka, new items are created limited while lag > \~1 min (DD1), and severe hash blocks still happen in the sync tier and are logged on recovery

**If there's time:** hourly, match newly added bank hashes against the media hashes stored with each still-visible item from the last \~7 days (only a hash lookup)

**Trade-off:** I chose sending reports and appeals straight to the Decision engine because they need a decision, not a new score: the event already carries the item's latest scores and the engine has the thresholds. Re-scoring every reported item through the ensemble also works and is better when reports often follow edits or new context; I'd add it if many upheld reports had stale scores.

**In the interview:** "Reports and appeals go on their own topic straight to the Decision engine, carrying the latest scores from the item row. An appeal gets its own queue and a different reviewer; an overturn restores the item and removes our hash from the bank. Human verdicts stick: for the same content and policy version, automation can only ask for another review. Before acting, the engine appends the decision, keyed by decision id, so a retry writes it once; sync blocks come through a Post service outbox, never lost; if the log is down, it stops acting and new items post limited. A new policy or model runs in shadow first, then a batch job runs only that policy's model on visible content above a reach cutoff or from the last day, highest reach first; crossing 10k, then 100k views triggers a re-score with bigger models. I chose sending reports to the engine over re-scoring them because a report needs a decision, not a new score. Here I'd do the math: a re-scan of about 1B recent items on 12k a second of spare capacity takes about a day."
