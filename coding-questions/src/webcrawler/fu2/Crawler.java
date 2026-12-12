package webcrawler.fu2;

import java.util.*;
import java.util.concurrent.*;
import webcrawler.HtmlParser;

/**
 * Concurrent crawl with limits and failures:
 * - a failed fetch is retried up to {@code retries} more times, then reported in {@code failed};
 *   one bad page never stops the crawl,
 * - {@code maxDepth}: links followed from the start (start = depth 0),
 * - {@code maxPages}: at most this many URLs are fetched.
 *
 * [FU2 CHANGED] Crawls level by level: fetch all of depth d in parallel, then build depth d+1.
 * This gives every URL its shortest depth (finish order cannot make a near page look far) and
 * makes the page cap pick the same pages every run. The cost: a level waits for its slowest
 * page before the next level starts.
 */
public class Crawler {
    public record Result(List<String> pages, List<String> failed) {}

    private final int threads, retries, maxDepth, maxPages;

    public Crawler(int threads, int retries, int maxDepth, int maxPages) {
        this.threads = threads;
        this.retries = retries;
        this.maxDepth = maxDepth;
        this.maxPages = maxPages;
    }

    /** pages = fetched successfully, failed = gave up after retries; both in BFS discovery order. */
    public Result crawl(String startUrl, HtmlParser parser) {
        String host = HtmlParser.hostOf(startUrl);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            Set<String> seen = new HashSet<>(List.of(startUrl));
            List<String> level = List.of(startUrl), pages = new ArrayList<>(), failed = new ArrayList<>();
            for (int depth = 0; !level.isEmpty(); depth++) {
                List<Future<List<String>>> fetches = new ArrayList<>();
                for (String url : level) fetches.add(pool.submit(() -> fetchWithRetry(parser, url)));
                List<String> next = new ArrayList<>();
                for (int i = 0; i < level.size(); i++) {           // submission order, so the result is deterministic
                    List<String> links;
                    try {
                        links = fetches.get(i).get();
                    } catch (ExecutionException e) {
                        failed.add(level.get(i));
                        continue;
                    }
                    pages.add(level.get(i));
                    if (depth == maxDepth) continue;
                    for (String link : links) {
                        if (seen.size() >= maxPages) break;
                        if (HtmlParser.hostOf(link).equals(host) && seen.add(link)) next.add(link);
                    }
                }
                level = next;
            }
            return new Result(pages, failed);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("interrupted", e);
        } finally {
            pool.shutdownNow();
        }
    }

    private List<String> fetchWithRetry(HtmlParser parser, String url) {     // [FU2 NEW]
        for (int attempt = 0; ; attempt++) {
            try {
                return parser.getUrls(url);
            } catch (RuntimeException e) {
                if (attempt == retries) throw e;
            }
        }
    }
}
