package retryer.base;

import java.util.*;
import java.util.concurrent.Callable;

/**
 * Function Retryer, base: call a task up to maxAttempts times with a fixed delay between tries.
 * The delay goes through an injectable Sleeper so tests never really sleep.
 */
public final class Retryer {
    /** Waits between attempts. The real one is Thread::sleep. */
    @FunctionalInterface
    public interface Sleeper { void sleep(long ms) throws InterruptedException; }

    /**
     * Thrown when retrying stops. getCause() is the failure that ended it (or the interrupt);
     * the earlier failures are attached to this exception as suppressed, oldest first. The task's
     * own exceptions are never modified, so a shared or cached exception instance is safe.
     */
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

    private final int maxAttempts;
    private final long delayMs;
    private final Sleeper sleeper;

    public Retryer(int maxAttempts, long delayMs) { this(maxAttempts, delayMs, Thread::sleep); }

    public Retryer(int maxAttempts, long delayMs, Sleeper sleeper) {
        if (maxAttempts < 1) throw new IllegalArgumentException("maxAttempts must be >= 1");
        if (delayMs < 0) throw new IllegalArgumentException("delayMs must be >= 0");
        if (sleeper == null) throw new IllegalArgumentException("sleeper is null");
        this.maxAttempts = maxAttempts;
        this.delayMs = delayMs;
        this.sleeper = sleeper;
    }

    /**
     * Runs task until it returns. Any Exception is retried; an Error (out of memory, assertion) is
     * not, it is a bug, not a transient failure. An InterruptedException from the task or the sleep
     * stops retrying, keeps the interrupt flag set and is rethrown inside RetryException.
     */
    public <T> T call(Callable<T> task) {
        if (task == null) throw new IllegalArgumentException("task is null");
        List<Exception> failures = new ArrayList<>();               // history, oldest first
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                return task.call();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RetryException(attempt, e, failures);
            } catch (Exception e) {
                failures.add(e);
            }
            if (attempt == maxAttempts) break;
            if (Thread.currentThread().isInterrupted())                // a task may turn an interrupt into an IOException
                throw new RetryException(attempt, new InterruptedException("interrupted"), failures);
            try {
                if (delayMs > 0) sleeper.sleep(delayMs);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new RetryException(attempt, ie, failures);
            }
        }
        Exception last = failures.get(failures.size() - 1);
        throw new RetryException(maxAttempts, last, failures);
    }
}
