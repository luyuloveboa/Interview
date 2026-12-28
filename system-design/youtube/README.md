# YouTube · system design, step by step

**Company tags:** `OpenAI` `Netflix`

Whiteboard (Claude artifact): https://claude.ai/artifact/XmoQtLQpRX4Rbctkhs67SG · PDF: [youtube.pdf](youtube.pdf)

> Part 2 · Design: clients upload in resumable parts straight to S3; a workflow transcodes segments in parallel into an adaptive bitrate ladder; players stream segments from a CDN

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. Users can upload videos (up to 256 GB or 12 hours)
2. Users can watch videos, with playback adapting to their network speed
3. Users can see a video's details (title, description, uploader) and its processing status

Below the line: sharing controls beyond public / unlisted / private, search, recommendations, comments and likes, live streaming, view counts, copyright detection (Content ID), monetization

### Non-functional requirements

- **Available over consistent:** a new video may take minutes to become watchable; watching must keep working when uploads or processing are degraded
- **Large, unreliable uploads:** a 100 GB upload over a flaky connection must resume where it stopped, not restart
- **Fast playback:** video starts in < 2 s (p95) and rarely buffers, on networks from 3G to fiber
- **Durable:** an uploaded video is never lost
- **Scale:** \~1M uploads/day (avg \~10 min, \~1 GB raw → \~1 PB raw/day); \~5B views/day ≈ 60k starts/s; at \~10 min per view and \~3 Mbps, \~35M concurrent streams ≈ \~100 Tbps of egress

### API

**Core**

- POST /videos {title, description, visibility, size} → video_id, upload_id
- POST /videos/{id}/upload-urls {parts: [{n, checksum}]} → a presigned S3 URL per part (\~1 h) that signs that part's checksum
- GET /videos/{id}/upload-status → parts already received (to resume)
- POST /videos/{id}/complete {parts: [{n, etag}]} → status = processing
- GET /videos/{id} → title, description, uploader, status, manifest_url (CDN URL when ready; for a private video also a signed CDN cookie, the CDN being a subdomain of the API's, or a path token for apps)
- The player then GETs the manifest and media segments from the CDN

**Below the line**

- GET /search?q=, POST /videos/{id}/comments

Auth: user session; uploads need a logged-in user; private videos need a signed CDN cookie (or token)

### Entities

**Core**

- **video**: video_id PK, uploader_id, title, description, visibility (public / unlisted / private), status (uploading / processing / ready / failed), status_at, upload_id, raw_key, manifest_key, thumbnail_key
- **raw file**: the original upload in S3 (multipart, one object per video)

**Used by the deep dives**

- **segment** (DD2, DD3): a 2 s piece of one rendition (one resolution × bitrate × codec, e.g. 720p H.264), starting on a keyframe; its own small fMP4 object in S3 (after one init segment per rendition)
- **manifest** (DD3): HLS/DASH playlists: the master lists renditions, each media playlist lists that rendition's segments

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · upload:** the client sends the file to the Video service in one HTTP request; it stores the file in S3 and writes a video row (status ready) to Video metadata DB

**Core 2 · watch:** the client asks the Video service for the video, which streams the original file from S3 (HTTP range requests, so seeking works)

**Core 3 · details:** the Video service reads the video row from the metadata DB

**Why start here:** the shortest path that covers the core flows; make it clear first, then fix problems one at a time

**Problems:**

1. A 100 GB upload through our servers is one long request: any drop restarts it from zero, and every byte passes through the Video service
2. The original is one huge file in one format: a phone on 3G can't play a 4K upload, and some devices can't decode its codec at all
3. Streaming from S3 through our servers can't reach \~100 Tbps or start fast far from the region
4. Every watch reads the metadata DB, and storing every rendition of every video forever is the largest cost

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Resumable uploads straight to S3

![Step 1 · DD1 Resumable uploads straight to S3](diagrams/step-1.png)

#### DD1 · 100 GB over a flaky link

**Problem:** a 100 GB upload through our servers drops and restarts, and puts \~1 PB/day of traffic on the Video service

**Changed:** the client uploads parts directly to S3 with presigned URLs (S3 multipart upload); the Video service only coordinates

- POST /videos creates the video row (status uploading) and starts an S3 multipart upload; the upload_id is stored in the row
- The client cuts the file into 64 MB parts (≤ 10,000 parts ≈ 640 GB) and gets presigned URLs in batches. Parts go straight to S3 with their checksums, several in parallel
- Resume: upload-status lists the parts S3 already has (ListParts); the client sends only the missing ones, and a part sent twice just overwrites itself
- Complete: the idempotency comes from our row, not from S3. If the row is ready, return it. Else call CompleteMultipartUpload (joins the parts without copying; NoSuchUpload with the raw object already in S3 means an earlier call finished it), move the row uploading → processing (conditional) and start processing (DD2); a row already processing just starts it again, which the workflow id = video_id makes a no-op. So the client simply retries complete until it gets an answer
- Cleanup: an S3 lifecycle rule aborts multipart uploads left incomplete after 7 days; a sweeper marks videos still uploading after 7 days as failed, and starts the workflow again for rows in processing for over 1 h (a no-op if it is running), in case the first start was lost and the client never came back

**When things fail:** the Video service is down → uploaded parts stay in S3, and the client resumes from upload-status when it is back

**Trade-off:** I chose presigned multipart uploads to S3 because S3 takes the bandwidth, durability and retries, and resume is just ListParts. Our own chunk-upload service (as in Dropbox) also works and is better when we need dedup, delta sync or scanning bytes in flight; I'd switch if content had to be inspected before it lands.

**In the interview:** "Instead of one long request through our servers, the client uploads straight to S3 with a multipart upload. The client cuts the file into 64 MB parts and sends them in parallel, each signed with its checksum. To resume, upload-status lists the parts S3 already has and the client sends only the missing ones; a part sent twice just overwrites itself. Complete is made idempotent by our row, not S3, so the client retries until it answers. If the Video service is down, the client resumes later; a lifecycle rule aborts uploads left after 7 days, and a sweeper marks them failed and restarts any video stuck in processing. I chose presigned S3 over our own chunk service because S3 takes bandwidth, durability and retries; I'd switch if bytes had to be inspected before they land. Here I'd do the math: 10,000 parts of 64 MB is about 640 GB, above the 256 GB limit, and keeping 1 PB a day off our servers is the point."

### Step 2 · DD2 Fast transcoding into many renditions

![Step 2 · DD2 Fast transcoding into many renditions](diagrams/step-2.png)

#### DD2 · A 1-hour video ready in minutes

**Problem:** transcoding into renditions takes hours on one machine; playback switches to the renditions in DD3

**Added:** Processing workflow (Temporal), Transcode workers, Processed S3 bucket

- On complete, the Video service starts one workflow per video (workflow id = video_id with reuse policy AllowDuplicateFailedOnly: a retried complete never starts a second run; a new run only after a failure), with a child workflow per \~5 min of video
- Split: S3 already checked each part's signed checksum on UploadPart, and complete fails on a mismatch, so no whole-file pass; the first task indexes keyframes. Chunks are 10 s spans; a task range-reads from the keyframe before its span; audio is one task per video (single track)
- Transcode in parallel: each chunk × rendition (144p … 1080p H.264) is one task that writes its five 2 s segments as their own S3 objects. Same frame rate and 2 s closed GOPs, so segments line up across renditions. Tasks are stateless and retry-safe (same keys)
- Package: a final task writes the HLS and DASH playlists listing the segment objects, plus thumbnails. Then status = ready (or failed after retries)
- Size: a 1-hour video ≈ 360 chunks × 6 ≈ 2,000 tasks: minutes, not hours. \~1M uploads/day × \~60 chunks × 6 ≈ 360M tasks/day (\~4.2k/s); workers autoscale on backlog. CPU: 1M × 600 s ≈ 7k seconds of video arrive per second; at \~8 core-seconds each for all renditions (assumed) ≈ 55k cores on average, \~2× at peak

**When things fail:** a worker dies mid-task → Temporal times the task out and runs it elsewhere; the video waits, nothing is lost

**Trade-off:** I chose Temporal because thousands of tasks per video, retries and fan-in are exactly what it tracks, so I write no state machine. SQS plus a job table with a per-video done counter also works and is lighter for a short fixed pipeline; I'd switch if running a Temporal cluster at \~4.2k tasks/s became the operational burden.

**In the interview:** "On complete I start one Temporal workflow per video, with workflow id equal to video_id, so a retried complete never starts a second run. The first task indexes keyframes. Then every 10-second chunk times every rendition, 144p to 1080p H.264, is one task that writes its five 2-second segments as their own objects. A final task writes the HLS and DASH playlists and thumbnails, and sets status ready. If a worker dies, Temporal times the task out and runs it elsewhere; tasks are retry-safe because they write the same keys. I chose Temporal because thousands of tasks per video with retries and fan-in is what it tracks; SQS plus a job table with a done counter is lighter, and I'd switch if running Temporal became the burden. Here I'd do the math: a 1-hour video is 360 chunks times 6, about 2,000 tasks, so minutes; 1M uploads a day is about 360M tasks a day, about 4.2k a second, and at 8 core-seconds per second of video about 55k cores."

### Step 3 · DD3 Adaptive streaming from a CDN

![Step 3 · DD3 Adaptive streaming from a CDN](diagrams/step-3.png)

#### DD3 · Start fast, rarely buffer

**Problem:** \~100 Tbps of egress can't come from our servers, and one bitrate either buffers on a slow network or looks bad on a fast one

**Added:** a CDN in front of the processed bucket; players use adaptive bitrate (ABR) streaming

- GET /videos/{id} returns the CDN URL of the master manifest. The player picks a rendition and fetches its 2 s segment objects one after another from the CDN, the only path video bytes take
- ABR: the player measures download speed and its buffer and switches rendition at the next segment boundary; segments of every rendition start on the same keyframes, so the switch is seamless
- Fast start: playback starts at a low rendition, whose segments are small, so it begins in < 2 s and steps up as the buffer fills; a seek jumps straight to the segment holding that time
- Edges cache segments; misses go to a regional shield, then S3. \~100 Tbps is more than one CDN carries: several CDNs share it, plus caches inside ISPs for the hot head
- Private videos: a signed CDN cookie (or path token) covers the manifest and every segment for a few hours, refreshed through GET /videos/{id}; it is left out of the cache key, so segments are cached once for everyone

**When things fail:** an edge or CDN region degrades → DNS or the player fails over to another CDN; the processed bucket is replicated to a second region

**Trade-off:** I chose one S3 object per 2 s segment because every CDN caches whole objects well, a miss fetches exactly one segment, and nothing is special. One CMAF file per rendition with byte ranges also works and is better when object count drives cost (\~12k objects per video-hour); I'd switch if per-object request and tiering overhead became significant.

**In the interview:** "Video bytes only come from a CDN. GET video returns the master manifest's CDN URL, and the player fetches 2-second segment objects. With adaptive bitrate, the player measures download speed and buffer and switches rendition at the next segment boundary; segments start on the same keyframes, so it's seamless. To start fast it begins at a low rendition and steps up as the buffer fills. Private videos get a signed cookie covering manifest and segments, left out of the cache key, so each segment is cached once for everyone. If a CDN region degrades, DNS or the player fails over to another CDN. I chose one object per segment because every CDN caches whole objects well; one CMAF file with byte ranges is better if object count drives cost. Here I'd do the math: 5B views a day is about 60k starts a second; at 10 minutes and 3 Mbps that's 35M streams, about 100 Tbps, more than one CDN, so I use several plus ISP caches."

### Step 4 · DD4 Scale and cost: hot metadata, cold videos

![Step 4 · DD4 Scale and cost: hot metadata, cold videos](diagrams/step-4.png)

#### DD4 · 60k starts/s, a long tail

**Problem:** \~60k video starts/s read metadata, mostly for a few hot videos; and storing every rendition of \~1M new videos a day forever dominates cost, while most videos are rarely watched

**Added:** a Redis cache in front of the metadata DB (drawn inside it); storage tiers by popularity

- The Video service reads video rows through Redis (cache-aside, TTL \~10 min, \~99% hit rate overall, assumed since the hot head dominates starts → 60k × 1% ≈ 600 DB reads/s across the replicas); a change deletes the key. The DB is one Postgres primary with read replicas: 1M new rows/day (\~12 inserts/s) at an assumed \~1 KB is \~365 GB/year, so I'd shard by video_id only once rows reach several TB
- Hot keys: each Video service instance caches a viral video's row in-process for a few seconds, so one Redis shard doesn't take every request
- Storage by popularity: processed segments sit in S3 Intelligent-Tiering, which moves objects nobody reads to cheaper tiers on its own (segments under 128 KB, the lowest renditions and audio, stay in the frequent tier; they are a few percent of the bytes). Raw originals move to Glacier Instant Retrieval after \~30 days (still readable in ms)
- Size: renditions 1M/day × 600 s × \~9 Mbps for the whole 144p to 1080p ladder (assumed) ≈ 0.7 PB/day, + 1 PB raw ≈ 1.7 PB/day; tiering moves most of it to cheaper storage within a month

**If there's time:** 4K and AV1 renditions only for videos past \~10k views/day: AV1 saves \~70 MB/view (≈ 700 GB ≈ $7/day at 10k views) vs a one-time \~$0.50 to $1 encode

**When things fail:** a Redis shard fails → its replica takes over in seconds. All of Redis down → up to \~60k PK reads/s fall on the DB replicas, minus what the in-process copies absorb; assuming \~10k PK reads/s per replica, we keep \~6 replicas so they can carry it

**Trade-off:** I chose cache-aside Redis plus automatic S3 tiering because the hot head is small and the cold tail only pays slightly slower starts. Keeping everything in S3 Standard is simpler and is better when most uploads keep getting watched (a curated catalog); I'd switch if per-object tiering fees outgrew the savings.

**In the interview:** "For metadata, the Video service reads rows through Redis, cache-aside with a 10-minute TTL, in front of one Postgres primary with read replicas. I don't shard yet: about 12 inserts a second at about 1 KB is under 400 GB a year, so I'd shard by video_id only at several TB. For a viral video each instance also keeps the row in-process for a few seconds. A Redis shard fails over to its replica in seconds; if all of Redis is down, the replicas carry up to 60k reads a second, so I keep about 6. For storage, segments sit in S3 Intelligent-Tiering, and raw originals move to Glacier Instant Retrieval after 30 days. I chose this over keeping everything in Standard because most videos are rarely watched; for a curated catalog I'd skip tiering. Here I'd do the math: a 99% hit rate leaves about 600 of the 60k starts a second for the replicas, and we add 1.7 PB a day, so tiering matters."
