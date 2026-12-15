# Enterprise Search · system design, step by step

**Company tags:** `Glean`

PDF: [enterprise-search.pdf](enterprise-search.pdf)

> Part 2 · Design: every indexed chunk carries the principals allowed to read it, the query filters on the user's principals inside the index, and a final check against our item store drops anything revoked since; connectors treat webhooks as hints that trigger a cursor-based delta pull, under one token bucket per tenant and app with three priority lanes so permission changes and deletes go first and backfill gets only the leftovers; index writers build segments from a log off the serving path, tenants are routed to their own shards (small ones packed, large ones split), and each query fuses BM25 and vector results before a light feature ranker

Chunking, embedding and the "filter in the index, then check again" idea come from [RAG Document Q&A](../rag-document-qa/README.md); filtered vector search and segments from [Vector Database](../ai-vector-database/README.md); token buckets from [Rate Limiter](../rate-limiter/README.md). This design focuses on what differs: many source apps with different permission models, APIs we don't control that limit how fast we may read, and thousands of tenants in one index.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. A tenant admin connects the company's apps (docs, chat, tickets, email) once; we index their content
2. An employee searches all connected apps with one query and gets results ranked by keyword and meaning
3. A user only sees results (title and snippet included) they can open in the source app
4. New items, edits, deletes and permission changes show up within minutes

Below the line: AI answers over the results (see RAG Document Q&A), typeahead (see [Search Typeahead](../search-typeahead/README.md)), people search, admin analytics

### Non-functional requirements

- **Permission-correct:** never show a result the source would deny, as of the latest change we've received; a revocation applies within \~1 min of the source telling us
- **Fresh:** an edit, new item or delete is searchable within \~5 min p95 (\~1 min for apps with webhooks; a delete the source never reports, by the next reconcile: daily, weekly for the largest tenants (\~8 days if one app holds all their data))
- **Fast and relevant:** search p95 < 500 ms; hybrid BM25 + vector ranking
- **Isolated:** tenants never see each other's data; one tenant's backfill or query burst doesn't slow others
- **Scale (assumed):** 1,000 tenants, 2M employees (average 2k, largest 100k); \~5k items per employee → 10B items, \~1.5 chunks per item → 15B chunks; \~100 changes per employee per day → 200M/day ≈ 2.3k/s, peak \~7k/s; 10 searches per employee per day → 20M/day ≈ 230/s, peak \~1k/s; each source app allows us \~1,000 requests/min per (tenant, app)

### API

- GET /search?q=&apps=&page_token= → [{item_id, app, title, snippet, url, updated_at}]
- POST /connections {app, oauth_code} (tenant admin) → connection_id · DELETE /connections/{id}
- GET /connections/{id}/status → last synced, backlog
- POST /webhooks/{app}/{connection_id} (called by source apps)

Auth: SSO → (tenant_id, user_id); the tenant comes from the token, never from the request

### Entities

- **connection** (relational DB): (tenant_id, app) → credentials ref, delta cursors, status, last_synced_at
- **item** (relational DB, sharded by tenant_id): (tenant_id, item_id) PK, app, source_id, container_id, title, url, source_version, content_hash, own principals, deleted; text, chunks and vectors in an object-store blob
- **container**: (tenant_id, container_id) → principals, parent_id (folder, channel, project, mailbox)
- **principal**: (tenant_id, user_id) → app identities, groups and channels the user belongs to
- **chunk** (search index): chunk_id = item_id#n, tenant_id, text (\~200 tokens), embedding (384 dims, 8-bit), allow (flattened principals), source_version, acl_version, updated_at

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · connect:** the admin grants us read access to an app with OAuth

**Core 2 · crawl:** every night a crawler lists and fetches every item of every app and writes it to one shared index

**Core 3 · search:** BM25 over the index, filtered by tenant_id

**Core 4 · permissions:** before showing each result, the API asks the source app whether the user can read it

**Why start here:** the simplest thing that meets every functional requirement; then fix the problems one by one

**Problems:**

1. Asking the source per result costs several API calls per search under tight rate limits, and filtering after ranking often leaves an empty page, because most top hits belong to other people
2. A nightly full crawl shows edits a day late, keeps deleted and revoked items for a day, and burns the rate limit re-reading what didn't change
3. Indexing runs on the nodes that serve queries, one big tenant slows everyone, and BM25 alone misses meaning ("time off rules" vs "PTO policy")

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Permission-aware retrieval

![Step 1 · DD1 Permission-aware retrieval](diagrams/step-1.png)

#### DD1 · A user only sees what the source would show them

**Problem:** each app has its own permission model and user ids; checking the source per result is slow and rate-limited, and filtering after ranking empties pages

**Changed:** ACLs are normalized and stored on the indexed chunks (early binding); group membership is expanded at query time; a final check against our item store catches what the index hasn't applied yet

- **Normalize:** each app's user id maps to our employee id by verified email from the directory; unmapped guests map to nothing. Sharing becomes principals: user:u, group:app:g (also chat channels, ticket projects, mailbox delegates), everyone:tenant for "anyone in the company". "Anyone with the link" counts as only the explicit principals, the safe default
- **Index time:** the item store keeps the source's shape (item's own principals + container chain); the index gets the flattened list in each chunk's allow field. Groups are not expanded into chunks, so a membership change touches no chunk
- **Query time:** the query service expands the user into principals (user + groups, \~100 on average, up to a few thousand), cached 1 min and dropped on a membership change. The index applies tenant_id AND allow ∈ principals inside both searches, so restricted items never crowd out allowed ones
- **Final check:** one batched read of the top 50 items and their containers (containers are cached, dropped on a container change): a deleted item or principals that no longer match → dropped; an item edited since it was indexed stays, with title and snippet built from its current text, so no removed text is shown. A folder revoke is one container write in the item store, so it applies here at once while the index re-tags in the background. If too few results survive, fetch the next page
- **ACL changes:** they go through the highest-priority lane (DD2); re-tagging an item re-adds its chunks with the stored vectors, no re-embedding. Grants show up after the re-tag (\~30 s, DD3); revocations at the final check at once
- **Offboarding:** a disabled user in the directory ends their sessions, so no query runs as them

**Size:** principal cache: 2M users × \~1 KB ≈ 2 GB. ACL changes \~10M items/day ≈ 115/s, small next to content. A share change on a 100k-item folder → 150k chunk re-adds, \~30 s at \~5k/s on a shard writer. Final check: one batched read, \~10 ms

**When things fail:** directory sync stale → last synced groups (removals land when it catches up; the item-level final check still applies); item store unreachable → fail closed, return an error, never unchecked results; a source that sends no permission events is polled for them every 2 min (DD2)

**Trade-off:** I chose early binding plus a final check against our item store, because a search then costs no source API calls and filters inside the index. Late binding (asking the source per result) is always current but costs calls per search and empties pages; I'd use it only on the top 10 for an app that reports no permission changes.

**In the interview:** "I normalize every app's sharing into principals and store each chunk's flattened allow list in the index. Groups are not expanded into chunks, so a membership change touches no chunk; at query time I expand the user into user plus groups and filter on tenant and allow inside both searches, so restricted items never crowd out allowed ones. Then a final batched check of the top 50 against our item store drops anything deleted or revoked since; a folder revoke applies there at once while the index re-tags in the background. If the item store is unreachable, I fail closed. I chose early binding plus that check over asking the source per result, because a search then costs no source API calls; I'd ask the source only for an app that reports no permission changes. Here I'd do the math: the principal cache is 2M users at about 1 KB, 2 GB, and a 100k-item folder share is 150k chunk re-adds, about 30 seconds."

### Step 2 · DD2 Connectors: freshness under rate limits

![Step 2 · DD2 Connectors: freshness under rate limits](diagrams/step-2.png)

#### DD2 · Edits searchable in minutes without blowing the source's limits

**Problem:** a nightly full crawl is a day stale and wastes the budget; webhooks alone get lost, arrive out of order or don't exist for some apps

**Changed:** webhooks and polling both only mark a (tenant, app) dirty; a fetch worker then pulls the delta since our stored cursor, spending tokens from one budget per (tenant, app) in priority order

- **Webhooks as hints:** the receiver checks the signature, then marks that (tenant, app) dirty and returns at once; it never trusts the payload's content. A lost webhook is caught by the next poll, and order doesn't matter because the worker reads the current state and keeps the newer source_version
- **Polling:** every 2 min for every (tenant, app), so a lost webhook costs at most 2 min; a delta call returns changes since the cursor in pages of 100, and the cursor is saved once the page's changes are written and its body fetches queued, so it never waits on bodies
- **Coalesce:** the delta cursor is per (tenant, app) and the queue keeps one pending pull per (tenant, app), so a burst of webhooks across many containers becomes one pull that pages through every change since the cursor; a doc being edited has its body fetched at most once a minute, so 50 saves become one fetch
- **Three lanes:** 1) the delta pull itself (cheap list pages): each page's permission changes and deletes are applied at once, 2) body fetches for the page's edits and new items, 3) backfill and reconcile. One token bucket per (tenant, app) in the KV store, set to 80% of the app's limit; lane 1 takes first, lane 3 only leftovers. A 429 halves the bucket and honors Retry-After; it grows back 10% a minute
- **Skip work:** an unchanged content_hash skips chunking and embedding; an ACL-only change only re-tags (DD1)
- **Backfill and reconcile:** a new connection lists newest first, so recent items are searchable early. A reconcile lists all ids and finds deletes the source never reported, daily for a typical tenant, weekly for the largest (\~8 days if all in one app)

**Size:** largest tenant, worst case all in one app: 10M changes/day ≈ 6.9k/min; 10% are doc edits ≈ 690/min, \~300/min after the 1-min debounce (assumed) → 300 body fetches; the other \~6.2k/min come in delta pages of 100 ≈ 62 calls (assumed: chat, ticket and email deltas return content inline; only docs need a body fetch, and an app that returns ids only must offer a batch fetch) → \~360 calls/min, under our 800/min. At the 3× peak that is \~1.1k/min, over 800: lane 3 pauses and the per-doc debounce widens to a few minutes until lane 2 fits; spread over 4 apps it fits as is (\~270/min each). Backfill of a 2k-employee tenant: 10M items → 100k list pages + 1M doc bodies (10% docs) = 1.1M calls ÷ 800/min ≈ 1,375 min ≈ 23 h in one app, \~6 h spread over 4 apps. Reconcile: 10M ids ÷ 100 per page = 100k calls/day ≈ 70/min. Largest tenant (500M items over 4 apps): a reconcile is 5M calls ≈ 1–2 days on lane-3 leftovers (\~8 days if all in one app: it then runs back to back, an \~8-day cycle), so weekly; its first backfill is \~55M calls ≈ 2 weeks, newest first. Embedding at peak: \~7k items/s × 1.5 chunks ≈ 10k chunks/s × 200 tokens = 2M tokens/s ÷ \~100k tokens/s per GPU (small model, assumed) = 20 GPUs. Latency: webhook \~1 s + delta pull \~2 s + embed \~2 s + visible in index \~30 s (DD3) ≈ 35 s; poll-only apps add up to 2 min

**When things fail:** source down or throttling → backoff, the item stays at its last version and the status page shows "last synced"; a backlog → lane 2 waits behind lane 1, lane 3 stops; credentials revoked → connection paused and admin alerted; if a source can't be synced for 24 h its results are hidden, since we can no longer see its revocations

**Trade-off:** I chose webhooks as hints plus a 2-minute cursor poll, because webhooks give \~1 min freshness and polling makes lost or missing webhooks harmless. Webhooks alone are cheaper but silently drift; polling alone gives only 2-min freshness; I'd slow polling to 15 min for apps whose webhooks prove reliable, to cut \~2k mostly empty polls/min.

**In the interview:** "Webhooks and a 2 minute poll only mark a tenant and app dirty; a worker then pulls the delta since our stored cursor. That makes lost or out-of-order webhooks harmless, because the worker reads current state and keeps the newer source_version, and a burst of webhooks coalesces into one pull. Calls spend one token bucket per tenant and app, set to 80% of the source's limit, with three lanes: the delta pull with permission changes and deletes first, body fetches second, backfill and reconcile on leftovers. If a source can't sync for 24 hours, its results are hidden, since we can't see revocations. I chose hints plus polling over webhooks alone, which silently drift; I'd slow polling to 15 minutes for apps whose webhooks prove reliable. Here I'd do the math: the largest tenant's 10M changes a day is about 6.9k a minute, which becomes about 360 calls a minute after debouncing and paging, under our 800; at peak, three times that, lane 3 pauses."

### Step 3 · DD3 Index: separate indexing and serving, tenant shards, hybrid ranking

![Step 3 · DD3 Index: separate indexing and serving, tenant shards, hybrid ranking](diagrams/step-3.png)

#### DD3 · Fast, relevant search with indexing off the serving path

**Problem:** indexing and merging on query nodes slow searches; one shared index lets a big tenant hurt small ones; BM25 alone misses meaning, vectors alone miss exact ids and names

**Changed:** writers build immutable segments from a log and replicas only load them; a shard map routes each tenant to its own shards; each query runs BM25 and vector search and fuses them

- **Separate indexing and serving:** each shard's writer consumes its log partition and every 15 s publishes a small segment (BM25 postings, HNSW graph on 8-bit vectors, allow and tenant fields, delete bitmap) to the object store; replicas download it in seconds. Per item, a writer keeps the content (or delete) with the newest source_version and the allow list with the newest acl_version, so a late, older write (two racing fetches, a re-tag built from old vectors) can't roll either back. Merges run on writers and replicas swap in the merged segment. A new replica or a reshard just loads segments, no re-embedding
- **Tenant shards:** small tenants are packed into shared shards, and every query gets tenant_id from the token; a tenant past \~100 GB gets dedicated shards split by item hash, so a query only touches its tenant's shards. Moving a tenant first sends its new writes to both shards' logs, then rebuilds its segments on the new shard from item-store blobs (stored vectors), then flips the shard map; the newest-version rule makes the overlap harmless, so no write made during the move is lost. Per-tenant query and write quotas; the busiest tenants get extra replicas
- **Hybrid retrieval:** per shard, BM25 (title boosted) and vector search each return top 100 with the filter applied inside the search (a very selective filter switches to an exact scan, as in Vector Database). Chunks collapse to their best per item, then reciprocal rank fusion
- **Ranking:** in the query service, over the top 100: fused score, title match, recency (fast decay for chat, slow for docs), opens in the tenant over 30 days, and closeness to the author (same team, people I message). At launch these are fixed hand-tuned weights; once clicks accumulate, a small gradient-boosted model over the same features, one for all tenants, with no content features. Then the final check (DD1) and snippets

**Size:** per chunk ≈ 384 B vector + \~100 B graph links ≈ 0.5 KB → 15B × 0.5 KB = 7.5 TB in memory; at 150 GB per node (256 GB RAM) → \~50 shards, × 2 replicas = 100 serving nodes. BM25 postings \~30% of \~10 TB text (\~1 KB per item) ≈ 3 TB, \~60 GB per shard on SSD. Average tenant 10M items × 1.5 × 0.5 KB = 7.5 GB → \~20 tenants per shared shard; the largest, 500M items → 750M chunks ≈ 375 GB → 4 dedicated shards of \~95 GB. Peak 1k q/s over 50 shards ≈ 20 q/s per shard, 10 per replica. Writes at peak 10k chunks/s ≈ 200/s per shard. Latency: query embed \~10 ms + filtered search \~50 ms + fusion and ranker \~20 ms + final check \~10 ms + snippets \~20 ms ≈ 110 ms, well inside 500 ms p95

**When things fail:** a replica down → the other serves while a new one loads segments from the object store; a writer down → its partition waits in the log and that shard goes stale but stays searchable; a tenant over its query quota → 429 for that tenant only

**Trade-off:** I chose tenant-routed shards (packed when small, split when large) because a query touches one or a few shards and a tenant's load stays on them. Hashing all chunks over all shards spreads load evenly but makes every query fan out to 50 shards; I'd switch only if most tenants each outgrew a shard, since tenant routing would then fan out anyway.

**In the interview:** "I separate indexing from serving: each shard's writer consumes its log partition and every 15 seconds publishes an immutable segment to the object store, and replicas just load it. Writers keep the newest source_version and acl_version per item, so a late older write can't roll either back. Small tenants are packed into shared shards, and a tenant past about 100 GB gets its own shards, so a query only touches its tenant's shards. Each shard runs filtered BM25 and vector search, top 100 each, fused with reciprocal rank fusion, then a small feature ranker. A dead writer leaves its shard stale but searchable. I chose tenant routing over hashing every chunk across all shards because otherwise every query fans out to 50 shards; I'd switch only if most tenants outgrew a shard. Here I'd do the math: 15B chunks at about half a KB is 7.5 TB in memory, about 50 shards of 150 GB, and 1k queries a second is about 20 per shard."
