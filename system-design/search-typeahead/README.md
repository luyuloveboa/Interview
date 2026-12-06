# Search Typeahead · system design, step by step

Whiteboard (Claude artifact): https://claude.ai/artifact/GdBU4hQzdYWZXnZMEEbMoU · PDF: [search-typeahead.pdf](search-typeahead.pdf)

> Part 2 · Design: a daily Spark job builds a prefix trie with each prefix's top 10 precomputed; every server holds it in memory; a streaming job pushes trending changes within minutes

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements:

1. As a user types a search, they see up to 10 suggested completions of what they've typed so far
2. Suggestions are ranked by popularity (how many people searched that query recently)
3. Popular new queries (trending news) start being suggested within minutes

Below the line: personalized suggestions (your own history), spelling correction, rich results (entities, images), suggestions in the middle of words

### Non-functional requirements

- **Fast:** < 100 ms (p99) from sending a request to showing its suggestions (the client's short debounce wait comes on top), so the server's share is a few ms
- **Available over consistent:** different users may briefly see slightly different suggestions; suggestions must keep working when the pipelines that update them are down
- **Fresh:** trending queries appear within \~10 min; everyday rankings refresh daily
- **Safe:** never suggest offensive content or one person's private query (an address, a name)
- **Scale:** \~10B searches/day ≈ 115k/s; \~5 suggestion requests per search with client debouncing (\~15 without) ≈ \~600k/s on average, \~1.5M/s at peak; \~100M distinct queries popular enough to suggest (assumed)

### API

**Core**

- GET /suggest?q=<prefix>&locale=en-US → {suggestions: [{query}] (≤ 10), complete} (complete = true when the prefix has ≤ 10 completions in all; scores are not exposed). Cache-Control (CDN-cacheable only for 1–3 character prefixes) lets the CDN cache by (locale, prefix); other prefixes get a browser-only max-age
- The prefix is normalized first (lowercase, trimmed, Unicode-normalized), so "New York" and "new york " share results

**Input**

- The search log: every search the Search service runs, as {query, user_id (hashed), account_age_days, ip_prefix (hashed), locale, ts}, on a Kafka topic

**Below the line**

- GET /suggest?…&personalize=true

Auth: none for suggestions (public); results never include anything tied to one user

### Entities

**Core**

- **query**: query_id, normalized text, locale, score (decayed count of distinct searchers)
- **suggestion list**: (locale, prefix) → the \~12 highest-scoring queries that start with it (10 shown)

**Used by the deep dives**

- **prefix index** (DD1): a trie per locale, built daily; each node keeps its top \~12 query ids (10 shown); one immutable snapshot file in S3, with a version
- **overlay entry** (DD2): (locale, prefix) → top \~12 (10 shown) + complete flag, replacing the trie's answer for now
- **trending delta** (DD2): (locale, prefix) → new top \~12 (10 shown) + complete flag (or "remove"), with the snapshot version it applies to
- **blocklist** (DD4): queries and patterns that are never suggested

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 + 2 · suggest:** the Suggestion service runs SELECT query FROM queries WHERE query LIKE 'prefix%' ORDER BY score DESC LIMIT 10 on a Postgres table with a prefix (text_pattern_ops) index

**Core 3 · counts:** the Search service logs every search to Kafka; a nightly Count job (Spark) sums them per query and updates scores in the Queries DB

**Why start here:** the shortest path that meets the core requirements; make it clear first, then fix problems one at a time

**Problems:**

1. A short prefix ("s") matches millions of rows: each keystroke scans and sorts them, far beyond a few ms, at \~1.5M requests/s
2. Nightly counts can't show today's news, and a big event changes what people type within minutes
3. Every keystroke is a round trip to one region: \~1.5M/s, and > 100 ms for users far away
4. Raw counts suggest whatever is searched most, including offensive queries, one person's private searches, and queries pumped by bots

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Precompute top 10 per prefix, in memory

![Step 1 · DD1 Precompute top 10 per prefix, in memory](diagrams/step-1.png)

#### DD1 · A lookup, not a search

**Problem:** finding the top 10 matches for a prefix must be a lookup, not a scan and sort

**Changed:** the batch job builds a prefix index with the answers precomputed; every Suggestion server holds all of it in memory

- Scoring: per query, the number of distinct searchers per day, with exponential decay (half-life \~7 days), so a query that was hot last month fades
- The Index builder (Spark, daily) keeps queries above a minimum number of distinct searchers (DD4), \~100M of them, and builds a trie per locale; each node stores the ids of its \~12 best queries (12 so a takedown or two still leaves 10) and its completion count (for complete). A query's prefixes are its first 1 … \~20 characters, so each query is offered up the trie to at most \~20 nodes, keeping only each node's best \~12
- The result is written as an immutable, versioned snapshot to S3: a compact array-packed trie, the top-\~12 lists (10 shown) in a side array indexed by node, plus the query strings and each query's daily score
- Size: \~100M queries across all locales; the largest locale (assumed \~30M) has \~150M trie nodes × (12 × 4 B ids + overhead) + its query strings ≈ \~10–15 GB: it fits in RAM. Servers are grouped by locale (a group holds one large locale or several small ones, with RAM for 2× the snapshot during a swap); within a group no sharding: any server answers any prefix
- Lookup = walk the trie by the prefix's characters and return the node's 10 queries: microseconds. A prefix longer than \~20 characters walks the small subtree under it and ranks the queries found
- Deploy: servers download the new snapshot, load it beside the old one, then switch a pointer atomically; a bad snapshot is rolled back by pointing at the previous version

**Why precompute:** the ranking changes slowly compared to how often it's read (\~1.5M reads/s); doing the work once a day is far cheaper than per keystroke

**Alternative rejected:** Elasticsearch completion suggesters: they work, but add a network hop and cluster to operate for what is a read-only lookup

**When things fail:** the daily build fails → servers keep the last good snapshot; suggestions are a day older, nothing breaks

### Step 2 · DD2 Trending queries within minutes

![Step 2 · DD2 Trending queries within minutes](diagrams/step-2.png)

#### DD2 · Breaking news in ~10 min

**Problem:** a daily snapshot can't show breaking news: a new query can go from zero to millions of searches in minutes

**Added:** Trending job (Flink) reading the search log; servers apply its deltas on top of the snapshot

- The Trending job counts distinct searchers per query in 5-minute windows (HyperLogLog; a count-min sketch screens out the long tail first) and compares each with the query's usual rate; one far above it gets a boost in the same units: final score = daily score + boost, decaying over hours. A query needs ≥ \~50 distinct searchers and a classifier pass (DD4) before any delta
- Thousands of queries change enough per minute, each touching up to \~20 prefixes. State is keyed by (locale, prefix), only for prefixes of boosted queries; the first time the job touches a prefix it fetches its \~12 entries with their daily scores through an internal lookup that names the snapshot version (the load balancer routes it to servers reporting that version loaded); the same lookup gives any query's own daily score, so boosted and incumbent scores compare. When a boosted query enters a prefix's top 10, moves within it, or falls out of it as its boost decays, the job emits (prefix, new \~12, complete, snapshot version) to a deltas topic; once no boosted query is left, it emits "remove" and the trie answers again
- Each Suggestion server consumes the deltas topic (Kafka; drawn as the direct arrow) and keeps an overlay map, prefix → \~12 entries, checked before the trie. A delta for an older snapshot version is ignored. A new snapshot holds daily scores only, cut hours before it ships, so the job then re-emits every active prefix for the new version. After a server loads the new snapshot it keeps each old overlay entry until the new version's delta (or "remove") for that prefix arrives, so trends never vanish in between (the job also sends "remove" for prefixes no longer active, and re-emits every active prefix every \~30 min, so an entry not refreshed for a few hours is stale and expires); deltas for a version it hasn't loaded are buffered
- A delta carries query strings (a new query isn't in the snapshot)
- Freshness: 5-min windows sliding each minute + \~1 min to propagate + the CDN's 1 min and the client's \~2 min caches (DD3) ≈ \~10 min at worst
- Overlay size: ≤ \~1M prefixes × \~500 B ≈ 500 MB a day

**Why an overlay:** a trie rebuild takes hours; a map of changed prefixes applies in seconds

**When things fail:** the Trending job is down → servers keep the snapshot and last overlay; trends are late. A restarting server replays the deltas topic (kept 2 days)

### Step 3 · DD3 1.5M requests/s under 100 ms

![Step 3 · DD3 1.5M requests/s under 100 ms](diagrams/step-3.png)

#### DD3 · Fewer requests, closer to users

**Problem:** \~1.5M requests/s and a < 100 ms budget, of which the network to a far-away region alone can take most

**Changed:** fewer requests from the client, a CDN for short prefixes, servers in every region

- Client: wait \~150 ms after the last keystroke before asking (debounce) (this is what keeps it at \~5 requests per search, not \~15) and ignore responses that arrive out of order. Results are cached per prefix for \~2 min, so backspace costs nothing
- complete = true means the list holds every completion of that prefix, so the client filters it locally for longer prefixes until its cache for that prefix expires (\~2 min), then asks again so new trends still reach it
- CDN: short prefixes (1–3 characters, a few hundred thousand keys per locale) are the most requested and the same for everyone; they are served from the CDN with a \~1 min TTL (short enough for trends), taking a large share of requests (assumed \~30–40%) off the servers. Longer prefixes go to the servers
- Servers run in every region behind geo-DNS/anycast; snapshots are replicated to each region's S3, and the deltas topic (takedowns included) is mirrored to a regional Kafka cluster that servers read locally (\~1 s more); an in-memory lookup takes microseconds, so latency is the user's distance to the nearest region
- Size: \~1.5M req/s peak, \~1M after the CDN; one server does \~50k req/s (in-memory, tiny responses) → \~20 servers' worth of load; but every region runs every locale group at N+1 or more, so a few hundred servers in all, with an L7 load balancer routing each request to its locale group by the locale parameter

**Why the CDN only for short prefixes:** long prefixes are a long tail with low hit rates; caching them wastes the CDN and delays trends further

**When things fail:** a region is down → geo-DNS sends users to the next region (a slower response, still working); the CDN keeps serving short prefixes

### Step 4 · DD4 Safe, private, hard to game

![Step 4 · DD4 Safe, private, hard to game](diagrams/step-4.png)

#### DD4 · Safe suggestions

**Problem:** popularity alone suggests offensive queries, private ones (someone typing their own address), and queries pumped by bots, and one bad suggestion shown to millions is a headline

**Changed:** filters in the Index builder and the Trending job, a privacy threshold, and a takedown list servers apply within a minute

- Privacy: a query is suggested only if it was searched by at least \~50 distinct users (k-anonymity), so no one's personal search shows up
- Gaming: scores count distinct searchers, not raw searches: accounts under \~7 days old don't count, and each hashed ip_prefix counts at most a few times (the same rule applies to the ≥ \~50 threshold), so one bot repeating a query doesn't move it; sudden spikes from new or similar accounts get no trending boost
- Content: queries go through a blocklist and a classifier (offensive, adult, violent, hateful, defaming a person) both when building the snapshot and before any trending delta is emitted; flagged queries are dropped from every list
- Takedown: trust and safety can block a query at once (their tool isn't drawn); the block goes out on the deltas topic, exempt from the version check and kept in a blocklist set that survives snapshot swaps; it is also written to the durable blocklist the Index builder applies, which servers load at startup before following the topic, and servers drop it from every list within a minute, without waiting for the next snapshot. Servers check a small blocklist set on each response (lists hold \~12, so a takedown or two still leaves 10; a pattern takedown that leaves lists short triggers an out-of-cycle Index builder run, shipped as a new snapshot within \~1 h; until then those lists show fewer than 10). The CDN keys for its 1–3 character prefixes are purged, and client caches expire within \~2 min
- Locales: each locale has its own trie, scores and blocklist, because what is popular, and what is offensive, differs by language and country

**Why filter at build time:** the read path stays a lookup plus a cheap check against a small takedown set; running the classifier per request would cost time on every keystroke

**When things fail:** the classifier service is down → the Trending job stops emitting deltas (fails closed) rather than push unchecked trends; the snapshot keeps serving
