# Search Typeahead · system design, step by step

**Company tags:** `Glean`

Whiteboard (Claude artifact): https://claude.ai/artifact/XtnNckV3MHsUPYTXyvRRJG · PDF: [search-typeahead.pdf](search-typeahead.pdf)

> Part 2 · Design: a daily Spark job builds a prefix trie with each prefix's top 10 precomputed; every server holds it in memory; a streaming job publishes boosted trending queries that servers merge in within minutes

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
- **Safe:** never suggest offensive content or one person's private query (an address, a name); takedowns take effect within a few minutes
- **Scale:** \~10B searches/day ≈ 115k/s; \~5 suggestion requests per search with client debouncing (\~15 without) ≈ \~600k/s on average, \~1.5M/s at peak; \~100M distinct queries popular enough to suggest (assumed)

### API

**Core**

- GET /suggest?q=<prefix>&locale=en-US → {suggestions: [{query}] (≤ 10)} (scores are not exposed). Cache-Control: browser-only max-age \~2 min
- The prefix is normalized first (lowercase, trimmed, Unicode-normalized), so "New York" and "new york " share results

**Input**

- The search log: every search the Search service runs, as {query, searcher_id (hashed user_id, or a hashed first-party cookie when logged out), searcher_age_days, ip_prefix (hashed), locale, ts}, on a Kafka topic

**Below the line**

- GET /suggest?…&personalize=true

Auth: none for suggestions (public); results never include anything tied to one user

### Entities

**Core**

- **query**: query_id, normalized text, locale, score (decayed count of distinct searchers), eligible (set the first day 50 distinct searchers search it, DD4); from DD1 on, both are kept in a score file in S3 that the Index builder rewrites daily

**Used by the deep dives**

- **prefix index** (DD1): a trie per locale, built daily; each node keeps its top \~12 query ids with scores (10 shown); one immutable snapshot file in S3, with a version
- **boosted set** (DD2): (locale, prefix) → a few trending queries, each with a score in the trie's units and an expiry (emission + 10 min)
- **blocklist** (DD4): a file in S3 of queries and patterns that are never suggested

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

- Scoring: distinct searchers per query per day, exponentially decayed (half-life \~7 days), so last month's hot query fades. The builder reads yesterday's score file from S3, decays it, adds the day's counts, marks a query eligible the first time one day's distinct count reaches 50 (DD4), and writes it back beside the snapshot, so no Queries DB is needed
- The Index builder (Spark, daily) keeps \~100M queries above a minimum of distinct searchers (DD4) and builds a trie per locale; each node stores its \~12 best query ids (12 so a takedown or two still leaves 10). Each query is offered to all its prefixes, so lookup is correct at any length
- Output: an immutable, versioned snapshot in S3 (array-packed trie, top-\~12 lists, query strings and scores)
- Size: largest locale (\~30M queries): assume \~5 new nodes per query after prefix sharing ≈ 150M, plus tail nodes for the \~5% over 20 chars at \~10 chars each (30M × 5% × 10 ≈ 15M) ≈ \~165M nodes × (12 × 4 B + overhead) + strings ≈ 11–17 GB: fits in RAM. Servers are grouped by locale with RAM for 2× the snapshot; no sharding inside a group
- Lookup = walk the trie by the prefix and return the node's 10: microseconds
- Deploy: load the new snapshot beside the old one and swap a pointer; roll back by pointing at the previous version

**When things fail:** the daily build fails → servers keep the last good snapshot; suggestions are a day older, nothing breaks

**Trade-off:** I chose a precomputed in-RAM trie because ranking changes daily but is read 1.5M times/s, it needs no extra hop or cluster, and \~17 GB fits per server. Elasticsearch completion suggesters also work and are better when the data changes per second or doesn't fit in RAM; I'd switch if a locale grew past \~50 GB.

**In the interview:** "Finding the top 10 for a prefix has to be a lookup, not a scan and sort. So a daily Spark job scores each query by distinct searchers, decayed with a 7-day half-life, keeps about 100M queries, and builds a trie per locale where every node stores its 12 best query ids. The output is an immutable, versioned snapshot in S3; every server in a locale group loads it into RAM beside the old one and swaps a pointer, so rollback is just pointing back. A lookup walks the trie and returns the node's list in microseconds. I chose an in-RAM trie over Elasticsearch completion suggesters because ranking changes daily but is read 1.5M times a second, with no extra hop; I'd switch if a locale grew past 50 GB. If the daily build fails, servers keep the last snapshot. Here I'd do the math: the largest locale is 30M queries, about 165M nodes, around 11 to 17 GB, so it fits in RAM without sharding."

### Step 2 · DD2 Trending queries within minutes

![Step 2 · DD2 Trending queries within minutes](diagrams/step-2.png)

#### DD2 · Breaking news in ~10 min

**Problem:** a daily snapshot can't show breaking news: a new query can go from zero to millions of searches in minutes

**Added:** Trending job (Flink) reading the search log; it publishes a small boosted set per prefix that servers merge with the trie at read time

- The job counts distinct searchers per query in 5-min windows (HyperLogLog); a query far above its usual rate gets a score in the trie's units (decayed count + a boost fading over hours). It needs ≥ \~50 distinct searchers and a classifier pass (DD4)
- For each of a boosted query's prefixes the job publishes that prefix's boosted set (a few queries, scores; empty when none is left) to a Kafka topic compacted by (locale, prefix). Windows slide each minute, so every active boosted prefix is re-emitted each minute with decay applied then; each entry has TTL = emission + 10 min, so a decayed rank is re-scored or dropped within 10 min
- Each server keeps prefix → boosted set in a map. Per request: take the trie node's \~12, add the unexpired boosted entries (a query in both keeps the higher score), return the top 10 by score
- Size: ≤ \~1M boosted prefixes × \~200 B ≈ 200 MB per server
- Freshness: 5-min windows sliding each minute + \~1 min to propagate + client \~2 min cache (DD3) ≈ \~8 min at worst

**When things fail:** the Trending job is down → boosted entries expire and the trie answers alone; trends are late. A restarting server reads the compacted topic from the start

**Trade-off:** I chose merging a small boosted set at read time because it applies in seconds, never depends on which snapshot a server has loaded, and costs \~200 MB. A full replacement top 10 per prefix, tied to a snapshot version, also works and is better when ranking needs signals beyond one score; I'd switch then.

**In the interview:** "I don't rebuild the trie for trends. A Flink job counts distinct searchers per query in 5-minute windows. A query far above its usual rate gets a score in the trie's units, if it has at least 50 searchers and passes the classifier. For each of its prefixes the job publishes that prefix's boosted set to a compacted Kafka topic, re-emitted every minute, and each entry expires 10 minutes after emission. Servers keep a map of boosted sets and per request merge them with the trie's 12, returning the top 10 by score. I chose a read-time merge over a full replacement top 10 tied to a snapshot version because it applies in seconds; I'd switch if ranking needed more than one score. If the job dies, boosts expire and the trie answers alone. Here I'd do the math: at most 1M boosted prefixes at 200 bytes is 200 MB per server, and 5-minute windows plus a minute to propagate and the 2-minute client cache give about 8 minutes."

### Step 3 · DD3 1.5M requests/s under 100 ms

![Step 3 · DD3 1.5M requests/s under 100 ms](diagrams/step-3.png)

#### DD3 · Fewer requests, closer to users

**Problem:** \~1.5M requests/s and a < 100 ms budget, of which the network to a far-away region alone can take most

**Changed:** fewer requests from the client, servers in every region

- Client: \~150 ms debounce (keeps it at \~5 requests per search, not \~15), drop out-of-order responses, cache results per prefix for \~2 min so backspace costs nothing
- Servers in every region behind geo-DNS/anycast; snapshots replicated to each region's S3, the boosted-set topic mirrored to a regional Kafka (\~1 s more); latency is the distance to the nearest region
- Size: \~1.5M req/s at peak ÷ \~50k req/s per server ≈ 30 servers of load; every region runs every locale group at N+1, so a few hundred in all, with an L7 load balancer routing by locale

**When things fail:** a region is down → geo-DNS sends users to the next region (slower, still working); client caches keep recent prefixes working meanwhile

**Trade-off:** I chose regional in-memory servers plus client caching over a CDN because the servers already answer in microseconds near every user, and a CDN would add a purge path for takedowns and a minute of staleness. An edge cache for 1 to 3 character prefixes (the hottest keys, the same for everyone) also works; I'd add it if origin load or far-region latency missed the 100 ms target.

**In the interview:** "The cheapest request is the one never sent. The client debounces about 150 ms, which keeps it at 5 requests per search instead of 15, drops out-of-order responses, and caches each prefix for 2 minutes, so backspace is free. Every request then goes to in-memory servers in the nearest region behind geo-DNS, so latency is just the distance to that region. I chose regional servers plus the client cache over a CDN because the servers already answer near every user, and a CDN would add a purge path for takedowns and another minute of staleness; I'd add an edge cache for 1 to 3 character prefixes if origin load or far-region latency missed 100 ms. If a region is down, geo-DNS sends users to the next one, slower but working. Here I'd do the math: 1.5M requests a second at peak divided by 50k per server is about 30 servers of load, and a few hundred in all with every locale group at N plus 1 in every region."

### Step 4 · DD4 Safe, private, hard to game

![Step 4 · DD4 Safe, private, hard to game](diagrams/step-4.png)

#### DD4 · Safe suggestions

**Problem:** popularity alone suggests offensive queries, private ones (someone's own address) and bot-pumped ones

**Changed:** filters in the Index builder and the Trending job, a privacy threshold, and a blocklist file servers poll every \~30 s

- Privacy: a query is suggested only if ≥ \~50 distinct searchers (searcher_id) searched it on a single day (k-anonymity). The check uses one day's count, not the decayed score, which adds up days: 5 people searching a home address daily would pass 50 in about four weeks. Once eligible, a query stays so while its score is above the minimum
- Gaming: scores count distinct searchers; accounts or logged-out cookies under \~7 days old don't count and each hashed ip_prefix counts at most a few times, so one bot repeating a query doesn't move it; spikes from new or similar accounts get no boost
- Content: a blocklist and a classifier (offensive, adult, violent, hateful, defaming a person) run when building the snapshot and before any boost is published
- Takedown: trust and safety add a query or pattern to the blocklist file in S3; servers poll it every \~30 s and drop matches from each response; client caches expire within \~2 min. A broad pattern may leave some lists short of 10 until the next daily build

**When things fail:** the classifier is down → the Trending job stops publishing boosts (fails closed); the snapshot keeps serving. S3 unreachable → servers keep the last blocklist they loaded

**Trade-off:** I chose filtering at build time plus a polled blocklist because the read path stays a lookup, the file is tiny, and 30 s meets "takedowns take effect within a few minutes". Pushing takedowns over a stream also works and is better when takedowns must land in seconds; I'd switch if legal required faster removal.

**In the interview:** "I filter at build time and in the Trending job, so reads stay a lookup. Privacy: a query is suggested only after at least 50 distinct searchers on one day, not on the decayed score, where 5 people repeating it for weeks would add up. Gaming: scores count distinct searchers, a hashed user id or, logged out, a cookie; ids under 7 days old don't count, and each hashed IP prefix counts only a few times, so one bot can't move it. Content: a blocklist and a classifier run before the snapshot or any boost ships. For takedowns, a query goes into a blocklist file in S3 that servers poll every 30 seconds, and client caches expire within 2 minutes. I chose a polled file over pushing takedowns on a stream because it's tiny and simple; I'd switch if legal needed removal in seconds. If the classifier is down, boosts stop. Here I'd do the math: a 30-second poll clears every server within a minute, and 2-minute client caches make it 2 to 3 minutes everywhere, inside our target."
