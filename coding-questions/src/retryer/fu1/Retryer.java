package retryer.fu1;

import java.util.*;
import java.util.concurrent.Callable;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/**
 * Function Retryer, FU1: exponential backoff with a cap and full jitter, retry only on some
 * failures, an overall deadline, and a listener. Built with a builder so new options don't
 * break callers.
 */
public final class Retryer {
    @FunctionalInterface
    public interface Sleeper { void sleep(long ms) throws InterruptedException; }

    /** Called before each wait: the attempt that just failed, its failure, the wait chosen. */
    @FunctionalInterface
    public interface Listener { void onRetry(int failedAttempt, Throwable cause, long delayMs); }   // [FU1 NEW]

    /** cause = what ended retrying; earlier failures suppressed, oldest first; task exceptions never modified. */
    public static final class RetryException extends RuntimeException {
        private final int attempts;
        public RetryException(int attempts, Throwable last) { this(attempts, last, List.of()); }
        public RetryException(int attempts, Throwable last, List<? extends Throwable> earlier) {
            super("gave up after " + attempts + " attempt(s): " + last, last);
            this.attempts = attempts;
            Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
            seen.add(last);
            for (Throwable t : earlier) if (seen.add(t)) addSuppressed(t);
        }
        public int attempts() { return attempts; }
    }

    /** Wait before retry number n (n = 1 for the wait after the first failure), before jitter. */
    public interface Backoff { long delayMs(int n); }                                          // [FU1 NEW]

    public static Backoff fixed(long ms) {                                                     // [FU1 NEW]
        if (ms < 0) throw new IllegalArgumentException("delay must be >= 0");
        return n -> ms;
    }

    /** base * multiplier^(n-1), capped. Computed in double and clamped, so it never overflows. */
    public static Backoff exponential(long baseMs, double multiplier, long capMs) {           // [FU1 NEW]
        if (baseMs < 0 || capMs < baseMs || !(multiplier >= 1.0) || Double.isInfinite(multiplier))
            throw new IllegalArgumentException("need 0 <= base <= cap and finite multiplier >= 1");
        return n -> {
            double d = baseMs * Math.pow(multiplier, n - 1);
            return d >= capMs ? capMs : (long) d;
        };
    }

    private final int maxAttempts;
    private final Backoff backoff;
    private final boolean jitter;
    private final DoubleSupplier random;          // [0, 1)
    private final Predicate<Throwable> retryOn;
    private final long maxElapsedMs;              // <= 0 means no deadline
    private final LongSupplier clockMs;
    private final Sleeper sleeper;
    private final Listener listener;

    private Retryer(Builder b) {
        maxAttempts = b.maxAttempts; backoff = b.backoff; jitter = b.jitter; random = b.random;
        retryOn = b.retryOn; maxElapsedMs = b.maxElapsedMs; clockMs = b.clockMs; sleeper = b.sleeper;
        listener = b.listener;
    }

    public static Builder builder() { return new Builder(); }

    public static final class Builder {
        private int maxAttempts = 3;
        private Backoff backoff = fixed(0);
        private boolean jitter = false;
        private DoubleSupplier random = Math::random;
        private Predicate<Throwable> retryOn = t -> true;
        private long maxElapsedMs = 0;
        private LongSupplier clockMs = () -> System.nanoTime() / 1_000_000;   // monotonic: NTP jumps must not move the deadline
        private Sleeper sleeper = Thread::sleep;
        private Listener listener = (a, c, d) -> { };

        public Builder maxAttempts(int n) { if (n < 1) throw new IllegalArgumentException("maxAttempts must be >= 1"); maxAttempts = n; return this; }
        public Builder backoff(Backoff b) { backoff = nonNull(b); return this; }
        /** Full jitter: wait a uniform random time in [0, backoff]. Spreads out clients that failed together. */
        public Builder fullJitter(boolean on) { jitter = on; return this; }
        public Builder random(DoubleSupplier r) { random = nonNull(r); return this; }
        public Builder retryOn(Predicate<Throwable> p) { retryOn = nonNull(p); return this; }
        /** Give up rather than start a wait that would end after this much time since the first try. */
        public Builder maxElapsedMs(long ms) { if (ms < 0) throw new IllegalArgumentException("maxElapsedMs must be >= 0"); maxElapsedMs = ms; return this; }
        public Builder clock(LongSupplier ms) { clockMs = nonNull(ms); return this; }
        public Builder sleeper(Sleeper s) { sleeper = nonNull(s); return this; }
        public Builder listener(Listener l) { listener = nonNull(l); return this; }
        public Retryer build() { return new Retryer(this); }

        private static <X> X nonNull(X x) { if (x == null) throw new IllegalArgumentException("null option"); return x; }
    }

    public <T> T call(Callable<T> task) {
        if (task == null) throw new IllegalArgumentException("task is null");
        long start = clockMs.getAsLong();                                                     // [FU1 NEW]
        List<Exception> failures = new ArrayList<>();
        for (int attempt = 1; ; attempt++) {
            Exception last;
            try {
                return task.call();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RetryException(attempt, e, failures);
            } catch (Exception e) {
                failures.add(e);
                last = e;
            }
            if (attempt == maxAttempts || !retryOn.test(last)) throw new RetryException(attempt, last, failures);   // [FU1 CHANGED]
            if (Thread.currentThread().isInterrupted())
                throw new RetryException(attempt, new InterruptedException("interrupted"), failures);
            long delay = nextDelay(attempt);                                                  // [FU1 NEW]
            if (maxElapsedMs > 0 && clockMs.getAsLong() - start + delay > maxElapsedMs)       // [FU1 NEW]
                throw new RetryException(attempt, last, failures);
            listener.onRetry(attempt, last, delay);
            try {
                if (delay > 0) sleeper.sleep(delay);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new RetryException(attempt, ie, failures);
            }
        }
    }

    long nextDelay(int n) {                                                                   // [FU1 NEW]
        long d = backoff.delayMs(n);
        if (d < 0) throw new IllegalStateException("backoff returned a negative delay");
        if (!jitter || d == 0) return d;
        double r = random.getAsDouble();
        if (!(r >= 0.0 && r < 1.0)) throw new IllegalStateException("random must be in [0, 1)");
        return Math.min(d, (long) (r * ((double) d + 1)));                                    // uniform in [0, d], no overflow at Long.MAX_VALUE
    }
}
