package retryer.fu2;

import testutil.Check;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import retryer.RetryerSuite.Flaky;
import static retryer.RetryerSuite.*;

public final class RetryerTest {
    public static void main(String[] args) { run(); }

    /** Collects scheduled tasks; runNext() runs the earliest one. Lets tests step through waits. */
    static final class ManualScheduler implements Retryer.Scheduler {
        final List<Long> delays = new ArrayList<>();
        final Deque<Runnable> queue = new ArrayDeque<>();
        @Override public synchronized void schedule(Runnable r, long ms) { delays.add(ms); queue.add(r); }
        boolean runNext() { Runnable r; synchronized (this) { r = queue.poll(); } if (r == null) return false; r.run(); return true; }
        void runAll() { while (runNext()) { } }
    }

    /** Async task: attempt i fails with IOException while i <= fails, then returns value. */
    static java.util.function.Supplier<CompletableFuture<String>> asyncFlaky(int fails, AtomicInteger calls) {
        return () -> {
            int n = calls.incrementAndGet();
            return n <= fails ? CompletableFuture.failedFuture(new java.io.IOException("io" + n))
                              : CompletableFuture.completedFuture("ok");
        };
    }

    static String outcome(CompletableFuture<?> f) {
        try { return "value " + f.getNow(null); }
        catch (CancellationException e) { return "cancelled"; }
        catch (CompletionException e) {
            Throwable c = e.getCause();
            if (c instanceof Retryer.RetryException re)
                return "gave up " + re.attempts() + (re.budgetExhausted() ? " budget" : "") + " " + re.getCause().getMessage();
            return c.getClass().getSimpleName();
        }
    }

    public static void run() {
        Check.section("Retryer FU2");
        // ---- retry budget ----
        Check.eq("fu2: budget adds ratio per request, capped", () -> {
            Retryer.RetryBudget b = new Retryer.RetryBudget(0.5, 0, 2);
            for (int i = 0; i < 10; i++) b.onRequest();
            return b.tokens(); }, 2.0);
        Check.eq("fu2: budget spends whole tokens only", () -> {
            Retryer.RetryBudget b = new Retryer.RetryBudget(0.4, 0, 10);
            b.onRequest(); b.onRequest();                                     // 0.8
            boolean first = b.tryRetry();
            b.onRequest();                                                    // 1.2
            return first + " " + b.tryRetry() + " " + b.tryRetry(); }, "false true false");
        Check.eq("fu2: outage -> retries limited to about ratio x requests", () -> {
            Retryer.RetryBudget b = new Retryer.RetryBudget(0.1, 0, 100);
            Retryer r = Retryer.builder().maxAttempts(4).budget(b).sleeper(ms -> { }).build();
            AtomicInteger calls = new AtomicInteger();
            int budgetGiveUps = 0;
            for (int i = 0; i < 1000; i++) {
                try { r.call(() -> { calls.incrementAndGet(); throw new java.io.IOException("down"); }); }
                catch (Retryer.RetryException e) { if (e.budgetExhausted()) budgetGiveUps++; }
            }
            return (calls.get() <= 1100) + " " + (calls.get() >= 1090) + " " + (budgetGiveUps > 800); }, "true true true");
        Check.eq("fu2: budget not spent when not retrying (non-retryable)", () -> {
            Retryer.RetryBudget b = new Retryer.RetryBudget(1, 5, 10);
            thrown(() -> Retryer.builder().maxAttempts(3).budget(b).retryOn(t -> false).build()
                    .call(new Flaky("ok", io(3))));
            return b.tokens(); }, 6.0);
        Check.eq("fu2: budget not spent on the last attempt", () -> {
            Retryer.RetryBudget b = new Retryer.RetryBudget(0, 5, 10);
            thrown(() -> Retryer.builder().maxAttempts(3).budget(b).sleeper(ms -> { }).build().call(new Flaky("ok", io(9))));
            return b.tokens(); }, 3.0);
        Check.eq("fu2: budget thread-safe", () -> {
            Retryer.RetryBudget b = new Retryer.RetryBudget(0, 1000, 1000);
            ExecutorService ex = Executors.newFixedThreadPool(8);
            AtomicInteger got = new AtomicInteger();
            List<Future<?>> fs = new ArrayList<>();
            for (int i = 0; i < 5000; i++) fs.add(ex.submit(() -> { if (b.tryRetry()) got.incrementAndGet(); }));
            try { for (Future<?> f : fs) f.get(); } catch (Exception e) { return -1; } finally { ex.shutdown(); }
            return got.get(); }, 1000);
        Check.eq("fu2: ten requests at ratio 0.1 allow exactly one retry", () -> {
            Retryer.RetryBudget b = new Retryer.RetryBudget(0.1, 0, 10);
            for (int i = 0; i < 10; i++) b.onRequest();
            return b.tryRetry() + " " + b.tryRetry(); }, "true false");
        Check.eq("fu2: throwing listener gives the token back", () -> {
            Retryer.RetryBudget b = new Retryer.RetryBudget(0, 2, 2);
            thrown(() -> Retryer.builder().budget(b).sleeper(ms -> { }).listener((a, c, d) -> { throw new IllegalStateException(); })
                    .build().call(new Flaky("ok", io(2))));
            return b.tokens(); }, 2.0);
        Check.eq("fu2: bad budget", () -> thrown(() -> new Retryer.RetryBudget(0.1, 5, 2)), "IllegalArgumentException");
        Check.eq("fu2: NaN ratio", () -> thrown(() -> new Retryer.RetryBudget(Double.NaN, 0, 2)), "IllegalArgumentException");

        // ---- async ----
        Check.eq("fu2: async succeeds after two failures, waits via scheduler", () -> {
            ManualScheduler s = new ManualScheduler();
            AtomicInteger calls = new AtomicInteger();
            CompletableFuture<String> f = Retryer.builder().maxAttempts(5).backoff(Retryer.exponential(100, 2, 1000))
                    .scheduler(s).build().callAsync(asyncFlaky(2, calls));
            boolean pendingAfterFirst = !f.isDone();
            s.runAll();
            return pendingAfterFirst + " " + outcome(f) + " " + calls.get() + " " + s.delays; }, "true value ok 3 [100, 200]");
        Check.eq("fu2: async gives up after maxAttempts", () -> {
            ManualScheduler s = new ManualScheduler();
            AtomicInteger calls = new AtomicInteger();
            CompletableFuture<String> f = Retryer.builder().maxAttempts(3).scheduler(s).build().callAsync(asyncFlaky(9, calls));
            s.runAll();
            return outcome(f) + " " + calls.get(); }, "gave up 3 io3 3");
        Check.eq("fu2: async synchronous throw counts as failed attempt", () -> {
            ManualScheduler s = new ManualScheduler();
            AtomicInteger calls = new AtomicInteger();
            CompletableFuture<String> f = Retryer.builder().maxAttempts(3).scheduler(s).build().callAsync(() -> {
                if (calls.incrementAndGet() == 1) throw new IllegalStateException("sync");
                return CompletableFuture.completedFuture("ok"); });
            s.runAll();
            return outcome(f) + " " + calls.get(); }, "value ok 2");
        Check.eq("fu2: async task returning null counts as failure", () -> {
            ManualScheduler s = new ManualScheduler();
            CompletableFuture<String> f = Retryer.builder().maxAttempts(2).scheduler(s).build().callAsync(() -> null);
            s.runAll();
            return outcome(f); }, "gave up 2 task returned null");
        Check.eq("fu2: cancel while waiting stops further attempts", () -> {
            ManualScheduler s = new ManualScheduler();
            AtomicInteger calls = new AtomicInteger();
            CompletableFuture<String> f = Retryer.builder().maxAttempts(5).scheduler(s).build().callAsync(asyncFlaky(9, calls));
            f.cancel(true);
            s.runAll();
            return outcome(f) + " " + calls.get(); }, "cancelled 1");
        Check.eq("fu2: cancel reaches the attempt in flight", () -> {
            ManualScheduler s = new ManualScheduler();
            CompletableFuture<String> attempt = new CompletableFuture<>();
            CompletableFuture<String> f = Retryer.builder().maxAttempts(5).scheduler(s).build().callAsync(() -> attempt);
            f.cancel(true);
            return attempt.isCancelled() + " " + s.queue.size(); }, "true 0");
        Check.eq("fu2: Error not retried async", () -> {
            ManualScheduler s = new ManualScheduler();
            AtomicInteger calls = new AtomicInteger();
            CompletableFuture<String> f = Retryer.builder().maxAttempts(5).scheduler(s).build().callAsync(() -> {
                calls.incrementAndGet(); return CompletableFuture.failedFuture(new AssertionError("bug")); });
            s.runAll();
            return outcome(f) + " " + calls.get(); }, "AssertionError 1");
        Check.eq("fu2: async honors retryOn and deadline", () -> {
            ManualScheduler s = new ManualScheduler();
            long[] now = {0};
            AtomicInteger calls = new AtomicInteger();
            CompletableFuture<String> f = Retryer.builder().maxAttempts(10).backoff(Retryer.fixed(400)).maxElapsedMs(1000)
                    .clock(() -> now[0]).scheduler((r, ms) -> s.schedule(() -> { now[0] += ms; r.run(); }, ms))
                    .build().callAsync(asyncFlaky(9, calls));
            s.runAll();
            return outcome(f) + " " + calls.get(); }, "gave up 3 io3 3");        // 0, 400, 800; 800+400 > 1000
        Check.eq("fu2: async budget exhaustion", () -> {
            ManualScheduler s = new ManualScheduler();
            Retryer.RetryBudget b = new Retryer.RetryBudget(0, 1, 1);
            AtomicInteger calls = new AtomicInteger();
            CompletableFuture<String> f = Retryer.builder().maxAttempts(5).budget(b).scheduler(s).build().callAsync(asyncFlaky(9, calls));
            s.runAll();
            return outcome(f) + " " + calls.get(); }, "gave up 2 budget io2 2");
        Check.eq("fu2: earlier failures kept as suppressed", () -> {
            ManualScheduler s = new ManualScheduler();
            CompletableFuture<String> f = Retryer.builder().maxAttempts(3).scheduler(s).build().callAsync(asyncFlaky(9, new AtomicInteger()));
            s.runAll();
            try { f.join(); return "none"; } catch (CompletionException e) {
                Throwable re = e.getCause();
                List<String> sup = new ArrayList<>();
                for (Throwable t : re.getSuppressed()) sup.add(t.getMessage());
                return re.getCause().getMessage() + " " + sup; } },
            "io3 [io1, io2]");
        Check.eq("fu2: scheduler rejecting work ends the call", () -> {
            CompletableFuture<String> f = Retryer.builder().maxAttempts(3)
                    .scheduler((r, ms) -> { throw new RejectedExecutionException("shut down"); })
                    .build().callAsync(asyncFlaky(9, new AtomicInteger()));
            return outcome(f); }, "gave up 1 io1");
        Check.eq("fu2: scheduler rejecting work refunds the budget token", () -> {
            Retryer.RetryBudget b = new Retryer.RetryBudget(0, 3, 3);
            Retryer.builder().maxAttempts(3).budget(b).scheduler((r, ms) -> { throw new RejectedExecutionException(); })
                    .build().callAsync(asyncFlaky(9, new AtomicInteger()));
            return b.tokens(); }, 3.0);
        Check.eq("fu2: throwing listener completes the future instead of hanging", () -> {
            ManualScheduler s = new ManualScheduler();
            CompletableFuture<String> f = Retryer.builder().maxAttempts(3).scheduler(s)
                    .listener((a, c, d) -> { throw new IllegalStateException("log bug"); })
                    .build().callAsync(asyncFlaky(9, new AtomicInteger()));
            s.runAll();
            return f.isDone() + " " + outcome(f); }, "true IllegalStateException");
        Check.eq("fu2: throwing retryOn completes the future", () -> {
            ManualScheduler s = new ManualScheduler();
            CompletableFuture<String> f = Retryer.builder().maxAttempts(3).scheduler(s)
                    .retryOn(t -> { throw new UnsupportedOperationException(); })
                    .build().callAsync(asyncFlaky(9, new AtomicInteger()));
            s.runAll();
            return outcome(f); }, "UnsupportedOperationException");
        Check.eq("fu2: same exception instance every async attempt", () -> {
            ManualScheduler s = new ManualScheduler();
            java.io.IOException shared = new java.io.IOException("shared");
            CompletableFuture<String> f = Retryer.builder().maxAttempts(3).scheduler(s).build()
                    .callAsync(() -> CompletableFuture.failedFuture(shared));
            s.runAll();
            return outcome(f) + " " + shared.getSuppressed().length; }, "gave up 3 shared 0");
        Check.eq("fu2: orTimeout on the result cancels the attempt in flight", () -> {
            ManualScheduler s = new ManualScheduler();
            CompletableFuture<String> attempt = new CompletableFuture<>();
            CompletableFuture<String> f = Retryer.builder().scheduler(s).build().callAsync(() -> attempt);
            f.orTimeout(20, TimeUnit.MILLISECONDS);
            try { f.get(2, TimeUnit.SECONDS); } catch (Exception ignored) { }
            return attempt.isCancelled(); }, true);
        Check.eq("fu2: cancel racing with attempts on a real executor stops the chain", () -> {
            ScheduledExecutorService ses = Executors.newScheduledThreadPool(4);
            ExecutorService io = Executors.newFixedThreadPool(4);
            try {
                Retryer r = Retryer.builder().maxAttempts(1_000_000).backoff(Retryer.fixed(0)).scheduler(Retryer.scheduler(ses)).build();
                Random rnd = new Random(1);
                List<AtomicInteger> counts = new ArrayList<>();
                List<Integer> atCancel = new ArrayList<>();
                for (int i = 0; i < 100; i++) {
                    AtomicInteger calls = new AtomicInteger();
                    CompletableFuture<String> f = r.callAsync(() -> { calls.incrementAndGet();
                        return CompletableFuture.supplyAsync(() -> { throw new CompletionException(new java.io.IOException("x")); }, io); });
                    Thread.sleep(0, rnd.nextInt(500_000));
                    f.cancel(true);
                    counts.add(calls); atCancel.add(calls.get());
                }
                Thread.sleep(200);
                for (int i = 0; i < counts.size(); i++)            // at most one attempt may already be starting
                    if (counts.get(i).get() > atCancel.get(i) + 1) return "call " + i + " kept retrying";
                return "ok";
            } catch (Exception e) { return e.toString(); } finally { ses.shutdownNow(); io.shutdownNow(); } }, "ok");
        Check.eq("fu2: async without scheduler", () -> thrown(() -> Retryer.builder().build()
                .callAsync(() -> CompletableFuture.completedFuture(1))), "IllegalStateException");
        Check.eq("fu2: real executor, many concurrent async calls, no thread sleeps", () -> {
            ScheduledExecutorService ses = Executors.newScheduledThreadPool(2);
            try {
                Retryer r = Retryer.builder().maxAttempts(4).backoff(Retryer.exponential(1, 2, 4)).fullJitter(true)
                        .scheduler(Retryer.scheduler(ses)).build();
                List<CompletableFuture<String>> fs = new ArrayList<>();
                for (int i = 0; i < 300; i++) fs.add(r.callAsync(asyncFlaky(i % 4, new AtomicInteger())));
                int ok = 0;
                for (var f : fs) if ("ok".equals(f.get(5, TimeUnit.SECONDS))) ok++;
                return ok;
            } catch (Exception e) { return e.toString(); } finally { ses.shutdownNow(); } }, 300);
        Check.eq("fu2: sync call still works with listener", () -> {
            List<Long> d = new ArrayList<>();
            return Retryer.builder().backoff(Retryer.fixed(5)).sleeper(ms -> { }).listener((a, c, ms) -> d.add(ms)).build()
                    .call(new Flaky("ok", io(2))) + " " + d; }, "ok [5, 5]");
    }
}
