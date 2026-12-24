package retryer.fu2;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Function Retryer, FU2: an async version that waits on a scheduler instead of blocking a thread,
 * can be cancelled, and a retry budget shared by many calls so a struggling dependency does not
 * get hit by a retry storm.
 */
public final class Retryer {
    @FunctionalInterface
    public interface Sleeper { void sleep(long ms) throws InterruptedException; }

    @FunctionalInterface
    public interface Listener { void onRetry(int failedAttempt, Throwable cause, long delayMs); }

    /** Runs r after delayMs without holding a thread meanwhile. */
    @FunctionalInterface
    public interface Scheduler { void schedule(Runnable r, long delayMs); }                    // [FU2 NEW]

    public static Scheduler scheduler(ScheduledExecutorService ses) {                          // [FU2 NEW]
        return (r, ms) -> ses.schedule(r, ms, TimeUnit.MILLISECONDS);
    }

    public static final class RetryException extends RuntimeException {
        private final int attempts;
        private final boolean budgetExhausted;                                                 // [FU2 NEW]
        public RetryException(int attempts, Throwable last) { this(attempts, last, List.of(), false); }
        public RetryException(int attempts, Throwable last, List<? extends Throwable> earlier) { this(attempts, last, earlier, false); }
        public RetryException(int attempts, Throwable last, List<? extends Throwable> earlier, boolean budgetExhausted) {
            super((budgetExhausted ? "retry budget exhausted" : "gave up") + " after " + attempts
                    + " attempt(s): " + last, last);
            this.attempts = attempts;
            this.budgetExhausted = budgetExhausted;
            Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
            seen.add(last);
            for (Throwable t : earlier) if (seen.add(t)) addSuppressed(t);    // history lives here, task exceptions untouched
        }
        public int attempts() { return attempts; }
        public boolean budgetExhausted() { return budgetExhausted; }
    }

    /**
     * [FU2 NEW] Token bucket shared by every call through the same dependency. Each first attempt
     * adds `ratio` tokens (up to `max`), each retry spends one. Over time retries stay at most
     * ratio x requests (plus the starting tokens), so when everything fails the extra load is about
     * ratio, not (maxAttempts - 1) x. Thread-safe.
     */
    public static final class RetryBudget {
        private final double ratio, max;
        private double tokens;

        public RetryBudget(double ratio, double initialTokens, double max) {
            if (!(ratio >= 0) || !(max >= 0) || !(initialTokens >= 0) || initialTokens > max
                    || Double.isInfinite(ratio) || Double.isInfinite(max))
                throw new IllegalArgumentException("need ratio >= 0, 0 <= initial <= max, finite");
            this.ratio = ratio; this.max = max; this.tokens = initialTokens;
        }
        public synchronized void onRequest() { tokens = Math.min(max, tokens + ratio); }
        public synchronized boolean tryRetry() {
            if (tokens < 1.0 - 1e-9) return false;            // 10 x 0.1 is 0.9999999999999999 in double
            tokens = Math.max(0.0, tokens - 1.0);
            return true;
        }
        /** Gives back a token taken for a retry that then could not be scheduled. */
        public synchronized void refund() { tokens = Math.min(max, tokens + 1.0); }
        public synchronized double tokens() { return tokens; }
    }

    public interface Backoff { long delayMs(int n); }

    public static Backoff fixed(long ms) {
        if (ms < 0) throw new IllegalArgumentException("delay must be >= 0");
        return n -> ms;
    }

    public static Backoff exponential(long baseMs, double multiplier, long capMs) {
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
    private final DoubleSupplier random;
    private final Predicate<Throwable> retryOn;
    private final long maxElapsedMs;
    private final LongSupplier clockMs;
    private final Sleeper sleeper;
    private final Listener listener;
    private final RetryBudget budget;             // [FU2 NEW] null = unlimited
    private final Scheduler scheduler;            // [FU2 NEW] null = callAsync not allowed

    private Retryer(Builder b) {
        maxAttempts = b.maxAttempts; backoff = b.backoff; jitter = b.jitter; random = b.random;
        retryOn = b.retryOn; maxElapsedMs = b.maxElapsedMs; clockMs = b.clockMs; sleeper = b.sleeper;
        listener = b.listener; budget = b.budget; scheduler = b.scheduler;
    }

    public static Builder builder() { return new Builder(); }

    public static final class Builder {
        private int maxAttempts = 3;
        private Backoff backoff = fixed(0);
        private boolean jitter = false;
        private DoubleSupplier random = Math::random;
        private Predicate<Throwable> retryOn = t -> true;
        private long maxElapsedMs = 0;
        private LongSupplier clockMs = () -> System.nanoTime() / 1_000_000;   // monotonic
        private Sleeper sleeper = Thread::sleep;
        private Listener listener = (a, c, d) -> { };
        private RetryBudget budget = null;
        private Scheduler scheduler = null;

        public Builder maxAttempts(int n) { if (n < 1) throw new IllegalArgumentException("maxAttempts must be >= 1"); maxAttempts = n; return this; }
        public Builder backoff(Backoff b) { backoff = nonNull(b); return this; }
        public Builder fullJitter(boolean on) { jitter = on; return this; }
        public Builder random(DoubleSupplier r) { random = nonNull(r); return this; }
        public Builder retryOn(Predicate<Throwable> p) { retryOn = nonNull(p); return this; }
        public Builder maxElapsedMs(long ms) { if (ms < 0) throw new IllegalArgumentException("maxElapsedMs must be >= 0"); maxElapsedMs = ms; return this; }
        public Builder clock(LongSupplier ms) { clockMs = nonNull(ms); return this; }
        public Builder sleeper(Sleeper s) { sleeper = nonNull(s); return this; }
        public Builder listener(Listener l) { listener = nonNull(l); return this; }
        public Builder budget(RetryBudget b) { budget = nonNull(b); return this; }             // [FU2 NEW]
        public Builder scheduler(Scheduler s) { scheduler = nonNull(s); return this; }         // [FU2 NEW]
        public Retryer build() { return new Retryer(this); }

        private static <X> X nonNull(X x) { if (x == null) throw new IllegalArgumentException("null option"); return x; }
    }

    /** Blocking version, as in FU1, plus the shared budget. */
    public <T> T call(Callable<T> task) {
        if (task == null) throw new IllegalArgumentException("task is null");
        long start = clockMs.getAsLong();
        if (budget != null) budget.onRequest();                                               // [FU2 NEW]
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
            if (Thread.currentThread().isInterrupted() && attempt < maxAttempts)
                throw new RetryException(attempt, new InterruptedException("interrupted"), failures);
            long delay = decide(attempt, last, failures, start);                              // [FU2 CHANGED]
            notifyListener(attempt, last, delay);
            try {
                if (delay > 0) sleeper.sleep(delay);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new RetryException(attempt, ie, failures);
            }
        }
    }

    /**
     * [FU2 NEW] Async version. task starts one attempt and returns its future. Waits go through the
     * scheduler, so no thread sleeps. Cancelling the returned future cancels the attempt in flight
     * and stops further attempts. Same rules as call(): maxAttempts, retryOn, deadline, budget.
     */
    public <T> CompletableFuture<T> callAsync(Supplier<? extends CompletionStage<T>> task) {
        if (task == null) throw new IllegalArgumentException("task is null");
        if (scheduler == null) throw new IllegalStateException("callAsync needs a scheduler");
        CompletableFuture<T> out = new CompletableFuture<>();
        AtomicReference<CompletableFuture<T>> inFlight = new AtomicReference<>();
        out.whenComplete((v, e) -> {                       // any completion of out (cancel, orTimeout, ...)
            CompletableFuture<T> f = inFlight.get();       // stops the attempt in flight; no-op if it is done
            if (f != null) f.cancel(true);
        });
        long start = clockMs.getAsLong();
        if (budget != null) budget.onRequest();
        attemptAsync(task, out, inFlight, 1, start, List.of());
        return out;
    }

    private <T> void attemptAsync(Supplier<? extends CompletionStage<T>> task, CompletableFuture<T> out,
                                  AtomicReference<CompletableFuture<T>> inFlight, int attempt, long start,
                                  List<Exception> history) {
        if (out.isDone()) return;                                          // finished while waiting
        CompletableFuture<T> f;
        try {
            CompletionStage<T> s = task.get();
            if (s == null) throw new NullPointerException("task returned null");
            f = s.toCompletableFuture();
        } catch (Throwable t) {                                            // a synchronous throw is a failed attempt
            f = CompletableFuture.failedFuture(t);
        }
        inFlight.set(f);
        if (out.isDone()) { f.cancel(true); return; }                      // finished between check and set
        f.whenComplete((v, err) -> {
            try {
                if (err == null) { out.complete(v); return; }
                if (out.isDone()) return;
                Throwable cause = unwrap(err);
                if (!(cause instanceof Exception ex) || cause instanceof CancellationException) {
                    out.completeExceptionally(cause);                     // Errors and cancels are not retried
                    return;
                }
                List<Exception> failures = new ArrayList<>(history);       // each attempt owns its copy
                failures.add(ex);
                long delay;
                try {
                    delay = decide(attempt, ex, failures, start);
                } catch (RetryException give) {
                    out.completeExceptionally(give);
                    return;
                }
                notifyListener(attempt, ex, delay);
                try {
                    scheduler.schedule(() -> attemptAsync(task, out, inFlight, attempt + 1, start, failures), delay);
                } catch (RuntimeException rejected) {                      // scheduler shut down
                    if (budget != null) budget.refund();
                    out.completeExceptionally(new RetryException(attempt, ex, failures));
                }
            } catch (Throwable bug) {                                      // a throwing listener, retryOn or backoff
                out.completeExceptionally(bug);                            // must never leave out pending forever
            }
        });
    }

    /** A throwing listener ends the call; give back the token decide() just took for the retry. */
    private void notifyListener(int attempt, Throwable cause, long delay) {
        try {
            listener.onRetry(attempt, cause, delay);
        } catch (RuntimeException | Error e) {
            if (budget != null) budget.refund();
            throw e;
        }
    }

    /** Returns the wait before the next attempt, or throws RetryException to give up. */
    private long decide(int attempt, Exception last, List<Exception> failures, long start) {
        if (attempt == maxAttempts || !retryOn.test(last)) throw new RetryException(attempt, last, failures);
        long delay = nextDelay(attempt);
        if (maxElapsedMs > 0 && clockMs.getAsLong() - start + delay > maxElapsedMs)
            throw new RetryException(attempt, last, failures);
        if (budget != null && !budget.tryRetry())                          // last check: spend only if retrying
            throw new RetryException(attempt, last, failures, true);
        return delay;
    }

    long nextDelay(int n) {
        long d = backoff.delayMs(n);
        if (d < 0) throw new IllegalStateException("backoff returned a negative delay");
        if (!jitter || d == 0) return d;
        double r = random.getAsDouble();
        if (!(r >= 0.0 && r < 1.0)) throw new IllegalStateException("random must be in [0, 1)");
        return Math.min(d, (long) (r * ((double) d + 1)));
    }

    private static Throwable unwrap(Throwable t) {
        while ((t instanceof CompletionException || t instanceof ExecutionException) && t.getCause() != null)
            t = t.getCause();
        return t;
    }
}
