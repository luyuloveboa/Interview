package csvclassify;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import testutil.Check;

public class CsvClassifyTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        baseCsv();
        baseErrors();
        baseJson();
        fu1();
        fu2RetriesAndCache();
        fu2Concurrency();
    }

    static String err(Runnable r) {
        try { r.run(); return "ok"; } catch (RuntimeException e) { return e.getMessage(); }
    }

    static List<Map<String, String>> obj(String csv) { return csvclassify.base.Csv.toObjects(csv); }

    // ---------------------------------------------------------------- base

    static void baseCsv() {
        Check.section("base: CSV parsing");
        Check.eq("simple", obj("a,b\n1,2\n3,4\n").toString(), "[{a=1, b=2}, {a=3, b=4}]");
        Check.eq("no final newline", obj("a,b\n1,2").toString(), "[{a=1, b=2}]");
        Check.eq("CRLF", obj("a,b\r\n1,2\r\n").toString(), "[{a=1, b=2}]");
        Check.eq("quoted comma", obj("name,city\n\"Doe, Jane\",Paris\n").toString(), "[{name=Doe, Jane, city=Paris}]");
        Check.eq("escaped quote", obj("q\n\"say \"\"hi\"\"\"\n").get(0).get("q"), "say \"hi\"");
        Check.eq("embedded newline", obj("id,note\n1,\"line1\nline2\"\n2,x\n").toString(), "[{id=1, note=line1\nline2}, {id=2, note=x}]");
        Check.eq("embedded CRLF kept", obj("n\n\"a\r\nb\"\n").get(0).get("n"), "a\r\nb");
        Check.eq("empty fields", obj("a,b,c\n,,\n").toString(), "[{a=, b=, c=}]");
        Check.eq("empty quoted field", obj("a,b\n\"\",x\n").toString(), "[{a=, b=x}]");
        Check.eq("trailing comma = empty last field", obj("a,b\n1,\n").toString(), "[{a=1, b=}]");
        Check.eq("blank lines skipped", obj("a\n\n1\n\n2\n").toString(), "[{a=1}, {a=2}]");
        Check.eq("one-column quoted empty value kept", obj("a\n\"\"\n").toString(), "[{a=}]");
        Check.eq("header only", obj("a,b\n").toString(), "[]");
        Check.eq("empty input", obj("").toString(), "[]");
        Check.eq("BOM ignored", obj("﻿a\n1\n").get(0).keySet().toString(), "[a]");
        Check.eq("spaces kept", obj("a\n  x  \n").get(0).get("a"), "  x  ");
        Check.eq("column order kept", obj("z,a,m\n1,2,3\n").get(0).keySet().toString(), "[z, a, m]");
        Check.eq("lone CR is data", obj("a\nx\ry\n").get(0).get("a"), "x\ry");
        Check.eq("record line numbers count embedded newlines",
                csvclassify.base.Csv.parse("a\n\"x\ny\"\nz\n").get(2).line(), 4);
    }

    static void baseErrors() {
        Check.section("base: CSV errors");
        Check.eq("too few fields", err(() -> obj("a,b\n1\n")), "line 2: expected 2 fields, got 1");
        Check.eq("too many fields, line after a multi-line field", err(() -> obj("a,b\n\"x\ny\",1\n1,2,3\n")),
                "line 4: expected 2 fields, got 3");
        Check.eq("unterminated quote names where it started", err(() -> obj("a\n\"open\n\nmore")), "line 2: unterminated quoted field");
        Check.eq("text after closing quote", err(() -> obj("a\n\"x\"y\n")), "line 2: unexpected 'y' after closing quote");
        Check.eq("quote inside unquoted field", err(() -> obj("a\nab\"c\n")), "line 2: '\"' inside an unquoted field");
        Check.eq("duplicate column", err(() -> obj("a,a\n1,2\n")), "line 1: duplicate column 'a'");
        Check.eq("empty column name", err(() -> obj("a,,c\n1,2,3\n")), "line 1: empty column name");
    }

    static void baseJson() {
        Check.section("base: JSON output");
        Check.eq("to JSON", csvclassify.base.Csv.toJson("a,b\n1,\"x,\"\"y\"\"\"\n"), "[{\"a\":\"1\",\"b\":\"x,\\\"y\\\"\"}]");
        Check.eq("escapes newline, tab, backslash, control", csvclassify.base.Json.write(List.of("a\nb\tc\\d\u0001")),
                "[\"a\\nb\\tc\\\\d\\u0001\"]");
        Check.eq("empty", csvclassify.base.Csv.toJson(""), "[]");
        Check.eq("non-ASCII kept", csvclassify.base.Csv.toJson("名\n值\n"), "[{\"名\":\"值\"}]");
        // round trip through the FU1 parser
        String csv = "id,text\n1,\"he said \"\"no\"\"\nthen left\"\n2,\\back\n";
        Object back = csvclassify.fu1.Json.parse(csvclassify.fu1.Csv.toJson(csv));
        Check.eq("JSON round trip", back.toString(), csvclassify.fu1.Csv.toObjects(csv).toString());
    }

    // ---------------------------------------------------------------- fake LLM

    /** Deterministic, thread-safe fake model. */
    static class FakeModel {
        final Function<Map<?, ?>, String> rule;
        final ConcurrentLinkedDeque<Object> script = new ConcurrentLinkedDeque<>();   // Throwable | String reply
        final AtomicInteger calls = new AtomicInteger(), inFlight = new AtomicInteger(), maxInFlight = new AtomicInteger();
        final List<Integer> batchSizes = Collections.synchronizedList(new ArrayList<>());
        volatile CountDownLatch gate;

        FakeModel(Function<Map<?, ?>, String> rule) { this.rule = rule; }

        /** Returns a reply, or the scripted Throwable for the caller to throw. */
        Object answer(String prompt) {
            calls.incrementAndGet();
            int now = inFlight.incrementAndGet();
            maxInFlight.accumulateAndGet(now, Math::max);
            try {
                CountDownLatch g = gate;
                if (g != null) {
                    g.countDown();
                    try { g.await(2, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                }
                Object scripted = script.poll();
                if (scripted != null) return scripted;
                List<?> items = (List<?>) csvclassify.fu2.Json.parse(prompt.substring(prompt.indexOf("ROWS:\n") + 6));
                batchSizes.add(items.size());
                List<Object> reply = new ArrayList<>();
                for (Object o : items) {
                    Map<?, ?> item = (Map<?, ?>) o;
                    reply.add(new LinkedHashMap<>(Map.of("id", item.get("id"), "label", rule.apply((Map<?, ?>) item.get("row")))));
                }
                return "Sure! Here you go:\n```json\n" + csvclassify.fu2.Json.write(reply) + "\n```";
            } finally {
                inFlight.decrementAndGet();
            }
        }
    }

    static String topic(Map<?, ?> row) {
        String t = String.valueOf(row.get("text")).toLowerCase(Locale.ROOT);
        if (t.contains("refund") || t.contains("charge")) return "billing";
        if (t.contains("crash") || t.contains("error")) return " BUG ";   // sloppy casing / spaces on purpose
        if (t.contains("weird")) return "spam";                           // not an allowed label
        return "other";
    }

    static final List<String> LABELS = List.of("billing", "bug", "other");

    static List<Map<String, String>> rows(String... texts) {
        List<Map<String, String>> out = new ArrayList<>();
        for (int i = 0; i < texts.length; i++) {
            Map<String, String> m = new LinkedHashMap<>();
            m.put("id", String.valueOf(i));
            m.put("text", texts[i]);
            out.add(m);
        }
        return out;
    }

    // ---------------------------------------------------------------- FU1

    static csvclassify.fu1.LlmClient fu1Client(FakeModel m) {
        return prompt -> {
            Object a = m.answer(prompt);
            if (a instanceof Throwable t) throw new csvclassify.fu1.LlmClient.LlmException(t.getMessage());
            return (String) a;
        };
    }

    static void fu1() {
        Check.section("FU1: batching, parsing, validation");
        FakeModel m = new FakeModel(CsvClassifyTest::topic);
        var c = new csvclassify.fu1.Classifier(fu1Client(m), LABELS, 2);
        var data = rows("please refund me", "app crash on start", "hello", "weird stuff", "charge twice");
        Check.eq("labels, canonical spelling, invalid label rejected", c.classify(data).toString(),
                "[0:billing, 1:bug, 2:other, 3:ERR(invalid label 'spam'), 4:billing]");
        Check.eq("batches of 2 -> 3 calls", m.calls.get(), 3);
        Check.eq("batch sizes", m.batchSizes, List.of(2, 2, 1));
        Check.eq("empty input makes no call", c.classify(List.of()).toString() + " " + m.calls.get(), "[] 3");

        String prompt = c.prompt(List.of(0), data);
        Check.eq("prompt lists the labels", prompt.contains("[\"billing\",\"bug\",\"other\"]"), true);
        Check.eq("prompt carries the row as JSON with its id", prompt.endsWith("[{\"id\":0,\"row\":{\"id\":\"0\",\"text\":\"please refund me\"}}]"), true);

        m.script.add("I can't help with that.");
        m.script.add(new RuntimeException("503 overloaded"));
        Check.eq("unreadable reply fails its batch, llm error fails the next, last batch fine",
                c.classify(data).toString(),
                "[0:ERR(unparseable reply: no JSON array in reply), 1:ERR(unparseable reply: no JSON array in reply), "
                        + "2:ERR(llm error: 503 overloaded), 3:ERR(llm error: 503 overloaded), 4:billing]");

        var one = new csvclassify.fu1.Classifier(fu1Client(m), LABELS, 3);
        m.script.add("[{\"id\": 0, \"label\": \"bug\"}, {\"id\": 0, \"label\": \"other\"}, {\"id\": 2, \"label\": 7}, {\"id\": 99, \"label\": \"bug\"}]");
        Check.eq("duplicate, missing, non-string, unknown id ignored", one.classify(rows("a", "b", "c")).toString(),
                "[0:ERR(duplicate id in reply), 1:ERR(missing from reply), 2:ERR(label is not a string)]");
        m.script.add("[{\"label\": \"bug\"}]");
        Check.eq("entry without id = unreadable", one.classify(rows("a")).get(0).error().startsWith("unparseable reply: entry without a numeric id"), true);
        m.script.add("[{\"id\": 0, \"label\": \"bug\"");
        Check.eq("broken JSON = unreadable", one.classify(rows("a")).get(0).error().startsWith("unparseable reply"), true);
        Check.eq("bad batch size", err(() -> new csvclassify.fu1.Classifier(fu1Client(m), LABELS, 0)), "batchSize must be >= 1");
        Check.eq("no labels", err(() -> new csvclassify.fu1.Classifier(fu1Client(m), List.of(), 1)), "no labels");

        Check.section("FU1: JSON parser");
        Check.eq("nested", csvclassify.fu1.Json.parse(" {\"a\": [1, 2.5, true, null, \"x\\u0041\\n\"]} ").toString(), "{a=[1, 2.5, true, null, xA\n]}");
        Check.eq("trailing garbage", err(() -> csvclassify.fu1.Json.parse("[1] x")), "trailing characters at 4");
        Check.eq("unterminated string", err(() -> csvclassify.fu1.Json.parse("\"abc")), "unterminated string at 4");
    }

    // ---------------------------------------------------------------- FU2

    static csvclassify.fu2.LlmClient fu2Client(FakeModel m) {
        return prompt -> {
            Object a = m.answer(prompt);
            if (a instanceof csvclassify.fu2.LlmClient.LlmException e) throw e;
            if (a instanceof Throwable t) throw new csvclassify.fu2.LlmClient.LlmException(t.getMessage(), false);
            return (String) a;
        };
    }

    static csvclassify.fu2.LlmClient.LlmException transientErr(String msg) { return new csvclassify.fu2.LlmClient.LlmException(msg, true); }

    static void fu2RetriesAndCache() {
        Check.section("FU2: retries with backoff");
        FakeModel m = new FakeModel(CsvClassifyTest::topic);
        List<Long> sleeps = Collections.synchronizedList(new ArrayList<>());
        var opts = new csvclassify.fu2.Classifier.Options(10, 1, 4, 100, 250);
        var c = new csvclassify.fu2.Classifier(fu2Client(m), LABELS, opts, sleeps::add);
        m.script.add(transientErr("429 rate limited"));
        m.script.add(transientErr("timeout"));
        m.script.add("garbage");                                    // unreadable replies are retried too
        var r = c.classify(rows("refund", "crash"));
        Check.eq("succeeds on the 4th attempt", r.results().toString(), "[0:billing, 1:bug]");
        Check.eq("backoff 100, 200, then capped at 250", sleeps, List.of(100L, 200L, 250L));
        Check.eq("summary counts calls and retries", r.summary().llmCalls() + "/" + r.summary().retries(), "4/3");

        sleeps.clear();
        for (int k = 0; k < 4; k++) m.script.add(transientErr("503"));
        var r2 = c.classify(rows("hello"));
        Check.eq("gives up after maxAttempts", r2.results().toString(), "[0:ERR(llm error: 503 (after 4 attempts))]");
        Check.eq("three sleeps", sleeps.size(), 3);

        sleeps.clear();
        m.script.add(new csvclassify.fu2.LlmClient.LlmException("400 bad request", false));
        var r3 = c.classify(rows("hello again"));
        Check.eq("permanent error not retried", r3.results().toString() + " sleeps=" + sleeps, "[0:ERR(llm error: 400 bad request)] sleeps=[]");

        Check.section("FU2: cache and summary");
        FakeModel m2 = new FakeModel(CsvClassifyTest::topic);
        var c2 = new csvclassify.fu2.Classifier(fu2Client(m2), LABELS, new csvclassify.fu2.Classifier.Options(2, 2, 2, 1, 1), ms -> {});
        List<Map<String, String>> data = new ArrayList<>();
        String[] texts = {"refund", "crash", "refund", "weird", "hi", "crash"};
        for (String t : texts) data.add(new LinkedHashMap<>(Map.of("text", t)));
        var first = c2.classify(data);
        Check.eq("duplicates share one answer", first.results().toString(),
                "[0:billing, 1:bug, 2:billing, 3:ERR(invalid label 'spam'), 4:other, 5:bug]");
        Check.eq("only distinct rows sent: 4 distinct / batch 2 = 2 calls", m2.calls.get(), 2);
        Check.eq("summary", first.summary().toString(),
                "Summary[total=6, classified=5, fromCache=0, failed=1, llmCalls=2, retries=0, failuresByReason={invalid label=1}]");
        Check.eq("failures are not cached", c2.cacheSize(), 3);

        Map<String, String> reordered = new LinkedHashMap<>();
        reordered.put("text", "hi");
        var second = c2.classify(List.of(data.get(0), reordered, data.get(3), new LinkedHashMap<>(Map.of("text", "new error"))));
        Check.eq("second run: cached rows not sent, failed row retried", second.results().toString(),
                "[0:billing(cached), 1:other(cached), 2:ERR(invalid label 'spam'), 3:bug]");
        Check.eq("one more call for the 2 uncached rows", m2.calls.get(), 3);
        Check.eq("summary of second run", second.summary().fromCache() + "/" + second.summary().classified() + "/" + second.summary().failed(), "2/1/1");

        Map<String, String> ab = new LinkedHashMap<>(), ba = new LinkedHashMap<>();
        ab.put("a", "1"); ab.put("b", "2");
        ba.put("b", "2"); ba.put("a", "1");
        ab.put("text", "refund"); ba.put("text", "refund");
        c2.classify(List.of(ab));
        Check.eq("cache key ignores column order", c2.classify(List.of(ba)).results().toString(), "[0:billing(cached)]");
        Check.eq("empty input", c2.classify(List.of()).summary().total(), 0);
        Check.eq("bad options", err(() -> new csvclassify.fu2.Classifier.Options(0, 1, 1, 0, 0)), "bad options");
        Check.eq("negative delay rejected", err(() -> new csvclassify.fu2.Classifier.Options(1, 1, 1, -5, 10)), "bad options");

        List<Long> bigSleeps = Collections.synchronizedList(new ArrayList<>());
        FakeModel mBig = new FakeModel(CsvClassifyTest::topic);
        for (int k = 0; k < 69; k++) mBig.script.add(transientErr("503"));
        var cBig = new csvclassify.fu2.Classifier(fu2Client(mBig), LABELS,
                new csvclassify.fu2.Classifier.Options(1, 1, 70, 1_000_000_000L, 60_000_000_000L), bigSleeps::add);
        cBig.classify(rows("refund"));
        boolean capped = bigSleeps.size() == 69;
        for (long d : bigSleeps) capped &= d > 0 && d <= 60_000_000_000L;
        Check.eq("long backoff never overflows, stays capped", capped + " last=" + bigSleeps.get(bigSleeps.size() - 1), "true last=60000000000");

        FakeModel m3 = new FakeModel(CsvClassifyTest::topic);
        var c3 = new csvclassify.fu2.Classifier(fu2Client(m3), LABELS, new csvclassify.fu2.Classifier.Options(1, 1, 1, 1, 1), ms -> {});
        m3.script.add(new IllegalStateException("client bug"));
        m3.script.add(transientErr("timeout"));
        var r4 = c3.classify(rows("a", "b", "refund"));
        Check.eq("failures grouped by reason", r4.summary().failuresByReason().toString(), "{llm error=2}");
        Check.eq("other batches still succeed", r4.results().get(2).toString(), "2:billing");
    }

    static void fu2Concurrency() {
        Check.section("FU2: concurrency limit and thread safety");
        FakeModel m = new FakeModel(CsvClassifyTest::topic);
        m.gate = new CountDownLatch(3);                            // the first 3 calls wait until 3 are in flight
        var c = new csvclassify.fu2.Classifier(fu2Client(m), LABELS, new csvclassify.fu2.Classifier.Options(2, 3, 3, 1, 1), ms -> {});
        List<String> texts = new ArrayList<>();
        for (int i = 0; i < 40; i++) texts.add((i % 3 == 0 ? "refund " : i % 3 == 1 ? "crash " : "note ") + i);
        var r = c.classify(rows(texts.toArray(new String[0])));
        Check.eq("never more than maxConcurrent calls in flight", m.maxInFlight.get(), 3);
        Check.eq("40 rows / batch 2 = 20 calls", m.calls.get(), 20);
        boolean allRight = true;
        for (var res : r.results()) allRight &= res.label() != null && res.label().equals(
                res.row() % 3 == 0 ? "billing" : res.row() % 3 == 1 ? "bug" : "other");
        Check.eq("every row got its own label back, in input order", allRight, true);

        // many threads using one classifier (shared cache) at once, with transient failures sprinkled in
        FakeModel m2 = new FakeModel(CsvClassifyTest::topic);
        for (int k = 0; k < 15; k++) m2.script.add(transientErr("flaky"));
        var shared = new csvclassify.fu2.Classifier(fu2Client(m2), LABELS, new csvclassify.fu2.Classifier.Options(3, 4, 20, 1, 1), ms -> {});
        ExecutorService callers = Executors.newFixedThreadPool(8);
        List<Future<csvclassify.fu2.Classifier.Report>> fs = new ArrayList<>();
        for (int t = 0; t < 8; t++) fs.add(callers.submit(() -> shared.classify(rows("refund", "crash", "hello", "charge", "error", "x"))));
        boolean ok = true;
        for (var f : fs) {
            Object got = Check.attempt(() -> { try { return f.get().results().toString(); } catch (Exception e) { return e.toString(); } }).value;
            ok &= "[0:billing, 1:bug, 2:other, 3:billing, 4:bug, 5:other]".equals(String.valueOf(got).replace("(cached)", ""));
        }
        callers.shutdownNow();
        Check.eq("concurrent callers all get correct labels", ok, true);
        Check.eq("cache holds each distinct row once", shared.cacheSize(), 6);
    }
}
