# Image Sharing with Deduplication · system design, step by step

**Company tags:** `OpenAI`

PDF: [image-sharing-dedup.pdf](image-sharing-dedup.pdf)

> Part 2 · Design: phones upload in resumable parts straight to a staging area of the object store; a worker strips metadata, hashes the bytes on the server and links the image to one stored blob per distinct content, so a user can never learn whether an image already exists; a 64-bit perceptual hash finds resized or recompressed copies, only among the uploader's own images, and never merges bytes; access, URLs and CDN entries go by image, never by content, and blobs are freed by reference rows and a delayed sweeper

Follower feeds work as in [News Feed](../news-feed/README.md) and matching against a list of known-bad images as in [Content Moderation](../ai-content-moderation/README.md); a learned-embedding index for edited copies would be the one in [Vector Database](../ai-vector-database/README.md). This design focuses on what differs: storing each image once without leaking anything through dedup, finding near-duplicates, and deleting blobs that many users share.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. Upload an image (up to 50 MB) from a phone or the web; a dropped connection resumes instead of starting over
2. Share an image by link or with followers, as private, followers-only or public
3. View images fast, at the right size for the screen
4. Store each distinct image once, find near-duplicates (the same photo resized or recompressed), and delete: the image disappears for its owner at once, and the bytes go once nobody else uses them

Below the line: editing and filters, albums, comments and likes, video, search, the moderation pipeline itself

### Non-functional requirements

- **Private:** access is checked per image, never per content; dedup changes nothing a user can see or time, so it can't tell anyone whether some image exists
- **Durable:** an uploaded image is never lost; a delete is honored (hidden at once, bytes gone 35 days after the last reference)
- **Fast:** thumbnails p99 < 200 ms worldwide; uploads work on flaky mobile networks
- **Scale (assumed):** 500M monthly users, 100M daily; 100M uploads/day (\~1.2k/s, peak \~3.5k/s), average 3 MB; 20% are byte-identical copies of something already stored; 20% of images are public; 10B views/day (\~115k/s, peak \~350k/s)

### API

- POST /uploads {size, content_type} → {upload_id, part URLs (presigned, 1 h)} · GET /uploads/{id} → parts received, fresh URLs for the rest
- POST /uploads/{id}/complete {visibility} → {image_id, state: processing}
- GET /images/{image_id} → metadata + a URL per size (signed unless public) · PATCH /images/{id} {visibility?, ungroup?} · DELETE /images/{id} · GET /images/{id}/similar (owner only) → the owner's near-duplicate group
- POST /images/{id}/links → {share_url} · GET /s/{token} → same as GET /images/{id}

### Entities

- **image** (SQL database, sharded by owner_id): image_id (random, so unguessable; embeds the owner's shard, like blob_id, so every lookup by image_id or share token goes to one shard), owner_id, upload_id (unique), blob_id, visibility, metadata (EXIF, owner only), phash, dup_of (first image of its near-duplicate group, or null), state (processing / ready / failed / deleted)
- **blob** (same SQL database, sharded by content hash): blob_id (derived from the first upload_id, so unguessable; embeds its shard), sha256 (unique), size, phash, refcount, zero_since, state (live / deleting)
- **blob_ref** (same shard as its blob): (blob_id, image_id)
- **share_link** (owner's shard): token (128-bit random plus the owner's shard) → image_id
- **upload** (owner's shard): upload_id PK, owner_id, size, multipart id, expires_at
- **outbox** (image shards): job_id PK, kind (process / unref / purge), upload_id or (blob_id, image_id), run_after, lease_until, created_at
- **Object store:** staging/{upload_id}, blobs/{blob_id}, renditions/{blob_id}/{size}

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · upload:** the client sends the whole file to the API, which hashes it and stores it under its hash unless that hash exists

**Core 2 · share:** an image row has a visibility; a link or the follower feed points at the image

**Core 3 · view:** the URL is the hash; the API resizes the original on every request

**Core 4 · delete:** the image row is removed; the object stays, since someone else may use it

**Why start here:** the simplest thing that meets every functional requirement; then fix the problems one by one

**Problems:**

1. Bytes pass through the API and a dropped 20 MB upload starts over; the URL is the content hash, so anyone who knows a hash can fetch a private image, and a fast "already stored" path tells an uploader that some image exists
2. A resized or recompressed copy has a different hash, so it is never found
3. Shared objects are never freed (or, if deleted, other users' images break); every view resizes on our servers, with no CDN

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Upload once, store once, leak nothing

![Step 1 · DD1 Upload once, store once, leak nothing](diagrams/step-1.png)

#### DD1 · Every upload goes all the way, and dedup happens where no one can see it

**Problem:** we want to store each distinct image once, but the obvious shortcuts (send the hash first and skip the upload, or name objects by hash) turn dedup into a way to test whether an image exists or to fetch it

**Changed:** presigned, resumable uploads to a staging prefix of the object store; a worker hashes on the server after the full upload; images (per owner) are split from blobs (per content, in blob tables sharded by hash in the same SQL database), and every access goes by image_id

- **Upload and complete:** POST /uploads returns presigned URLs for staging/{upload_id}, limited to the declared size and 1 h. Files over 5 MB go in 5 MB parts; after a drop the client asks GET /uploads/{id} which parts arrived and gets fresh URLs for the rest. Bytes never touch the API servers. Complete creates the image row (state processing) and an outbox row job(upload_id) in one transaction; the outbox table is also the work queue: workers claim due rows on each shard with SKIP LOCKED and a 5-min lease, renewed while they work, and delete a row when its job is done (DD3 reuses this for unrefs). So a retry returns the same image_id and no image is left without a job. A lifecycle rule deletes staged objects after 7 days, past a job's 6 h limit
- **Canonical bytes:** the worker checks size and pixel limits (no decompression bombs), then strips metadata except orientation. EXIF, including location, goes to the image row, visible only to the owner. The hash is SHA-256 of these canonical bytes, so two copies with different camera tags still match, and one user's location never travels with another's copy.
- **Link:** look up the hash on its blob shard. Hit on a live blob → one transaction inserts blob_ref (blob_id, image_id) and, if the ref is new, adds 1 to refcount and clears zero_since. Miss → copy the bytes to blobs/{blob_id derived from upload_id} (a retry reuses that object), then one transaction inserts the blob row and the ref; if a racing upload won the unique sha256, take the hit path and delete our copy. Only then set the image's blob_id and state ready, if it is still processing, and delete the staged object
- **No oracle, access by image:** the client always uploads every byte, the quota is charged the full size even on a hit, and the response is processing either way. On a hit, the worker leaves the final set-ready step on the same row with run_after set to a delay drawn from recent miss latencies of the same size, so a hit is not ready sooner than a miss. The hash never appears in any URL or response. A viewer gets an image only through image_id (or a share token) after a check of owner, visibility and follows; having the same bytes gives you a reference to a blob, never to someone's image

**Size:** 100M uploads × 3 MB = 300 TB/day into staging, \~28 Gbps on average, \~83 Gbps at peak, all straight to the object store. Workers: validate, strip and hash \~50 ms per image × 3.5k/s peak ≈ 175 cores. Exact dedup keeps 20%, 60 TB/day (\~22 PB/year), out of storage; 240 TB/day of new blobs remain (\~88 PB/year).

**When things fail:** a worker dies → its lease ends and another worker claims the row; every step is idempotent (fixed image_id, blob_id from upload_id, unique ref), so a retry finishes it; if the image was deleted meanwhile, the job removes the ref it added (found by re-hashing the staged object) instead of setting ready; after 6 h of retries a final step removes any ref the job added (found the same way; the staged object is kept 7 days) and marks the image failed

**Trade-off:** I chose server-side hashing after a full upload over skipping known content by client hash; it costs the bandwidth of the 20% duplicates but removes the existence oracle and hash-claiming. I'd skip uploads by client hash only within the user's own library (re-backing up a camera roll), where it reveals nothing new. The outbox doubles as the queue because \~3.5k jobs/s at peak is easy over the SQL shards; a separate queue is better past \~50k jobs/s.

**In the interview:** "Every upload goes all the way: the client sends every byte to presigned staging URLs in resumable 5 MB parts. Complete writes the image row and a job outbox row in one transaction, so no image is left without a job. Workers claim outbox rows with SKIP LOCKED, so there's no separate queue. A worker strips metadata and hashes the canonical bytes. On a hit it adds a blob_ref and bumps the refcount; on a miss it copies the bytes and inserts the blob, and if a racing upload won the unique hash, it takes the hit path. The point is no oracle: the quota is charged in full, a hit becomes ready only after a delay like a miss, and every URL and access check goes by image_id, never by hash. I chose this over skipping uploads by client hash, which reveals an image exists; I'd allow that only within your own library. Here I'd do the math: 100M uploads times 3 MB is 300 TB a day, about 83 Gbps at peak, and dedup keeps 60 TB a day out."

### Step 2 · DD2 Near-duplicates: same photo, resized or recompressed

![Step 2 · DD2 Near-duplicates: same photo, resized or recompressed](diagrams/step-2.png)

#### DD2 · Find resized copies without letting one user's private photo affect another

**Problem:** a resized or recompressed copy has new bytes and a new SHA-256; we want to find it, but a match against another user's private image must never show up anywhere

**Changed:** each new blob gets a 64-bit perceptual hash; two images are near-duplicates if the hashes differ in ≤ 3 bits. We search only the uploader's own images, with two indexes on the image table, and never replace one image's bytes with another's

- **Hash:** shrink to 32×32 grayscale, take the low-frequency DCT coefficients, one bit per coefficient above the median. Resizing and recompression usually move 0–2 bits; different photos differ in about 32. Computed once per blob (an exact-dup hit reuses it) and copied to the image row
- **Own library by bands:** if two hashes differ in ≤ 3 bits, one 32-bit half differs in ≤ 1 bit. So the image table has two indexes, (owner_id, high 32 bits) and (owner_id, low 32 bits); a query probes each half and its 32 one-bit neighbours (66 probes) and checks the full distance of the candidates. A 10k-photo camera-roll backup never rescans the library. The worker writes the phash and probes under a per-owner lock on the image shard, so of two copies processed at once the second sees the first. A match sets dup_of to the match's dup_of, or to the match itself if that is null, so a group is flat; GET /images/{id}/similar reads the group through an (owner_id, dup_of) index ("3 versions of this photo") and the user keeps the best one; deleting the others (DELETE /images/{id}) frees storage through DD3. Near-solid images all hash alike, so images with very low pixel variance are not grouped

**Size:** own-library probes: 66 × 3.5k/s ≈ 230k index probes/s at peak, spread over the image shards. Perceptual hash on pixels already decoded in DD1: \~5 ms

**When things fail:** grouping fails or lags → uploads still finish, since nothing waits on it, and the check is retried; a false match (two different photos 3 bits apart) only groups two photos, which the user can undo (ungroup clears the matched copy's dup_of), and never changes bytes

**Trade-off:** I chose a 64-bit perceptual hash and never merging bytes across near-duplicates, because the hash ignores small edits (a changed number, a watermark), so sharing bytes could change your picture or leak a private one. A learned embedding also catches crops and filters; I'd add it for copyright or abuse matching, on public images only.

**In the interview:** "Each new blob gets a 64-bit perceptual hash, and two images are near-duplicates if they differ in at most 3 bits; resizing moves 0 to 2 bits, different photos about 32. I search only the uploader's own library, so another user's private photo never affects anything. The trick is banding: if two hashes are within 3 bits, one 32-bit half is within 1 bit, so the image table has an index on owner plus each half, and I probe each half and its 32 neighbours, 66 probes, then check the full distance. A match sets dup_of on the image so its versions show as one group in my library, but nothing ever shares bytes, because the hash ignores small edits like a watermark. A learned embedding would catch crops; I'd add it for abuse matching on public images. Here I'd do the math: 66 probes times 3.5k uploads a second at peak is about 230k index probes a second, spread over the image shards."

### Step 3 · DD3 Serve fast, delete safely when many share one blob

![Step 3 · DD3 Serve fast, delete safely when many share one blob](diagrams/step-3.png)

#### DD3 · URLs and cache entries per image; bytes freed only when the last reference is gone

**Problem:** resizing on every view can't take 350k/s; and with one blob behind many images, a delete must hide one image at once without breaking the others or freeing bytes someone is about to link

**Changed:** renditions per blob, a CDN keyed by image with the API servers as its origin, and reference rows with a strict order (add the ref before the pointer, remove the pointer before the ref) plus a delayed sweeper run by the workers

- **Renditions and URLs:** made once per blob, so dedup also saves thumbnail work: a fixed set (256 and 1080 px made up front, plus the stored original) and no other sizes, since a size made on demand would answer faster when someone else had already asked for it, which reveals the duplicate. Public images get cdn/i/{image_id}/{size}, cacheable for 1 h; the origin serves /i/ only for public images. Private ones get cdn/p/{image_id}/{size}, signed by the API (image_id, size, viewer, 15 min) after checking owner, follows or a share token; the edge refuses any /p/ request without a valid signature, even on a cache hit. On a miss the origin re-reads the image row and serves only ready images (and /i/ only if still public), so a deleted or newly private image 404s even with a valid signature. The cache key is the image, not the blob, so two users with the same bytes get separate entries and a purge of one never touches the other.
- **Delete:** one transaction on the owner's shard marks the image deleted and, if it already points at a blob, writes an outbox row unref(blob_id, image_id) (if not, the job unrefs itself, DD1); a worker claims it like any DD1 job: it deletes the ref and lowers refcount on the blob shard, setting zero_since = now when it reaches 0 (no ref row, nothing to do, so a retry is harmless). The same transaction also writes a purge(image_id) outbox row: the API purges the image's CDN URLs right away, and a worker retries the row until every edge acknowledges. Making an image private works the same way
- **Sweeper:** a worker cron takes blobs whose refcount has been 0 for 35 days, and in one transaction locks the row, re-checks that refcount is still 0, sets it deleting and removes it from the hash lookup, then deletes its bytes and renditions. A link takes the same row lock and only links a live blob; if it finds one deleting, it stores a new blob. A pointer never exists without its ref, so the sweeper can't free bytes an image uses

**Size:** 10B views × \~100 KB average ≈ 1 PB/day ≈ 93 Gbps on average, \~280 Gbps at peak; with 95% CDN hits the origin sees \~17.5k requests/s and \~14 Gbps at peak. Renditions: 220 KB per new blob × 80M/day ≈ 18 TB/day, +7% on top of 240 TB/day of originals. The 35-day grace holds at most an assumed 10M deleted images/day (10% of uploads) × 3 MB × 35 ≈ 1 PB, about 1% of a year's storage

**When things fail:** the workers are down → refs come off late and bytes are freed late, never early; the CDN purge fails → retried until every edge acknowledges, with an alert past 5 min

**Trade-off:** I chose ref rows with a delayed sweeper over deleting in the delete request; it costs \~1 PB of 35-day grace but turns a race into wasted space, not a lost photo. Pure mark-and-sweep (scan every image row for live pointers) also works and survives ref bugs; I'd add it as a periodic audit if refs ever drift.

**In the interview:** "Renditions are made once per blob, but the CDN and URLs go by image: public images get a cacheable /i/ URL, private ones a 15-minute URL the API signs, and the edge refuses a /p/ request without a valid signature. Two users with the same bytes get separate cache entries, so a delete purges only theirs. Delete marks the image deleted and writes unref and purge rows to the outbox in one transaction; a worker removes the ref, lowers the refcount and retries the purge. The sweeper frees bytes only after 35 days at zero, and a link won't attach to a blob being deleted, so bytes in use are never freed; a worker outage only frees them late. I chose this over deleting inline because a race costs space, not a photo. Here I'd do the math: 10B views a day is about 280 Gbps at peak; with 95% CDN hits the origin sees about 17.5k requests a second, and assuming 10M deletes a day, the 35-day grace holds about 1 PB."

**If there's time:**

- A monthly audit that compares ref rows with live image pointers and fixes refcounts before the sweeper runs
- Takedown of illegal known-bad content by blob and blocklist, as in Content Moderation
