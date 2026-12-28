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
- **Fresh:** an edit, new item or delete is searchable within \~5 min p95 (\~1 min for apps with webhooks, \~2 min for an edited doc; a delete the source never reports, by the next reconcile: daily, weekly for the largest tenants)
- **Fast and relevant:** search p95 < 500 ms; hybrid BM25 + vector ranking
- **Isolated:** tenants never see each other's data; one tenant's backfill or query burst doesn't slow others
- **Scale (assumed):** 1,000 tenants, 2M employees (average 2k, largest 100k); \~5k items per employee → 10B items, \~1.5 chunks per item → 15B chunks; \~100 changes per employee per day → 200M/day ≈ 2.3k/s, peak \~7k/s; 10 searches per employee per day → 20M/day ≈ 230/s, peak \~1k/s; each source app allows us \~1,000 requests/min per (tenant, app)

### API

- GET /search?q=&apps=&page_token= → [{item_id, app, title, snippet, url, updated_at}]
- POST /connections {app, oauth_code} (tenant admin) → connection_id
- POST /webhooks/{app}/{connection_id} (called by source apps)

Below the line: GET /connections/{id}/status (last synced, backlog), DELETE /connections/{id}

Auth: SSO → (tenant_id, user_id); the tenant comes from the token, never from the request

### Entities

- **connection** (relational DB): connection_id, (tenant_id, app) unique → credentials ref, delta cursors, status, last_synced_at, dirty, bucket_tokens, bucket_rate, bucket_refilled_at (DD2), pull_lease_until
- **body_fetch** (same DB, DD2): (connection_id, item_id) PK, source_version (newest seen), not_before (the 1-min debounce)
- **item** (relational DB, sharded by tenant_id): (tenant_id, item_id) PK (item_id = app + the source's own id), app, container_id, title, url, source_version, content_hash, own principals, acl_version (bumped on any change to its own or its containers' principals; each re-tag carries it), deleted; text, chunks and vectors in an object-store blob
- **container**: (tenant_id, container_id) → principals, parent_id (folder, channel, project, mailbox)
- **principal** (relational DB, beside items): (tenant_id, user_id) → app identities, groups and channels the user belongs to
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

**Why start here:** the simplest design that covers the core flows; then fix the problems one by one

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

- **Normalize, flatten per item:** each app's user id maps to our employee id by verified email from the directory; unmapped guests map to nothing. Sharing becomes principals: user:u, group:app:g (also channels, projects), everyone:tenant; "anyone with the link" counts as only the explicit principals. The item store keeps the source's shape (item's own principals + container chain); the index gets the flattened list in each chunk's allow field. Groups are not expanded into chunks, so a membership change touches no chunk
- **Query time:** the query service expands the user into principals (user + groups, \~100 on average, up to a few thousand) from the principals table, cached 1 min and dropped on a membership change. The index applies tenant_id AND allow ∈ principals inside both searches, so restricted items never crowd out allowed ones
- **Final check:** one batched read of the top 50 items and their containers: a deleted item or principals that no longer match → dropped; an edited item stays, with title and snippet from its current text. A folder revoke is one container write in the item store, so it applies here at once while the index re-tags in the background. If too few results survive, fetch the next page
- **ACL changes:** they go first in the connector's highest-priority lane (DD2); re-tagging re-adds an item's chunks with the stored vectors, no re-embedding. Grants show up after the re-tag (\~30 s, DD3); revocations at the final check at once. A user disabled in the directory has their sessions ended

**Size:** principal cache: 2M users × \~1 KB ≈ 2 GB. ACL changes \~10M items/day ≈ 115/s, small next to content. A share change on a 100k-item folder → 150k chunk re-adds, \~30 s at \~5k/s on a shard writer. Final check: one batched read, \~10 ms. Item store: 10B rows × \~1 KB (assumed) ≈ 10 TB, \~20 shards of \~500 GB by tenant (the largest tenant fills about one); the final check reads 1k q/s × 50 items ≈ 50k rows/s at peak, in batches

**When things fail:** directory sync stale → last synced groups (the item-level final check still applies); item store unreachable → fail closed, return an error, never unchecked results; a source that sends no permission events is polled for them every 2 min (DD2)

**Trade-off:** I chose early binding plus a final check against our item store, because a search then costs no source API calls and filters inside the index. Late binding (asking the source per result) is always current but costs calls per search and empties pages; I'd use it only on the top 10 for a small tenant's app that reports no permission changes: at \~10 calls per search, the largest tenant's 100k × 10 = 1M searches/day ≈ 12/s would need \~7k calls/min against our 800/min budget.

**In the interview:** "I normalize every app's sharing into principals and store each chunk's flattened allow list in the index. Groups aren't expanded into chunks; at query time I expand the user into user plus groups and filter on tenant and allow inside both searches, so restricted items never crowd out allowed ones. Then a final batched check of the top 50 against our item store drops anything deleted or revoked since; a folder revoke applies there at once while the index re-tags in the background. If the item store is unreachable, I fail closed. I chose early binding plus that check over asking the source per result, because a search then costs no source API calls; I'd ask the source only for a small tenant's app that reports no permission changes, since 10 calls per search blows a big tenant's budget. Here I'd do the math: the principal cache is 2M users at about 1 KB, 2 GB, and a 100k-item folder share is 150k chunk re-adds, about 30 seconds."

### Step 2 · DD2 Connectors: freshness under rate limits

![Step 2 · DD2 Connectors: freshness under rate limits](diagrams/step-2.png)

#### DD2 · Edits searchable in minutes without blowing the source's limits

**Problem:** a nightly full crawl is a day stale and wastes the budget; webhooks alone get lost, arrive out of order or don't exist for some apps

**Changed:** one connector worker service replaces the crawler: webhooks and polling only mark a (tenant, app) dirty on its connection row; a worker then pulls the delta since our stored cursor, spending tokens from one budget per (tenant, app) in priority order, and normalizes, chunks and embeds what changed

- **Webhooks as hints, plus polling:** the receiver checks the signature, marks that (tenant, app) dirty and returns at once; it never trusts the payload's content. Every (tenant, app) is also polled every 2 min, so a lost webhook costs at most 2 min. Order doesn't matter because the worker reads the current state and keeps the newer source_version. The cursor is saved once a delta page's changes are written and its body fetches queued as body_fetch rows, so a worker crash loses no edit
- **Coalesce:** there is one pending pull per (tenant, app), so a burst of webhooks becomes one pull that pages through every change since the cursor; a doc being edited has its body fetched at most once a minute, so 50 saves become one fetch; its row is deleted only if source_version hasn't changed since the fetch began, else not_before moves 1 min ahead, so a save during it is fetched next. A worker claims a dirty connection with one conditional UPDATE that takes pull_lease_until and clears dirty, so two workers never page the same cursor; a webhook during the pull sets dirty again
- **Three lanes, one budget:** 1) the delta pull itself, whose permission changes and deletes are applied at once, 2) body fetches for edits and new items, 3) backfill and reconcile. One token bucket per (tenant, app) on the connection row, set to 80% of the app's limit; a worker takes tokens a few at a time with one conditional UPDATE, so the existing DB needs no separate store; lane 1 takes first, lane 3 only leftovers. A 429 halves the bucket and honors Retry-After; it grows back 10% a minute
- **Skip work, backfill, reconcile:** an unchanged content_hash (saved only after the item's chunks are sent to the index) skips chunking and embedding; an ACL-only change only re-tags (DD1). A new connection lists newest first, so recent items are searchable early. A reconcile lists all ids to find deletes the source never reported: daily, weekly for the largest tenants

**Size:** largest tenant, worst case all in one app: 10M changes/day ≈ 6.9k/min; 10% are doc edits ≈ 690/min, \~300/min after the 1-min debounce (assumed) → 300 body fetches; the other \~6.2k/min come in delta pages of 100 ≈ 62 calls (assumed: chat, ticket and email deltas return content inline) → \~360 calls/min, under our 800/min. At the 3× peak that is \~1.1k/min: lane 3 pauses and the per-doc debounce widens until lane 2 fits; spread over 4 apps it fits as is. Embedding at peak: \~10k chunks/s × 200 tokens = 2M tokens/s ≈ 20 GPUs (small model, assumed). Backfill and reconcile get lane 3's \~440 spare calls/min (800 − 360) ≈ 630k calls/day: listing the largest tenant's 500M items spread over 4 apps (assumed) is 125M ids per app at 100 per page ≈ 1.25M calls ≈ 2 days, so a weekly reconcile fits (an average tenant's 2.5M per app takes \~1 h, so daily fits). A backfill lists the same way, but each doc body is one call: if 10% of items are docs (assumed), the largest tenant has 50M bodies, and even the docs app's whole 800/min (\~1.15M/day) takes about 6 weeks, so recent items come first and we ask for a raised quota or a bulk export at onboarding. Latency: webhook \~1 s + delta pull \~2 s + embed \~2 s + visible in index \~30 s (DD3) ≈ 35 s; an edited doc adds its 1-min debounce (≈ 95 s), poll-only apps up to 2 min

**When things fail:** source down or throttling → backoff, items stay at their last version and the connection's last_synced_at stops advancing; credentials revoked → connection paused and admin alerted; if a source can't be synced for 24 h its results are hidden, since we can no longer see its revocations

**Trade-off:** I chose webhooks as hints plus a 2-minute cursor poll, because webhooks give \~1 min freshness and polling makes lost or missing webhooks harmless. Webhooks alone are cheaper but silently drift; polling alone gives only 2-min freshness; I'd slow polling to 15 min for apps whose webhooks prove reliable, to cut \~2k mostly empty polls/min.

**In the interview:** "Webhooks and a 2 minute poll only mark a tenant and app dirty; a worker then pulls the delta since our stored cursor. That makes lost or out-of-order webhooks harmless, because the worker reads current state and keeps the newer source_version. Calls spend one token bucket per tenant and app, set to 80% of the source's limit, with three lanes: the delta pull with permission changes and deletes first, body fetches second, backfill and reconcile on leftovers. A source that can't sync for 24 hours has its results hidden, and a big tenant's backfill takes weeks under the limit, so it goes newest first. I chose hints plus polling over webhooks alone, which silently drift; I'd slow polling to 15 minutes for apps whose webhooks prove reliable. Here I'd do the math: the largest tenant's 10M changes a day is about 6.9k a minute, which becomes about 360 calls a minute after debouncing and paging, under our 800; at peak, about 1.1k, lane 3 pauses and the per-doc debounce widens until the rest fits."

### Step 3 · DD3 Index: separate indexing and serving, tenant shards, hybrid ranking

![Step 3 · DD3 Index: separate indexing and serving, tenant shards, hybrid ranking](diagrams/step-3.png)

#### DD3 · Fast, relevant search with indexing off the serving path

**Problem:** indexing and merging on query nodes slow searches; one shared index lets a big tenant hurt small ones; BM25 alone misses meaning, vectors alone miss exact ids and names

**Changed:** writers build immutable segments from a log and replicas only load them; a shard map routes each tenant to its own shards; each query runs BM25 and vector search and fuses them

- **Separate indexing and serving:** each shard's writer consumes its log partition and every 15 s publishes a small segment (BM25 postings, HNSW graph on 8-bit vectors, allow and tenant fields, delete bitmap) to the object store; replicas download it in seconds. Per item, a writer keeps the content (or delete) with the newest source_version and the allow list with the newest acl_version, so a late, older write (two racing fetches, a re-tag built from old vectors) can't roll either back. Merges run on writers; a new replica just loads segments, no re-embedding
- **Tenant shards:** small tenants are packed into shared shards, and every query gets tenant_id from the token; a tenant past \~100 GB gets dedicated shards split by item hash, so a query only touches its tenant's shards. Per-tenant query and write quotas; the busiest tenants get extra replicas
- **Hybrid retrieval:** per shard, BM25 (title boosted) and vector search each return top 100 with the filter applied inside the search (a very selective filter switches to an exact scan, as in Vector Database). Chunks collapse to their best per item, then reciprocal rank fusion
- **Ranking:** in the query service, over the top 100, with fixed hand-tuned weights: fused score, title match, and recency (fast decay for chat, slow for docs). Then the final check (DD1) and snippets

**Size:** per chunk ≈ 384 B vector + \~100 B graph links ≈ 0.5 KB → 15B × 0.5 KB = 7.5 TB in memory; at 150 GB per node (256 GB RAM) → \~50 shards, × 2 replicas = 100 serving nodes. BM25 postings \~60 GB per shard on SSD. Average tenant 10M items × 1.5 × 0.5 KB = 7.5 GB → \~20 tenants per shared shard; the largest, 500M items ≈ 375 GB → 4 dedicated shards. Peak 1k q/s over 50 shards ≈ 20 q/s per shard. Latency: query embed \~10 ms + filtered search \~50 ms + fusion and ranker \~20 ms + final check \~10 ms + snippets \~20 ms ≈ 110 ms, well inside 500 ms p95

**When things fail:** a replica down → the other serves while a new one loads segments from the object store; a writer down → its partition waits in the log and that shard goes stale but stays searchable; a tenant over its query quota → 429 for that tenant only

**If there's time:** moving a tenant to new shards (write to both logs, rebuild its segments from item-store blobs, flip the shard map; newest version wins, so nothing is lost); open counts and closeness to the author as features (needs click logging and an org graph), then a small gradient-boosted ranker over them once clicks accumulate

**Trade-off:** I chose tenant-routed shards (packed when small, split when large) because a query touches one or a few shards and a tenant's load stays on them. Hashing all chunks over all shards spreads load evenly but makes every query fan out to 50 shards; I'd switch only if most tenants each outgrew a shard, since tenant routing would then fan out anyway.

**In the interview:** "I separate indexing from serving: each shard's writer consumes its log partition and every 15 seconds publishes an immutable segment to the object store, and replicas just load it. Writers keep the newest source_version and acl_version per item, so a late older write can't roll either back. Small tenants are packed into shared shards, and a tenant past about 100 GB gets its own shards, so a query only touches its tenant's shards. Each shard runs filtered BM25 and vector search, top 100 each, fused with reciprocal rank fusion, then a small hand-weighted ranker. A dead writer leaves its shard stale but searchable. I chose tenant routing over hashing every chunk across all shards because otherwise every query fans out to 50 shards; I'd switch only if most tenants outgrew a shard. Here I'd do the math: 15B chunks at about half a KB is 7.5 TB in memory, about 50 shards of 150 GB, and 1k queries a second is about 20 per shard."
