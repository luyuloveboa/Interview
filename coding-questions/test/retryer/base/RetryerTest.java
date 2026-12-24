package retryer.base;

import testutil.Check;
import java.util.*;
import retryer.RetryerSuite.Flaky;
import static retryer.RetryerSuite.*;

public final class RetryerTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        Check.section("Retryer base");
        Check.eq("base: first try succeeds, no sleep", () -> {
            List<Long> sleeps = new ArrayList<>();
            Flaky f = new Flaky("ok");
            String r = new Retryer(3, 100, sleeps::add).call(f);
            return r + " " + f.calls + " " + sleeps; }, "ok 1 []");
        Check.eq("base: succeeds on third try, two fixed waits", () -> {
            List<Long> sleeps = new ArrayList<>();
            Flaky f = new Flaky("ok", io(2));
            String r = new Retryer(3, 100, sleeps::add).call(f);
            return r + " " + f.calls + " " + sleeps; }, "ok 3 [100, 100]");
        Check.eq("base: all attempts fail -> RetryException with last cause, no wait after last", () -> {
            List<Long> sleeps = new ArrayList<>();
            Flaky f = new Flaky("ok", io(5));
            try { new Retryer(3, 50, sleeps::add).call(f); return "no exception"; }
            catch (Retryer.RetryException e) {
                List<String> sup = new ArrayList<>();
                for (Throwable t : e.getSuppressed()) sup.add(t.getMessage());
                return e.attempts() + " " + e.getCause().getMessage() + " suppressed=" + sup
                        + " own=" + e.getCause().getSuppressed().length + " " + f.calls + " " + sleeps; } },
            "3 io3 suppressed=[io1, io2] own=0 3 [50, 50]");
        Check.eq("base: maxAttempts 1 means no retry", () -> {
            Flaky f = new Flaky("ok", io(1));
            return thrown(() -> new Retryer(1, 10, ms -> { throw new AssertionError("slept"); }).call(f)) + " " + f.calls; },
            "RetryException 1");
        Check.eq("base: zero delay never calls sleeper", () -> {
            Flaky f = new Flaky("ok", io(2));
            return new Retryer(3, 0, ms -> { throw new AssertionError("slept"); }).call(f); }, "ok");
        Check.eq("base: Error is not retried", () -> {
            int[] calls = {0};
            try { new Retryer(5, 0).call(() -> { calls[0]++; throw new OutOfMemoryError("boom"); }); return "none"; }
            catch (OutOfMemoryError e) { return "OOM " + calls[0]; } }, "OOM 1");
        Check.eq("base: RuntimeException is retried", () -> {
            Flaky f = new Flaky("ok", new IllegalStateException("x"));
            return new Retryer(2, 0).call(f) + " " + f.calls; }, "ok 2");
        Check.eq("base: interrupted during sleep stops and keeps flag", () -> {
            Flaky f = new Flaky("ok", io(3));
            String t;
            try { new Retryer(5, 10, ms -> { throw new InterruptedException(); }).call(f); t = "none"; }
            catch (Retryer.RetryException e) { t = e.getCause().getClass().getSimpleName() + " " + e.attempts(); }
            boolean flag = Thread.interrupted();                  // clears it again
            return t + " " + flag + " " + f.calls; }, "InterruptedException 1 true 1");
        Check.eq("base: InterruptedException from task not retried", () -> {
            int[] calls = {0};
            String t = thrown(() -> new Retryer(5, 0).call(() -> { calls[0]++; throw new InterruptedException(); }));
            boolean flag = Thread.interrupted();
            return t + " " + calls[0] + " " + flag; }, "RetryException 1 true");
        Check.eq("base: null result returned as is", () -> String.valueOf((Object) new Retryer(2, 0).call(() -> null)), "null");
        Check.eq("base: real sleeper waits", () -> {
            long t0 = System.nanoTime();
            new Retryer(2, 20).call(new Flaky("ok", io(1)));
            return (System.nanoTime() - t0) / 1_000_000 >= 19; }, true);
        Check.eq("base: same exception instance every attempt", () -> {
            java.io.IOException shared = new java.io.IOException("shared");
            try { new Retryer(3, 0).call(() -> { throw shared; }); return "none"; }
            catch (Retryer.RetryException e) { return e.attempts() + " " + (e.getCause() == shared) + " " + e.getSuppressed().length
                    + " " + shared.getSuppressed().length; } }, "3 true 0 0");
        Check.eq("base: interrupt flag set by task stops the loop", () -> {
            int[] calls = {0};
            String t;
            try { new Retryer(100, 0).call(() -> { calls[0]++; Thread.currentThread().interrupt();
                    throw new java.io.InterruptedIOException("x"); }); t = "none"; }
            catch (Retryer.RetryException e) { t = e.getCause().getClass().getSimpleName(); }
            boolean flag = Thread.interrupted();
            return t + " " + calls[0] + " " + flag; }, "InterruptedException 1 true");
        Check.eq("base: bad maxAttempts", () -> thrown(() -> new Retryer(0, 1)), "IllegalArgumentException");
        Check.eq("base: negative delay", () -> thrown(() -> new Retryer(1, -1)), "IllegalArgumentException");
        Check.eq("base: null task", () -> thrown(() -> new Retryer(1, 1).call(null)), "IllegalArgumentException");
        Check.eq("base: null sleeper", () -> thrown(() -> new Retryer(1, 1, null)), "IllegalArgumentException");
    }
}
