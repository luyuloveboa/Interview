package retryer;

import java.util.*;
import java.util.concurrent.Callable;

/** Runs the base and follow-up tests of Function Retryer. */
public class RetryerSuite {
    public static void main(String[] args) { run(); }

    public static void run() {
        retryer.base.RetryerTest.run();
        retryer.fu1.RetryerTest.run();
        retryer.fu2.RetryerTest.run();
    }

    public static String thrown(Runnable r) {
        try { r.run(); return "no exception"; } catch (RuntimeException e) { return e.getClass().getSimpleName(); }
    }

    /** A task that throws the given exceptions in order, then returns value. Counts calls. */
    public static final class Flaky implements Callable<String> {
        public final Deque<Exception> failures;
        public final String value;
        public int calls = 0;
        public Flaky(String value, Exception... fails) { this.value = value; this.failures = new ArrayDeque<>(List.of(fails)); }
        @Override public String call() throws Exception {
            calls++;
            if (!failures.isEmpty()) throw failures.poll();
            return value;
        }
    }

    public static Exception[] io(int n) {
        Exception[] a = new Exception[n];
        for (int i = 0; i < n; i++) a[i] = new java.io.IOException("io" + (i + 1));
        return a;
    }
}
