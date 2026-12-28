# RLHF Labeling Platform · system design, step by step

**Company tags:** `Snorkel AI` `CoreWeave`

Whiteboard (Claude artifact): https://claude.ai/artifact/9mq5Q611eY4F6D8pNGHsqA · PDF: [ai-rlhf-labeling.pdf](ai-rlhf-labeling.pdf)

> Part 2 · Design: one Postgres holds tasks, leases and labels; labelers claim tasks with SKIP LOCKED, gold questions and overlap score every labeler, and exports are immutable, lineage-tagged snapshots in S3

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. Researchers create a campaign: a prompt set, the models to sample, a task type (compare 2–4 responses, rate on a rubric, or rewrite) and labeler requirements
2. The platform generates tasks (prompt + model responses) and assigns each to labelers who match its skill, language and clearance
3. Labelers submit preference labels, ratings or rewrites; quality is measured with gold questions and agreement between labelers
4. Researchers export a versioned dataset that reward-model training reads, with the model and prompt behind every response

Below the line: labeler payroll and invoicing, recruiting and onboarding tests, the labeling UI's design

### Non-functional requirements

- **Correct assignment:** a labeler never sees the same item twice; a task is never double-counted; abandoned work returns to the pool within \~30 min
- **Trustworthy data:** careless labelers are flagged within \~a day (speed and position checks), subtler errors within \~1–2 weeks (gold); their labels are excluded from exports
- **Reproducible:** a dataset version never changes after export; any label traces back to its labeler, guidelines, prompt and model checkpoint
- **Safe:** sensitive content reaches only cleared, opted-in labelers, under daily exposure limits
- **Fast UI:** next task < 300 ms p95
- **Scale (assumed):** \~5k labelers, \~1.5k online at peak; \~1M labels/week ≈ \~1.7/s average, \~10/s peak; \~10 KB per task (prompt + responses)

### API

**Core**

- POST /campaigns {prompt_set@version, models [checkpoint ids], task_type, rubric@version, requirements {language, skill, clearance, vendors?, regions?}, overlap_rate} → campaign_id
- POST /tasks/next → {task_id, prompt, responses (shuffled), rubric, lease_until}
- POST /tasks/{id}/labels {choice or ranking, ratings, rewrite?, time_spent} → 200, or 409 if the lease was lost
- POST /tasks/{id}/lease → new lease_until, or 409 if the lease was lost (the open task page renews every \~5 min, DD1)
- POST /tasks/{id}/skip {reason} (e.g. distressing, can't judge)
- POST /datasets/{name}/versions {campaigns, filter policy} → version; GET /datasets/{name}/versions/{v} → manifest

**Below the line**

- GET /campaigns/{id}/quality (agreement, labeler scores) · labeler admin

Auth: SSO for researchers and employees; vendor labelers via their own IdP, scoped to their allowed campaigns

### Entities

**Core**

- **campaign**: campaign_id, prompt_set@version, models, task_type, rubric@version, requirements, overlap_rate, status
- **task**: task_id, campaign_id + item_id (prompt hash; unique together), response ids, labels_needed, open_slots, language, skill, priority, severity, sensitive category (DD4), gold flag + expert_answer (DD2; gold tasks are their own pool, no open_slots)
- **response** (DD3): response_id, prompt_id, model checkpoint hash, sampling settings + seed, system prompt version, text
- **label** (append-only): label_id, task_id, labeler_id, values, display order (the shuffled order this labeler saw), rubric version, time_spent, created_at, excluded_at (nullable; the one field set later, by DD2)
- **labeler**: labeler_id, languages, skills, clearance + opted-in categories, vendor, region, trust score and status (probation / active / paused) per skill

**Used by the deep dives**

- **assignment** (DD1): (labeler_id, item_id) UNIQUE → task_id, lease_until, status, display order (set at claim; a re-returned lease reuses it, and submit copies it into the label)
- **dataset version** (DD3): name, v, parent, manifest path in S3, content hash, filter policy
- **exposure** (DD4): (labeler_id, day) → sensitive tasks seen per category, run_count, last_sensitive_at

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 + 2 · generate:** one Labeling service serves researchers and labelers; when a campaign is created, its background generate job samples each prompt from the chosen models (Model endpoints) and inserts one task per prompt into the Labeling DB (Postgres), unique on (campaign_id, item_id); a cron restarts the job of a campaign still generating if its lock is free (the running job holds a Postgres advisory lock), and it skips prompts that already have a task

**Core 2 + 3 · label:** the Labeling service hands a labeler the oldest unlabeled task and stores the submitted label

**Core 4 · export:** a script dumps the labels table to JSONL in S3 for reward-model training

**Why start here:** the shortest path that covers the core requirements; make it clear first, then fix problems one at a time

**Problems:**

1. Two labelers grab the same task, abandoned tasks stay stuck, a labeler can see an item twice, nothing matches skill or language, and there is no overlap to measure agreement
2. No idea whether labels are any good: careless or spamming labelers pollute the data
3. A dump of a live table can't be reproduced, and nothing records which model or prompt produced each response
4. Harmful content is shown to anyone, with no clearance, no limits and no audit

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Task assignment: leases, no repeats, overlap

![Step 1 · DD1 Task assignment: leases, no repeats, overlap](diagrams/step-1.png)

#### DD1 · The right task, once, to the right labeler

**Problem:** \~1.5k labelers asking for work at once; each task needs 1 label (3 for overlap tasks) from different, qualified labelers; people walk away mid-task

**Changed:** a claim query with leases in the Labeling service; an assignment table in Postgres

- Claim, one transaction: lock the labeler's row, so two open tabs can't both claim; if they already hold a live lease, return that task; otherwise pick the highest-priority task with open_slots > 0 whose language, skill and clearance match the labeler and whose item has no assignment row for them; FOR UPDATE SKIP LOCKED, so concurrent claims never wait on each other (gold claims take a separate branch, DD2)
- Insert assignment (labeler_id, item_id) with lease_until = now + 30 min and decrement open_slots. The UNIQUE key means no labeler ever gets the same item twice, even from another campaign
- Overlap: when tasks are created, \~10% (overlap_rate) get labels_needed = 3, picked at random; the unique key makes those 3 different people
- Submit: accepted only while the lease is held (409 otherwise); one transaction inserts the label and marks the assignment submitted, so a retried submit gets the stored label back instead of adding a second; while the labeler is active, the open task page renews the lease every \~5 min, so a long rewrite keeps it and only abandoned work expires; a cron in the Labeling service expires leases every minute and gives the slot back (gold: just drops the lease)
- Skip: accepted only while the lease is held, like submit, so an expired lease's slot is never returned twice; one transaction sets the assignment's status = skipped (its unique key still blocks a repeat) and adds 1 to open_slots (gold: no slot to return)
- No claiming ahead: the UI calls /tasks/next right after submit (\~5 ms), so a labeler who logs off holds at most one lease

**Size:** \~10 claims/s at peak; a partial index (language, skill, priority) WHERE open_slots > 0 keeps a claim \~5 ms

**When things fail:** a labeler's browser dies → the lease expires in ≤ 30 min and the task goes back; Postgres fails over → claims fail for \~30 s, the UI retries

**Trade-off:** I chose SKIP LOCKED in our existing Postgres because claims are \~10/s and the no-repeat rule is just a unique key. A Redis sorted set per (language, skill) also works and is better at 1k+ claims/s; I'd switch if claim latency passed \~50 ms.

**In the interview:** "When a labeler asks for work, one transaction in our Postgres locks their row and returns any task they still hold, so two tabs can't claim two; otherwise it picks the highest-priority task with open slots that matches their language, skill and clearance and whose item they haven't seen, with SKIP LOCKED so claims never wait. It inserts an assignment row, unique on labeler and item, with a 30-minute lease, and decrements open_slots. That unique key means nobody sees an item twice, and it sends the 10% overlap tasks to three different people. Submit needs the lease, else 409; the open page renews it every 5 minutes, so a long rewrite keeps it. A skip marks the row skipped and returns the slot at once. If a browser dies, a cron expires the lease and gives the slot back. I chose Postgres over a Redis sorted set because no-repeat is just a unique key; past 1k claims a second I'd switch. Here I'd do the math: 1M labels a week peaks around 10 claims a second, and a partial index keeps each claim about 5 ms."

### Step 2 · DD2 Quality: gold questions, agreement, trust scores

![Step 2 · DD2 Quality: gold questions, agreement, trust scores](diagrams/step-2.png)

#### DD2 · Know which labels to trust

**Problem:** some labelers click fast without reading, always pick the first answer, or misread the rubric; their labels look exactly like good ones

**Changed:** gold questions mixed into the claim; a scoring cron in the Labeling service; trust scores per labeler and skill

- Gold: \~5% of claims return a gold item (expert answer) of the same skill and language, like any task; probation labelers get \~20% gold and only overlap tasks. Gold is its own pool (≥ \~1k per skill + language, topped up by experts), no slots; each labeler sees one once; DD4 filters apply. The claim transaction rolls the dice first; on a gold roll it runs the same query on gold tasks without the open_slots filter, inserts the assignment (its unique key gives the once per labeler) and decrements nothing; if no unseen gold is left, it falls back to a normal task
- Agreement: on overlap tasks each label is compared with the other two; per campaign we report Krippendorff's alpha, and items where labelers split are sent to expert review as ambiguous, not counted as errors
- Trust score (cron every \~10 min): a Beta estimate of gold accuracy, recent weeks weighted more, blended with agreement with peers. Flags: median time far below others, or always choosing the same position (responses are shown in random order); skips never count toward trust or flags
- After \~20 gold answers a score of 80% still has a standard error of \~9 points, so decisions use the score's 90% range, not its mean: probation ends (status = active) when the low end is above a threshold; the high end below it, or a flag → paused for that skill; in between → (back) on probation, with its \~20% gold (\~40 answers a week) and only overlap tasks. On a pause, their last 2 weeks of labels in it (as long as gold needs to confirm, see Size) are marked excluded (never deleted); the same transaction adds 1 to each such task's open_slots, so it is claimable again until labels_needed valid labels exist

**Size:** \~200 labels/labeler/week → \~10 gold/week (\~40 on probation), so gold confirms within \~1–2 weeks; speed and position flags catch spammers within a day (\~40 labels); \~50k gold labels/week

**When things fail:** a wrong gold answer → good labelers miss it; items missed by > 50% are pulled for review; a labeler who has used all gold is scored on agreement until experts add new gold

**Trade-off:** I chose gold items plus a simple Beta score because they are explainable to labelers and vendors and need no model. Dawid–Skene (learns each labeler's error pattern from overlap alone) is better when most items have several labels; I'd switch if gold became too costly to write.

**In the interview:** "About 5% of claims return a hidden gold item with an expert answer; new or borderline labelers get 20% gold and only overlap tasks. On overlap tasks, items where labelers split go to expert review as ambiguous, not as errors. A cron every 10 minutes turns gold accuracy, as a Beta estimate, plus peer agreement into a trust score per labeler and skill, and flags anyone far faster than others or always picking the same position. Twenty answers still leave about 9 points of error, so I pause only when the top of the 90% range is below the threshold, or on a flag; then their last two weeks of labels are marked excluded, never deleted, and those slots reopen. Gold that over half of labelers miss is pulled for review. I chose gold plus a Beta score because labelers and vendors can understand it; Dawid-Skene is better when most items have several labels. Here I'd do the math: 200 labels a week at 5% is 10 gold a week, so gold takes 1 to 2 weeks, while speed and position flags catch spammers within a day."

### Step 3 · DD3 Datasets: immutable snapshots with lineage

![Step 3 · DD3 Datasets: immutable snapshots with lineage](diagrams/step-3.png)

#### DD3 · A dataset you can train on twice

**Problem:** reward-model runs must be reproducible; every label must trace to its checkpoint and guidelines

**Changed:** lineage columns; an export job, a background job in the Labeling service; immutable snapshots in S3

- Lineage: each response stores checkpoint hash, sampling settings + seed, system prompt version; each prompt its dataset@version; each label its rubric version and display order
- Labels are append-only: a correction is a new row; exclusions (DD2) are timestamped flags, so state "as of T" in the hot window is queryable
- Export job: one query as of T (created_at ≤ T, flags set ≤ T) applies the filter policy (not excluded; overlap → majority or keep all) and writes Parquet to S3. Trust acts only through timestamped exclusions, so reruns match
- A version is a manifest listing the Parquet files, T, the filter policy and a content hash; files are written once (S3 Object Lock). A version row records parent and manifest; training records name@v
- Archive: weeks older than \~6 months move out of Postgres into a raw label archive in S3 (every label with its flags, written once); an export reads Postgres for the hot window and the archive for older weeks, so a new filter policy can still be applied to old weeks. Exclusions (DD2) only reach back 2 weeks, so archived weeks never change

**Size:** \~1M labels/week × \~10 KB (rows carry prompt + responses) ≈ 10 GB/week raw, \~3 GB Parquet; \~6 months hot in Postgres (\~250 GB), older weeks only in the raw archive

**When things fail:** export crashes → no manifest, so a half export is invisible; rerun as of T gives the same files

**Trade-off:** I chose Postgres plus Parquet manifests because data is \~150 GB/year of Parquet and one job writes it. Iceberg or Delta (time travel) is better when many teams query labels ad hoc; I'd switch past tens of TB or many writers.

**In the interview:** "Each response stores its checkpoint hash, sampling settings, seed and system prompt version. Labels are append-only: a correction is a new row and an exclusion is a timestamped flag, so the state as of time T is queryable. The export job runs one query as of T, applies the filter policy, and writes Parquet plus a manifest with T and a content hash to S3. After 6 months, raw labels with their flags move to a write-once archive in S3, so a new policy still works on old weeks. A crashed export leaves no manifest, so it is invisible, and a rerun gives the same files. I chose Postgres plus Parquet manifests over Iceberg or Delta because one job writes about 150 GB a year; at tens of terabytes or many writers I'd switch. Here I'd do the math: 1M labels a week at 10 KB is 10 GB raw, about 3 GB of Parquet, and 6 months hot in Postgres is about 250 GB."

### Step 4 · DD4 Sensitive content and labeler wellbeing

![Step 4 · DD4 Sensitive content and labeler wellbeing](diagrams/step-4.png)

#### DD4 · Protect the data and the labelers

**Problem:** RLHF needs judgments on harmful prompts (violence, self-harm, abuse) and sometimes on real user data; viewing them hurts people and leaking them hurts users

**Changed:** the generate job (Labeling service) tags content; the claim checks clearance and exposure; the Labeling service enforces access

- Tagging: a safety classifier (on the existing Model endpoints) scores every prompt and response by category and severity; the task stores the highest. Illegal material never becomes a task; it is removed and reported
- Claim filter: severity ≤ the labeler's clearance and the category is one they opted into (trained, signed, can opt out any time)
- Exposure caps: the exposure row (labeler, day) limits sensitive tasks per day and forces a break after a run of them; a "skip: distressing" never lowers trust (DD2). The claim transaction itself increments it, only if count < cap. The row also keeps run_count and last_sensitive_at: after N sensitive tasks in a row, the next claims get only ordinary tasks until the break is over
- UI: sensitive text and images are blurred until clicked; counselling one click away
- Access: a task is visible only with a live lease, no bulk view or download, watermarked; user-derived prompts are PII-scrubbed first; vendor and region limits are claim filters; every view is audit-logged

**Size:** \~10% sensitive ≈ 100k tasks/week ≈ 20k/workday; a labeler does \~40 labels a workday (1M ÷ 5k ÷ 5), so at a cap of 20/day (half a typical day) that needs ≥ \~1k cleared labelers each workday, about a fifth of the 5k

**When things fail:** classifier down → the generate job stops creating tasks and retries (fail closed on creation); it is a background batch, so it can wait, and no task ever gets a guessed severity

**Trade-off:** I chose one pool with clearance filters because it reuses the claim query and keeps one QC system. A fully separate pool and tool is better when legal or a vendor contract requires physical isolation; I'd switch if a campaign demanded that.

**In the interview:** "A safety classifier tags every prompt and response with a category and severity, and the task keeps the highest; illegal material never becomes a task. The claim query then adds filters: severity within the labeler's clearance, a category they opted into, and their daily exposure row under its cap, which also forces breaks. Skipping as distressing never hurts trust. Sensitive content is blurred until clicked, a task is visible only under a live lease, and every view is audited. If the classifier is down, the generate job waits, so nothing untagged ever becomes a task. I chose one pool with clearance filters because it reuses the claim query and one quality system; a physically separate pool is better when legal or a vendor contract demands it. Here I'd do the math: about 10% sensitive is 20k tasks a workday; a labeler does about 40 a day, so at a cap of 20 a day that needs about 1k cleared labelers, a fifth of the 5k."
