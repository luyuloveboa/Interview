package agentloop;

import agentloop.Messages.*;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;
import testutil.Check;

public class AgentLoopTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        base();
        fu1();
        fu2();
    }

    // ------------------------------------------------------------------ fakes

    /** A model that replays fixed responses and records how many messages it saw on each call. */
    static final class Scripted implements Model {
        final Deque<ModelResponse> script;
        final List<Integer> seen = new ArrayList<>();
        Scripted(ModelResponse... r) { script = new ArrayDeque<>(List.of(r)); }
        public ModelResponse next(List<Message> m, List<ToolSpec> tools) {
            seen.add(m.size());
            return script.isEmpty() ? ModelResponse.text("(script ended)") : script.poll();
        }
    }

    /** A tiny rule-based "model" for the stock example: asks for prices, then answers from the results. */
    static final class StockModel implements Model {
        public ModelResponse next(List<Message> m, List<ToolSpec> tools) {
            Message last = m.get(m.size() - 1);
            if (last.content().get(0) instanceof Text t) {                   // a new question: look up every ticker in it
                List<Block> calls = new ArrayList<>();
                int id = 0;
                for (String w : t.text().split("\\W+"))
                    if (w.length() >= 2 && w.equals(w.toUpperCase()) && w.chars().allMatch(Character::isLetter))
                        calls.add(new ToolUse("t" + (++id), "get_stock_price", Map.of("ticker", w)));
                return calls.isEmpty() ? ModelResponse.text("no tickers") : new ModelResponse(calls, StopReason.TOOL_USE);
            }
            StringBuilder sb = new StringBuilder();                          // tool results came back: summarise
            for (Block b : last.content()) {
                ToolResult r = (ToolResult) b;
                if (sb.length() > 0) sb.append("; ");
                sb.append(r.isError() ? "unavailable (" + r.content() + ")" : r.content());
            }
            return ModelResponse.text(sb.toString());
        }
    }

    static Tool tool(String name, List<String> required, Function<Map<String, Object>, String> f) {
        return new Tool() {
            public ToolSpec spec() { return new ToolSpec(name, name, required); }
            public String call(Map<String, Object> in) { return f.apply(in); }
        };
    }

    static final Map<String, Double> PRICES = Map.of("AAPL", 190.5, "MSFT", 410.0);

    static Tool stockTool() {
        return tool("get_stock_price", List.of("ticker"), in -> {
            Double p = PRICES.get((String) in.get("ticker"));
            if (p == null) throw new IllegalArgumentException("unknown ticker " + in.get("ticker"));
            return in.get("ticker") + "=" + p;
        });
    }

    static ToolUse use(String id, String name, Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return new ToolUse(id, name, m);
    }

    static Supplier<Object> safe(Supplier<?> f) {
        return () -> { try { return f.get(); } catch (RuntimeException e) { return e.getClass().getSimpleName() + ": " + e.getMessage(); } };
    }

    interface Call { Object run() throws Exception; }

    /** Simple name of whatever c throws (Errors included), or "no throw". */
    static Supplier<Object> thrown(Call c) {
        return () -> { try { c.run(); return "no throw"; } catch (Throwable e) { return e.getClass().getSimpleName(); } };
    }

    static Supplier<Object> catching(Call c) {
        return () -> { try { return c.run(); } catch (Exception e) { return e.getClass().getSimpleName() + ": " + e.getMessage(); } };
    }

    // ------------------------------------------------------------------ tests

    static void base() {
        Check.section("Agent loop: base");
        agentloop.base.Agent a = new agentloop.base.Agent(new StockModel(), List.of(stockTool()), 5);
        Check.eq("stock: two tools, one answer", catching(() -> a.run("Compare AAPL and MSFT")), "AAPL=190.5; MSFT=410.0");
        Check.eq("transcript", a.transcript().toString(), "[user[text:Compare AAPL and MSFT], "
                + "assistant[tool_use(t1,get_stock_price,{ticker=AAPL}), tool_use(t2,get_stock_price,{ticker=MSFT})], "
                + "user[tool_result(t1,AAPL=190.5), tool_result(t2,MSFT=410.0)], "
                + "assistant[text:AAPL=190.5; MSFT=410.0]]");
        Check.eq("follow-up answer", catching(() -> a.run("And MSFT?")), "MSFT=410.0");
        Check.eq("history length", a.transcript().size(), 8);

        Scripted twice = new Scripted(ModelResponse.text("one"), ModelResponse.text("two"));
        agentloop.base.Agent h = new agentloop.base.Agent(twice, List.of(), 3);
        Check.eq("second run() answer", catching(() -> { h.run("first"); return h.run("second"); }), "two");
        Check.eq("follow-up keeps history: model saw 1, then 3 messages", twice.seen, List.of(1, 3));

        Scripted direct = new Scripted(ModelResponse.text("hi"));
        agentloop.base.Agent b = new agentloop.base.Agent(direct, List.of(), 3);
        Check.eq("no tool needed", catching(() -> b.run("hello")), "hi");
        Check.eq("one model call", direct.seen, List.of(1));

        Scripted chain = new Scripted(
                ModelResponse.tools(use("a", "echo", "x", "1")),
                new ModelResponse(List.of(new Text("checking "), use("b", "echo", "x", "2")), StopReason.TOOL_USE),
                ModelResponse.text("done"));
        agentloop.base.Agent c = new agentloop.base.Agent(chain, List.of(tool("echo", List.of("x"), in -> "got " + in.get("x"))), 5);
        Check.eq("sequential tool turns", catching(() -> c.run("go")), "done");
        Check.eq("model sees the growing conversation", chain.seen, List.of(1, 3, 5));
        Check.eq("narration text kept in transcript", c.transcript().get(3).toString(), "assistant[text:checking , tool_use(b,echo,{x=2})]");

        Scripted loop = new Scripted(ModelResponse.tools(use("1", "echo", "x", 1)), ModelResponse.tools(use("2", "echo", "x", 2)),
                ModelResponse.tools(use("3", "echo", "x", 3)));
        agentloop.base.Agent d = new agentloop.base.Agent(loop, List.of(tool("echo", List.of(), in -> "ok")), 2);
        Check.eq("max turns", catching(() -> d.run("go")), "IllegalStateException: no answer after 2 model calls");

        Scripted maxTok = new Scripted(new ModelResponse(List.of(new Text("partial")), StopReason.MAX_TOKENS));
        agentloop.base.Agent e = new agentloop.base.Agent(maxTok, List.of(), 3);
        Check.eq("max_tokens returns what it has", catching(() -> e.run("q")), "partial");

        agentloop.base.Agent f = new agentloop.base.Agent(new Scripted(ModelResponse.tools(use("1", "nope"))), List.of(), 3);
        Check.eq("base: unknown tool crashes", catching(() -> f.run("q")), "IllegalStateException: unknown tool nope");
        Check.eq("duplicate tool names rejected", safe(() -> new agentloop.base.Agent(direct, List.of(stockTool(), stockTool()), 1)),
                "IllegalArgumentException: duplicate tool get_stock_price");
    }

    static void fu1() {
        Check.section("Agent loop: FU1 (tool errors go back to the model)");
        agentloop.fu1.Agent a = new agentloop.fu1.Agent(new StockModel(), List.of(stockTool()), 5);
        Check.eq("one bad ticker doesn't crash", safe(() -> a.run("AAPL vs ZZZZ")), "AAPL=190.5; unavailable (error: unknown ticker ZZZZ)");
        Check.eq("error flag in transcript", a.transcript().get(2).toString(),
                "user[tool_result(t1,AAPL=190.5), tool_result(t2,error: unknown ticker ZZZZ,error)]");

        Scripted retry = new Scripted(
                ModelResponse.tools(use("1", "get_stock_price")),                         // forgot the argument
                ModelResponse.tools(use("2", "get_price", "ticker", "AAPL")),             // wrong tool name
                ModelResponse.tools(use("3", "get_stock_price", "ticker", "AAPL")),
                ModelResponse.text("AAPL is 190.5"));
        agentloop.fu1.Agent b = new agentloop.fu1.Agent(retry, List.of(stockTool()), 6);
        Check.eq("model recovers", safe(() -> b.run("price of apple?")), "AAPL is 190.5");
        Check.eq("missing argument", b.transcript().get(2).toString(), "user[tool_result(1,missing argument: ticker,error)]");
        Check.eq("unknown tool", b.transcript().get(4).toString(), "user[tool_result(2,unknown tool: get_price,error)]");
        Check.eq("then success", b.transcript().get(6).toString(), "user[tool_result(3,AAPL=190.5)]");

        Scripted mixed = new Scripted(
                ModelResponse.tools(use("x", "boom"), use("y", "get_stock_price", "ticker", "MSFT")),
                ModelResponse.text("ok"));
        Tool boom = tool("boom", List.of(), in -> { throw new IllegalStateException("disk full"); });
        agentloop.fu1.Agent c = new agentloop.fu1.Agent(mixed, List.of(boom, stockTool()), 3);
        Check.eq("one result per tool use, in order", safe(() -> { c.run("q"); return c.transcript().get(2).toString(); }),
                "user[tool_result(x,error: disk full,error), tool_result(y,MSFT=410.0)]");
        agentloop.fu1.Agent d = new agentloop.fu1.Agent(new Scripted(ModelResponse.tools(use("1", "boom")),
                ModelResponse.tools(use("2", "boom")), ModelResponse.tools(use("3", "boom"))), List.of(boom), 3);
        Check.eq("still capped by max turns", safe(() -> d.run("q")), "IllegalStateException: no answer after 3 model calls");

        Tool assertFails = tool("check", List.of(), in -> { throw new AssertionError("bad state"); });
        agentloop.fu1.Agent e = new agentloop.fu1.Agent(new Scripted(ModelResponse.tools(use("1", "check")), ModelResponse.text("ok")),
                List.of(assertFails), 3);
        Check.eq("an Error (not Exception) from a tool is an error result too", safe(() -> { e.run("q"); return e.transcript().get(2).toString(); }),
                "user[tool_result(1,error: bad state,error)]");

        Tool npe = tool("npe", List.of(), in -> { throw new NullPointerException(); });
        agentloop.fu1.Agent f = new agentloop.fu1.Agent(new Scripted(ModelResponse.tools(use("1", "npe")), ModelResponse.text("ok")),
                List.of(npe), 3);
        Check.eq("no message: class name, not \"error: null\"", safe(() -> { f.run("q"); return f.transcript().get(2).toString(); }),
                "user[tool_result(1,error: NullPointerException,error)]");

        Tool overflow = tool("deep", List.of(), in -> { throw new StackOverflowError(); });
        agentloop.fu1.Agent g = new agentloop.fu1.Agent(new Scripted(ModelResponse.tools(use("1", "deep")), ModelResponse.text("ok")),
                List.of(overflow), 3);
        Check.eq("JVM error is rethrown", thrown(() -> g.run("q")), "StackOverflowError");
    }

    static void fu2() {
        Check.section("Agent loop: FU2 (parallel tool calls with a timeout)");
        Tool slow = tool("sleep", List.of("ms"), in -> {
            try { Thread.sleep(((Number) in.get("ms")).longValue()); } catch (InterruptedException e) { return "interrupted"; }
            return "slept " + in.get("ms");
        });
        Scripted s = new Scripted(
                ModelResponse.tools(use("a", "sleep", "ms", 300), use("b", "sleep", "ms", 300), use("c", "sleep", "ms", 300), use("d", "sleep", "ms", 10)),
                ModelResponse.text("done"));
        try (agentloop.fu2.Agent a = new agentloop.fu2.Agent(s, List.of(slow), 3, 4, 2000)) {
            long t0 = System.nanoTime();
            Check.eq("answer", safe(() -> a.run("q")), "done");
            long ms = (System.nanoTime() - t0) / 1_000_000;
            Check.eq("ran in parallel (~300 ms, not 910)", ms < 800, true);
            Check.eq("results in call order, not finish order", a.transcript().get(2).toString(),
                    "user[tool_result(a,slept 300), tool_result(b,slept 300), tool_result(c,slept 300), tool_result(d,slept 10)]");
        }

        CountDownLatch interrupted = new CountDownLatch(1);                  // set when the hanging call is cancelled
        Tool hang = tool("hang", List.of(), in -> {
            try { Thread.sleep(5000); } catch (InterruptedException e) { interrupted.countDown(); return "interrupted"; }
            return "finished";
        });
        Scripted t = new Scripted(
                ModelResponse.tools(use("fast", "sleep", "ms", 10), use("hang", "hang"), use("bad", "nope")),
                ModelResponse.text("partial answer"));
        try (agentloop.fu2.Agent a = new agentloop.fu2.Agent(t, List.of(slow, hang), 3, 4, 200)) {
            long t0 = System.nanoTime();
            Check.eq("timeout doesn't block the run", safe(() -> a.run("q")), "partial answer");
            long ms = (System.nanoTime() - t0) / 1_000_000;
            Check.eq("returned after ~timeout", ms < 1500, true);
            Check.eq("timeout + unknown tool as errors", a.transcript().get(2).toString(),
                    "user[tool_result(fast,slept 10), tool_result(hang,error: timed out after 200 ms,error), tool_result(bad,unknown tool: nope,error)]");
            // checked before close(): close() would interrupt it too, so only cancel(true) can pass this
            Check.eq("timed-out call is interrupted", catching(() -> interrupted.await(1500, TimeUnit.MILLISECONDS)), true);
        }

        try (agentloop.fu2.Agent a = new agentloop.fu2.Agent(new StockModel(), List.of(stockTool()), 5, 2, 1000)) {
            Check.eq("stock example still works", safe(() -> a.run("AAPL MSFT ZZZZ")), "AAPL=190.5; MSFT=410.0; unavailable (error: unknown ticker ZZZZ)");
        }

        // Parallelism 1: calls run one at a time, but the deadline is shared, so the turn still ends near the timeout.
        // Each call alone fits the 600 ms timeout; together (400 + 400) they don't. Margins are 200 ms either way.
        Scripted one = new Scripted(ModelResponse.tools(use("a", "sleep", "ms", 400), use("b", "sleep", "ms", 400)), ModelResponse.text("ok"));
        try (agentloop.fu2.Agent a = new agentloop.fu2.Agent(one, List.of(slow), 3, 1, 600)) {
            Check.eq("pool of 1: second call times out", safe(() -> { a.run("q"); return a.transcript().get(2).toString(); }),
                    "user[tool_result(a,slept 400), tool_result(b,error: timed out after 600 ms,error)]");
        }

        Tool assertFails = tool("check", List.of(), in -> { throw new AssertionError("bad state"); });
        Scripted err = new Scripted(ModelResponse.tools(use("1", "check")), ModelResponse.text("ok"));
        try (agentloop.fu2.Agent a = new agentloop.fu2.Agent(err, List.of(assertFails), 3, 2, 1000)) {
            Check.eq("an Error from a tool: same text as FU1", safe(() -> { a.run("q"); return a.transcript().get(2).toString(); }),
                    "user[tool_result(1,error: bad state,error)]");
        }

        Tool npe = tool("npe", List.of(), in -> { throw new NullPointerException(); });
        try (agentloop.fu2.Agent a = new agentloop.fu2.Agent(new Scripted(ModelResponse.tools(use("1", "npe")), ModelResponse.text("ok")),
                List.of(npe), 3, 2, 1000)) {
            Check.eq("no message: class name, same as FU1", safe(() -> { a.run("q"); return a.transcript().get(2).toString(); }),
                    "user[tool_result(1,error: NullPointerException,error)]");
        }

        Tool overflow = tool("deep", List.of(), in -> { throw new StackOverflowError(); });
        try (agentloop.fu2.Agent a = new agentloop.fu2.Agent(new Scripted(ModelResponse.tools(use("1", "deep")), ModelResponse.text("ok")),
                List.of(overflow), 3, 2, 1000)) {
            Check.eq("JVM error is rethrown, same as FU1", thrown(() -> a.run("q")), "StackOverflowError");
        }

        // Interrupting the run thread while it waits on two blocked calls: both calls are cancelled, and the
        // model is not asked again. Latches only, no sleeps.
        CountDownLatch started = new CountDownLatch(2), cancelled = new CountDownLatch(2), never = new CountDownLatch(1);
        Tool block = tool("block", List.of(), in -> {
            started.countDown();
            try { never.await(); } catch (InterruptedException e) { cancelled.countDown(); return "interrupted"; }
            return "finished";
        });
        Scripted stop = new Scripted(ModelResponse.tools(use("a", "block"), use("b", "block")), ModelResponse.text("should not be asked"));
        try (agentloop.fu2.Agent a = new agentloop.fu2.Agent(stop, List.of(block), 3, 2, 60_000)) {
            Object[] outcome = new Object[1];
            Thread runner = new Thread(() -> outcome[0] = catching(() -> a.run("q")).get());
            runner.start();
            Check.eq("both calls started", catching(() -> started.await(2, TimeUnit.SECONDS)), true);
            runner.interrupt();
            Check.eq("run stops", catching(() -> { runner.join(2000); return runner.isAlive() ? "still running" : outcome[0]; }),
                    "CancellationException: interrupted");
            // checked before close(): close() would interrupt them too, so only cancel(true) can pass this
            Check.eq("both calls interrupted", catching(() -> cancelled.await(2, TimeUnit.SECONDS)), true);
            Check.eq("model not called again", stop.seen, List.of(1));
            Check.eq("one result per tool use", a.transcript().get(2).toString(),
                    "user[tool_result(a,error: interrupted,error), tool_result(b,error: interrupted,error)]");
        }
    }
}
