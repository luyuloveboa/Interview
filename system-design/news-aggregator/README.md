# Personalized News Aggregator · system design, step by step

**Company tags:** `Rippling`

> Part 2 · Design: a scheduler leases due sources from Postgres and hands them to fetchers keyed by host, so politeness is enforced by the one fetcher that owns each host; each source's poll interval halves when a poll finds several new items and grows when it finds none, between 2 min and 6 h; one clusterer per language drops copies by SimHash and joins each article to a story by nearest neighbours among the last 72 h of articles, as a single writer whose state is snapshotted and replayed, so story ids are deterministic; a ranker publishes versioned top lists per topic and region every minute, a user's feed blends their top topics into a 200-story snapshot that the cursor pages through, so new articles never shift a page

Diagrams are Mermaid. Orange = new or changed in that step. Per-host politeness and robots.txt work as in [Web Crawler](../web-crawler/README.md); the leased poller with a sequence number comes from [Webhook Delivery](../webhook-delivery/README.md); banded hash lookups for near-duplicates from [Image Sharing with Deduplication](../image-sharing-dedup/README.md); card hydration and cursor paging from [News Feed](../news-feed/README.md). This design focuses on what differs: a few hundred thousand sources we must poll, not crawl, and the same story written by hundreds of publishers.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; confirm with the interviewer):

1. Ingest articles from publishers through feeds (RSS / Atom), publisher APIs and push, and by crawling section pages of sites with no feed
2. Group articles about the same event into one story, and drop copies of the same text
3. Topic and category pages (World, Tech, a followed topic), per region and language
4. A personalized feed of stories, ranked, paged with a cursor that never repeats or skips while new articles arrive

Below the line: training the ranking model, full-text search, breaking-news push notifications, ads, paywalls and licensing, comments

### Non-functional requirements

- **Fresh:** an article from a top source shows in its topic pages within 5 min of publishing (p95); other sources within their poll interval (\~15 min for mid-size sources, at most 6 h for ones that rarely post)
- **Fast:** feed or topic page p99 < 200 ms
- **Available over consistent:** reads keep working, slightly stale, if ingestion, clustering or ranking is down
- **Polite:** at most 1 request/s per host by default, robots.txt and Retry-After honored, publishers can opt out
- **Scale (assumed):** 200K sources; 5M new articles/day (\~58/s, peak \~175/s); 100M daily users × \~30 reads/day = 3B/day (\~35k/s, peak 100k/s: 60k feed pages, 30k topic pages, 10k story pages); article metadata \~2 KB, kept 1 year; extracted text \~10 KB, kept 30 days

### API

- GET /feed?cursor= → {stories: [card], next_cursor}; a card is story_id, title, lead article (publisher, url, image), source count, updated_at
- GET /topics/{topic_id}?region=&lang=&cursor= → same shape, not personalized
- GET /stories/{story_id} → all coverage, grouped by publisher
- POST /me/topics {topic_id, follow / unfollow} · POST /me/feedback {story_id, click / hide / less_like_this}
- Publishers: POST /publisher/articles {url, title, published_at, ...} with an API key → 202 (push); register feed URLs or opt out in a publisher console

### Entities

- **source** (Postgres): source_id, publisher_id, kind (feed / api / page), url, host, interval, next_poll_at, lease_seq, etag, last_modified, last_item_at, error_count, status
- **publisher** (Postgres): publisher_id, domains, authority (0–1), opt_out
- **url_seen** (key-value store): hash of normalized URL → article_id, state (claimed / stored), claimed_at; written with a conditional insert
- **article** (same store): article_id = first 16 bytes of SHA-256(normalized canonical URL), url, publisher_id, title, summary, image_url, published_at, language, topics, entities, content_hash, simhash, embedding (256 × fp16), dup_of, story_id; text in object storage
- **story** (same store): story_id = article_id of its first article, language, regions (from publisher countries and place entities), lead_article_id, topics, first_seen, updated_at, merged_into; **story_member** rows (story_id, article_id)
- **topic list** (Redis): toplist:{lang, region, topic}:{version} → top 500 entries (story_id, score, lead publisher_id), by score; pointer :current → version
- **feed snapshot** (Redis, TTL 30 min): snap:{user_id}:{snap_id} → 200 story ids
- **user_state** (key-value store): user_id, region, language, followed topics, topic weights, last 500 clicked or hidden story ids

## Part 2 · Design, step by step

### Step 0 · Baseline (high-level design)

```mermaid
flowchart LR
  CRON[Cron fetcher: every source every 15 min] -- "RSS, APIs, pages" --> PUB[Publisher sites]
  CRON -- "parsed articles" --> DB[(SQL DB: sources, articles)]
  APP[App] -- "GET /feed, /topics, /stories" --> API[Feed API]
  API -- "my topics, ORDER BY time, OFFSET n" --> DB
```

#### Step 0: works, but has problems

**Core 1 · ingest:** a cron job polls every source, parses items and inserts new URLs as articles

**Core 2 · group:** articles whose normalized titles match are shown as one

**Core 3 · topic pages:** SELECT articles in the topic ORDER BY published_at DESC

**Core 4 · feed:** the same query over the user's followed topics, paged with LIMIT 20 OFFSET n

**Why start here:** the simplest thing that meets every functional requirement; then fix the problems one by one

**Problems:**

1. A fixed 15 min is too slow for a wire service and wasteful for a blog that posts weekly (19.2M polls/day); 50 feeds on one host are hit in the same second; a dead source is retried forever
2. A wire story republished by 300 papers with edited headlines fills the feed 300 times, and different write-ups of one event are never grouped
3. 100k QPS of per-user ORDER BY queries can't run on one SQL database, and OFFSET paging repeats or skips articles as new ones arrive

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Ingestion with adaptive poll scheduling and politeness

```mermaid
flowchart LR
  SCH[Scheduler: lease due sources]:::new -- "SKIP LOCKED, lease_seq" --> SRC[(Postgres: sources, publishers)]:::new
  SCH -- "key = host" --> FK[Kafka: fetch tasks]:::new
  FK --> F[Fetchers: one owner per host, gap, robots, conditional GET]:::new
  F --> PUB[Publisher feeds, APIs, pages]
  F -- "result: new interval, etag, lease_seq" --> SRC
  F -- "conditional insert" --> KV[(Key-value store: url_seen, articles)]:::new
  PP[Publisher push API]:::new --> RAW
  F -- "new items" --> RAW[Kafka: raw articles]:::new
  RAW --> EN[Enrich workers: text, language, topics, entities, SimHash, embedding]:::new
  EN --> KV
  classDef new stroke:#f60,stroke-width:3px
  class SCH,SRC,FK,F,KV,PP,RAW,EN new
```

#### DD1 · Poll each source about as often as it publishes, never faster than its host allows

**Problem:** sources range from a wire service posting every minute to blogs posting monthly; polling all at one rate is both stale and wasteful, and many sources share a host

**Changed:** each source has its own interval and next_poll_at; a scheduler leases due sources; fetchers are keyed by host so one owner enforces politeness; new URLs are claimed once and enriched

- **Lease:** every second the scheduler runs SELECT due sources FOR UPDATE SKIP LOCKED LIMIT 1000, sets next_poll_at = now + 10 min (a lease) and lease_seq + 1, and produces fetch tasks keyed by host. The fetcher writes the result only WHERE lease_seq matches, so a late, stale fetch can't overwrite a newer one; a lost task is simply polled again when the lease ends
- **Adaptive interval:** after each poll, n = items not seen before. n = 0 → interval × 1.5; n ≥ 2 → interval ÷ 2; n = 1 → keep. Clamped to [2 min, 6 h], with ±10% jitter so sources don't line up. This aims at about one new item per poll, which would let an item wait a whole posting gap, so the \~10k feeds of top publishers (by authority) that don't push stay pinned at 2 min: the 5-min target needs it and their polls are mostly cheap 304s. If every item in the feed is new (no overlap with what we have), we may have missed some: halve the interval and fetch the site's news sitemap once
- **Cheap polls:** conditional GET with ETag / If-Modified-Since, so an unchanged feed is a 304 with no body. Push sources (publisher API, feed hub callbacks) arrive in seconds and are still polled every 6 h as a safety net
- **Politeness:** fetch tasks are keyed by host, so one fetcher owns each host and keeps a small queue per host in memory (a slow host never blocks the others on its partition), spacing requests: at least 1 s apart, or the robots.txt crawl-delay, and at most 2 in flight. robots.txt is cached 24 h; 429 / 503 honor Retry-After. Half of a host's budget (43k requests/day) is reserved for feed polls; if a host's sources want more, the scheduler stretches their intervals in proportion, and the rest is for article page fetches. User-Agent names us with a contact URL; opt_out stops a publisher at once
- **New articles:** normalize the item URL (lowercase host, drop fragments and tracking parameters) and claim it in url_seen with a conditional insert; only the winner fetches the page (through the same host owner), reads its canonical link and claims that too, so a mobile or tracking variant of a known URL is dropped. Order: claim, fetch page, produce to raw articles, mark the claim stored, then write the source result; a crash anywhere before the last step leaves the old etag, so the source is re-polled when its lease ends, and only claims still unstored after 5 min may be taken again, so an item already in Kafka is not produced twice (a rare repeat is skipped by the clusterer, which ignores an article_id it has already placed). A poll that meets a claim still unstored (a crashed attempt's redelivered task, or a push in flight) also leaves the source result unwritten, so the new etag can't hide that item and the source is re-polled at lease end; push items take the same claim in the push API. Enrich workers extract text, detect language, classify topics, extract entities, compute SimHash and an embedding, and upsert the article keyed by article_id, writing only their own columns, so a retry writes the same values and never clears dup_of or story_id, which only the clusterer writes. A known URL whose feed entry shows a newer updated time is re-fetched and its title and text updated, keeping its story
- **Errors:** timeouts and 5xx double the interval up to 6 h; after 3 days of failures the source is marked broken and shows in the publisher console

**Size:** 10k hot sources at 2 min (7.2M polls/day) + 40k at \~15 min (3.8M) + 150k at \~3 h (1.2M) ≈ 12.2M polls/day ≈ 140/s, fewer than the fixed 19.2M and fresher where it matters. \~80% are 304s; 2.4M bodies × 50 KB ≈ 120 GB/day. Article pages: \~60% of 5M need a fetch × 100 KB ≈ 300 GB/day ≈ 3.5 MB/s. A host with 200 feeds that each want 2 min would need 144k polls/day; the 43k budget stretches them to \~6.7 min, so we ask that publisher for one all-articles feed or push. Freshness for a hot source: ≤ 2 min wait + \~20 s fetch and enrich + ≤ 1 min clustering and ranking (DD2, DD3) + ≤ 1 min of caches (CDN 30 s, feed-server lists 30 s) ≈ 4.3 min worst case, inside 5 min. Stores: 5M × 2 KB = 10 GB/day, 3.7 TB/year, × 3 replicas ≈ 11 TB; text 50 GB/day × 30 days = 1.5 TB in object storage

**When things fail:** a fetcher crashes → its host partitions move to another fetcher; unfinished sources are re-polled when their lease ends, and repeated items lose the url_seen insert; the scheduler's Postgres fails over → polling pauses a minute and resumes, since every due row is still due; enrich lags → raw articles wait in Kafka (7 days)

**Trade-off:** I chose a simple multiply / divide rule per source over predicting each source's publish times (hour-of-week models), because it adapts within a few polls and needs no training. A predictive schedule is better for sources with sharp daily patterns (a morning edition after a quiet night), and I'd add it for mid-size sources whose interval stretches overnight and misses the first morning items.

**In the interview:** "A scheduler leases due sources from Postgres, fetchers keyed by host enforce one request a second and robots.txt, and each source's interval halves when it has news and grows when it doesn't, between 2 minutes and 6 hours."

### Step 2 · DD2 Drop copies and cluster articles into stories

```mermaid
flowchart LR
  EN[Enrich workers] -- "key = language" --> CK[Kafka: enriched articles]:::new
  CK --> CL[Story clusterer, one owner per language: SimHash bands 7 d, kNN of last 72 h]:::new
  CL -- "dup_of, story_id, story_member" --> KV[(Key-value store: articles, stories)]
  CL -- "state + offset every 10 min" --> OS[(Object storage: snapshots)]:::new
  CL -- "story changed" --> SK[Kafka: story updates]:::new
  classDef new stroke:#f60,stroke-width:3px
  class CK,CL,OS,SK new
```

#### DD2 · One card per event, however many publishers write it

**Problem:** \~30% of articles are syndicated copies with small edits, and different write-ups of one event share no text; two articles of a new story arriving together must not start two stories

**Changed:** one clusterer per language reads articles in order; it first drops copies by SimHash, then joins the article to a story by its nearest neighbours; it is the only writer of story membership, with its state in memory, checkpointed

- **Copies:** content_hash catches exact copies. SimHash: 64 bits over weighted word 3-grams of the text; small edits move a few bits. Two texts are copies if ≤ 3 bits differ. The hash is split into 4 bands of 16 bits; with ≤ 3 differing bits at least one band matches exactly, so we look up 4 buckets and check the full distance. A copy gets dup_of = the earliest article and joins its story, and the story shows one entry with "also in N sources"
- **Stories:** for a non-copy, find the 10 nearest articles by embedding (title + first paragraphs) among the last 72 h of the same language. Join the story most of the neighbours above cosine 0.80 belong to, if the article shares at least one named entity with that story's articles and the story was updated in the last 48 h; otherwise start a new story with story_id = this article_id. The kNN index is in memory, one small graph index per 6 hours, append-only, with graph levels drawn from a hash of the article_id rather than a random generator; we query the last 12 in parallel, merge by (distance, article_id) and drop the oldest
- **No races:** articles are keyed by language, so one consumer decides everything for a language, in Kafka order; it never needs a lock. It writes article.story_id and a story_member row, both upserts, then emits "story changed" with the counts
- **Deterministic replay:** state (SimHash bands, kNN indexes, and a story table: article → story, each story's entities, updated_at, merged_into) is snapshotted every 10 min to object storage with the Kafka offset. A new owner loads the snapshot and replays from that offset; the same state, the same inputs in the same order and story_id = founding article_id give the same decisions, so replays rewrite the same rows. Decisions read only this state, never the key-value store, which may already hold the dead owner's later writes. Anything time-based uses the Kafka message's timestamp (set when enriched), not the wall clock or the publisher's published_at, which can be wrong
- **Merges:** two stories that start apart and converge are merged inside the same consumer every 10 min of message time: for each story changed in that window, its centroid (mean of member vectors) is compared with nearby stories, and at cosine ≥ 0.85 with a shared entity, the smaller one gets merged_into = the larger, its members are re-pointed, and so are stories already merged into the smaller one, so reads follow merged_into at most once. Splits are not automatic; an editor tool can split a story
- **Lead article:** the story card shows the member with the highest publisher authority, preferring originals over copies and recent updates

**Size:** 5M articles/day: \~1.5M copies, \~3.5M distinct; \~2.1M join a story, \~1.4M start one (most stay single-source and rank low). Largest language \~50%: peak 88/s. Per article \~1 ms SimHash lookup (4 buckets × \~270 entries over 7 days) + \~2 ms kNN in parallel + writes ≈ 3–4 ms, so one thread is \~30% busy, 3× headroom for breaking news. Memory for that language: kNN 72 h × 1.75M distinct/day ≈ 5.3M vectors × (512 B + \~130 B graph) ≈ 3.4 GB; SimHash 7 days × 2.5M × 4 bands × 12 B ≈ 0.84 GB; story table (2.1M stories × \~150 B + 5.3M article → story entries) ≈ 0.5 GB; snapshot \~4.7 GB every 10 min ≈ 8 MB/s

**When things fail:** a clusterer dies → its language moves to another instance, which loads the snapshot (\~1 min) and replays ≤ 10 min of messages (\~53k at peak × 3–4 ms ≈ 3 min), so new stories appear \~4–5 min late at peak (\~2 min at average load) but nothing is lost or doubled; a bad merge shows wrong coverage until an editor splits it; the embedding model is updated → new indexes are built side by side from 72 h of stored articles and switched at a known offset, so old and new vectors never mix

**Trade-off:** I chose SimHash for copies plus nearest neighbours on embeddings for stories, decided by a single writer per language, over MinHash LSH on shingles and a distributed clustering job, because one writer removes every race and the state fits in 5 GB. MinHash is better when copies are heavily edited (it estimates set overlap more precisely), and I'd split a language by region with a cross-region merge pass if one language grew past \~250 articles/s, what one thread can place.

**In the interview:** "Articles are keyed by language to one clusterer that drops copies with a 4-band SimHash and joins each article to the story of its nearest neighbours from the last 72 hours; being the single writer with snapshots and replay, it has no races and its story ids are deterministic."

### Step 3 · DD3 Feeds and topic pages at 100k QPS with stable cursors

```mermaid
flowchart LR
  SK[Kafka: story updates] --> RK[Ranker: scores every minute, active stories in memory]:::new
  RK -- "versioned topic lists, story cards" --> R[(Redis: topic lists, cards, feed snapshots)]:::new
  APP[App] --> CDN[CDN: topic pages, 30 s]:::new
  CDN --> FS[Feed servers: local cache of lists 30 s, cards 10 s]:::new
  FS --> R
  FS -- "topic weights, recent clicks" --> USR[(Key-value store: user state)]:::new
  FS -- "clicks, hides" --> EV[Kafka: feedback]:::new
  EV --> PU[Profile updater]:::new
  PU --> USR
  classDef new stroke:#f60,stroke-width:3px
  class RK,R,CDN,FS,USR,EV,PU new
```

#### DD3 · Every page in under 200 ms, and a cursor that never repeats or skips

**Problem:** 60k feed pages/s can't each scan articles, and scores change every minute while users scroll, so ranking by score or by time shifts pages

**Changed:** a ranker precomputes top lists per (language, region, topic); a feed is a blend of the user's lists, frozen into a snapshot that the cursor pages through; cards are hydrated from Redis and local caches

- **Ranker:** keeps the 72 h of active stories in memory, fed by story updates. Every minute: score = freshness decay (half-life 6 h) × log(1 + distinct publishers) × average authority × velocity boost (new articles in the last hour); writes the top 500 (story id, score, lead publisher) for each list as a new version, moves :current, sets a 35 min expiry on the previous version (the current one never expires, so a stopped ranker leaves lists stale, not empty), and rewrites cards of changed stories
- **Topic pages:** cursor = (version, offset); page 1 reads :current, later pages read the same version, so the order is fixed for at least 30 min; an expired version falls back to :current and the app drops ids it already shows. A page is the same for everyone in (language, region, topic) with the same cursor, so page 1 and later pages, keyed by (version, offset), are cached at the CDN for 30 s
- **Feed, page 1:** read user_state; take the top 100 from each of the user's top 20 topic lists plus the region's top stories; score = story score × (0.2 + topic weight), using the score and publisher stored in the list entries, so the 2,000 candidates need no card reads; drop clicked or hidden stories, dedup stories that are in several topics, at most 3 per topic and 1 per publisher in any 20, and keep at least 5 top stories in the first 20 so no one misses big news. Keep 200, store them as snap:{user}:{snap_id} (TTL 30 min), return the first 20 with cursor = (snap_id, 20)
- **Feed, later pages:** read ids [offset, offset + 20) from the snapshot and hydrate. New stories never enter a snapshot, so nothing shifts; pull-to-refresh builds a new one, and so does a cursor whose snapshot has expired (the app drops ids it already shows). Past 200, a new snapshot is built that excludes every id in the old one
- **Hydration:** snapshots and lists hold only ids and cards are read at page time, so a story that grows mid-scroll shows its latest title and count; a merged id is followed to its new story, and the server drops ids already on that page. Feed servers cache topic lists for 30 s and cards for 10 s, which absorbs the hot keys (everyone reads the same top stories)
- **Profile:** clicks and hides go through Kafka to the profile updater, which decays topic weights daily and appends to the recent list; a hide takes effect on the next snapshot

**Size:** 60k feed pages/s; \~1/3 are page 1 → 20k snapshot builds/s × \~3 ms CPU ≈ 60 cores, plus 20k user_state reads/s (\~10 KB each, mostly the 500 recent ids × 16 B); 40k/s snapshot range reads. Hydration: (60k feed + 3k topic pages past the CDN) × 20 ≈ 1.3M cards/s, \~95% from local cache → \~65k card reads/s to Redis; 10k story pages/s read members from the key-value store behind the same card cache. Redis memory: snapshots 20k builds/s at peak × 30 min TTL ≈ 36M × (200 × 16 B = 3.2 KB) ≈ 115 GB; cards 4M × 1 KB ≈ 4 GB; lists 20k × 500 × 24 B = 240 MB per version × \~35 live versions ≈ 8.4 GB; \~127 GB on 16 shards with replicas. Topic pages: 30k/s, \~90% CDN hits → 3k/s at the feed servers

**When things fail:** a Redis shard and its replica are lost → snapshots on it are gone, and the next page returns a fresh page 1 with a "feed updated" flag while the app drops ids it already shows; lists come back on the ranker's next minute and cards are read through from the store. The user_state store is down → serve the region's top stories, not personalized. The ranker is down → lists and cards stay as last written; new stories wait; a restarted ranker rebuilds its 72 h of stories by replaying story updates from Kafka (\~15M messages, a few minutes). Ingestion or clustering is down → everything is served, only staler

**Trade-off:** I chose precomputed topic lists plus a per-user blend at read time over a fully precomputed feed per user, because 20k shared lists are cheap to refresh every minute, while 100M personal feeds would be rewritten every minute for users who are not reading. A per-user ranking model over thousands of candidates gives better relevance, and I'd add it as a re-ranking step on the same 200-story candidate set when the latency budget allows.

**In the interview:** "A ranker publishes versioned top lists per topic every minute, a user's first page blends their top topics into a 200-story snapshot in Redis, and the cursor is the snapshot id and offset, so new articles never shift a page and topic pages are cached at the edge."
