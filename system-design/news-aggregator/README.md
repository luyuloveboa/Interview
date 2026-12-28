# Personalized News Aggregator · system design, step by step

**Company tags:** `Rippling`

PDF: [news-aggregator.pdf](news-aggregator.pdf)

> Part 2 · Design: fetchers lease due sources from Postgres and own hosts, so politeness has one owner; each source's poll interval adapts between 2 min and 6 h; one clusterer per language drops copies by SimHash and joins articles to stories by nearest neighbours, as a single replayable writer; the same clusterer publishes versioned top lists every minute, and a feed is a 200-story snapshot that the cursor pages through, so new articles never shift a page

Per-host politeness and robots.txt work as in [Web Crawler](../web-crawler/README.md); the leased poller with a sequence number comes from [Webhook Delivery](../webhook-delivery/README.md); banded hash lookups for near-duplicates from [Image Sharing with Deduplication](../image-sharing-dedup/README.md); card hydration and cursor paging from [News Feed](../news-feed/README.md). This design focuses on what differs: a few hundred thousand sources we must poll, not crawl, and the same story written by hundreds of publishers.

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
- GET /stories/{story_id}?cursor= → {coverage, next_cursor}, highest publisher authority first, \~50 a page
- POST /me/topics {topic_id, follow / unfollow} · POST /me/feedback {story_id, click / hide}
- Publishers: POST /publisher/articles {url, title, published_at, ...} with an API key → 202 (push); opt out in a publisher console

### Entities

- **source** (Postgres): source_id, publisher_id, kind (feed / api / page), url, host, interval, next_poll_at, lease_seq, etag, last_modified, failing_since, status
- **publisher** (Postgres): publisher_id, country, authority (0–1), opt_out
- **article** (key-value store): article_id = first 16 bytes of SHA-256(normalized URL), url, publisher_id, title, summary, image_url, published_at, language, topics, entities, simhash, embedding (256 × fp16), dup_of, story_id; text in object storage
- **story** (same store): story_id = article_id of its first article, language, regions (from publisher countries and place entities), lead_article_id, topics, updated_at; **story_member** rows: (story_id, article_id) PK, publisher authority (the story page sorts by it)
- **topic list** (Redis): toplist:{lang, region, topic}:{version} → top 500 entries (story_id, score, lead publisher_id), by score; pointer :current → version
- **story card** (Redis): story_id → title, lead article (publisher, url, image), source count, updated_at
- **feed snapshot** (Redis, TTL 30 min): snap:{user_id}:{snap_id} → 200 story ids
- **user_state** (key-value store): user_id, region, language, followed topics, topic weights, last 500 clicked or hidden story ids

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · ingest:** a cron job polls every source, parses items and inserts new URLs as articles

**Core 2 · group:** articles whose normalized titles match are shown as one

**Core 3 · topic pages:** SELECT articles in the topic ORDER BY published_at DESC

**Core 4 · feed:** the same query over the user's followed topics, paged with LIMIT 20 OFFSET n

**Why start here:** the simplest design that covers the core flows; then fix the problems one by one

**Problems:**

1. A fixed 15 min is too slow for a wire service and wasteful for a blog that posts weekly (19.2M polls/day); 50 feeds on one host are hit in the same second; a dead source is retried forever
2. A wire story republished by 300 papers with edited headlines fills the feed 300 times, and different write-ups of one event are never grouped
3. 100k QPS of per-user ORDER BY queries can't run on one SQL database, and OFFSET paging repeats or skips articles as new ones arrive

**Next:** each deep dive fixes one problem; new or changed parts are orange

### Step 1 · DD1 Ingestion with adaptive poll scheduling and politeness

![Step 1 · DD1 Ingestion with adaptive poll scheduling and politeness](diagrams/step-1.png)

#### DD1 · Poll each source about as often as it publishes, never faster than its host allows

**Problem:** sources range from a wire service posting every minute to blogs posting monthly; polling all at one rate is both stale and wasteful, and many sources share a host

**Changed:** each source has its own interval; every fetcher runs the lease loop itself; fetch tasks go through Kafka keyed by host, so one fetcher owns each host; fetchers also enrich new articles

- **Lease:** every second each fetcher runs SELECT due sources FOR UPDATE SKIP LOCKED LIMIT 1000, sets next_poll_at = now + min(10 min, interval + 1 min) as a lease and lease_seq + 1, and produces fetch tasks keyed by host. SKIP LOCKED lets every fetcher run this loop at once. A result is written only WHERE lease_seq matches, so a stale fetch can't overwrite a newer one; a lost task is polled again when the lease ends
- **Adaptive interval:** after each poll, n = new items: n = 0 → interval × 1.5, n ≥ 2 → ÷ 2, n = 1 → keep; clamped to [2 min, 6 h] with ±10% jitter. The \~10k top feeds that don't push stay pinned at 2 min for the 5-min target; polls are conditional GETs (ETag / If-Modified-Since), mostly cheap 304s. Push sources are still polled every 6 h as a safety net. Errors double the interval; after 30 days of errors, status = dead and the lease loop skips the source until the publisher console re-enables it
- **Politeness:** the host's fetcher spaces requests at least 1 s apart (or the robots.txt crawl-delay), at most 2 in flight; Retry-After is honored, opt_out stops a publisher at once
- **Push and pages:** POST /publisher/articles (or a feed hub ping) checks the API key and opt_out, then produces a fetch task keyed by host, so the host's owner handles it on the New articles path below (same normalized URL and article_id, so a push and a later poll dedupe). A kind = page source is polled like a feed, and an adapter extracts item links from the section page; everything after is the same
- **New articles:** normalize the item URL (drop fragments and tracking parameters); article_id is its hash. If no row with that id has its url set (only the fetcher writes url), fetch the page and extract text, language, topics, entities, SimHash and an embedding; then produce to Kafka keyed by language, with the publisher's authority and country, upsert its own columns of the article row (never dup_of or story_id), and only then write the source result. A crash leaves the old etag, so the source is re-polled and the article fetched again, even if the clusterer already wrote its story_id, and the clusterer skips an article_id it has already placed. A URL variant is caught as an exact copy in DD2

**Size:** 10k sources at 2 min (7.2M polls/day) + 40k at \~15 min (3.8M) + 150k at \~3 h (1.2M) ≈ 12.2M polls/day ≈ 140/s, below the fixed 19.2M; \~80% are 304s. Hot-source freshness: ≤ 2.2 min wait + \~20 s fetch and enrich + ≤ 1.1 min clustering and ranking tick + ≤ 1 min of caches ≈ 4.6 min, inside 5 min. Stores: 10 GB/day of metadata, \~11 TB/year with 3 replicas; text 1.5 TB (30 days) in object storage

**When things fail:** a fetcher crashes → its hosts move to another fetcher and unfinished sources are re-polled at lease end; Postgres fails over → polling pauses a minute; the clusterer lags → articles wait in Kafka (7 days)

**Trade-off:** I chose a multiply / divide rule per source over predicting publish times (hour-of-week models) because it adapts within a few polls and needs no training. Prediction is better for sources with sharp daily patterns.

**In the interview:** "Every fetcher runs a lease loop: each second it takes due sources from Postgres with SKIP LOCKED, bumps lease_seq and sends fetch tasks through Kafka keyed by host, so the fetcher that owns a host spaces requests 1 second apart. A result is written only if lease_seq still matches. A pushed item or a section page link becomes a fetch task the same way, so push and poll dedupe on article_id. The interval halves on two or more new items and grows by half on none, between 2 minutes and 6 hours; the 10k top feeds stay at 2 minutes, mostly cheap 304s. For a new article I produce to Kafka before writing the row, so a crash means a re-poll and refetch, and the clusterer skips the repeat. I chose this over predicting publish times because it needs no training. Here I'd do the math: 10k sources at 2 minutes, 40k at 15 and 150k at 3 hours is about 12.2M polls a day, about 140 a second."

### Step 2 · DD2 Drop copies and cluster articles into stories

![Step 2 · DD2 Drop copies and cluster articles into stories](diagrams/step-2.png)

#### DD2 · One card per event, however many publishers write it

**Problem:** \~30% of articles are syndicated copies with small edits, and different write-ups of one event share no text; two articles of a new story arriving together must not start two stories

**Changed:** one clusterer per language reads articles in Kafka order; it drops copies by SimHash, then joins the article to a story by its nearest neighbours; it is the only writer of story membership, with its state in memory, snapshotted

- **Copies:** SimHash is 64 bits over word 3-grams; exact copies match fully and edited copies differ in ≤ 3 bits. Split into 4 bands of 16 bits, at least one band then matches exactly, so we look up 4 buckets and check the full distance. A copy gets dup_of = the earliest article and joins its story ("also in N sources")
- **Stories:** for a non-copy, find the 10 nearest articles by embedding among the last 72 h of the language (in-memory graph indexes, one per 6 h). Join the story most neighbours above cosine 0.80 belong to if it shares a named entity and was updated in the last 48 h; else start a story with story_id = this article_id. The lead article is the member with the highest publisher authority
- **One writer, replayable:** one consumer decides everything for a language, in order, with no locks. It writes article.story_id only if absent (on a conflict it keeps the stored value), then upserts the story_member row, so a paused old clusterer that wakes up can't move an article. Its state (SimHash bands, kNN indexes, article → story table with each story's publishers and recent arrivals, which ranking needs) is snapshotted every 10 min to object storage with the Kafka offset; a new owner loads it and replays from that offset. Before deciding, it reads the article row: one that already has a story_id (the dead owner's write) keeps it, re-upserts its member row and is loaded into state, so a replay never moves an article or adds it to a second story

**Size:** 5M articles/day: \~1.5M copies, \~2.1M join a story, \~1.4M start one. The largest language peaks at 88/s × 3–4 ms ≈ 30% of one thread, 3× headroom. Memory: kNN 5.3M vectors (72 h) × \~640 B ≈ 3.4 GB, SimHash 0.84 GB, story table 0.5 GB; a \~4.7 GB snapshot every 10 min

**When things fail:** a clusterer dies → another instance loads the snapshot (\~1 min) and replays ≤ 10 min (\~53k messages ≈ 3 min), so stories are \~4–5 min late at peak but none are lost or doubled

**Trade-off:** I chose SimHash for copies and embedding neighbours for stories, decided by one writer per language, over MinHash and a distributed clustering job, because one writer removes every race and its state fits in 5 GB. MinHash suits heavily edited copies; past \~250 articles/s in one language I'd split it by region.

**In the interview:** "One clusterer per language reads articles in Kafka order as the only writer of stories, so there are no races. It drops copies first by SimHash: 4 bands of 16 bits, so texts within 3 bits share a band. For a non-copy, it finds the 10 nearest articles by embedding in the last 72 hours and joins the story most neighbours above cosine 0.80 belong to; else it starts a story whose id is this article_id. State is snapshotted every 10 minutes with the Kafka offset, and a new owner replays from there; an article that already has a story_id keeps it, so a replay never moves or doubles an article. I chose one writer over a distributed job because its state fits in 5 GB; past 250 articles a second in one language I'd split by region. Here I'd do the math: the largest language peaks at 88 a second at 3 to 4 ms each, so one thread is 30% busy."

### Step 3 · DD3 Feeds and topic pages at 100k QPS with stable cursors

![Step 3 · DD3 Feeds and topic pages at 100k QPS with stable cursors](diagrams/step-3.png)

#### DD3 · Every page in under 200 ms, and a cursor that never repeats or skips

**Problem:** 60k feed pages/s can't each scan articles, and scores change while users scroll, so pages shift

**Changed:** each clusterer also ranks its language every minute, since it already holds every live story, and writes versioned top lists and cards to Redis; a feed is a blend of the user's lists, frozen into a snapshot

- **Ranking:** every minute, on its own thread: score = freshness decay (half-life 6 h) × log(1 + distinct publishers) × average authority × velocity boost; write the top 500 of each (region, topic) list as a new version, move :current, expire the previous version in 35 min (the current one never expires, so lists go stale, not empty), and rewrite cards of changed stories
- **Topic pages:** cursor = (version, offset), so the order stays fixed while the user scrolls; an expired version falls back to :current and the app drops ids it already shows; a page is the same for everyone in (language, region, topic), so the CDN caches it 30 s
- **Story pages:** also the same for everyone, so the CDN caches them 30 s; a page shows the \~50 members with the highest authority, and the rest are paged
- **Feed snapshot:** page 1 takes the top 100 from each of the user's top 20 topic lists plus the region's top stories and scores them by story score × (0.2 + topic weight), from the list entries alone; a story found in several lists is kept once, with its highest topic weight. It drops clicked or hidden stories, keeps at most 3 per topic and 1 per publisher in any 20, stores 200 as snap:{user}:{snap_id} (TTL 30 min) and returns 20 with cursor = (snap_id, 20). Later pages read the next 20 ids, so new stories never shift a page. Past 200, a new snapshot is built that excludes every id in the old one, and the app drops ids it already shows; an expired snapshot starts a fresh one and the app drops ids it already shows. Clicks and hides are upserts to user_state
- **Hydration:** snapshots and lists hold only ids; cards are read at page time, so a growing story shows its latest title. Feed servers cache lists 30 s and cards 10 s, which absorbs the hot keys

**Size:** 60k feed pages/s, \~1/3 page 1 → 20k snapshot builds/s × \~3 ms ≈ 60 cores. Hydration: \~1.3M cards/s, \~95% from local cache → \~65k Redis reads/s. Redis: snapshots 36M live × 3.2 KB ≈ 115 GB, cards 4 GB, lists \~8.4 GB (35 versions × 240 MB) ≈ 127 GB on 16 shards. Topic pages: 30k/s, \~90% CDN hits

**When things fail:** a Redis shard is lost → the next page is a fresh page 1 with a "feed updated" flag, lists return on the next minute, and a missing card is rebuilt from the story, its members and its lead article; user_state is down → serve the region's top stories; a clusterer is down → its lists stay as last written until the new owner catches up (DD2)

**Trade-off:** I chose shared topic lists plus a per-user blend at read time over a precomputed feed per user, because 20k lists are cheap to refresh every minute while 100M feeds would be rewritten for users not reading. A per-user model ranks better; I'd add it as a re-ranker on the 200 candidates.

**In the interview:** "Every minute each clusterer, which already holds its language's live stories, writes the top 500 for each region and topic as a new version in Redis; the current version never expires, so stopped ranking means stale, not empty. A topic page cursor is version plus offset, so its order stays fixed. A feed's first page blends the user's top 20 topic lists and the region's top stories, and keeps 200 as a 30-minute snapshot; the cursor is snapshot id plus offset, so new articles never shift a page. I chose shared lists over a feed per user because 20k lists are cheap to refresh while 100M feeds would be rewritten for users not reading. A lost Redis shard just means a fresh page 1. Here I'd do the math: a third of 60k feed pages a second are page 1, so 20k snapshot builds at 3 ms is about 60 cores."

**If there's time:**

- **Story merges:** every 10 min, merge a changed story into a nearby one at centroid cosine ≥ 0.85 with a shared entity; an editor tool splits bad merges
- **Missed items:** if every item in a feed is new, halve the interval and read the site's news sitemap once
- **Per-host budget:** cap feed polls per host and stretch intervals in proportion when one host has hundreds of feeds
