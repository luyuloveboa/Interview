package webcrawler;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import testutil.Check;

public class WebCrawlerTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        base();
        fu1();
        fu2();
        randomVsReference();
    }

    /** A fake web: url -> links. Unknown URLs have no links. Counts fetches and peak concurrency. */
    static class FakeWeb implements HtmlParser {
        final Map<String, List<String>> links = new HashMap<>();
        final Map<String, Integer> failuresLeft = new ConcurrentHashMap<>();
        final Map<String, AtomicInteger> fetches = new ConcurrentHashMap<>();
        final AtomicInteger running = new AtomicInteger(), peak = new AtomicInteger();
        long delayMs = 0;

        FakeWeb page(String url, String... out) { links.put(url, List.of(out)); return this; }

        public List<String> getUrls(String url) {
            fetches.computeIfAbsent(url, u -> new AtomicInteger()).incrementAndGet();
            int now = running.incrementAndGet();
            peak.accumulateAndGet(now, Math::max);
            try {
                if (delayMs > 0) Thread.sleep(delayMs);
                boolean[] fail = {false};
                failuresLeft.computeIfPresent(url, (u, left) -> { fail[0] = left > 0; return left > 0 ? left - 1 : 0; });
                if (fail[0]) throw new RuntimeException("503 " + url);
                return links.getOrDefault(url, List.of());
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            } finally {
                running.decrementAndGet();
            }
        }
    }

    static final String H = "http://news.ex.org";

    static FakeWeb sample() {
        return new FakeWeb()
                .page(H + "/", H + "/a", H + "/b", "http://other.org/x", H + "/a")
                .page(H + "/a", H + "/c", H + "/", "http://ex.org/root")
                .page(H + "/b", H + "/c", H + "/d")
                .page(H + "/c", H + "/a")
                .page(H + "/d", H + "/e")
                .page("http://other.org/x", H + "/zzz");
    }

    static void base() {
        Check.section("base: single-threaded BFS");
        var c = new webcrawler.base.Crawler();
        var web = sample();
        Check.eq("host", HtmlParser.hostOf("http://news.ex.org/a/b?q=1"), "news.ex.org");
        Check.eq("host without path", HtmlParser.hostOf("https://ex.org"), "ex.org");
        Check.eq("BFS order, same host only", c.crawl(H + "/", web),
                List.of(H + "/", H + "/a", H + "/b", H + "/c", H + "/d", H + "/e"));
        Check.eq("each page fetched once", web.fetches.values().stream().allMatch(a -> a.get() == 1), true);
        Check.eq("other host never fetched", web.fetches.containsKey("http://other.org/x"), false);
        Check.eq("parent domain is another host", web.fetches.containsKey("http://ex.org/root"), false);
        Check.eq("start from a leaf", c.crawl(H + "/e", sample()), List.of(H + "/e"));
        Check.eq("start with self loop", c.crawl(H + "/s", new FakeWeb().page(H + "/s", H + "/s")), List.of(H + "/s"));
        Check.eq("start in the middle", c.crawl(H + "/b", sample()), List.of(H + "/b", H + "/c", H + "/d", H + "/a", H + "/e", H + "/"));
        Check.eq("start page with no entry", c.crawl(H + "/none", sample()), List.of(H + "/none"));
    }

    static void fu1() {
        Check.section("FU1: concurrent");
        var c = new webcrawler.fu1.Crawler(4);
        Check.eq("same pages as BFS, sorted", c.crawl(H + "/", sample()),
                List.of(H + "/", H + "/a", H + "/b", H + "/c", H + "/d", H + "/e"));

        var wide = new FakeWeb();
        String[] kids = new String[40];
        for (int i = 0; i < 40; i++) kids[i] = H + "/p" + i;
        wide.page(H + "/", kids);
        for (String k : kids) wide.page(k, H + "/", kids[0]);
        wide.delayMs = 30;
        long t0 = System.nanoTime();
        List<String> got = new webcrawler.fu1.Crawler(10).crawl(H + "/", wide);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        Check.eq("all 41 pages", got.size(), 41);
        Check.eq("runs in parallel (41 x 30ms sequential = 1230ms)", ms < 700, true);
        Check.eq("never more than 10 at once", wide.peak.get() <= 10, true);
        Check.eq("really concurrent", wide.peak.get() > 1, true);
        Check.eq("no page fetched twice", wide.fetches.values().stream().allMatch(a -> a.get() == 1), true);
        Check.eq("one thread still works", new webcrawler.fu1.Crawler(1).crawl(H + "/", sample()).size(), 6);
        var bad = sample();
        bad.failuresLeft.put(H + "/b", 5);
        Check.eq("a failing fetch fails the crawl", err(() -> c.crawl(H + "/", bad)), "RuntimeException: fetch failed");
    }

    static String err(Runnable r) {
        try { r.run(); return "no exception"; }
        catch (RuntimeException e) { return e.getClass().getSimpleName() + ": " + e.getMessage(); }
    }

    static void fu2() {
        Check.section("FU2: retries, depth and page limits");
        var unlimited = new webcrawler.fu2.Crawler(4, 0, Integer.MAX_VALUE, Integer.MAX_VALUE);
        var r = unlimited.crawl(H + "/", sample());
        Check.eq("pages in BFS order", r.pages(), List.of(H + "/", H + "/a", H + "/b", H + "/c", H + "/d", H + "/e"));
        Check.eq("nothing failed", r.failed(), List.of());

        var flaky = sample();
        flaky.failuresLeft.put(H + "/b", 2);
        var r2 = new webcrawler.fu2.Crawler(4, 2, 99, 99).crawl(H + "/", flaky);
        Check.eq("2 failures, 2 retries: succeeds", r2.failed(), List.of());
        Check.eq("fetched 3 times", flaky.fetches.get(H + "/b").get(), 3);

        var broken = sample();
        broken.failuresLeft.put(H + "/b", 3);
        var r3 = new webcrawler.fu2.Crawler(4, 2, 99, 99).crawl(H + "/", broken);
        Check.eq("gave up on /b", r3.failed(), List.of(H + "/b"));
        Check.eq("links only /b had are lost, the rest continues", r3.pages(), List.of(H + "/", H + "/a", H + "/c"));

        var d1 = new webcrawler.fu2.Crawler(4, 0, 1, 99).crawl(H + "/", sample());
        Check.eq("depth 1", d1.pages(), List.of(H + "/", H + "/a", H + "/b"));
        Check.eq("depth 0 = start only", new webcrawler.fu2.Crawler(4, 0, 0, 99).crawl(H + "/", sample()).pages(), List.of(H + "/"));

        // /far is 1 hop from the start but also 3 hops along a slow chain: it must count as depth 1
        var tricky = new FakeWeb()
                .page(H + "/", H + "/x", H + "/far")
                .page(H + "/x", H + "/y")
                .page(H + "/y", H + "/far")
                .page(H + "/far", H + "/deep");
        Check.eq("shortest depth used", new webcrawler.fu2.Crawler(4, 0, 2, 99).crawl(H + "/", tricky).pages(),
                List.of(H + "/", H + "/x", H + "/far", H + "/y", H + "/deep"));

        Check.eq("page cap keeps the first pages in BFS order",
                new webcrawler.fu2.Crawler(4, 0, 99, 4).crawl(H + "/", sample()).pages(),
                List.of(H + "/", H + "/a", H + "/b", H + "/c"));
        Check.eq("cap of 1", new webcrawler.fu2.Crawler(4, 0, 99, 1).crawl(H + "/", sample()).pages(), List.of(H + "/"));
        var startFails = sample();
        startFails.failuresLeft.put(H + "/", 1);
        var r4 = new webcrawler.fu2.Crawler(2, 0, 99, 99).crawl(H + "/", startFails);
        Check.eq("start fails", r4.pages() + " " + r4.failed(), "[] [" + H + "/]");

        // 40 slow children on one level: fetched in parallel, never more than 10 at once
        var wide = new FakeWeb();
        String[] kids = new String[40];
        for (int i = 0; i < 40; i++) kids[i] = H + "/p" + i;
        wide.page(H + "/", kids);
        for (String k : kids) wide.page(k, H + "/", kids[0]);
        wide.delayMs = 30;
        var rw = new webcrawler.fu2.Crawler(10, 0, 99, 99).crawl(H + "/", wide);
        Check.eq("wide: all 41 pages", rw.pages().size(), 41);
        Check.eq("wide: never more than 10 at once", wide.peak.get() <= 10, true);
        Check.eq("wide: really concurrent", wide.peak.get() > 1, true);
        Check.eq("wide: each page fetched once", wide.fetches.values().stream().allMatch(a -> a.get() == 1), true);

        // same link twice on one level: two parents link to /c, and / lists /b twice
        var dup = new FakeWeb()
                .page(H + "/", H + "/a", H + "/b", H + "/b")
                .page(H + "/a", H + "/c", H + "/c")
                .page(H + "/b", H + "/c");
        var rd = new webcrawler.fu2.Crawler(4, 0, 99, 99).crawl(H + "/", dup);
        Check.eq("duplicate links: each page reported once", rd.pages(), List.of(H + "/", H + "/a", H + "/b", H + "/c"));
        Check.eq("duplicate links: each page fetched once", dup.fetches.values().stream().allMatch(a -> a.get() == 1), true);
        Check.eq("duplicate links: 4 pages fetched", dup.fetches.size(), 4);
    }

    /** Reference: sequential BFS with the same rules. */
    static List<String> reference(String start, Map<String, List<String>> g, Set<String> broken, int maxDepth, int maxPages, List<String> failedOut) {
        Set<String> seen = new HashSet<>(List.of(start));
        List<String> level = List.of(start), pages = new ArrayList<>();
        for (int d = 0; !level.isEmpty(); d++) {
            List<String> next = new ArrayList<>();
            for (String u : level) {
                if (broken.contains(u)) { failedOut.add(u); continue; }
                pages.add(u);
                if (d == maxDepth) continue;
                for (String v : g.getOrDefault(u, List.of())) {
                    if (seen.size() >= maxPages) break;
                    if (HtmlParser.hostOf(v).equals(HtmlParser.hostOf(start)) && seen.add(v)) next.add(v);
                }
            }
            level = next;
        }
        return pages;
    }

    static void randomVsReference() {
        Check.section("random graphs vs sequential reference");
        Random rnd = new Random(3);
        int badBase = 0, badFu1 = 0, badFu2 = 0, badFu2Once = 0;
        for (int round = 0; round < 150; round++) {
            FakeWeb web = new FakeWeb();
            int n = 2 + rnd.nextInt(25);
            Set<String> broken = new HashSet<>();
            for (int i = 0; i < n; i++) {
                List<String> out = new ArrayList<>();
                for (int k = rnd.nextInt(4); k > 0; k--) {
                    String host = rnd.nextInt(6) == 0 ? "http://o.org" : H;
                    out.add(host + "/" + rnd.nextInt(n));
                }
                web.page(H + "/" + i, out.toArray(new String[0]));
                if (i > 0 && rnd.nextInt(8) == 0) { broken.add(H + "/" + i); web.failuresLeft.put(H + "/" + i, 1000); }
            }
            Set<String> brokenNone = Set.of();
            FakeWeb clean = new FakeWeb();
            clean.links.putAll(web.links);
            List<String> all = reference(H + "/0", web.links, brokenNone, Integer.MAX_VALUE, Integer.MAX_VALUE, new ArrayList<>());
            if (!new webcrawler.base.Crawler().crawl(H + "/0", clean).equals(all)) badBase++;
            List<String> sorted = new ArrayList<>(all);
            Collections.sort(sorted);
            if (!new webcrawler.fu1.Crawler(1 + rnd.nextInt(6)).crawl(H + "/0", clean).equals(sorted)) badFu1++;
            int depth = rnd.nextInt(5), cap = 1 + rnd.nextInt(20), retries = rnd.nextInt(2);
            List<String> failed = new ArrayList<>();
            List<String> pages = reference(H + "/0", web.links, broken, depth, cap, failed);
            var got = new webcrawler.fu2.Crawler(1 + rnd.nextInt(6), retries, depth, cap).crawl(H + "/0", web);
            if (!got.pages().equals(pages) || !got.failed().equals(failed)) badFu2++;
            for (var e : web.fetches.entrySet())                 // pages that never fail are fetched exactly once
                if (!broken.contains(e.getKey()) && e.getValue().get() != 1) badFu2Once++;
        }
        Check.eq("base matches", badBase, 0);
        Check.eq("FU1 matches", badFu1, 0);
        Check.eq("FU2 matches (depth, cap, failures)", badFu2, 0);
        Check.eq("FU2 fetches each healthy page once", badFu2Once, 0);
    }
}
