package retryer.fu1;

import testutil.Check;
import java.util.*;
import retryer.RetryerSuite.Flaky;
import static retryer.RetryerSuite.*;

public final class RetryerTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        Check.section("Retryer FU1");
        Check.eq("fu1: exponential 100,200,400 capped at 500", () -> {
            List<Long> sleeps = new ArrayList<>();
            Flaky f = new Flaky("ok", io(5));
            String r = Retryer.builder().maxAttempts(6).backoff(Retryer.exponential(100, 2, 500)).sleeper(sleeps::add).build().call(f);
            return r + " " + sleeps; }, "ok [100, 200, 400, 500, 500]");
        Check.eq("fu1: huge attempt count does not overflow", () -> {
            Retryer.Backoff b = Retryer.exponential(1, 10, Long.MAX_VALUE);
            return b.delayMs(1000); }, Long.MAX_VALUE);
        Check.eq("fu1: full jitter scales into [0, d]", () -> {
            List<Long> sleeps = new ArrayList<>();
            double[] rs = {0.0, 0.5, 0.999999};
            int[] i = {0};
            Retryer.builder().maxAttempts(4).backoff(Retryer.fixed(100)).fullJitter(true)
                    .random(() -> rs[i[0]++]).sleeper(ms -> { }).listener((a, c, d) -> sleeps.add(d)).build().call(new Flaky("ok", io(3)));
            return sleeps; }, List.of(0L, 50L, 100L));
        Check.eq("fu1: jitter at a Long.MAX_VALUE cap does not overflow", () -> {
            Retryer r = Retryer.builder().backoff(Retryer.exponential(1, 10, Long.MAX_VALUE)).fullJitter(true)
                    .random(() -> 0.999999).build();
            long d = r.nextDelay(1000);
            return d > 0 && d <= Long.MAX_VALUE; }, true);
        Check.eq("fu1: same exception instance every attempt", () -> {
            java.io.IOException shared = new java.io.IOException("shared");
            try { Retryer.builder().maxAttempts(4).sleeper(ms -> { }).build().call(() -> { throw shared; }); return "none"; }
            catch (Retryer.RetryException e) { return e.attempts() + " " + shared.getSuppressed().length; } }, "4 0");
        Check.eq("fu1: bad random rejected", () -> thrown(() -> Retryer.builder().backoff(Retryer.fixed(10)).fullJitter(true)
                .random(() -> 1.0).sleeper(ms -> { }).build().call(new Flaky("ok", io(1)))), "IllegalStateException");
        Check.eq("fu1: retryOn stops on non-retryable", () -> {
            Flaky f = new Flaky("ok", new java.io.IOException("io"), new IllegalArgumentException("bad request"));
            try { Retryer.builder().maxAttempts(5).retryOn(t -> t instanceof java.io.IOException).sleeper(ms -> { }).build().call(f); return "none"; }
            catch (Retryer.RetryException e) { return e.attempts() + " " + e.getCause().getMessage() + " " + f.calls; } },
            "2 bad request 2");
        Check.eq("fu1: deadline stops before a wait that would pass it", () -> {
            long[] now = {0};
            List<Long> sleeps = new ArrayList<>();
            Flaky f = new Flaky("ok", io(10));
            try {
                Retryer.builder().maxAttempts(10).backoff(Retryer.exponential(100, 2, 10_000)).maxElapsedMs(1000)
                        .clock(() -> now[0]).sleeper(ms -> { sleeps.add(ms); now[0] += ms; }).build().call(f);
                return "none";
            } catch (Retryer.RetryException e) { return e.attempts() + " " + sleeps + " " + now[0]; } },
            "4 [100, 200, 400] 700");                         // 700 + 800 > 1000 -> give up after attempt 4
        Check.eq("fu1: deadline counts time spent inside the task", () -> {
            long[] now = {0};
            int[] calls = {0};
            try {
                Retryer.builder().maxAttempts(10).backoff(Retryer.fixed(100)).maxElapsedMs(1000)
                        .clock(() -> now[0]).sleeper(ms -> now[0] += ms).build()
                        .call(() -> { calls[0]++; now[0] += 400; throw new java.io.IOException("slow"); });
                return "none";
            } catch (Retryer.RetryException e) { return e.attempts() + " " + calls[0]; } }, "3 3");   // 400 +100 +400 = 900; 900+100 = 1000 ok; 1400 > 1000
        Check.eq("fu1: wait landing exactly on deadline allowed", () -> {
            long[] now = {0};
            Flaky f = new Flaky("ok", io(1));
            return Retryer.builder().backoff(Retryer.fixed(1000)).maxElapsedMs(1000).clock(() -> now[0])
                    .sleeper(ms -> now[0] += ms).build().call(f) + " " + f.calls; }, "ok 2");
        Check.eq("fu1: listener sees each failure and delay", () -> {
            List<String> log = new ArrayList<>();
            Retryer.builder().maxAttempts(3).backoff(Retryer.exponential(10, 3, 1000)).sleeper(ms -> { })
                    .listener((a, c, d) -> log.add(a + ":" + c.getMessage() + ":" + d)).build().call(new Flaky("ok", io(2)));
            return log; }, List.of("1:io1:10", "2:io2:30"));
        Check.eq("fu1: listener not called when giving up", () -> {
            List<String> log = new ArrayList<>();
            thrown(() -> Retryer.builder().maxAttempts(2).sleeper(ms -> { })
                    .listener((a, c, d) -> log.add("" + a)).build().call(new Flaky("ok", io(5))));
            return log; }, List.of("1"));
        Check.eq("fu1: Error not retried", () -> {
            int[] calls = {0};
            try { Retryer.builder().maxAttempts(4).build().call(() -> { calls[0]++; throw new StackOverflowError(); }); return "none"; }
            catch (StackOverflowError e) { return "SOE " + calls[0]; } }, "SOE 1");
        Check.eq("fu1: retryer reusable and thread-safe", () -> {
            Retryer r = Retryer.builder().maxAttempts(3).sleeper(ms -> { }).build();
            java.util.concurrent.ExecutorService ex = java.util.concurrent.Executors.newFixedThreadPool(8);
            List<java.util.concurrent.Future<String>> fs = new ArrayList<>();
            for (int i = 0; i < 400; i++) { int k = i % 3; fs.add(ex.submit(() -> r.call(new Flaky("v", io(k))))); }
            int ok = 0;
            try { for (var f : fs) if (f.get().equals("v")) ok++; } catch (Exception e) { return e.toString(); } finally { ex.shutdown(); }
            return ok; }, 400);
        Check.eq("fu1: bad exponential args", () -> thrown(() -> Retryer.exponential(100, 0.5, 1000)), "IllegalArgumentException");
        Check.eq("fu1: cap below base", () -> thrown(() -> Retryer.exponential(100, 2, 50)), "IllegalArgumentException");
        Check.eq("fu1: NaN multiplier", () -> thrown(() -> Retryer.exponential(1, Double.NaN, 5)), "IllegalArgumentException");
        Check.eq("fu1: negative backoff from custom strategy", () -> thrown(() -> Retryer.builder().backoff(n -> -1)
                .sleeper(ms -> { }).build().call(new Flaky("ok", io(1)))), "IllegalStateException");
        Check.eq("fu1: null option", () -> thrown(() -> Retryer.builder().retryOn(null)), "IllegalArgumentException");
        Check.eq("fu1: bad maxAttempts", () -> thrown(() -> Retryer.builder().maxAttempts(0)), "IllegalArgumentException");
    }
}
