package webcrawler.base;

import java.util.*;
import webcrawler.HtmlParser;

/** Single-threaded BFS over pages on the start URL's host. */
public class Crawler {
    /** Every reachable URL on the same host, in BFS order (start first). */
    public List<String> crawl(String startUrl, HtmlParser parser) {
        String host = HtmlParser.hostOf(startUrl);
        Set<String> seen = new LinkedHashSet<>(List.of(startUrl));
        Deque<String> queue = new ArrayDeque<>(List.of(startUrl));
        while (!queue.isEmpty()) {
            for (String next : parser.getUrls(queue.poll())) {
                if (HtmlParser.hostOf(next).equals(host) && seen.add(next)) queue.add(next);
            }
        }
        return new ArrayList<>(seen);
    }
}
