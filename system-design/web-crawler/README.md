# Web Crawler · system design, step by step

**Company tags:** `Google`

Whiteboard (Claude artifact): https://claude.ai/artifact/TtbxwvKKqzhmSzavX8auQb · PDF: [web-crawler.pdf](web-crawler.pdf)

> Part 2 · Design: a restartable fetch → parse loop with a host-aware frontier and the URL table as the source of truth

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (goal: text to train an LLM):

1. Crawl the web starting from a given set of seed URLs
2. Extract text data from each web page and store the text for later processing

Out of scope: processing the text (e.g. training), non-text data (images, video), JavaScript-rendered pages, login-required pages

### Non-functional requirements

- **Fault tolerant:** a crashed worker or a failed fetch never loses progress; crawling resumes where it stopped
- **Polite:** obey robots.txt and never overload a site (about 1 request/s per host by default)
- **Scale:** 10B pages in under 5 days ≈ 23k pages/s; HTML only, \~100 KB a page ≈ 1 PB raw (\~2.3 GB/s); \~50B unique URLs discovered along the way
- **Efficient:** don't fetch the same URL twice or store the same text twice

### API

**Interfaces** (no user-facing API)

- Input: a list of seed URLs, inserted like any discovered URL
- Output: extracted text in S3, in \~100 MB+ JSONL files written by the parsers; each URL row records its (file, offset) (DD4)
- Frontier: URLs (with depth and attempt) waiting to be fetched (SQS in DD1, per-host Redis queues from DD2); parse event = the S3 event for raw/{url_hash}; the parser reads url and depth from the object's metadata

### Entities

**Core**

- **url**: url_hash PK, url, host, depth, status (queued / parked / sent / fetched / parsed / failed / skipped), updated_at, attempts, content_hash, text location
- **unfinished index** (GSI, DD1): only queued / parked / sent / fetched rows; key = shard#(hash(host) mod \~6,400), sort = status + host + updated_at
- **raw page**: S3 raw/{url_hash} (kept \~14 days by lifecycle)

**Used by the deep dives**

- **host** (Redis, DD2): URL queue, next_allowed, robots rules, crawl delay, pages crawled, has-parked flag (last drop time)
- **seen URLs** (Bloom filter in the same Redis, DD3): normalized URL → probably seen
- **content** (DD3): content_hash PK → owner url_hash (first writer wins)

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · crawl:** seed URLs go into the URL frontier (a queue). Crawler workers take a URL, fetch the page and put every link they find back into the frontier

**Core 2 · extract:** the same worker strips the HTML down to text and stores it in S3

**Why start here:** the shortest loop that covers both core requirements; make it clear first, then fix problems one at a time

**Problems:**

1. One worker fetches, parses and stores: a crash mid-page loses the URL, a failed fetch is never retried, and slow parsing holds up network I/O
2. Nothing stops 1,000 workers from hitting one site at once, or crawling pages robots.txt forbids
3. The same URL is found millions of times, the same text appears under many URLs, and link loops (calendars, session ids) never end
4. 23k pages/s needs thousands of concurrent fetches, fast DNS, and enough distinct sites to keep busy politely

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Never lose progress: URL table, queues, split fetch and parse

![Step 1 · DD1 Never lose progress: URL table, queues, split fetch and parse](diagrams/step-1.png)

#### DD1 · Fault tolerance

**Problem:** at 23k pages/s some fetches always fail and some workers always crash; neither may lose a URL or the work already done

**Added:** URL DB as the source of truth, raw HTML in S3, a parse queue fed by S3 events, Parser workers

- Every URL, seeds included, first gets a row in the URL DB (conditional put on url_hash: one row per URL, status queued); whoever wins the put sends the URL to the frontier and marks the row sent
- Frontier is SQS: a crawler fetches, stores raw/{url_hash}, marks the row fetched, then deletes the message; a crashed crawler's message reappears
- The raw/ write emits the S3 event that feeds the parse queue. Parser: extract text and links, write the text, put new URL rows, mark the row parsed
- Failed fetch → re-send with a delay (30 s, 2 min, then 10 min) and attempt + 1; after \~5 the row is failed
- Sweeper: a sparse GSI holds only unfinished rows, keyed by shard#(hash(host) mod \~6,400), sorted by status + host + updated_at. Every few minutes it queries each key and re-sends rows stuck > \~1 h in queued (crash before send) or fetched (parse lost); from DD2 on it also refills host queues, and after a Redis shard is lost or fails over it re-pushes that shard's sent rows. Age alone says nothing for sent rows: \~2B URLs wait there about a day, and re-pushing them hourly would add \~550k writes/s. No full Scan (\~15 TB ≈ $500, hours). Steps are idempotent: keys are URL hashes, status only moves forward
- Separate fleets: fetch is I/O-bound, parse CPU-bound; a parser bug is fixed by re-parsing raw HTML (\~14 days)

**When things fail:** S3, SQS or DynamoDB briefly down → workers back off and retry; nothing is acked until stored

**Trade-off:** I chose "write the row, then send" plus a sweeper over a sparse index because the crash window is tiny and the sweeper reads only unfinished rows. A change stream from the URL DB into the frontier is better when every URL must be queued within seconds; I'd switch if stuck rows were common.

**In the interview:** "The URL table is the source of truth. Every URL first gets a row by a conditional put on url_hash, and whoever wins sends it to the SQS frontier and marks it sent. A crawler fetches, stores the raw HTML in S3, marks the row fetched, then deletes the message, so a crash makes it reappear. The S3 write feeds a parse queue for separate parser workers, since fetch is I/O-bound and parse is CPU-bound. A failed fetch is re-sent after 30 seconds, 2 minutes, then 10. A sweeper reads a sparse index of unfinished rows and re-sends rows stuck over an hour as queued but never sent, or as fetched but never parsed; rows waiting in the frontier are left alone. I chose write-then-send plus a sweeper over a change stream because the crash window is tiny; I'd switch if stuck rows were common. Here I'd do the math: 50B URLs at about 300 bytes is 15 TB, and a full scan costs about $500 and hours, so the sweeper reads only the unfinished index."

### Step 2 · DD2 Politeness: a host-aware frontier

![Step 2 · DD2 Politeness: a host-aware frontier](diagrams/step-2.png)

#### DD2 · Politeness

**Problem:** obey robots.txt and never overload a site. With one shared queue, workers keep pulling URLs for sites that aren't ready yet and putting them back, and most links on a page point to the same site

**Changed:** the frontier becomes host-aware: a queue per host and a ready set ordered by next fetch time, kept in Redis (replacing SQS); crawlers lease from Redis directly, so there is no scheduler process

- Sharded by hash(host). Each host has a short queue (≤ \~100 URLs, ZADD NX so a re-push is a no-op); overflow is parked in the table (status parked, host's has-parked flag set). The sweeper tops up flagged hosts under \~20 URLs with one Query on parked#host (pushed first, then marked sent, so a crash between only repeats a no-op push), and clears the flag on a short result unless a URL was parked in the last few seconds (index lag). So queued > 1 h means only a crash before the push
- A sorted set orders hosts by next_allowed; a crawler leases a URL from a host whose time has come (Lua: ZRANGEBYSCORE ≤ now, then ZREM). After each fetch, next_allowed = now + delay (1 s, the site's crawl-delay, or longer after 429 / 503 or slow answers)
- robots.txt: a host's first lease is its robots.txt; the crawler returns the rules with its ack, cached in Redis \~1 day, and disallowed URLs are marked skipped at lease time. 4xx → allow all; 5xx or timeout → hold the host and retry with backoff (RFC 9309)
- A leased URL sits in a per-shard lease set until acked; one not acked within a few minutes returns to its host queue, and a failed fetch waits in a per-shard retry set (30 s, 2 min, then 10 min). The lease Lua script first moves a small batch of expired leases and due retries back into their host queues, so no scheduler process is needed. The crawler sends a User-Agent with a contact URL

**When things fail:** a Redis shard is lost, or a failover drops recent writes → its hosts pause until a replica takes over. Each shard's replication id changes on a failover; the sweeper sees the new id and once re-pushes the sent rows of that shard's hosts from its \~100 index keys, with ZADD NX so a URL still queued is a no-op. After a whole-shard loss it also sets the has-parked flag for that shard's hosts with parked rows (read from its index keys)

**Trade-off:** I chose limits per hostname because it is one key per host and matches robots.txt and crawl-delay. Adding a per-IP limit also works and is better when thousands of subdomains share one server (shared hosting, blog farms); I'd switch if sites behind one IP started answering 429.

**In the interview:** "The frontier becomes host-aware in Redis: each host has a short queue, and a sorted set orders hosts by next allowed time. A crawler leases a URL only from a host whose time has come, and each fetch pushes that time out by the crawl-delay, or longer after a 429. The same Lua script first moves expired leases and due retries back, so no scheduler process is needed. A host's first lease is its robots.txt, cached a day; disallowed URLs are skipped. Overflow beyond 100 URLs is parked in the table and refilled by the sweeper, which also re-pushes sent URLs that a lost Redis shard dropped. I limit per hostname because it matches robots.txt; I'd add a per-IP limit if sites behind one IP answered 429. Here I'd do the math: 23k pages a second at 1 per host means at least 23k hosts in flight, and assuming 20M hosts with a queue times 100 URLs at 100 bytes, host queues take about 200 GB across 64 Redis shards."

### Step 3 · DD3 Skip duplicates and crawler traps

![Step 3 · DD3 Skip duplicates and crawler traps](diagrams/step-3.png)

#### DD3 · Duplicates and traps

**Problem:** \~50 links per page means \~1M link checks/s; most point to pages already seen, and many sites repeat the same text under different URLs

**Changed:** Parser normalizes and checks links before saving them; text is deduplicated by hash; depth limits stop traps

- Normalize every link: lowercase the host, drop fragments, default ports and tracking parameters, sort query parameters; drop binary extensions (.jpg, .pdf, .zip)
- Seen check: a Bloom filter in the same Redis cluster, sized for \~50B URLs at 0.1% false positives ≈ 90 GB, sharded; the \~0.1% of new URLs it wrongly skips is accepted. The conditional put stays the truth: put the row, send it, then add it to the filter
- Content dedup: a conditional put on content_hash in a content table (in the URL DB box) claims it for this url_hash (first writer wins). Only the owner writes the text; others point their URL row at that content_hash. An owner that crashes stays fetched; the sweeper re-parses it and it finds its own claim. Accepted: until then (≤ \~1–2 h: \~15 min parser buffer + \~1 h sweeper threshold) a duplicate may point at text not yet written; nothing reads text per URL during the crawl
- Traps: depth ≤ \~20 from the seed, a maximum URL length, a page cap per host (URLs over it are skipped), and dropping links with repeating path segments

**When things fail:** Bloom filter lost → restored from its last Redis snapshot (minutes); URLs added since are caught by the conditional put. A rebuild from the URL DB is a last resort (full scan, hours)

**Trade-off:** I chose a Bloom filter in front of conditional puts because it answers \~1M checks/s from memory and only new URLs reach DynamoDB. Checking DynamoDB alone also works and is better at small scale (≤ \~50k checks/s) with no false positives; I'd switch if missing \~0.1% of new pages mattered. Content rows with pending → stored and a \~15 min takeover close the dangling-pointer window; I'd add them if text were read per URL mid-crawl.

**In the interview:** "The parser first normalizes links: lowercase host, drop fragments and tracking parameters, sort the query. Then a Bloom filter in the same Redis drops links probably seen, and only new ones reach DynamoDB, where the conditional put on url_hash stays the real check. I chose the Bloom filter because it answers from memory; checking DynamoDB alone is better at small scale with no false positives, and I'd switch if missing 0.1% of new pages mattered. A lost filter is restored from its last snapshot, and the conditional put catches URLs added since. For text, a conditional put on content_hash makes the first URL the owner and the only writer of the text. Traps stop at depth about 20, a max URL length, a page cap per host and dropping repeated path segments. Here I'd do the math: 50 links times 23k pages a second is about 1M checks a second, and 50B URLs at 0.1% false positives is about a 90 GB filter, sharded."

### Step 4 · DD4 Scale: 10B pages in 5 days

![Step 4 · DD4 Scale: 10B pages in 5 days](diagrams/step-4.png)

#### DD4 · Scale to 10B pages

**Problem:** 10B pages in 5 days = \~23k pages/s, sustained, while staying polite

**Changed:** async crawlers with local DNS; parsers write large JSONL files; the numbers that size each fleet

- Breadth: at ≤ 1 request/s per host, 23k pages/s needs ≥ 23k hosts in flight. The web has hundreds of millions of hosts, so the goal relies on breadth; very large sites get a page cap per crawl
- Crawlers: \~500 async fetches each at \~1 s per fetch → \~500 pages/s, so \~50 machines (\~100 with headroom), each with a local caching DNS resolver (e.g. Unbound). Only text/html, bodies cut at \~2 MB, so \~2.3 GB/s holds
- Parsers: \~50 ms a page → \~1,200 cores, autoscaled on parse-queue depth. Each buffers text locally and writes a \~100 MB+ JSONL file to S3, then marks those rows parsed with their (file, offset); a crashed parser's rows stay fetched and the sweeper re-parses them
- Size: URL DB \~50B rows × \~300 B ≈ 15 TB, keyed by url_hash; \~115k inserts/s, each then updated to sent or parked, + fetched, parsed and content writes ≈ 300k writes/s, plus \~450k/s into the unfinished index (a status change there is a delete and a put; \~40B mostly parked rows × \~100 B ≈ 4 TB; \~6,400 keys → \~70 writes/s each) → \~750k write units/s, fine on demand. Redis: \~64 shards, host queues: \~20M hosts with a queue (assumed) × \~100 URLs × \~100 B ≈ 200 GB, + \~90 GB of Bloom filter

**When things fail:** a slow site ties up only its own fetches (timeouts \~10–30 s); per-host limits keep any one site's share small

**Trade-off:** I chose parsers writing large files directly because it removes a whole batch job and training reads big files anyway. Small per-page objects plus an hourly compaction job also works and is better when text must be readable within seconds; I'd switch if losing a parser's \~15 min buffer (re-parsed from raw HTML) got too costly.

**In the interview:** "At 1 request a second per host, 23k pages a second needs at least 23k hosts in flight, so the goal relies on breadth, and very large sites get a page cap. Crawlers are async with a local caching DNS resolver, fetch only text/html and cut bodies at about 2 MB. Parsers buffer text and write 100 MB JSONL files straight to S3. I chose that over small objects plus an hourly compaction job because it removes a batch job and training reads big files anyway; I'd switch if text had to be readable within seconds. A crashed parser loses its 15-minute buffer, but its rows stay fetched and the sweeper re-parses them. Here I'd do the math: 500 async fetches at about 1 second each is 500 pages a second per machine, so about 50 machines, 100 with headroom; 50 ms of parsing a page is about 1,200 cores."
