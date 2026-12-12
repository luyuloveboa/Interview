# Image Sharing with Deduplication · system design, step by step

**Company tags:** `OpenAI`

> Part 2 · Design: phones upload in resumable parts straight to a staging bucket; a worker strips metadata, hashes the bytes on the server and links the image to one stored blob per distinct content, so a user can never learn whether an image already exists; a 64-bit perceptual hash finds resized or recompressed copies, only among the uploader's own images and public ones, and never merges bytes; access, URLs and CDN entries go by image, never by content, and blobs are freed by reference rows and a delayed sweeper

Diagrams are Mermaid (most Markdown viewers render them). Orange = new or changed in that step. Follower feeds work as in [News Feed](../news-feed/README.md) and matching against a list of known-bad images as in [Content Moderation](../ai-content-moderation/README.md); a learned-embedding index for edited copies would be the one in [Vector Database](../ai-vector-database/README.md). This design focuses on what differs: storing each image once without leaking anything through dedup, finding near-duplicates, and deleting blobs that many users share.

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
- **Durable:** an uploaded image is never lost; a delete is honored (hidden at once, bytes gone about 5 weeks after the last reference: 35-day grace plus one audit pass)
- **Fast:** thumbnails p99 < 200 ms worldwide; uploads work on flaky mobile networks
- **Scale (assumed):** 500M monthly users, 100M daily; 100M uploads/day (\~1.2k/s, peak \~3.5k/s), average 3 MB; 20% are byte-identical copies of something already stored; 20% of images are public; 10B views/day (\~115k/s, peak \~350k/s)

### API

- POST /uploads {size, content_type} → {upload_id, part URLs (presigned, 1 h)} · GET /uploads/{id} → parts received, fresh URLs for the rest
- POST /uploads/{id}/complete {caption, visibility} → {image_id, state: processing}
- GET /images/{image_id} → metadata + a URL per size (signed unless public) · PATCH /images/{id} {visibility} · DELETE /images/{id}
- POST /images/{id}/links → {share_url} · DELETE /links/{token}
- GET cdn/i/{image_id}/{size} (public) · GET cdn/p/{image_id}/{size}?sig=... (private, followers-only)

### Entities

- **image** (SQL database, sharded by owner_id): image_id (random, so unguessable; embeds the owner's shard, like blob_id, so every lookup by image_id or share token goes to one shard), owner_id, upload_id (unique), blob_id, visibility, caption, metadata (EXIF, owner only), phash, ready_at, state (processing / ready / failed / deleted)
- **blob** (SQL database, sharded by content hash): blob_id (derived from the first upload_id, so unguessable; embeds its shard), sha256 (unique), size, phash, refcount, zero_since, state (live / deleting)
- **blob_ref** (same shard as its blob): (blob_id, image_id)
- **share_link**: token (128-bit random) → image_id, revoked
- **Object store:** staging/{upload_id}, blobs/{blob_id}, renditions/{blob_id}/{size}

## Part 2 · Design, step by step

### Step 0 · Baseline (high-level design)

```mermaid
flowchart LR
  CL[Client app] -- "upload bytes" --> API[API servers]
  API -- "SHA-256: new? store it" --> OS[(Object store: images/sha256)]
  API --> DB[(SQL database: images, follows)]
  V[Viewer] -- "GET /images/sha256" --> API
  API -- "resize on every read" --> OS
```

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

```mermaid
flowchart LR
  CL[Client app] -- "POST /uploads, complete" --> API[API servers]
  CL -- "PUT parts, presigned, resumable" --> STG[(Staging bucket)]:::new
  API --> Q[Processing queue]:::new
  Q --> W[Workers: validate, strip metadata, SHA-256]:::new
  W -- "hash → blob, add ref" --> BDB[(Blob DB: by hash)]:::new
  W -- "new content only" --> OS[(Object store: blobs/blob_id)]:::new
  W -- "image → blob_id" --> DB[(SQL database: images by owner)]:::new
  classDef new stroke:#f60,stroke-width:3px
  class STG,Q,W,BDB,OS,DB new
```

#### DD1 · Every upload goes all the way, and dedup happens where no one can see it

**Problem:** we want to store each distinct image once, but the obvious shortcuts (send the hash first and skip the upload, or name objects by hash) turn dedup into a way to test whether an image exists or to fetch it

**Changed:** presigned, resumable uploads to a staging bucket; a worker hashes on the server after the full upload; images (per owner) are split from blobs (per content), and every access goes by image_id

- **Upload:** POST /uploads returns presigned URLs for staging/{upload_id}, limited to the declared size and 1 h. Files ≤ 5 MB go in one PUT; bigger ones in 5 MB parts, and after a drop the client asks GET /uploads/{id} which parts arrived and gets fresh URLs for the rest. Bytes never touch the API servers. Only uploads that never completed are deleted after 24 h: incomplete multipart uploads are aborted, and single PUTs carry an "incomplete" tag that complete removes, so a queue backlog never loses a finished upload. A backstop lifecycle rule deletes anything in staging older than 7 days, well past a job's 6 h limit
- **Complete:** creates the image row (state processing) and queues the job, keyed by upload_id, so a retried complete returns the same image_id and state without a second row or job; the response is the same whether or not the content is new
- **Canonical bytes:** the worker checks it is a real image within size and pixel limits (no decompression bombs), then strips metadata except orientation. EXIF, including location, goes to the image row, visible only to the owner. The hash is SHA-256 of these canonical bytes, so two people's copies of one photo with different camera tags still match, and one user's location never travels with another user's copy. A file that fails these checks sets the image to failed (the owner sees "upload failed, retry") and its staged object is deleted
- **Link:** on the blob shard for that hash, in one transaction: if a live blob exists, insert blob_ref (blob_id, image_id) and add 1 to refcount; otherwise copy the bytes to blobs/{blob_id derived from upload_id} first, then insert the blob row and the ref; a retry reuses that same object. If two first uploads race, the unique sha256 makes one insert win; the other adds a ref to the winner and deletes its own copy, as does a retry that finds a hit on another blob_id (a hit on the blob_id from its own upload_id means an earlier attempt already linked it, so it keeps the bytes). Then one write on the image row sets blob_id, ready_at and state ready only if state is still processing; if the image was deleted meanwhile, the worker writes the unref itself (idempotent). Then the staged object is deleted
- **No oracle:** the client always uploads every byte; the quota is charged the full size even on a hit; on a hit, ready_at is the complete time plus a delay drawn from recent miss latencies of the same size and pixel bucket (so a fast large upload doesn't stand out), and until then GET /images says processing and no rendition is served, so a hit can't be seen early. The hash never appears in any URL or response
- **Access by image:** a viewer gets an image only through image_id (or a share token) after a check of owner, visibility and follows. Having the same bytes as someone else gives you a reference to a blob, never to their image

**Size:** 100M uploads × 3 MB = 300 TB/day into staging, \~28 Gbps on average, \~83 Gbps at peak, all straight to the object store. Workers: validate, strip and hash \~50 ms per image × 3.5k/s peak ≈ 175 cores. Exact dedup keeps 20%, 60 TB/day (\~22 PB/year), out of storage; 240 TB/day of new blobs remain (\~88 PB/year). Blob DB: 3.5k link transactions/s at peak, spread over shards by hash

**When things fail:** a worker dies mid-job → the queue redelivers; each job first reads the image row and acks at once if it is no longer processing (so a redelivery after the staged object is gone does nothing; a ref a crashed job left on a since-deleted image is caught by the DD3 audit); every step is idempotent (the image_id is fixed at complete, the candidate blob_id comes from the upload_id, the ref is unique per (blob_id, image_id)), so a retry finishes the job; the staged object is deleted only after the image row points at the blob, so nothing is lost; a job gives up for good after 6 h, retries and DLQ replays included, setting the image to failed (the owner sees "upload failed, retry") and deleting the staged object, and an orphan blobs/ object with no row (a job that gave up) is deleted by the monthly audit (DD3) once a day old, well past any job's lifetime, so a slow retry can't reuse an object the audit is deleting

**Trade-off:** I chose to hash on the server after a full upload over asking the client for the hash and skipping known content; it costs the upload bandwidth of the 20% duplicates, but removes the existence oracle and stops anyone claiming an image by its hash. I'd skip uploads by client hash only within the user's own library (re-backing up a camera roll), where all it can reveal is their own images.

**In the interview:** "Clients upload every byte to a presigned staging URL, a worker hashes the canonical bytes on the server and links the user's own image row to one shared blob, and every URL and check goes by image, so dedup is invisible and leaks nothing."

### Step 2 · DD2 Near-duplicates: same photo, resized or recompressed

```mermaid
flowchart LR
  W[Workers] -- "new blob: 64-bit perceptual hash" --> BDB[(Blob DB: phash)]:::new
  W -- "scan owner's phashes" --> DB[(SQL database: images by owner)]
  W -- "public images only" --> NDX[(Public near-dup index: 2 bands × 32 bits)]:::new
  NDX -- "≤ 3 bits apart" --> R[Repost links, feed collapse]:::new
  W -- "match known-bad list" --> MOD[Moderation]
  classDef new stroke:#f60,stroke-width:3px
  class BDB,NDX,R new
```

#### DD2 · Find resized copies without letting one user's private photo affect another

**Problem:** a resized or recompressed copy has new bytes and a new SHA-256; we want to find it, but a match against another user's private image must never show up anywhere

**Changed:** each new blob gets a 64-bit perceptual hash; two images are near-duplicates if the hashes differ in ≤ 3 bits. We search only the uploader's own images and public images, and never replace one image's bytes with another's

- **Hash:** shrink to 32×32 grayscale, take the low-frequency DCT coefficients, one bit per coefficient above the median. Resizing and recompression usually move 0–2 bits; different photos differ in about 32. Computed once per blob (an exact-dup hit reuses it) and copied to the image row
- **Own library:** the worker reads the owner's (image_id, phash) list from the owner's shard and compares all of it: 10k images is 80 KB, a few hundred microseconds. Matches are grouped in the library ("3 versions of this photo") and the user can keep the best one; deleting the others frees storage through DD3
- **Public index:** only images marked public go in. Each 64-bit hash is split into two 32-bit halves, each a key in a sharded key-value index. If two hashes differ in ≤ 3 bits, one half differs in ≤ 1 bit, so a query looks up each half and its 32 one-bit neighbours (66 keys) and checks the full distance of the candidates. Making an image public adds it; making it private or deleting it removes it
- **What a public match does:** links a repost to the earliest public post, and the feed shows one card for several people posting the same picture. The feed can also do this alone by comparing the phashes of the posts on one page
- **Known-bad:** the same hash is checked against a moderation list of known-bad images (as in Content Moderation); that list is ours, not a user's, so a match leaks nothing
- **Blank images:** near-solid images all hash alike; images with very low pixel variance are not indexed, and a bucket over 10k entries keeps only its first 10k

**Size:** public images 20M/day ≈ 230/s on average, \~700/s at peak × 66 keys ≈ 46k lookups/s. Index: 2 entries × 7.3B public images/year × \~20 B ≈ 290 GB/year; a bucket holds 7.3B ÷ 2^32 ≈ 2 entries on average, so \~110 candidates per query. Perceptual hash on pixels already decoded in DD1: \~5 ms

**When things fail:** the index is down → uploads still finish; near-dup checks are queued and run later, since nothing waits on them; a false match (two different photos 3 bits apart) only groups or collapses cards, which the user can undo, and never changes bytes

**Trade-off:** I chose a 64-bit perceptual hash and to never merge bytes across near-duplicates, because the hash ignores small edits (a changed number in a screenshot, a watermark), so serving someone else's copy would change your picture, and it could leak a private one. A learned embedding with an approximate nearest-neighbour index also catches crops and filters; I'd add it for copyright or abuse matching, still on public images only.

**In the interview:** "A 64-bit perceptual hash with a 3-bit threshold finds resized and recompressed copies, searched only in the uploader's own library and in a banded index of public images, and a near-duplicate groups or collapses cards but never shares bytes."

### Step 3 · DD3 Serve fast, delete safely when many share one blob

```mermaid
flowchart LR
  W[Workers] -- "new blob: 256 px + 1080 px" --> REN[(Renditions by blob_id)]:::new
  V[Viewer] -- "/i/ public, /p/ signed" --> CDN[CDN: edge requires signature on /p/]:::new
  CDN -- "miss" --> IMG[Image service: check image, map to blob, resize on demand]:::new
  IMG --> REN
  DB[(SQL database: images + outbox)]:::new -- "unref(blob, image)" --> BDB[(Blob DB: refs)]
  GC[Sweeper: zero refs for 35 days and an audit since]:::new --> BDB
  GC -- "delete bytes" --> REN
  API[API servers] -- "purge on delete or made private" --> CDN
  classDef new stroke:#f60,stroke-width:3px
  class REN,CDN,IMG,DB,GC new
```

#### DD3 · URLs and cache entries per image; bytes freed only when the last reference is gone

**Problem:** every view resizing on our servers can't take 350k/s; and with one blob behind many images, deleting must hide one user's image at once without breaking the others or freeing bytes someone is about to link

**Changed:** renditions per blob, a CDN keyed by image, and reference rows with a strict order (add the ref before the pointer, remove the pointer before the ref) plus a delayed sweeper

- **Renditions:** made once per blob, so dedup also saves thumbnail work: 256 px and 1080 px in a modern compressed format up front; other sizes on first request, cached at the origin by image_id (not blob), so their speed says nothing about other users. Renditions show EXIF-free pixels only
- **URLs:** public images: cdn/i/{image_id}/{size}, cacheable for a day; the origin serves /i/ only for public images. Private and followers-only: cdn/p/{image_id}/{size}, a URL the API signs (image_id, size, viewer, 15 min) after checking owner, follows or a share token; the edge refuses any /p/ request without a valid signature, even on a cache hit, and the cache key leaves the signature out. The cache key is the image, not the blob, so two users with the same bytes get separate entries and a purge of one never touches the other
- **Share links:** /s/{token} resolves to the image and hands out signed URLs; revoking the token stops new URLs at once and old ones expire within 15 min
- **Delete:** one transaction on the owner's shard marks the image deleted and, if it has a blob_id, writes an outbox row unref(blob_id, image_id) (if not, the worker's final write sees deleted and unrefs); a relay deletes the ref and lowers refcount on the blob shard (idempotent: no ref row, nothing to do). The API purges the image's CDN URLs. Making an image private purges the same way
- **Sweeper:** a blob whose refcount has been 0 for 35 days, and which a monthly audit pass that started after its zero_since has checked and found no live image row (state not deleted) pointing at (the audit restores any lost ref), is locked, set to deleting and removed from the hash lookup in one transaction, then its bytes and renditions are deleted. A link takes the same row lock and only links a live blob; if it finds one deleting, it stores a new blob. A pointer never exists without its ref, so the sweeper can't free bytes an image uses
- **Takedown:** copyright and abuse removals work per image, since another user's copy of the same bytes may be legitimate. Only illegal known-bad content works on the blob: every image on it is marked removed and purged, and the hash and perceptual hash join the blocklist, so a re-upload is refused

**Size:** 10B views × \~100 KB average ≈ 1 PB/day ≈ 93 Gbps on average, \~280 Gbps at peak; with 95% CDN hits the origin sees \~17.5k requests/s and \~14 Gbps at peak. Renditions: 220 KB per new blob × 80M/day ≈ 18 TB/day, +7% on top of 240 TB/day of originals, so \~260 TB/day (\~94 PB/year). Rendition work \~150 ms × \~2.8k new blobs/s at peak ≈ 420 cores. The 35-day grace holds at most 10M deleted images/day × 3 MB × 35 ≈ 1 PB, about 1% of a year's storage

**When things fail:** the relay is down → refs come off late and bytes are freed late, never early; the CDN purge fails → retried, and signed URLs expire within 15 min anyway; a bug that loses a ref → a monthly audit (count refs per blob against live image rows, not deleted ones) restores it; the grace (35 days) is longer than the audit period and the sweeper also waits for an audit pass that started after zero_since, so every wrongly zeroed blob is checked before its bytes go

**Trade-off:** I chose ref rows with a delayed sweeper over decrementing and deleting in the delete request; it costs 35 days of storage for deleted blobs (\~1 PB), and waits for an audit pass, but makes a race or a bug cost space instead of losing someone's photo. A pure mark-and-sweep with no refcount is simpler to get right, but needs a scan of tens of billions of image rows per pass; I keep it only as the monthly audit.

**In the interview:** "Renditions are made once per blob, the CDN and its signed URLs are keyed by image so one user's delete or privacy change purges only their entries, and bytes are freed by a sweeper only after the last reference has been gone for 35 days and a monthly audit has confirmed no image still uses them."
