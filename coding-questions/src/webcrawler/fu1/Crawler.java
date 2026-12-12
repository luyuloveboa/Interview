package webcrawler.fu1;

import java.util.*;
import java.util.concurrent.*;
import webcrawler.HtmlParser;

/**
 * Concurrent crawl: up to {@code threads} fetches run at once.
 *
 * Only the calling thread touches {@code seen} and decides what to fetch next; workers only call
 * getUrls. A completion service hands finished fetches back in the order they finish, and the
 * crawl ends when no fetch is in flight. No shared mutable state, so no locks and no race on
 * "is the crawl done?".
 */
public class Crawler {
    private final int threads;

    public Crawler(int threads) {                                  // [FU1 NEW]
        this.threads = threads;
    }

    /** Every reachable URL on the same host, sorted (finish order is not deterministic). */
    public List<String> crawl(String startUrl, HtmlParser parser) {
        String host = HtmlParser.hostOf(startUrl);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CompletionService<List<String>> done = new ExecutorCompletionService<>(pool);
            Set<String> seen = new HashSet<>(List.of(startUrl));
            done.submit(() -> parser.getUrls(startUrl));
            int inFlight = 1;
            while (inFlight > 0) {
                List<String> links = done.take().get();            // waits for any fetch to finish
                inFlight--;
                for (String next : links) {
                    if (HtmlParser.hostOf(next).equals(host) && seen.add(next)) {
                        done.submit(() -> parser.getUrls(next));
                        inFlight++;
                    }
                }
            }
            List<String> out = new ArrayList<>(seen);
            Collections.sort(out);
            return out;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("interrupted", e);
        } catch (ExecutionException e) {
            throw new RuntimeException("fetch failed", e.getCause());
        } finally {
            pool.shutdownNow();
        }
    }
}
