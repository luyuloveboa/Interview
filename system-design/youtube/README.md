# YouTube · system design, step by step

Whiteboard (Claude artifact): https://claude.ai/artifact/1AatbjS4uJmHxLqy59T4ib · PDF: [youtube.pdf](youtube.pdf)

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
- POST /videos/{id}/complete {parts: [{n, etag}], checksum} → status = processing (the client hashes the file while uploading)
- GET /videos/{id} → title, description, uploader, status, manifest_url (CDN URL when ready; for a private video also a signed CDN cookie, the CDN being a subdomain of the API's, or a path token for apps)
- The player then GETs the manifest and media segments from the CDN

**Below the line**

- GET /search?q=, POST /videos/{id}/comments

Auth: user session; uploads need a logged-in user; private videos need a signed CDN cookie (or token)

### Entities

**Core**

- **user**: user_id, name (the uploader)
- **video**: video_id PK, uploader_id, title, description, visibility (public / unlisted / private), status (uploading / processing / ready / failed), upload_id, raw_key, manifest_key, thumbnail_key, duration, created_at
- **raw file**: the original upload in S3 (multipart, one object per video)

**Used by the deep dives**

- **segment** (DD2, DD3): a 2 s piece of one rendition (e.g. 720p H.264), starting on a keyframe; a byte range inside that rendition's one fMP4 file in S3
- **rendition**: one resolution × bitrate × codec of the whole video
- **manifest** (DD3): HLS/DASH playlists: the master lists renditions, each media playlist lists that rendition's segments
- **processing job** (DD2): the workflow state for one video: which tasks are done

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · upload:** the client sends the file to the Video service in one HTTP request; it stores the file in S3 and writes a video row (status ready) to Video metadata DB

**Core 2 · watch:** the client asks the Video service for the video, which streams the original file from S3 (HTTP range requests, so seeking works)

**Core 3 · details:** the Video service reads the video row from the metadata DB

**Why start here:** the shortest path that meets the core requirements; make it clear first, then fix problems one at a time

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
- The client cuts the file into parts (64 MB: S3 allows 10,000 parts, so up to \~640 GB) and asks for presigned URLs in batches. Each part goes straight to S3 with its checksum, several in parallel; S3 returns an ETag per part
- Resume: after a crash or network switch the client calls upload-status (the Video service lists the parts S3 already has (ListParts, paginated at 1,000 per call)) and sends only the missing ones; a part sent twice just overwrites itself
- Complete: the client sends the part list; the Video service calls CompleteMultipartUpload, which checks every part and joins them into one object without copying, then sets status = processing and starts processing (DD2)
- Uploads use S3 Transfer Acceleration (the nearest edge, then AWS's network to one home region, so the transcode workers sit next to the raw files), and an S3 lifecycle rule aborts multipart uploads left incomplete after 7 days, so abandoned parts stop costing money; a sweeper re-starts the workflow for any video stuck in processing without one, and checks a video idle in uploading for \~1 h (and the complete handler does the same when S3 answers NoSuchUpload) with HeadObject: if the joined object exists (complete succeeded but the status write was lost) it moves to processing and its workflow starts, otherwise it is marked failed once 7 days have passed

**Why presigned URLs:** S3 takes the bandwidth, durability and retries; our servers handle a few small requests per upload

**Alternative rejected:** our own chunk-upload service (as in Dropbox): needed for dedup and sync, not for one-time video uploads

- Watching still goes through the Video service (the original, streamed from S3) until DD3 moves it to the CDN

**When things fail:** the Video service is down → parts already uploaded stay in S3, and the client resumes from upload-status when it is back

### Step 2 · DD2 Fast transcoding into many renditions

![Step 2 · DD2 Fast transcoding into many renditions](diagrams/step-2.png)

#### DD2 · A 1-hour video ready in minutes

**Problem:** one huge file in one format can't play on slow networks or every device, and transcoding a 1-hour video on one machine takes hours

**Added:** Processing workflow (Temporal), Transcode workers, Processed S3 bucket

- On complete, the Video service starts one workflow per video (workflow id = video_id with a reject-duplicate reuse policy, so a retried complete never starts a second run; re-runs and upgrades use video_id:<purpose>-N; not drawn). A history is capped at \~50k events, so a parent starts a child workflow per \~5 min of video, keeping even 12 hours far under the cap
- Check and split: the first task verifies the whole-file checksum sent with complete (a mismatch fails the video), and indexes its keyframes in one read pass. Chunks are fixed 10 s spans of output time, whatever the source's keyframes: a task range-reads from the source keyframe just before its span and decodes forward to it, so no copies are written; audio is processed separately
- Transcode in parallel: each chunk × each rendition (144p, 240p, 360p, 480p, 720p, 1080p in H.264, which every device plays) is one task. All renditions use the same frame rate and 2 s closed GOPs (keyframes forced), so keyframes line up across renditions. A 1-hour video ≈ 360 × 6 ≈ 2,000 tasks over the fleet: minutes, not hours. Tasks are stateless and safe to retry (same output key)
- Package: a final task joins each rendition's chunks into one CMAF (fMP4) file of 2 s segments, addressed by byte range in the playlists (HLS EXT-X-BYTERANGE, DASH SegmentBase): \~7 objects per video (6 renditions + audio) instead of \~12k tiny ones (1 h), serving both HLS and DASH; it also writes the playlists and thumbnails
- Finish: status = ready and manifest_key, by a conditional write so a late retry can't reopen it; a task failing after retries sets status = failed and tells the uploader
- Size: \~1M uploads/day × \~10 min = 60 chunks each ≈ 60M chunks/day × 6 renditions ≈ 360M tasks/day (\~4k/s, more at peak); Temporal runs with many history shards, and workers autoscale on backlog. Short uploads and large channels get their own task queue with most worker slots

**Why a workflow engine:** thousands of tasks per video, retries and fan-in are what Temporal tracks for us

**When things fail:** a worker dies mid-task → Temporal times the task out and runs it elsewhere; the video waits, nothing is lost

### Step 3 · DD3 Adaptive streaming from a CDN

![Step 3 · DD3 Adaptive streaming from a CDN](diagrams/step-3.png)

#### DD3 · Start fast, rarely buffer

**Problem:** \~100 Tbps of egress can't come from our servers, and one bitrate either buffers on a slow network or looks bad on a fast one

**Added:** a CDN in front of the processed bucket; players use adaptive bitrate (ABR) streaming

- GET /videos/{id} returns the CDN URL of the master manifest. The player reads it, picks a rendition, and fetches its 2 s segments (byte ranges, cached per range) one after another from the CDN, which is the only path video bytes take
- ABR: the player measures download speed and its buffer, and switches to a lower or higher rendition at the next segment boundary; segments of every rendition start on the same keyframes, so the switch is seamless
- Fast start: playback starts at a low rendition, whose 2 s segments are small, so it begins in under 2 s and quality steps up as the buffer fills; seeking jumps straight to the segment holding that time
- The CDN caches segments at the edge; misses go to a regional shield cache and only then to S3, so the origin sees a tiny fraction of requests. \~100 Tbps is more than one CDN carries: several CDNs share it, plus caches inside ISPs' networks for the hot head, so most bytes never cross the backbone. For a scheduled premiere, segments are pushed to the edges ahead of time
- Private videos: the player gets a signed CDN cookie (or a token in the path prefix) covering the manifest and every segment, valid for a few hours and refreshed through GET /videos/{id} before it expires; the CDN checks it and leaves it out of the cache key, so segments are still cached once for everyone

**Why 2 s segments as byte ranges of one file per rendition:** the player can switch quality mid-video, and \~7 objects per video are cheaper to store and tier than \~12k. The CDN caches by range (fixed \~1–2 MB slices), so a miss fetches a slice or two, not the whole file; storing each segment as its own object is the fallback for a CDN that can't

**When things fail:** an edge or CDN region degrades → DNS or the player fails over to another CDN (multi-CDN); the processed bucket is replicated to a second region

### Step 4 · DD4 Scale and cost: hot metadata, cold videos

![Step 4 · DD4 Scale and cost: hot metadata, cold videos](diagrams/step-4.png)

#### DD4 · 60k starts/s, a long tail

**Problem:** \~60k video starts/s read metadata, most of it for a few hot videos; and storing every rendition of \~1M new videos a day forever dominates cost, while most videos are rarely watched

**Added:** a Redis cache in front of the metadata DB (drawn inside it); storage tiers by popularity

- The Video service reads video rows through Redis (cache-aside, TTL \~10 min, \~99% hit rate for hot videos); a status change (the workflow's finish task, edits through the Video service) deletes the key. The metadata DB is Postgres sharded by video_id (or Cassandra), with read replicas
- Hot keys: a viral video's row is cached in-process in each Video service instance for a few seconds, so one Redis shard doesn't take every request
- Storage by popularity: processed files (\~7 large objects per video) sit in S3 Intelligent-Tiering, which moves objects nobody reads (CDN misses are the only reads) to cheaper tiers on its own. Raw originals move to Glacier Instant Retrieval after \~30 days: cheap, yet still readable in milliseconds for re-encoding
- Extra renditions (4K when the source has it, AV1 to save bandwidth) are made only once a video's view count passes a threshold (from the view-count pipeline, or CDN logs as a proxy): a daily Temporal cron workflow reads those counts and starts an upgrade workflow for each video that crossed it: a better codec pays off only on heavily watched videos
- Size: \~1 PB raw/day + \~0.7 PB of renditions/day (\~167k hours of video a day × \~10 Mbps summed over the ladder ≈ 4.4 GB per hour); tiering moves most of it to cheaper storage within a month

**Why not cache everything:** the long tail is huge and rarely watched; the CDN and the cache keep the hot head, and the cold tail is served from S3 at slightly higher startup latency

**When things fail:** Redis is down → reads go to the DB replicas (they can take the load for minutes); the hot in-process copies absorb the worst of it
