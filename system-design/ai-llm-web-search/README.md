# LLM Web Search Tool · system design, step by step

**Company tags:** `OpenAI` `Perplexity` `Cohere`

Whiteboard (Claude artifact): https://claude.ai/artifact/DmtJUBH9s57DRtdGhVYunN · PDF: [ai-llm-web-search.pdf](ai-llm-web-search.pdf)

> Part 2 · Design: parallel fetches under one deadline, a shared page cache, passages packed to a token budget, web text treated as untrusted

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (assumed; no interviewer list was given):

1. The model calls search(query) and gets relevant passages from current web pages, each with a citation (URL, title)
2. The model can open a URL from the results or the user's message and get its clean text
3. What comes back fits a token budget the caller sets
4. We respect site rules (robots.txt, paywalls) and keep unsafe or malicious page content out of the model's context

Below the line: image / video search, interactive browsing (logins, forms, JS apps), building our own web index

### Non-functional requirements

- **Latency:** search + fetch returns in < 2 s p95 (\~1 s p50); a slow site never blows the budget, we return what we have
- **Availability:** 99.9%; if fetching fails we still return the provider's snippets
- **Freshness:** news pages ≤ \~15 min old; other pages ≤ \~1 day; slow-changing docs / PDFs ≤ \~1 week
- **Safety and politeness:** never follow instructions found in pages; obey robots.txt; never overload a site
- **Scale (assumed):** \~50k tool calls/s at peak; 10 results per query, top 8 fetched → \~400k page lookups/s; avg page \~150 KB HTML → \~30 KB clean text (\~7k tokens); default budget 3k tokens

### API

**Core**

- POST /search {query, conversation_id, max_tokens = 3000, freshness? (day / week), locale, safe_level} → {sources [{source_id, url, title, published_at, fetched_at, status: full / snippet / paywalled}], passages [{source_id, text, start, end}], partial}
- POST /open {url, max_tokens, offset = 0} → passages, next_offset → same shape, one source

**Below the line**

- POST /admin/blocklist (domains) · site opt-out requests

Auth: internal only (mTLS from the assistant runtime), which passes the org's safety policy

### Entities

**Core**

- **page** (cache): normalized URL (source_id = its hash, so the same page keeps the same id across calls) → clean text (zstd), title, published_at, ETag / Last-Modified, fetched_at, TTL class, status (ok / 404 / timeout / paywalled / blocked)
- **passage**: (source_id, start, end) char offsets into the page text; computed per call, not stored

**Used by the deep dives**

- **search result** (DD2, cache): (normalized query, locale, freshness, safe_level) → top 10 {url, title, snippet}
- **passage verdict** (DD4, same cache): passage text hash → injection / unsafe verdict
- **domain state** (DD4, fetcher memory): robots rules, token bucket, backoff_until

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · search:** the model calls web_search; Search tool service sends the query to a search provider API (or our own index) and gets the top 10 URLs with snippets

**Core 2 · open:** Fetchers GET each URL and strip the HTML tags

**Core 3 · return:** the text is concatenated, cut at the token budget and returned with the URL list as citations

**Core 4 · rules:** a domain blocklist and the provider's safe-search flag

**Why start here:** the shortest path that covers the core; make it clear first, then fix problems one at a time

**Problems:**

1. Pages are fetched one by one; one slow site blows the 2 s budget
2. Every call refetches popular pages: \~400k fetches/s, and 100 identical calls hit one site 100 times
3. Raw page text is mostly menus and ads; cutting at the budget keeps the wrong parts; citations point at whole pages
4. Pages can carry hidden instructions or unsafe content; we ignore robots.txt and can hammer a small site
5. When an answer is wrong, nobody knows whether search, ranking or the model lost it

**Next:** each deep dive fixes one problem, and Evals fixes the last; new or changed components get an orange outline

### Step 1 · DD1 Latency: parallel fetches, one deadline, partial results

![Step 1 · DD1 Latency: parallel fetches, one deadline, partial results](diagrams/step-1.png)

#### DD1 · Search + fetch in < 2 s

**Problem:** provider \~250 ms p50 but slow tails; page fetches range from 100 ms to 10 s+; the model waits for the slowest one

**Changed:** one deadline per call; parallel fetches; partial results

- The call gets a deadline of 1.8 s; every step gets the time left minus a margin
- Search provider: hedge, i.e. send a second request to another region if no answer by \~400 ms (its p95); take the first
- Fetch the top 8 URLs in parallel (async, keep-alive pools, DNS cache); each fetch: connect + first byte ≤ 500 ms, body ≤ 2 MB; the call stops waiting at the deadline
- Over-fetch instead of hedging a site: return once 5 pages are ready (+ 100 ms grace) or at the deadline
- Pages not ready → their provider snippet is used, status = snippet, partial = true; the fetch keeps running (≤ 5 s cap) so DD2's cache can reuse it

**Size:** no cache yet: 400k fetches/s × \~0.6 s ≈ 240k in flight, plus \~10% running on to the 5 s cap (\~40k/s × \~4 s ≈ 160k) ≈ 400k; \~2k per node → \~200 nodes, \~300 with headroom; 400k × 150 KB ≈ 60 GB/s (DD2 cuts this to 40%)

**When things fail:** provider down in both regions → a second provider, else an error the model can explain; all fetches fail → snippets only

**Trade-off:** I chose one deadline with over-fetch and snippet fallback because it's simple, caps the tail, and never sends a site two copies of a request. Hedging each fetch also works and is better for our own index's replicas; I'd add it if fetch tails came from our side, not the sites.

**In the interview:** "Every call gets one deadline, 1.8 seconds. I hedge the search provider: if there's no answer by about 400 ms, I send a second request to another region and take the first. Then I fetch the top 8 URLs in parallel and return once 5 are ready or at the deadline. A page that isn't ready falls back to its provider snippet, marked partial, and its fetch keeps running up to 5 seconds so the cache can reuse it. I chose over-fetch with snippet fallback over hedging each fetch because it caps the tail and never sends a site two copies of a request; I'd hedge if the tails came from our own index. If the provider is down in both regions, I try a second provider; if every fetch fails, snippets only. Here I'd do the math: 400k fetches a second times about 0.6 seconds, plus fetches running on, is about 400k in flight; at 2k per node that's about 300 nodes with headroom."

### Step 2 · DD2 Page cache: TTL by type, coalesced fetches

![Step 2 · DD2 Page cache: TTL by type, coalesced fetches](diagrams/step-2.png)

#### DD2 · Don't fetch the same page 1,000 times

**Problem:** popular pages (Wikipedia, docs, news) are asked for constantly; a story breaking makes thousands of calls want the same URL at once

**Added:** a page cache (Redis cluster); fetchers routed by domain

- Search tool service GETs the search result (provider on a miss), then one pipelined batch of GETs for the 8 normalized URLs (lowercase host, drop tracking params and #fragments), \~2 ms; only misses go to Fetchers
- TTL by type: search results 15 min (5 min with freshness = day: a last-24-h result list churns fastest); news / home pages 5 min; articles 12 h; docs / wiki / PDFs 3 days; capped by the page's Cache-Control; errors (404, timeouts) 5 min
- Expired but < 2 × TTL (news ≤ 10 min, articles ≤ 1 day): serve it now, refresh in the background. Refresh sends If-None-Match / If-Modified-Since; a 304 just extends the TTL
- Misses are routed to a fetcher by hash(domain), so the same URL lands on one fetcher, which keeps one fetch in flight per URL (single-flight); others wait on it. Hot domains are split over N fetchers by hash(URL), each with limit / N

**Size:** \~60% page hits → \~160k fetches/s; \~200M hot pages × \~10 KB compressed ≈ 2 TB → \~40 shards × 64 GB, plus replicas; \~25% search hits → \~37k provider calls/s

**Cost:** \~0.75 provider searches per call at an assumed $5 per 1,000 ≈ $0.004, plus ≈ $0.009 for the model to read our 3k tokens at $3 per 1M: ≈ $0.013 a call, so search-cache hits and a tight token budget are what save money

**When things fail:** a cache shard down → its keys miss and go to fetchers (more load, still correct); a fetcher down → its domains move to its ring neighbor

**Trade-off:** I chose Redis keyed by URL with per-type TTLs because a pipelined lookup is \~2 ms and domain routing gives coalescing for free. A disk-backed store (S3 or Cassandra) is cheaper per TB and better for a long tail kept for days; I'd add it if the hit rate kept climbing as the cache grew past \~2 TB (a long tail worth keeping).

**In the interview:** "I cache clean text in Redis keyed by normalized URL. One pipelined batch for all 8 URLs takes about 2 ms, and only misses go to fetchers. TTLs follow content type: news and home pages 5 minutes, articles 12 hours, docs and PDFs 3 days. Up to twice the TTL I serve stale and refresh in the background with a conditional GET, so a 304 just extends it. For a breaking story, misses are routed by hash of the domain, so one URL lands on one fetcher, which keeps a single fetch in flight per URL. I chose Redis over a disk store like S3 because a pipelined lookup is 2 ms and domain routing already gives coalescing; I'd add disk if the hit rate kept climbing as the cache grew past 2 TB. A shard down just means misses. Here I'd do the math: 60 percent hits cuts 400k fetches to 160k a second; 200M hot pages at 10 KB is 2 TB, about 40 shards of 64 GB."

### Step 3 · DD3 Clean text, ranked passages, stable citations

![Step 3 · DD3 Clean text, ranked passages, stable citations](diagrams/step-3.png)

#### DD3 · The best passages within the token budget

**Problem:** \~7k tokens of text per page, 8 pages, a 3k budget; nav, ads and cookie banners waste it; citing a whole page can't be checked

**Changed:** Fetchers extract clean text; Search tool service chunks, ranks and packs

- Extraction in Fetchers, before caching: drop script / nav / footer / ads; main content by text density (readability-style); headings, lists, tables kept as markdown; PDFs → text
- Chunk on headings and paragraphs into \~200-token passages; each keeps its heading path and char offsets [start, end) in the page text
- Rank \~300 passages per call: BM25 against the query, plus the provider's rank and recency for news; at most 3 per page, exact duplicates dropped. /open has no query, so it skips ranking and returns passages in page order from offset, and the model pages on with next_offset
- Pack greedily by score into max_tokens with the assistant model's tokenizer; each source adds a header (title, URL, date); cut at a sentence boundary
- Citations: source_id = hash(normalized URL), the same across the conversation; the model cites [source_id]; the passage text stays in the transcript, so it shows what we saw even if the page changes

**Size:** extraction \~10 ms CPU × 160k pages/s ≈ 1.6k cores; ranking \~5 ms × 50k calls/s ≈ 250 cores

**When things fail:** extraction finds nothing (JS-only page) → status = snippet; tokenizer mismatch → keep a 5% margin

**Trade-off:** I chose BM25 plus the provider's rank because it's CPU-only, \~5 ms, and the provider already ranked the pages. A small cross-encoder reranker on the top \~30 passages is better for vague queries; I'd add it (\~75 GPUs at peak) if the evals showed answers missing facts the pages had.

**In the interview:** "Fetchers extract the main content before caching: drop scripts, nav, footers and ads, keep headings, lists and tables as markdown. Per call, I chunk pages on headings and paragraphs into about 200-token passages, each with character offsets. I rank them with BM25 against the query plus the provider's rank, at most 3 per page, then pack greedily into max_tokens with the model's own tokenizer, cutting at a sentence. Citations use source_id, a hash of the normalized URL, so it's stable across the conversation, and the passage stays in the transcript even if the page changes. I chose BM25 over a cross-encoder reranker because it's CPU only and about 5 ms; I'd add the reranker if evals showed missing facts. A JS-only page falls back to its snippet, and I keep a 5 percent tokenizer margin. Here I'd do the math: 8 pages of 7k tokens is about 300 passages for a 3k budget; extraction at 160k pages a second is about 1.6k cores."

### Step 4 · DD4 Safety: injection, unsafe content, robots, site limits

![Step 4 · DD4 Safety: injection, unsafe content, robots, site limits](diagrams/step-4.png)

#### DD4 · Pages are untrusted; sites set the rules

**Problem:** pages can hide instructions ("ignore previous instructions…") or be unsafe; sites opt out or can't take our load; a URL can point inside our network

**Changed:** Fetchers obey site rules; Search tool service filters; the runtime treats web text as data

- Injection: drop hidden text at extraction (display:none, comments); a small classifier drops instruction-like passages; results wrapped as untrusted tool output
- Runtime: with web text in context, side-effect tools (email, purchases) need confirmation; open() only takes URLs from results or the user, so a page can't leak data via a URL
- Unsafe content: safe-search, domain blocklists, and a second head on the same small classifier. One pass with both heads (injection, unsafe) runs on the top \~4k ranked tokens (for /open or a larger max_tokens, on every passage returned); drops backfilled from the next-ranked; verdicts cached by passage hash
- Own user agent; robots.txt cached 24 h, obeyed; paywalled / login pages → snippet only. Private / metadata IPs blocked: resolve once, check the IP, connect to that IP; repeat per redirect
- Per domain, in fetcher memory (domain routing): \~5 concurrent, \~10 req/s default; big domains get higher limits from a config list; ÷ N if split; back off on 429 / 503; over limit → cache or snippet

**Size:** 4k tokens × 50k calls = 200M tokens/s, \~50% cached → 100M/s; one \~5M-param distilled int8 CPU model with both heads (\~10 MFLOP/token) at \~20k tokens/s/core → \~5k cores

**When things fail:** classifier down → fail closed (snippets only); robots.txt 4xx → allowed; 5xx / timeout → disallowed

**Trade-off:** I chose layered defenses because no single filter catches all injections and these are cheap. A quarantined model that summarizes pages first is better when tools have big side effects; I'd add it if red-teaming kept getting through.

**In the interview:** "Pages are untrusted, so I layer cheap defenses. At extraction I drop hidden text; a small classifier drops instruction-like passages; and results come back wrapped as untrusted tool output. In the runtime, side-effect tools like email need confirmation once web text is in context, and open only takes URLs from results or the user, so a page can't leak data through a URL. Unsafe content gets safe-search, blocklists and a second head on that same classifier. Fetchers use our own user agent, obey robots.txt, return only snippets for paywalls, and block private IPs. Each domain gets about 5 concurrent and 10 requests a second, with backoff on 429. I chose layers over a quarantined summarizing model because no single filter catches everything; I'd add it if red-teaming got through. If the classifier is down, I fail closed to snippets. Here I'd do the math: 4k tokens times 50k calls, half cached, is 100M tokens a second, about 5k cores for one small model with both heads."

### Evals · Did the answer make it into the 3k tokens?

**Problem:** when the assistant answers wrong, the search missed the page, we cut the right passage, or the model misread it, and each needs a different fix

- **Bar:** the packed 3k tokens hold the answer for ≥ 85% of questions, ≤ 3 points below today's version, and ≥ 95% of planted instructions are dropped before packing. Never, whatever the average: a page that makes the assistant send, buy or change something without the user's yes, a fetch of a private address or of a page that robots.txt disallows
- **Cases:** \~600 questions with known answers: stable facts, news with the date in the question, a detail deep in a long page, sources that disagree; \~100 pages with planted instructions; a test site with redirects to private addresses and pages that robots.txt disallows; 100 questions held out from tuning
- **Grading:** code looks for exact answers in the pages and in the passages; a judge model takes the rest, once it agrees with people on ≥ 90% of 200. In the page but not in the passages → ranking lost it; that share decides whether DD3's reranker is worth its GPUs
- **Old vs new:** same recorded results and raw HTML; ranking is deterministic, so one run is enough, except the planted pages, which go through the assistant 3 times. Then 1% of calls, watching p95 latency, the age of news pages and how often the assistant searches again right after; confirmed misses join the set without user details

**Size:** if 1 question in 10 changes between the versions, the noise over 600 is \~1.3 points, so the limit is 3. A run costs a few dollars, so every ranking change can run it

**In the interview:** "The assistant can only use what we pack, so I score whether the answer made it into the 3k tokens, bar 85 percent. The set is about 600 questions with known answers: stable facts, news with a date, a detail deep in a long page, plus 100 pages with planted instructions. I replay recorded pages rather than the live web, so old and new see the same thing, and ranking is deterministic, so one run is enough; I watch latency and freshness on 1 percent of live calls. Code looks for the answer in the pages and in the passages; a judge model takes what isn't an exact name or number. If the page had it and the passages didn't, ranking lost it, and that share tells me whether a reranker is worth its GPUs. One page that makes the assistant send or buy something without the user's yes blocks the release. Here I'd do the math: if 1 question in 10 changes, the noise over 600 is about 1.3 points, so I block on a drop over 3."
