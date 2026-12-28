# A/B Testing Platform (experimentation) · system design, step by step

**Company tags:** `Google` `Airbnb` `Affirm`

PDF: [ab-testing-platform.pdf](ab-testing-platform.pdf)

> Part 2 · Design: an SDK inside every service hashes user_id into layer buckets against a config snapshot it polls from S3, so assignment needs no network call and a ramp-up never moves a user; exposures are deduped in the SDK and go through Kafka to Parquet tables in the same S3; a daily Spark job joins each user's first exposure with per-user daily metrics into sufficient statistics per variant, checks sample ratio mismatch, applies CUPED and a fixed-horizon test; a Flink job keeps running totals for \~10 guardrail metrics, runs a sequential test every 5 minutes and stops a harmful experiment, which every SDK sees within a minute

Kafka-to-S3 ingestion and a streaming job checked by an exact batch work as in [Ad Click Aggregator](../ad-click-aggregator/README.md). This design focuses on what differs: assignment is a pure function evaluated in-process, every metric must be compared between randomly split groups, and the statistics must be right, not just the counts.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. Product teams create an experiment: variants with parameters, traffic split, targeting, a primary metric and guardrail metrics; then start, ramp up and stop it
2. Services ask "which variant is this user in?" and always get the same answer for the same user while the experiment runs
3. Exposures and product events are logged; a results page shows each metric's change per variant with a confidence interval
4. Guardrail metrics (crashes, errors, revenue) stop a harmful experiment automatically

Below the line: ratio metrics (clicks per session; later via numerator and denominator sums and Σnum·den for the delta method), multi-armed bandits, plain feature flags, client-side (mobile, web) assignment, cross-device identity for logged-out users, interleaving, heterogeneous effects by segment, approval workflows

### Non-functional requirements

- **Fast:** assignment < 1 ms at p99, in-process, with no network call on the request path
- **Consistent:** the same user gets the same variant on every request and every service; ramping an experiment up only adds users, never moves one between variants
- **Available:** assignment keeps working when the platform is down (last known config); a host with no config serves the default and logs nothing
- **Correct results:** no biased loss of exposures; every result is checked for sample ratio mismatch; results are reproducible from the logs. Full results daily; guardrails act within \~15 min
- **Scale (assumed):** 200M daily users; 1,000 experiments running, a user in \~30 at a time; 50k service hosts; 50B assignment calls/day (\~600k/s, all local); after SDK dedup 10B exposures/day (\~115k/s, \~350k/s peak) × 100 B ≈ 1 TB/day; product events already logged: 20B/day (\~230k/s) × 200 B ≈ 4 TB/day

### API

**Core**

- POST /experiments {name, layer_id, variants: [{name, weight, params}], targeting, primary_metric, mde, guardrails: [{metric, max_harm}]} → exp_id (users-per-arm target computed from mde, DD3)
- PATCH /experiments/{id} {status: running / stopped, allocation_pct, reason} → version (start, ramp, stop)
- SDK, in-process: getVariant(user_id, exp_name, attributes) → {variant, params}; logs an exposure when the user is in the experiment
- GET /experiments/{id}/results?metric= → per variant: users, mean, delta, CI, p-value, SRM status

**Below the line**

- metric definitions CRUD · QA overrides (force a user into a variant) · audit log

Auth: company SSO for the console; services read the snapshot with their service identity

### Entities

**Core**

- **experiment** (Config DB): exp_id PK, name (unique among running experiments), layer_id, salt, status, version, variants (name, weight, params), allocation_pct, targeting rule, primary metric, mde, users_per_arm (computed), guardrails, start_at, end_at (computed)
- **exposure** (log): user_id, exp_id, variant, config_version, ts
- **product event** (log, already exists): user_id, event name, value, ts

**Used by the deep dives**

- **layer** (DD1, Config DB): layer_id PK, salt, bucket map (10,000 buckets → exp_id, or free with the date it was freed; the only record of who owns which buckets)
- **config snapshot** (DD1, S3): every running experiment and layer, one JSON per environment, with config_version
- **assignment, user-day metric** (DD2, warehouse): (exp_id, user_id) → variant, first_ts, running x and pre-period y per metric (y: DD3); (date, user_id, metric_id) → value
- **result** (DD2–DD4, Config DB): (exp_id, metric_id, variant, date, source: batch / stream) → n, Σx, Σx², Σy, Σy², Σxy (y = pre-period value, DD3), delta, CI, SRM flag

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · define:** product teams create and start experiments in the Experiment service; rows live in the Config DB

**Core 2 · assign:** a product service calls the Experiment service for each request; it hashes user_id with the experiment's salt into a variant and writes an exposure row

**Core 3 · results:** a nightly Spark job joins exposures with product events in the warehouse, runs a t-test per metric and writes results; the console reads them

**Core 4 · guardrails:** the same nightly job stops experiments whose guardrail metric is significantly worse

**Why start here:** the shortest path that covers all four; then fix problems one at a time

**Problems:**

1. A network call on every assignment: \~600k/s, added latency, and an outage breaks every product page; experiments on the same page clash, and a ramp-up can move users between variants
2. 350k exposures/s at peak, with duplicates and losses; a naive nightly join of 10B exposures with 20B events is costly, and counting events from before exposure dilutes the effect
3. A plain t-test gives wrong answers: a broken split goes unnoticed, metrics are too noisy to see 1%, and teams that check daily ship false wins
4. A harmful experiment runs up to a day before the nightly job stops it

**Next:** each deep dive fixes one problem; new or changed parts get an orange outline

### Step 1 · DD1 Assignment in the SDK: hashed buckets, layers, config push

![Step 1 · DD1 Assignment in the SDK: hashed buckets, layers, config push](diagrams/step-1.png)

#### DD1 · Sub-millisecond, consistent assignment with no network call

**Problem:** every request needs its variants in well under a millisecond, the same user must land in the same variant everywhere, experiments that touch the same page must not overlap, and a ramp-up must not reshuffle users

**Changed:** an SDK in every service evaluates assignment locally from a config snapshot; the Experiment service allocates layer buckets and publishes the snapshot to S3

- **Hash:** bucket = hash(layer_salt, user_id) mod 10,000 picks the experiment that owns that bucket in the layer; then hash(exp_salt, user_id) mod 10,000 against the variant weights picks the variant. Same 64-bit hash (xxHash) in every SDK language, with shared test vectors, so Java and Python agree. No per-user storage: assignment is a pure function of user_id and the config
- **Layers:** experiments that change the same page or parameter share a layer and get disjoint bucket ranges, so a user is in at most one of them. Different layers use different salts, so they are independent, and a user is in one experiment per layer across many layers. Each parameter belongs to one layer, so two experiments never set it for the same user
- **Ramp:** an experiment owns the buckets the layer's map gives it; ramping 5% → 20% adds free buckets. The variant hash doesn't change, so users already in stay in their variant and both arms grow equally. Changing weights mid-run would move users, so it means a new experiment (new exp_id and exp_salt) with fresh results. Freed buckets wait 2 weeks before reuse, so the last experiment's effect doesn't carry over
- **Allocation race:** the Experiment service locks the layer row (SELECT … FOR UPDATE), checks the buckets are free, writes the experiment and bumps config_version in one transaction, so two experiments can't claim the same buckets
- **Snapshot:** a publisher loop in the Experiment service, at most every 30 s, rebuilds the whole snapshot from the Config DB and writes it to S3 with its config_version, only if that is higher than the object's (PUT with If-Match on the ETag it read), so a slow second instance can't overwrite a newer snapshot. The SDK polls every 30 s with If-None-Match (ETag), validates the JSON, swaps it in atomically, keeps a copy on local disk for restarts, and ignores a version older than the one it has
- **Targeting:** rules on attributes the caller passes (country, platform, app version) run in the SDK; a user who doesn't match gets the default and no exposure
- **Exposure:** logged only when getVariant is called where the variant is actually used, so users who never reach the change don't dilute results (DD2)

**Size:** 50B calls/day ≈ 600k/s fleet-wide, two hashes each ≈ 100 ns, so \~12 calls/s per host on average costs nothing. Snapshot: 1,000 experiments × \~2 KB ≈ 2 MB (\~300 KB gzipped). Polls: 50k hosts ÷ 30 s ≈ 1.7k GET/s on S3, nearly all 304 Not Modified; a change makes 50k × 300 KB = 15 GB of downloads spread over 30 s

**When things fail:** the Experiment service or S3 is down → SDKs keep their last snapshot and assignment never stops, only config changes wait. A new host with no snapshot and no disk copy → every call returns the default and logs no exposure, so results aren't skewed. A bad config → rejected by validation before publish; rollback puts the old values back in the Config DB and bumps config_version, so the next snapshot carries the previous content under a higher version. Two hosts on different versions for up to 30 s → exposures carry config_version, and users seen in two variants are dropped from analysis (DD2)

**Trade-off:** I chose deterministic hashing in an SDK over a remote assignment service, because it costs nothing per call, can't go down with the platform, and needs no per-user storage. Stored assignments are better when a user's variant must survive config changes or isn't a pure function of user_id (bandits); I'd add a store for those experiments only.

**In the interview:** "Assignment runs inside every service, in an SDK, with no network call. The layer hash, user_id with the layer's salt mod 10,000, picks which experiment owns that bucket; a second hash with the experiment's salt picks the variant by weight. Experiments on the same page share a layer and get disjoint buckets, so they never overlap; different layers use different salts, so they're independent. Ramping up adds free buckets, and since the variant hash doesn't change, nobody moves. The Experiment service allocates buckets inside one transaction that locks the layer row, then publishes a versioned snapshot to S3; SDKs poll it every 30 seconds with an ETag and keep a disk copy. If the platform is down, assignment keeps working on the last snapshot; a host with no config serves the default and logs nothing. I'd add stored assignments only for bandits. Here I'd do the math: 600k calls a second fleet-wide at about 100 ns each is free, and 50k hosts polling every 30 seconds is 1.7k mostly-304 GETs a second."

### Step 2 · DD2 Exposure logging and the daily join

![Step 2 · DD2 Exposure logging and the daily join](diagrams/step-2.png)

#### DD2 · 350k exposures/s, joined with 20B events a day

**Problem:** exposures peak at 350k/s from 50k hosts, with retries and duplicates; each experiment must count only what its users did after their first exposure; joining 10B exposures with 20B events per experiment per night would be far too costly

**Changed:** the SDK dedups and batches exposures to Kafka; hourly loads to the warehouse; the daily Spark job builds shared per-user tables once and joins them by user_id

- **SDK:** an in-memory LRU of (user, exp) seen in the last hour drops repeats (50B calls → 10B exposures); a buffer sends batches every 1 s or 500 events to the exposures topic, acks = all. The buffer is capped at 10k events; past that it drops and counts drops per experiment
- **Load:** a loader writes each topic hourly to Parquet in S3, partitioned by date and hour. Product events already flow through Kafka the same way
- **Assignment table:** the daily job merges the day's exposures into assignment (exp_id, user_id) → variant, first_ts, keeping the minimum ts; a new row also gets its pre-period y (DD3). Duplicates are harmless because only the first counts. A user seen in two variants is dropped and counted; above 0.1% the experiment is flagged
- **User-day metrics:** one pass over the day's events computes value per (user, metric), shared by every experiment, instead of a scan per experiment
- **Join:** both tables are bucketed by hash(user_id) into the same 4,096 files, so the join is a sort-merge with no full shuffle. Each (exp, user) keeps running totals of its metrics since first exposure; only days from the first-exposure day count (the few pre-exposure hours of that day dilute both arms equally and slightly). The job then writes, per (exp, metric, variant), n, Σx and Σx² (plus DD3's Σy, Σy², Σxy) to the Config DB: a few numbers per row, enough for any per-user mean and variance
- **Late data:** the job starts when the day's partitions are complete (events land within 2 h at 99.9%); later events are ignored for that day. Each run overwrites its own date partition, so a rerun is idempotent

**Size:** Kafka: 350k/s × 100 B = 35 MB/s at peak, 64 partitions; 1 TB/day × 3 days × 3 replicas ≈ 9 TB. Assignment: \~300M users seen over an experiment's weeks × \~30 experiments ≈ 10B rows; with running x and pre-period y for \~10 metrics, \~190 B each ≈ 1.9 TB, rewritten daily in \~30 min on 100 cores (\~10 MB/s per core). User-day metrics: 200M users × \~20 metrics ≈ 4B rows × 24 B ≈ 100 GB/day. Results: 1,000 × \~10 metrics × 3 variants = 30k rows/day

**When things fail:** Kafka unreachable → the SDK keeps 10k events, then drops and counts; the loss is the same in every variant unless the treatment itself breaks logging, which the SRM check catches (DD3). The Spark job fails → rerun; the page shows "as of" the last good day. A loader falls behind → the job waits for complete partitions; an alert fires after 4 h

**Trade-off:** I chose a daily batch join over a streaming join for all metrics, because it's exact, recomputable from S3, and builds the per-user tables once for 1,000 experiments. Streaming every metric is better for experiments that last hours (headlines); I'd stream those few metrics, as DD4 does for guardrails.

**In the interview:** "The SDK drops repeat exposures with a one-hour LRU, cutting 50 billion calls to 10 billion exposures, and sends batches to Kafka every second; loaders write hourly Parquet to S3. The daily Spark job does three things. It merges exposures into an assignment table keeping each user's first exposure, so duplicates don't matter; a user seen in two variants is dropped. It builds per-user daily metrics once, shared by all experiments. And it joins the two, both bucketed by user_id so there's no shuffle, counting only days from first exposure. Out come n, sum and sum of squares per variant per metric, which is all the stats need. If Kafka is down, the SDK buffers 10k events then drops and counts; loss in both arms is fine, and a biased loss shows up in the SRM check. I chose batch over streaming because it's exact and recomputable. Here I'd do the math: 350k exposures a second at 100 bytes is 35 MB/s, and 10B assignment rows at 190 bytes, with running totals and pre-period values, is 1.9 TB, about 30 minutes on 100 cores."

### Step 3 · DD3 Trustworthy statistics: SRM, CUPED, no peeking

![Step 3 · DD3 Trustworthy statistics: SRM, CUPED, no peeking](diagrams/step-3.png)

#### DD3 · Results you can ship on

**Problem:** a split broken by a bug looks like an effect; most metrics are so noisy that a 1% change needs millions of users per arm; teams that check every day and ship the first significant result get far more than 5% false wins

**Changed:** the Analysis job checks the split first, adjusts each metric with its pre-experiment value, and marks results final only at a planned end date; the Experiment service fixes the users-per-arm target at creation and updates the date at each ramp

- **Delta and CI:** from n, Σx, Σx² per variant: mean, variance, delta = mean_T − mean_C, 95% CI from the normal approximation (n is large). Every metric is a per-user sum or mean, because the user is the random unit
- **SRM:** a chi-square test of users per variant against the configured weights. p < 0.001 → every metric is hidden behind "SRM: don't trust". Usual causes: the treatment crashes before logging, a redirect drops users, bot filtering differs. Users seen in two variants (DD2) are flagged the same way
- **CUPED:** y = the same metric for that user in the 14 days before the experiment started (0 for new users). θ = cov(x, y) / var(y), pooled across variants; report x − θ(y − ȳ). Variance falls by (1 − ρ²): ρ = 0.7 halves it, so the same power needs half the users. Σxy needs each user's y beside the running x, so y lives in the assignment row: for each start date the job builds a pre-period table once (14 days of user-day metrics → \~300M users × 20 metrics × 8 B ≈ 50 GB) and keeps it while those experiments run; a user's y is filled when their assignment row is created, and Σy, Σy², Σxy are recomputed daily with Σx
- **No peeking:** at creation the Experiment service fixes the users-per-arm target, from which the end date (rounded up to whole weeks) follows and is recomputed at each ramp, since the ramp sets how fast users arrive; the target comes from the primary metric's history and the owner's mde δ (n ≈ 16σ²/δ² per arm for 5% significance and 80% power). The page shows daily numbers as "preliminary" and makes the ship decision only at the end date. Guardrails, watched all the time, use a sequential test instead (DD4)
- **Many metrics:** the primary metric is declared before start; other metrics are shown with Benjamini–Hochberg correction, so with \~10 metrics, one lighting up by chance isn't read as a win

**Size:** for 1% lift on a metric whose standard deviation is 3× its mean: 16 × 9 ÷ 0.0001 = 1.44M users per arm; with CUPED at ρ = 0.7, × 0.51 ≈ 0.73M. SRM: a 50/50 split with 1,003,000 vs 997,000 users gives chi-square = 2 × 3,000² ÷ 1,000,000 = 18, p ≈ 0.00002, flagged. Pre-period read: 14 × 100 GB = 1.4 TB, once per start date; \~30 start dates in flight × 50 GB ≈ 1.5 TB kept

**When things fail:** SRM flagged → results hidden, the owner is told the likely causes, the experiment keeps running so they can debug. Too few users at the end date → the page says "underpowered" instead of "no effect". A metric definition changes → results for that metric are recomputed from S3 from the experiment's start

**Trade-off:** I chose CUPED on the same metric's pre-period plus a fixed horizon, because it's cheap (one stored value per user-metric and three extra sums), easy to explain, and lets daily numbers be shown safely. Sequential tests for every metric are better when teams must stop early to save traffic; CUPAC (an ML-predicted covariate) is better when most users are new and have no history.

**In the interview:** "The stats run from n, sum and sum of squares per variant, so any mean, delta and CI is cheap; every metric is per user, because the user is the random unit. First, a sample ratio mismatch check: chi-square of users per variant against the weights, and if p is under 0.001 we hide every metric, because a broken split looks like an effect. Second, CUPED: subtract theta times the user's same metric from the 14 days before the start, stored in their assignment row when they first show up. With correlation 0.7, variance halves, so experiments need half the users. Third, peeking: at creation we fix users per arm, and the end date follows and updates at each ramp; daily numbers are marked preliminary and the decision is made only at the end. Guardrails, watched continuously, use a sequential test instead. I'd use CUPAC if most users were new. Here I'd do the math: for 1% lift with a standard deviation 3 times the mean, 16 times 9 over 0.0001 is 1.44M users per arm, and CUPED cuts it to about 0.73M."

### Step 4 · DD4 Guardrails: streaming totals, sequential test, auto-stop

![Step 4 · DD4 Guardrails: streaming totals, sequential test, auto-stop](diagrams/step-4.png)

#### DD4 · Stop a harmful experiment within minutes

**Problem:** an experiment that crashes the app or cuts revenue for 10% of users can't wait a day for the nightly job; but a guardrail checked every few minutes with a normal test stops many healthy experiments by chance

**Added:** a Flink job keeps running totals for \~10 guardrail metrics from Kafka and runs a sequential test every 5 minutes; the Experiment service stops an experiment with a conditional update

- **State per user:** keyed by user_id, the list of (exp, variant, first_ts, value per guardrail) from exposures; an entry lives until its experiment stops. A guardrail event for that user updates each of their experiments where ts ≥ first_ts. Every guardrail event is also kept for 5 min in that user's state, so an exposure that arrives after it (a crash can beat the exposure batch) still counts it, for that experiment only. When a user's value goes from x to x + v, the variant's totals add Σx += v and Σx² += 2xv + v², so mean and variance per variant stay exact without rescanning users. A new exposure adds 1 to the variant's n
- **Totals per variant:** one variant's users are spread over all 32 slots, so each slot sums its changes (n, Σx, Σx²) and every 10 s sends them to a second step of the same job, keyed by exp_id. That step holds the running totals, runs the test and upserts the results; both steps read max_harm, weights and status from the same S3 snapshot the SDKs poll
- **Test:** every 5 minutes, per (exp, guardrail), an always-valid sequential test (mSPRT) on treatment vs control; checking 288 times a day doesn't raise false stops. Stop when harm beyond the guardrail's max_harm has always-valid p < 0.01 with at least 1,000 users per arm. A streaming SRM check alerts the owner too, since a crash before logging shows up there first
- **Stop:** Flink calls PATCH /experiments/{id} {status: stopped, reason}; the Experiment service runs UPDATE experiment SET status = stopped WHERE id = ? AND status = running and bumps config_version; a repeat call matches 0 rows and does nothing. The next snapshot sends everyone to the default, and the owner is paged. Restarting needs the owner to acknowledge the guardrail
- **Only guardrails:** \~10 metrics with simple sums (crash, error, revenue, latency over a threshold); everything else stays in the daily batch, which also re-checks guardrails exactly and alerts if the two disagree

**Size:** input: 350k exposures/s + guardrail events, \~5% of 20B/day = 1B/day (\~35k/s peak) ≈ 400k events/s ÷ \~20k per core ≈ 20 cores, 32 slots with headroom. State: \~300M users seen over an experiment's life × 30 entries × \~100 B (ids, first_ts, 10 guardrail values × 8 B) ≈ 900 GB in RocksDB on local SSD, \~28 GB per slot; entries are cleared when their experiment stops. Output: 1,000 experiments × 3 variants × 10 guardrails = 30k rows per 5 min ≈ 100 upserts/s. Time to stop: 5 min window + 30 s publish + 30 s poll ≈ 6 min once there is enough data

**When things fail:** Flink restarts → it reloads the last checkpoint (every 1 min, in S3, only what changed, since the full state is \~900 GB) and replays Kafka from there; results are full cumulative values upserted, so a replay rewrites the same rows. Flink is down → no auto-stop; the daily batch still checks guardrails, and an alert fires when lag passes 15 min. Late mobile events → they land in a later window; cumulative totals are still right. A false stop → rare at p < 0.01 always-valid; the owner can restart after review

**Trade-off:** I chose streaming only \~10 guardrails with a sequential test, because it's the one place minutes matter, and running totals keep it small. An hourly Spark run on the same tables is simpler and fine if a 1–2 h detection is acceptable; I'd stream more metrics only if teams ran experiments shorter than a day.

**In the interview:** "Only about 10 guardrail metrics get a streaming path. A Flink job keyed by user_id keeps the user's experiments and first exposure time. When a crash or revenue event arrives after exposure, the user's value goes from x to x plus v, and the variant adds v to its sum and 2xv plus v squared to its sum of squares, so mean and variance stay exact. Those changes flow to a second step keyed by experiment, which holds the totals and every 5 minutes runs an always-valid sequential test, because checking 288 times a day with a normal one would stop healthy experiments by chance. On significant harm, with at least 1,000 users per arm, it calls the Experiment service, whose conditional update from running to stopped makes a repeat harmless; the next snapshot sends everyone to the default. If Flink is down, the daily batch still checks guardrails. An hourly batch is fine if two hours is acceptable. Here I'd do the math: about 400k events a second at 20k per core is 20 cores, and stopping takes about 6 minutes, mostly the 5-minute window."
