# Sensor Data Pipeline · system design, step by step

**Company tags:** `NVIDIA`

PDF: [sensor-data-pipeline.pdf](sensor-data-pipeline.pdf)

> Part 2 · Design: each car's logger cuts its log into 64 MB chunks and hashes them while recording; at the depot the drive stays docked and an uploader sends only the chunks the cloud is missing, flagged events first, and the drive is wiped only after every chunk's hash matches in the cloud; the log is split into 20 s segments, and every (segment, stage, version) is one leased task whose output is keyed by version, so a retry is harmless and a new model is a scoped backfill next to the old labels; search runs SQL over small columnar tables partitioned by day and geo cell, and a dataset is a frozen, hashed manifest that pins a label version and keeps its raw data hot

Leasing tasks and recording each result once work as in [Batch Inference](../ai-batch-inference/README.md) and [Image Processing Service](../image-processing-service/README.md), and versioned manifests that training pins as in [Pretraining Data Pipeline](../ai-pretraining-data/README.md); this design focuses on what differs: terabytes per car arriving at depots, GPU stages that must rerun when a model changes, and finding the right 20 seconds in petabytes of driving.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. Move every car's logs (camera, lidar, GPS/IMU; terabytes per car per day) from the depot to the cloud, complete and uncorrupted
2. Index each log by car, time and location
3. Process logs: decode, run perception models to auto-label, extract scenarios (cut-ins, close pedestrians, hard braking, disengagements); rerun when a model changes
4. Engineers search by time, place, scenario and labels, and save results as versioned datasets for training

Below the line: human labeling, blurring faces and plates, training itself, the onboard logger, simulation and replay

### Non-functional requirements

- **No silent loss or corruption:** a drive is wiped only after the cloud holds every chunk with a matching hash, or an operator has accepted an unreadable chunk as lost (its segments stay flagged)
- **Fresh enough:** flagged events searchable within \~1–2 h of the car docking; a full day's data processed within 24 h
- **Reproducible:** a dataset version always returns the same clips and the same labels
- **Cost:** GPUs and storage are the cost; each segment runs once per model version, and backfills are scoped
- **Scale (assumed):** 500 test cars, 10 depots (50 cars each); 8 h of driving per car per day, 8 cameras + 2 lidars ≈ 4 TB/car/day (\~140 MB/s while driving) → 2 PB/day; 20 s segments → 720k segments/day of \~2.8 GB each; \~100 engineers, a few hundred searches per hour

### API

- POST /logs {log_id, car_id, chunks: [idx, sha256, size], time index, sensor config, events} → {missing chunk idxs, upload URLs for the next \~1k}
- POST /logs/{log_id}/urls {idxs} → upload URLs for the next batch
- PUT {upload URL} chunk bytes, with sha256 header · POST /logs/{log_id}/complete {bad_idxs?} → verified, verified with gaps, or still missing
- POST /reprocess {label_version, filter} → backfill_id
- POST /search {time range, polygon, tags, attributes, label_version?} → segments and scenarios, paged
- POST /datasets/{name}/versions {query or segment list, label_version} → {version, state: pending | ready} · GET /datasets/{name}/versions/{v} → state, and the manifest uri and content hash once ready · DELETE /datasets/{name}/versions/{v} → retired

### Entities

- **log** (relational DB): log_id, car_id, start/end time, manifest uri, received bitmap (one bit per chunk), state (uploading / verified / verified with gaps)
- **segment** (relational DB, a row the control API inserts with the segment's first task): segment_id (log_id + start offset), time range, byte range in the log, damaged flag; the index stage's geo cells and 1 Hz GPS track go into DD3's columnar segment table, the search copy
- **task** (relational DB): (segment_id, stage, version) PK, priority, state (queued / leased / done / failed), attempt, lease_until, failures, output key
- **label_version**: name → stage versions (e.g. perception v7 + mining v3), state (backfilling / current / retired)
- **scenario** (columnar table): segment_id, time range, type, attributes, geo cell, label_version
- **dataset_version** (relational DB): (name, version), query, segment list, label_version, state (pending / ready / retired), manifest uri, content hash

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · ingest:** the depot server copies the car's log and uploads it as one file

**Core 2 · index:** the script reads the log's GPS track and writes time and place per log

**Core 3 · process:** a nightly script decodes each log, runs the models and writes every detection and scenario as rows

**Core 4 · search and datasets:** engineers query the database; a dataset is the result of a saved query

**Why start here:** the simplest design that covers the core flows; then fix the problems one by one

**Problems:**

1. A 4 TB upload that fails at 90% starts over, a flipped bit is never noticed, and a disengagement waits behind a full day of routine driving
2. One script per log can't keep up with 2 PB/day, a crash reruns the whole log, and a new model either overwrites old labels or needs a full rerun
3. \~60B detection rows a day make search by place and scenario slow, and a saved query returns different clips after reprocessing, so training isn't reproducible

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Ingest terabytes from depots

![Step 1 · DD1 Ingest terabytes from depots](diagrams/step-1.png)

#### DD1 · Every byte arrives once, checked end to end, important parts first

**Problem:** one huge file can't resume, nothing checks the bytes end to end, and everything waits in one line

**Changed:** hashing at the source, chunk-level resumable upload from the docked drive, and a received bitmap per log in a new control API; the drive is the buffer until the cloud confirms

- **At the source:** the logger writes the day's log as 64 MB chunks and computes each chunk's sha256 while recording; it writes a manifest (chunk list, hashes, sensor config, and a time index of byte offset per second, so the control API can cut 20 s segments and insert their tasks without reading the log) and event markers (disengagement, driver button, hard braking)
- **Drive swap:** the car leaves with an empty drive; the full one docks in the depot's upload rack and is itself the buffer, with no copy to a depot server
- **Resumable and checked:** the uploader posts the manifest; the control API answers with the chunks not yet set in the log's bitmap and upload URLs for the next \~1k of them, each signed with that chunk's sha256; the uploader asks for more as it goes (POST /logs/{log_id}/urls), so a 62,500-chunk log never gets one huge response or URLs that expire mid-upload. Each chunk is its own object (log_id/idx), so it retries alone and a repeated PUT rewrites the same bytes. The object store recomputes the hash and rejects a mismatch, and only a stored chunk's write event sets the bit. When all bits are set the log is verified and the drive can be wiped; a hash made on the car and checked in the cloud covers drive, rack, network and store
- **Order:** an event's window goes first (its segment plus one on each side), with the GPS/IMU stream, and once those chunks are stored its tasks are inserted at flagged priority; then the oldest drive, which frees drives soonest; the rest of the log's tasks are inserted when it is verified (the task PK makes a repeat a no-op). The uploader keeps the depot's dedicated 40 Gbps link full with \~64 parallel PUTs

**Size:** a depot's day is 50 × 4 TB = 200 TB; at \~35 Gbps usable that is ≈ 46,000 s ≈ 13 h. Events: \~20 per car-day × 3 segments × 2.8 GB ≈ 170 GB per car, 8.4 TB per depot ≈ 32 min even if all 50 cars dock at once. Chunks: 62,500 per log (bitmap 7.8 KB); cloud ingest 2 PB/day ≈ 185 Gbps. Each car rotates 3 drives, so a drive must be free \~48 h after docking: \~35 h of slack

**When things fail:** link down → drives stay docked and the backlog drains at full rate once it's back. A chunk that never matches (bad sector) is marked bad after 3 tries and its segments are flagged; the log is "verified with gaps" and the drive is parked, not wiped, until an operator re-reads it or accepts the loss. An uploader crash loses nothing: the bitmap says where to resume

**Trade-off:** I chose drive swap plus a dedicated depot link because data reaches the cloud the same night and cars leave in minutes. Shipping drives to the data center carries more bytes per dollar but adds days of delay; I'd ship drives for depots where a fast link costs more than shipping, and for outages longer than the slack.

**In the interview:** "The logger writes 64 MB chunks and hashes each one while recording. At the depot the car swaps drives; the full drive docks and is itself the buffer. The uploader posts the manifest and gets back only the chunks missing from the log's bitmap, each URL signed with its sha256, so the store rejects a mismatch; only a stored chunk sets its bit. A drive is wiped only when every bit is set. Event windows go first and get flagged processing priority; then the oldest drive. A chunk that never matches is marked bad after 3 tries and the drive is parked, not wiped, for an operator. I chose drive swap plus a 40 Gbps link over shipping drives because data lands the same night; I'd ship where a link costs more, or for long outages. Here I'd do the math: a depot's day is 200 TB, at 35 Gbps about 13 hours; events alone take about 32 minutes; 3 drives per car leave about 35 hours of slack."

### Step 2 · DD2 Processing at scale, and reprocessing

![Step 2 · DD2 Processing at scale, and reprocessing](diagrams/step-2.png)

#### DD2 · A crash costs one segment, a new model reruns only what it must

**Problem:** whole-log jobs make a crash expensive, and labels without a version can't coexist with a new model's labels

**Changed:** each (segment, stage, version) is a task leased from one table by GPU and CPU workers; outputs keyed by version; POST /reprocess on the control API starts a scoped backfill

- **Stages:** index (CPU: the segment's GPS → geo cells and 1 Hz track) → perceive (GPU: hardware-decode the 8 camera streams, run detection, tracking and lidar models at 10 Hz) → mine (CPU: rules over tracks find scenarios) → publish (CPU: write the segment's search rows as a file for DD3's tables). Finishing a task inserts the next stage's task in the same transaction
- **Leases:** workers claim a task with a conditional update (state queued or lease expired → leased, attempt + 1, 5 min lease renewed by heartbeat). Priority: flagged events, then fresh data, then backfill; fresh work preempts backfill, so in the evening rush it can use all 1,000 GPUs
- **Idempotent:** the output key is outputs/{stage}/{version}/{segment_id}/{attempt}, and only the current lease holder (matching attempt) marks the task done and records the key. A retry or a slow old worker writes its own key, which nothing points to; a cleanup task on the CPU workers deletes keys of done tasks whose attempt isn't the recorded one
- **Versions and reprocessing:** a label version names one version per stage (perception v7 + mining v3); a downstream task's version includes its inputs' versions, so a new perception model also reruns mining and publish. POST /reprocess inserts tasks at the new version for a filter: segments in live datasets plus recent flagged events, not the whole archive. The new version becomes current only when its scope is done (a failed segment keeps its old labels) and it beats the old one on a fixed eval set. Search reads each segment's newest promoted version, so segments outside the scope stay searchable

**Size:** 720k segments × 4 stages ≈ 2.9M tasks/day ≈ 33/s, easy for a relational DB. GPU: \~60 s per segment (decode \~10 s, models \~50 s) → 720k × 60 s = 43.2M GPU-s/day ÷ 86,400 s ≈ 500 GPUs of fresh work at 100%; fresh preempts backfill across all 1,000, so fresh uses about half on average, but \~920 during the \~13 h upload window, and backfill runs mostly in the other \~11 h; each GPU reads 2.8 GB per 60 s, so 500 busy GPUs read \~23 GB/s. A backfill of 2M segments × 60 s = 120M GPU-s on the \~500 GPUs fresh work leaves ≈ 2.8 days; a year of data took 500 GPUs a year, which is why backfills are scoped

**When things fail:** a worker dies → its lease expires and another worker reruns that one segment; a model crashes on some input → after 3 tries the task is marked failed with its error, and the rest flows on; a new model looks worse → it is never promoted; GPUs lost → backfill slows first, fresh data keeps its share

**Trade-off:** I chose versioned outputs with scoped backfills over rerunning everything on each model change, because a full rerun of a year costs \~500 GPU-years. A full rerun gives every segment the same labels and is simpler; I'd switch to it when the archive is small enough to rerun in about a week.

**In the interview:** "I split logs into 20-second segments, and each segment, stage and version is a task leased from one table: index, perceive on GPU, mine, publish. Workers claim with a conditional update and a 5-minute lease, flagged events first, then fresh data, then backfill. The output key includes version and attempt, and only the current lease holder marks it done, so a stale worker's output is never used. A task failing 3 times is marked failed. A downstream version includes its inputs' versions, so a new perception model also reruns mining and publish. Reprocessing is scoped to live datasets and recent events, and the new version becomes current only if it beats the old on a fixed eval set. I chose that over rerunning everything because a year's rerun costs about 500 GPU-years; I'd switch when the archive reruns in about a week. Here I'd do the math: 720k segments at 60 GPU-seconds is 43.2M GPU-seconds a day, about 500 GPUs, and 2.9M tasks a day is about 33 a second."

### Step 3 · DD3 Scenario search and versioned datasets

![Step 3 · DD3 Scenario search and versioned datasets](diagrams/step-3.png)

#### DD3 · Find the right 20 seconds, then freeze it

**Problem:** detection rows are too many to search, and a dataset defined by a live query changes under the training job

**Changed:** a SQL query engine over small columnar tables of segments and scenarios (per-frame labels stay in files); a dataset version is an immutable manifest with a hash, saved by the control API; pinned data never goes cold

- **Tables:** one row per segment (car, time range, geo cells, 1 Hz GPS track, weather, road type) and one per scenario (type, attributes such as speed and distance, time range), each tagged with label_version; files partitioned by day and sorted by geo cell, which a CPU-worker task commits from newly published files every few minutes, each file once (each table commit records the publish tasks it added, so a retry or a late-finishing task is neither doubled nor skipped)
- **Search:** time prunes partitions, a polygon becomes its covering geo cells and then an exact check on the GPS track, tags and attributes are column filters; queries use each segment's newest promoted label version unless one is named.
- **Dataset version:** saving records at once a dataset_version row with the query, the segment list and the label version; this row is the pin. Segments with no labels at that version get tasks; when each is done or failed, the control API writes the manifest (segments, raw chunk byte ranges, label file keys, and the failed segments it left out) and its content hash, and the version moves pending → ready (one retired meanwhile stays retired). Versions are immutable. Training pins name and version, and checks the hash
- **Retention:** a nightly task on the CPU workers reads the segment lists of all live dataset versions and moves raw data older than 90 days to cold storage, skipping pinned segments. A version with cold clips restores them first; retiring a version releases its pins

**Size:** scenarios \~10 per segment → 7.2M/day × \~500 B ≈ 3.6 GB/day; segments 720k/day × \~2 KB ≈ 1.4 GB/day; together \~5 GB/day ≈ 1.8 TB/year, small. A 30-day scenario search reads 216M rows but only the filtered columns, a few GB → seconds. Raw: 90 days hot = 180 PB; pinned past 90 days, e.g. 5M segments × 2.8 GB = 14 PB

**When things fail:** query engine down → saved dataset versions still load, since training reads manifests from the object store; a publish task fails → that segment is just missing from search until its retry, and the task table shows it

**Trade-off:** I chose a SQL engine on small columnar tables over a search index because every search filters by time, place, tag or scenario and reads only a few columns. A search index is better for free-text or ranked search; if engineers ask for find-similar clips, I'd add an embedding column first and a vector index, as in [Vector Database](../ai-vector-database/README.md), when unfiltered similarity becomes common.

**In the interview:** "Search reads two columnar tables, one row per segment and one per scenario, partitioned by day and sorted by geo cell. Time prunes partitions, a polygon becomes geo cells plus an exact GPS check, and tags and attributes are column filters, using each segment's newest promoted label version unless one is named. Saving a dataset version records the query, segment list and label version, which pins it; then the control API writes a manifest with a content hash that training checks. A nightly task moves raw data past 90 days to cold storage but skips pinned segments, and a version with cold clips restores them first. If the query engine is down, training still loads manifests. I chose a SQL engine on columnar tables over a search index because every search filters by time, place, tag or scenario; a search index fits free-text or ranked search. Here I'd do the math: about 5 GB a day, 1.8 TB a year; a 30-day search reads a few GB of columns, seconds."
