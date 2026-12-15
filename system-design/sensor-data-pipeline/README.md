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

- POST /logs {log_id, car_id, chunks: [idx, sha256, size], events} → {missing chunk idxs, upload URLs}
- PUT {upload URL} chunk bytes, with sha256 header · POST /logs/{log_id}/complete → verified, or still missing
- POST /reprocess {label_version, filter} → backfill_id
- POST /search {time range, polygon, tags, attributes, similar_to?, label_version?} → segments and scenarios, paged
- POST /datasets/{name}/versions {query or segment list, label_version} → {version, state: pending | ready}; manifest uri and hash once ready

### Entities

- **log** (relational DB): log_id, car_id, drive_id, start/end time, manifest uri, received bitmap (one bit per chunk), state (uploading / verified / verified with gaps)
- **segment**: segment_id (log_id + start offset), time range, byte range in the log, geo cells, 1 Hz GPS track
- **task** (relational DB): (segment_id, stage, version) PK, priority, state (queued / leased / done / failed), attempt, lease_until, failures, output key
- **label_version**: name → stage versions (e.g. perception v7 + mining v3), state (backfilling / current / retired)
- **scenario** (columnar table): segment_id, time range, type, attributes, geo cell, label_version
- **dataset_version** (relational DB): (name, version), query, segment list, label_version, state (pending / ready / retired), manifest uri, content hash, created_by

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · ingest:** the depot server copies the car's log and uploads it as one file

**Core 2 · index:** the script reads the log's GPS track and writes time and place per log

**Core 3 · process:** a nightly script decodes each log, runs the models and writes every detection and scenario as rows

**Core 4 · search and datasets:** engineers query the database; a dataset is the result of a saved query

**Why start here:** the simplest thing that meets every functional requirement; then fix the problems one by one

**Problems:**

1. A 4 TB upload that fails at 90% starts over, a flipped bit is never noticed, and a disengagement waits behind a full day of routine driving
2. One script per log can't keep up with 2 PB/day, a crash reruns the whole log, and a new model either overwrites old labels or needs a full rerun
3. \~60B detection rows a day make search by place and scenario slow, and a saved query returns different clips after reprocessing, so training isn't reproducible

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Ingest terabytes from depots

![Step 1 · DD1 Ingest terabytes from depots](diagrams/step-1.png)

#### DD1 · Every byte arrives once, checked end to end, important parts first

**Problem:** one huge file can't resume, nothing checks the bytes end to end, and everything waits in one line

**Changed:** hashing at the source, chunk-level resumable upload from the docked drive, a received bitmap per log, and the drive is the buffer until the cloud confirms

- **At the source:** the logger writes the day's log as 64 MB chunks and computes each chunk's sha256 while recording; it writes a manifest (chunk list, hashes, sensor config, a time index of byte offset per second, so the ingest service can cut 20 s segments and insert their tasks without reading the log) and event markers (disengagement, driver button, hard braking)
- **Drive swap:** the car gets an empty drive and leaves; the full drive goes into a dock slot in the depot's upload rack. No copy to a depot server: the drive itself is the buffer, so the depot needs no extra storage
- **Resumable:** the uploader posts the manifest; the ingest service answers with the chunks not yet set in the log's bitmap and an upload URL per chunk. Each chunk is its own object (key log_id/idx), so any chunk retries alone and there is no part-count limit; a repeated PUT writes the same bytes to the same key
- **Checksums:** each upload URL is signed with that chunk's sha256 from the manifest and every PUT carries it; the object store recomputes it and rejects a mismatch, and only a stored chunk's write event makes the ingest service set the bit. When all bits are set the log is verified and the drive is released for wiping. A hash computed on the car and checked in the cloud covers the drive, the rack, the network and the store
- **Order:** the chunks covering an event's window go first (its 20 s segment plus one on each side, so every segment is whole), with the small GPS/IMU stream; once an event's chunks are in, the ingest service inserts its segments' tasks at flagged priority, so they are processed at once. Then the oldest drive first, which frees drives soonest; the rest of the log's tasks are inserted when it is verified (the task PK makes a repeat insert a no-op)
- **Bandwidth:** each depot has a 40 Gbps link used only by the uploader, which keeps it full with \~64 parallel PUTs and backs off on errors

**Size:** a depot's day is 50 × 4 TB = 200 TB; at \~35 Gbps usable that takes 200 TB × 8 ÷ 35 Gbps ≈ 46,000 s ≈ 13 h. Events: \~20 per car-day × 60 s = 3 segments × 2.8 GB ≈ 8.4 GB each, \~170 GB per car, 8.4 TB per depot ≈ 32 min even if all 50 cars dock at once. Chunks: 4 TB ÷ 64 MB = 62,500 per log (bitmap 7.8 KB); fleet 31M chunks/day ≈ 680 PUTs/s while depots upload (10 × 35 Gbps ÷ 64 MB); cloud ingest 2 PB/day ≈ 185 Gbps. Each car rotates 3 drives, so a drive must be free \~48 h after docking: \~35 h of slack beyond the normal 13 h

**When things fail:** link down → drives stay docked and the backlog drains at full rate once it's back; for an outage longer than the slack, drives are shipped to the cloud site and uploaded there with the same manifest and bitmap. A chunk whose hash never matches (bad sector) is marked bad after 3 tries and the segments it touches are flagged; the log is "verified with gaps", and its drive is parked, not wiped, until an operator re-reads it or accepts the loss. An uploader crash loses nothing: the bitmap says where to resume

**Trade-off:** I chose drive swap plus a dedicated depot link because data reaches the cloud the same night and cars leave in minutes. Shipping drives to the data center carries more bytes per dollar but adds days of delay; I'd ship drives for depots where a fast link costs more than shipping, and as the fallback for long outages.

**In the interview:** "The logger writes 64 MB chunks and hashes each one while recording. At the depot the car swaps drives; the full drive docks and is itself the buffer. The uploader posts the manifest and gets back only the chunks missing from the log's bitmap, each URL signed with its sha256, so the store rejects a mismatch; only a stored chunk sets its bit. A drive is wiped only when every bit is set. Event windows go first and get flagged processing priority; then the oldest drive. A chunk that never matches is marked bad after 3 tries and the drive is parked, not wiped, for an operator. I chose drive swap plus a 40 Gbps link over shipping drives because data lands the same night; I'd ship where a link costs more, or for long outages. Here I'd do the math: a depot's day is 200 TB, at 35 Gbps about 13 hours; events alone take about 32 minutes; 3 drives per car leave about 35 hours of slack."

### Step 2 · DD2 Processing at scale, and reprocessing

![Step 2 · DD2 Processing at scale, and reprocessing](diagrams/step-2.png)

#### DD2 · A crash costs one segment, a new model reruns only what it must

**Problem:** whole-log jobs make a crash expensive, and labels without a version can't coexist with a new model's labels

**Changed:** logs are split into 20 s segments; each (segment, stage, version) is a task leased from one table; outputs are keyed by version, and a label version is promoted only after its backfill passes checks

- **Stages:** index (CPU: the segment's GPS → geo cells and 1 Hz track; segments were already cut from the manifest's time index) → perceive (GPU: hardware-decode the 8 camera streams, run detection, tracking and lidar models at 10 Hz) → mine (CPU: rules over tracks find scenarios, plus one embedding per segment) → publish (CPU: write the segment's search rows as a file at its output key; every few minutes a commit adds the files of newly done publish tasks to the tables once, DD3). Finishing a task inserts the next stage's task in the same transaction
- **Leases:** workers claim a task with a conditional update (state queued or lease expired → leased, attempt + 1, lease 5 min, renewed by heartbeat), as in Batch Inference. Priority: flagged events, then fresh data, then backfill; fresh work preempts backfill, so in the evening rush it can use all 1,000 GPUs
- **Idempotent:** the output key is outputs/{stage}/{version}/{segment_id}/{attempt}, and only the current lease holder (matching attempt) marks the task done and records the key. A retry or a slow old worker writes its own key, which nothing points to; a sweeper deletes only keys of done tasks whose attempt isn't the recorded one. A task that is already done is skipped, so rerunning a range is safe
- **Versions:** a label version names one version per stage (perception v7 + mining v3). A downstream task's version includes its inputs' versions, so a new perception model also reruns mining and publish, and a new mining rule reruns only mining and publish, on the old labels
- **Reprocessing:** POST /reprocess inserts tasks at the new version for a filter: segments in live datasets plus recent flagged events, not the whole archive. Old outputs and search rows stay; the new label version becomes current only when its scope is done and its metrics on a fixed eval set beat the old one. Search without a named version reads each segment's newest promoted version, so segments outside the backfill scope stay searchable. The old version's outputs are deleted only for segments that have a newer one and no dataset pin, and their task rows go with them, so a later pin reruns them

**Size:** 720k segments × 4 stages ≈ 2.9M tasks/day ≈ 33/s, easy for a relational DB. GPU: \~60 s per segment (decode \~10 s, models \~50 s) → 720k × 60 s = 43.2M GPU-s/day ÷ 86,400 s ≈ 500 GPUs for fresh data; each reads 2.8 GB per 60 s ≈ 47 MB/s, so 500 × 47 MB/s ≈ 23 GB/s from the object store, the same as the 2 PB/day ingest rate. Labels \~4 MB per segment ≈ 2.9 TB/day. A backfill of 2M segments × 60 s = 120M GPU-s on the other 500 GPUs ≈ 2.8 days; a year of data took 500 GPUs a year, which is why backfills are scoped

**When things fail:** a worker dies → its lease expires and another worker reruns that one segment; a model crashes on some input → the task fails 3 times, is marked failed with its error, and the rest flows on; a new model looks worse → it is never promoted, current stays the old version; GPUs lost → backfill slows first, fresh data keeps its share

**Trade-off:** I chose versioned outputs with scoped backfills over rerunning everything on each model change, because a full rerun of a year costs \~500 GPU-years. A full rerun gives every segment the same labels and is simpler to reason about; I'd switch to it when the archive is small enough to rerun in about a week.

**In the interview:** "I split logs into 20-second segments, and each segment, stage and version is a task leased from one table: index, perceive on GPU, mine, publish. Workers claim with a conditional update and a 5-minute lease, flagged events first, then fresh data, then backfill. The output key includes version and attempt, and only the current lease holder marks it done, so a stale worker's output is never used. A task failing 3 times is marked failed. A downstream version includes its inputs' versions, so a new perception model also reruns mining and publish. Reprocessing is scoped to live datasets and recent events, and the new version becomes current only if it beats the old on a fixed eval set. I chose that over rerunning everything because a year's rerun costs about 500 GPU-years; I'd switch when the archive reruns in about a week. Here I'd do the math: 720k segments at 60 GPU-seconds is 43.2M GPU-seconds a day, about 500 GPUs, and 2.9M tasks a day is about 33 a second."

### Step 3 · DD3 Scenario search and versioned datasets

![Step 3 · DD3 Scenario search and versioned datasets](diagrams/step-3.png)

#### DD3 · Find the right 20 seconds, then freeze it

**Problem:** detection rows are too many to search, and a dataset defined by a live query changes under the training job

**Changed:** search reads small columnar tables of segments and scenarios (per-frame labels stay in files); a dataset version is an immutable manifest with a hash, and pinned data never goes cold

- **Tables:** one row per segment (car, time range, geo cells, 1 Hz GPS track, weather, road type, embedding) and one per scenario (type, attributes such as speed and distance, time range), each tagged with label_version; files partitioned by day and sorted by geo cell, appended by the publish stage every few minutes
- **Search:** time prunes partitions, a polygon becomes its covering geo cells and then an exact check on the GPS track, tags and attributes are column filters; queries use each segment's newest promoted label version (the current one where backfilled) unless one is named. "More like this clip" computes similarity on the embedding column after the filters
- **Review:** results open in a viewer that streams just that segment's byte range from the raw chunks; the engineer drops bad clips and caps clips per scenario type and per place, so one busy intersection doesn't dominate
- **Dataset version:** saving records at once a dataset_version row with the query, the segment list and the label version; this is the pin, honored by the lifecycle job and the output cleanup. Segments with no labels at that version get tasks; when they finish, the service writes the manifest (segment_id, time range, raw chunk keys and byte ranges, label file keys) and its content hash, and the version is ready, as with a cold restore. Train, validation and test are split by geo cell hash, so the same place isn't in both. Versions are immutable; a new query or label version is a new version, shown as a diff of added and removed clips. Training pins name and version, and checks the hash
- **Retention:** each night the lifecycle job reads the segment lists of all live dataset versions, pending or ready, and moves raw data older than 90 days to cold storage, skipping pinned segments. Saving a version with clips already cold restores them first; the version is ready once they are hot. Retiring a dataset version releases its pins

**Size:** scenarios \~10 per segment → 7.2M/day × \~500 B ≈ 3.6 GB/day; segments 720k/day × \~3 KB (1 KB is a 512-dim fp16 embedding, \~300 B the 20-point GPS track) ≈ 2.2 GB/day; together \~5.8 GB/day ≈ 2.1 TB/year, small. A 30-day scenario search reads 216M rows but only the filtered columns, a few GB → seconds. Unfiltered similarity over a year: 263M × 1 KB ≈ 263 GB, tens of seconds. Raw: 90 days hot = 180 PB; pinned past 90 days, e.g. 5M segments × 2.8 GB = 14 PB. A 1M-clip manifest × \~200 B = 200 MB

**When things fail:** query engine down → saved dataset versions still load, since training reads manifests from the object store; a publish task fails → that segment is just missing from search until its retry, and the task table shows it; a segment deleted for legal reasons → new versions exclude it, and old versions that contain it are listed for their owners to rebuild

**Trade-off:** I chose to keep embeddings as a column and compute similarity after the filters, because almost every search filters by time, place or tag first and that leaves few rows. A separate vector index, as in [Vector Database](../ai-vector-database/README.md), answers unfiltered "find similar" across years in milliseconds; I'd add one when those searches become common.

**In the interview:** "Search reads two small columnar tables, one row per segment and one per scenario, partitioned by day and sorted by geo cell. Time prunes partitions, a polygon becomes geo cells plus an exact GPS check, and 'more like this' computes similarity on the embedding column after the filters. Saving a dataset version records the query, segment list and label version at once, which pins it; then the service writes a manifest with a content hash that training checks. The nightly lifecycle job moves raw data past 90 days to cold storage but skips pinned segments, and a version with cold clips restores them first. If the query engine is down, training still loads manifests from the object store. I chose an embedding column over a separate vector index because nearly every search filters first; I'd add one when unfiltered similarity becomes common. Here I'd do the math: about 5.8 GB a day, 2.1 TB a year; a 30-day search reads a few GB of columns, seconds."
