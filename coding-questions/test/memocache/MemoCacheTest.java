package memocache;

import java.util.*;
import testutil.Check;

public class MemoCacheTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        base();
        fu1();
        randomRestarts();
    }

    /** search(query, **kwargs) -> {"query": query, **kwargs}; counts how often it really runs. */
    static class Search implements CachedFunction {
        int calls = 0;
        final String name;
        Search() { this("search"); }
        Search(String name) { this.name = name; }
        public String name() { return name; }
        public Object call(List<Object> args, Map<String, Object> kwargs) {
            calls++;
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("query", args.isEmpty() ? null : args.get(0));
            res.putAll(kwargs);
            return res;
        }
    }

    static Map<String, Object> kw(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    static List<Object> args(Object... a) { return new ArrayList<>(Arrays.asList(a)); }

    static final String BOOK = "{\"limit\":10,\"page\":1,\"query\":\"book\"}";
    static final String MOVIE = "{\"limit\":10,\"page\":1,\"query\":\"movie\"}";
    static final String MUSIC = "{\"limit\":10,\"page\":1,\"query\":\"music\"}";

    static void base() {
        Check.section("Memo cache: base (createCacheKey)");
        memocache.base.FunctionCallCache c = new memocache.base.FunctionCallCache(2);
        Search s = new Search();
        call("ex: book (miss)", () -> c.callFunc(s, args("book"), kw("page", 1, "limit", 10)), s, BOOK + " calls=1");
        call("ex: book, kwargs reordered (hit)", () -> c.callFunc(s, args("book"), kw("limit", 10, "page", 1)), s, BOOK + " calls=1");
        call("ex: movie (miss)", () -> c.callFunc(s, args("movie"), kw("page", 1, "limit", 10)), s, MOVIE + " calls=2");
        call("ex: music (miss, evicts book)", () -> c.callFunc(s, args("music"), kw("page", 1, "limit", 10)), s, MUSIC + " calls=3");
        call("ex: book again (miss)", () -> c.callFunc(s, args("book"), kw("page", 1, "limit", 10)), s, BOOK + " calls=4");

        memocache.base.FunctionCallCache k = new memocache.base.FunctionCallCache(10);
        same("kwargs order doesn't matter", k.createCacheKey("search", args("book"), kw("page", 1, "limit", 10)),
                k.createCacheKey("search", args("book"), kw("limit", 10, "page", 1)), true);
        same("different positional value", k.createCacheKey("search", args("movie"), kw("page", 1, "limit", 10)),
                k.createCacheKey("search", args("book"), kw("page", 1, "limit", 10)), false);
        same("different kwarg values", k.createCacheKey("search", args("book"), kw("page", 2, "limit", 2)),
                k.createCacheKey("search", args("book"), kw("page", 1, "limit", 10)), false);
        same("positional vs keyword", k.createCacheKey("f", args("a", 1), kw()),
                k.createCacheKey("f", args("a"), kw("page", 1)), false);
        same("string \"1\" vs number 1", k.createCacheKey("f", args("1"), kw()), k.createCacheKey("f", args(1), kw()), false);
        same("nested map order inside args doesn't matter", k.createCacheKey("f", args(kw("x", 1, "y", 2)), kw()),
                k.createCacheKey("f", args(kw("y", 2, "x", 1)), kw()), true);
        same("list order matters", k.createCacheKey("f", args(List.of(1, 2)), kw()), k.createCacheKey("f", args(List.of(2, 1)), kw()), false);
        same("different function names", k.createCacheKey("f", args(1), kw()), k.createCacheKey("g", args(1), kw()), false);
        same("separator characters can't fake a match", k.createCacheKey("f", args("a,b"), kw()), k.createCacheKey("f", args("a", "b"), kw()), false);

        memocache.base.FunctionCallCache one = new memocache.base.FunctionCallCache(1);
        Search s1 = new Search();
        Check.eq("capacity 1: a, b, a -> 3 real calls", () -> {
            one.callFunc(s1, args("a"), kw());
            one.callFunc(s1, args("b"), kw());
            one.callFunc(s1, args("a"), kw());
            return s1.calls;
        }, 3);

        memocache.base.FunctionCallCache lru = new memocache.base.FunctionCallCache(2);
        Search s2 = new Search();
        Check.eq("a hit refreshes recency: a, b, a, c, a -> a is still cached", () -> {
            for (String q : new String[]{"a", "b", "a", "c", "a"}) lru.callFunc(s2, args(q), kw());
            return s2.calls;
        }, 3);

        memocache.base.FunctionCallCache nul = new memocache.base.FunctionCallCache(2);
        CachedFunction returnsNull = new CachedFunction() {
            int calls = 0;
            public String name() { return "nothing"; }
            public Object call(List<Object> a, Map<String, Object> k2) { return ++calls == 1 ? null : "called twice"; }
        };
        Check.eq("a null result is cached too", () -> {
            nul.callFunc(returnsNull, args(), kw());
            return String.valueOf(nul.callFunc(returnsNull, args(), kw()));
        }, "null");
    }

    static void fu1() {
        Check.section("Memo cache: FU1 (durable, append-only log)");
        InMemoryFileSystem fs = new InMemoryFileSystem();
        memocache.fu1.DurableFunctionCallCache c = new memocache.fu1.DurableFunctionCallCache(2, "cache.log", fs);
        Search s = new Search();
        call("ex: book (miss)", () -> c.callFunc(s, args("book"), kw("page", 1, "limit", 10)), s, BOOK + " calls=1");
        call("ex: movie (miss)", () -> c.callFunc(s, args("movie"), kw("page", 1, "limit", 10)), s, MOVIE + " calls=2");
        call("ex: book, kwargs reordered (hit)", () -> c.callFunc(s, args("book"), kw("limit", 10, "page", 1)), s, BOOK + " calls=2");
        call("ex: music (miss, evicts movie)", () -> c.callFunc(s, args("music"), kw("page", 1, "limit", 10)), s, MUSIC + " calls=3");
        Check.eq("ex: every access (hits too) appended one line", () -> fs.readLines("cache.log").size(), 4);
        fs.appendLine("cache.log", "{\"key\":[\"broken\"");

        memocache.fu1.DurableFunctionCallCache r1 = new memocache.fu1.DurableFunctionCallCache(2, "cache.log", fs);
        Search s1 = new Search();
        call("ex: restored, book (hit)", () -> r1.callFunc(s1, args("book"), kw("page", 1, "limit", 10)), s1, BOOK + " calls=0");
        call("ex: restored, music (hit)", () -> r1.callFunc(s1, args("music"), kw("page", 1, "limit", 10)), s1, MUSIC + " calls=0");
        call("ex: restored, movie (miss, evicted before restart)", () -> r1.callFunc(s1, args("movie"), kw("page", 1, "limit", 10)), s1, MOVIE + " calls=1");

        memocache.fu1.DurableFunctionCallCache r2 = new memocache.fu1.DurableFunctionCallCache(2, "not_exists.log", fs);
        Search s2 = new Search();
        call("ex: other path, book (miss)", () -> r2.callFunc(s2, args("book"), kw("page", 1, "limit", 10)), s2, BOOK + " calls=1");
        call("ex: other path, music (miss)", () -> r2.callFunc(s2, args("music"), kw("page", 1, "limit", 10)), s2, MUSIC + " calls=2");
        call("ex: other path, movie (miss)", () -> r2.callFunc(s2, args("movie"), kw("page", 1, "limit", 10)), s2, MOVIE + " calls=3");

        // no persistence
        InMemoryFileSystem fsEmpty = new InMemoryFileSystem();
        Check.eq("empty file_path: in-memory only, nothing written", () -> {
            memocache.fu1.DurableFunctionCallCache m = new memocache.fu1.DurableFunctionCallCache(2, "", fsEmpty);
            Search q = new Search();
            m.callFunc(q, args("a"), kw());
            m.callFunc(q, args("a"), kw());
            return "calls=" + q.calls + " lines=" + fsEmpty.readLines("").size();
        }, "calls=1 lines=0");
        Check.eq("null file_system: still works as a plain cache", () -> {
            memocache.fu1.DurableFunctionCallCache m = new memocache.fu1.DurableFunctionCallCache(2, "x.log", null);
            Search q = new Search();
            m.callFunc(q, args("a"), kw());
            m.callFunc(q, args("a"), kw());
            return q.calls;
        }, 1);

        // replay rules
        Check.eq("replay evicts beyond capacity (a, b, c with capacity 2 -> a gone)", () -> {
            InMemoryFileSystem f = new InMemoryFileSystem();
            Search q = new Search();
            memocache.fu1.DurableFunctionCallCache w = new memocache.fu1.DurableFunctionCallCache(3, "l", f);
            for (String x : new String[]{"a", "b", "c"}) w.callFunc(q, args(x), kw());
            memocache.fu1.DurableFunctionCallCache r = new memocache.fu1.DurableFunctionCallCache(2, "l", f);
            Search q2 = new Search();
            for (String x : new String[]{"c", "b", "a"}) r.callFunc(q2, args(x), kw());
            return q2.calls;
        }, 1);
        Check.eq("repeated key moves to most recent on replay (a, b, a -> b is LRU)", () -> {
            InMemoryFileSystem f = new InMemoryFileSystem();
            Search q = new Search();
            memocache.fu1.DurableFunctionCallCache w = new memocache.fu1.DurableFunctionCallCache(2, "l", f);
            for (String x : new String[]{"a", "b", "a"}) w.callFunc(q, args(x), kw());
            memocache.fu1.DurableFunctionCallCache r = new memocache.fu1.DurableFunctionCallCache(2, "l", f);
            Search q2 = new Search();
            r.callFunc(q2, args("c"), kw());                       // evicts the LRU, which must be b
            r.callFunc(q2, args("a"), kw());
            int afterA = q2.calls;
            r.callFunc(q2, args("b"), kw());
            return afterA + "," + q2.calls;
        }, "1,2");
        Check.eq("corrupted lines anywhere are skipped", () -> {
            InMemoryFileSystem f = new InMemoryFileSystem();
            Search q = new Search();
            memocache.fu1.DurableFunctionCallCache w = new memocache.fu1.DurableFunctionCallCache(5, "l", f);
            w.callFunc(q, args("a"), kw());
            f.appendLine("l", "not json at all");
            f.appendLine("l", "[1,2,3]");
            f.appendLine("l", "{\"key\":[\"x\"]}");               // no value
            f.appendLine("l", "");
            w.callFunc(q, args("b"), kw());
            f.appendLine("l", "{\"key\":[\"search\",[\"c\"],{}],\"value\":");
            memocache.fu1.DurableFunctionCallCache r = new memocache.fu1.DurableFunctionCallCache(5, "l", f);
            Search q2 = new Search();
            r.callFunc(q2, args("a"), kw());
            r.callFunc(q2, args("b"), kw());
            r.callFunc(q2, args("c"), kw());
            return q2.calls;
        }, 1);
        Check.eq("restored value equals the original (nested, escaped)", () -> {
            InMemoryFileSystem f = new InMemoryFileSystem();
            CachedFunction rich = new CachedFunction() {
                public String name() { return "rich"; }
                public Object call(List<Object> a, Map<String, Object> k2) {
                    return kw("text", "quote \" backslash \\ newline \n tab \t é", "nums", List.of(1, -2, 3.5, 10_000_000_000L),
                            "flags", List.of(true, false), "none", null, "nested", kw("z", List.of(), "a", kw()));
                }
            };
            memocache.fu1.DurableFunctionCallCache w = new memocache.fu1.DurableFunctionCallCache(2, "l", f);
            String original = Json.stringify(w.callFunc(rich, args("q"), kw("k", 1)));
            memocache.fu1.DurableFunctionCallCache r = new memocache.fu1.DurableFunctionCallCache(2, "l", f);
            String restored = Json.stringify(r.callFunc(new CachedFunction() {
                public String name() { return "rich"; }
                public Object call(List<Object> a, Map<String, Object> k2) { return "should not be called"; }
            }, args("q"), kw("k", 1)));
            return original.equals(restored) ? "same" : original + " vs " + restored;
        }, "same");
        Check.eq("each write is one record, independent of cache size", () -> {
            InMemoryFileSystem f = new InMemoryFileSystem();
            memocache.fu1.DurableFunctionCallCache w = new memocache.fu1.DurableFunctionCallCache(1000, "l", f);
            Search q = new Search();
            for (int i = 0; i < 500; i++) w.callFunc(q, args("x" + i), kw());
            int before = f.readLines("l").size();
            w.callFunc(q, args("x0"), kw());
            List<String> lines = f.readLines("l");
            return (lines.size() - before) + " line, " + lines.get(lines.size() - 1);
        }, "1 line, {\"key\":[\"search\",[\"x0\"],{}],\"value\":{\"query\":\"x0\"}}");
        Check.eq("restored cache keeps appending to the same file", () -> {
            InMemoryFileSystem f = new InMemoryFileSystem();
            Search q = new Search();
            new memocache.fu1.DurableFunctionCallCache(2, "l", f).callFunc(q, args("a"), kw());
            new memocache.fu1.DurableFunctionCallCache(2, "l", f).callFunc(q, args("b"), kw());
            memocache.fu1.DurableFunctionCallCache third = new memocache.fu1.DurableFunctionCallCache(2, "l", f);
            third.callFunc(q, args("a"), kw());
            third.callFunc(q, args("b"), kw());
            return "calls=" + q.calls + " lines=" + f.readLines("l").size();
        }, "calls=2 lines=4");
        Check.eq("restore() called again gives the same state", () -> {
            InMemoryFileSystem f = new InMemoryFileSystem();
            Search q = new Search();
            memocache.fu1.DurableFunctionCallCache w = new memocache.fu1.DurableFunctionCallCache(2, "l", f);
            for (String x : new String[]{"a", "b", "c"}) w.callFunc(q, args(x), kw());
            w.restore();
            w.restore();
            int before = q.calls;
            w.callFunc(q, args("b"), kw());
            w.callFunc(q, args("c"), kw());
            return q.calls - before;
        }, 0);
    }

    /** Random calls with restarts (sometimes after a torn write) vs a plain LRU list that never restarts. */
    static void randomRestarts() {
        Check.section("Memo cache: random calls with restarts vs reference LRU");
        Random rnd = new Random(31);
        int cases = 500, mismatches = 0;
        String first = null;
        for (int it = 0; it < cases; it++) {
            int cap = 1 + rnd.nextInt(4);
            InMemoryFileSystem f = new InMemoryFileSystem();
            memocache.fu1.DurableFunctionCallCache cache = new memocache.fu1.DurableFunctionCallCache(cap, "l", f);
            LinkedList<String> ref = new LinkedList<>();               // most recent at the end
            StringBuilder log = new StringBuilder("capacity " + cap + "\n");
            for (int step = 0; step < 40; step++) {
                if (rnd.nextInt(6) == 0) {
                    if (rnd.nextBoolean()) { f.appendLine("l", "{\"key\":[\"search\",[\"q"); log.append("  torn write\n"); }
                    cache = new memocache.fu1.DurableFunctionCallCache(cap, "l", f);
                    log.append("  restart\n");
                    continue;
                }
                String q = "q" + rnd.nextInt(6);
                boolean expectHit = ref.remove(q);
                ref.addLast(q);
                if (ref.size() > cap) ref.removeFirst();
                Search s = new Search();
                Object got = cache.callFunc(s, args(q), kw("n", 1));
                boolean hit = s.calls == 0;
                log.append("  call ").append(q).append(" -> expected ").append(expectHit ? "hit" : "miss").append('\n');
                if (hit != expectHit || !Json.stringify(got).equals("{\"n\":1,\"query\":\"" + q + "\"}")) {
                    if (mismatches++ == 0) first = log + "  got " + (hit ? "hit" : "miss") + " " + Json.stringify(got);
                    break;
                }
            }
        }
        if (mismatches == 0) Check.eq("FU1: random calls with restarts", 0, 0);
        else Check.fail("FU1: random calls with restarts", mismatches + " of " + cases + " runs wrong. First one:\n" + first);
    }

    static void call(String name, java.util.function.Supplier<Object> f, Search counter, String expected) {
        Check.eq(name, () -> Json.stringify(f.get()) + " calls=" + counter.calls, expected);
    }

    static void same(String name, String k1, String k2, boolean expectSame) {
        Check.eq(name + ": " + k1 + (expectSame ? " == " : " != ") + k2, () -> k1.equals(k2), expectSame);
    }
}
