package webcrawler;

import java.util.List;

/** Fetches a page and returns the links on it. Slow (network) and may throw. */
public interface HtmlParser {
    List<String> getUrls(String url);

    /** "http://news.example.org/a/b" -> "news.example.org". */
    static String hostOf(String url) {
        String rest = url.substring(url.indexOf("://") + 3);
        int slash = rest.indexOf('/');
        return slash < 0 ? rest : rest.substring(0, slash);
    }
}
