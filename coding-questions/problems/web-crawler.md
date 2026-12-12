# Concurrent Web Crawler

**Company tags:** `Anthropic`

> The statement is reconstructed from candidate reports (close to LeetCode 1242). Confirm the output order,
> whether "same host" means the exact host name, and what to do with failing pages.

`HtmlParser.getUrls(url)` fetches a page and returns its links (slow, may throw). Starting from `startUrl`,
return every URL reachable through links whose host equals the start URL's host. Fetch each URL once.

| Version | Requirement |
|---|---|
| base | Single-threaded |
| FU1 | Fetch with up to `threads` workers at once |
| FU2 | Retry failed fetches, report pages that still fail, depth limit and page cap |

## base: BFS

### Thought process
Queue + `seen` set; add a link only if its host matches and it was not seen. `seen.add` before enqueueing,
not when fetching, so a URL is never queued twice. Host = text between `://` and the next `/`
(`news.ex.org` and `ex.org` are different hosts).

### Complexity
O(V + E) fetches / link checks.

## FU1: concurrent

### Thought process
1. Fetches are I/O bound, so run them on a fixed pool.
2. Keep all bookkeeping on the calling thread: submit fetches to an `ExecutorCompletionService`, `take()` the
   next finished fetch, add its new links to `seen` and submit them. Count fetches in flight; stop at 0.
3. Workers share nothing, so no locks and no "am I the last one?" race. (The alternative, workers that
   submit their own children with a `ConcurrentHashMap` set and a `Phaser` / atomic counter, also works but
   needs care to detect the end.)
4. Finish order varies, so return the URLs sorted.

### Complexity
Same work; wall time about (pages / threads) * fetch latency.

## FU2: failures and limits

### Thought process
1. Each fetch retries up to `retries` more times; after that the URL goes to `failed` and its links are
   unknown. One bad page does not stop the crawl.
2. Crawl level by level: submit all URLs of depth `d`, collect results in submission order, build depth
   `d+1`. Every URL gets its shortest depth (with a free-running crawl a page might be found first through
   a long path and be cut by the depth limit), and the page cap picks the same pages every run.
3. Trade-off: a level waits for its slowest page. If that matters, drop the barrier and track the best depth
   per URL instead.
4. Next things to mention: per-host politeness (rate limit, robots.txt), timeouts per fetch (`Future.get`
   with a deadline), URL normalization (fragments, trailing slashes), and for a distributed crawler a shared
   frontier and a dedup store.
