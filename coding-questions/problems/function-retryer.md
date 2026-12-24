# Function Retryer

**Company tags:** `Harvey`

Source: Harvey software engineer interview, "write a robust retryer that takes a function and supports fixed-interval or exponential retries, with configurable max attempts and clean API design" ([PracHub Harvey guide](https://prachub.com/interview-guide/harvey-software-engineer-interview-guide-2026), question bank snapshot Dec 19, 2026). The follow-ups below are the usual ones for this prompt; confirm them with the interviewer.

```java
Retryer r = new Retryer(3, 100);              // base: 3 attempts, 100 ms apart
String body = r.call(() -> http.get(url));    // returns the first success, or throws RetryException

Retryer r = Retryer.builder()                 // FU1
        .maxAttempts(5)
        .backoff(Retryer.exponential(100, 2, 2_000)).fullJitter(true)
        .retryOn(e -> e instanceof IOException)
        .maxElapsedMs(5_000)
        .build();

CompletableFuture<String> f = r.callAsync(() -> client.getAsync(url));   // FU2, with a shared RetryBudget
```

| Version | Requirement |
|---------|-------------|
| base | `call(Callable)` with max attempts and a fixed delay; give up with the last failure as the cause |
| FU1 | Exponential backoff with a cap and full jitter; retry only some failures; an overall deadline; a listener for logging. Builder API |
| FU2 | Async version that does not block a thread while waiting and can be cancelled; a retry budget shared by all calls to one dependency, so an outage can't turn into a retry storm |

## base

A loop of at most `maxAttempts` tries. Each failure is kept in a list; the final `RetryException` has the last failure as its cause and the earlier ones as its own suppressed exceptions, so it shows the whole history. The task's exceptions are never modified: a cached or shared exception instance (thrown on every attempt) would otherwise hit "self-suppression not permitted" or grow its suppressed list across unrelated calls. There is no wait after the last attempt. The wait goes through an injected `Sleeper`, so tests run instantly and check the exact delays.

Which failures retry: any `Exception`. An `Error` (out of memory, assertion) is a bug, not a transient failure, so it is thrown straight away. `InterruptedException` (from the task or the sleep) means someone wants this thread to stop: stop retrying, set the interrupt flag again, and throw it as the cause of `RetryException`. The loop also stops if the task left the interrupt flag set (for example by turning it into an `InterruptedIOException`). Swallowing interrupts is the classic retry-loop bug.

O(maxAttempts) calls, O(1) extra memory besides the suppressed chain.

## FU1

- **Backoff** is a strategy: `fixed(ms)` or `exponential(base, multiplier, cap)` = `base x multiplier^(n-1)`, capped. It is computed in `double` and clamped, so attempt 1000 gives the cap instead of overflowing to a negative number.
- **Full jitter**: wait a uniform random time in `[0, backoff]`. When a dependency fails, all its clients fail together; without jitter they all retry at the same instants and knock it over again. The random source is injected for tests.
- **retryOn(predicate)**: a 400 Bad Request or a validation error will fail the same way every time, so only retry what can succeed later (timeouts, 503, connection reset).
- **maxElapsedMs** with an injected clock: before a wait, if `elapsed + wait > deadline`, give up now instead of sleeping and then failing anyway. Elapsed includes time spent inside the task. A wait that lands exactly on the deadline is allowed. The default clock is `System.nanoTime()` (monotonic), not the wall clock, which can jump with NTP. The deadline does not cut a single hanging attempt short; give each attempt its own timeout (in async, `orTimeout`).
- Jitter is computed in `double` too, so a `Long.MAX_VALUE` cap can't overflow to a negative wait.
- **Listener** `onRetry(attempt, cause, delay)` for logs and metrics; not called when giving up.
- The builder keeps the API stable as options grow. The `Retryer` is immutable, so one instance can be shared by many threads.

## FU2

**Async.** `callAsync(() -> future)` starts one attempt per call to the supplier. On failure it schedules the next attempt on a `Scheduler` (a `ScheduledExecutorService` in production), so no thread is parked during backoff; a server with 10,000 calls in retry would otherwise need 10,000 sleeping threads. The same `decide()` method is used by sync and async, so the rules can't drift apart. A supplier that throws, or returns null, counts as a failed attempt. If the scheduler rejects the task (shut down), the call fails instead of hanging and the budget token is given back. A listener, `retryOn` or backoff that throws completes the future with that exception: an async future that never completes is the worst failure. The callbacks run on whatever thread finished the attempt (often the client's I/O thread), so they must be fast and non-blocking. A cancelled call's already-scheduled wakeup stays queued until its delay ends and then does nothing.

**Cancellation.** Any completion of the returned future (`cancel`, `orTimeout`, `completeExceptionally` by the caller) cancels the attempt in flight and stops the chain: each scheduled attempt first checks whether the result future is already done. The in-flight attempt is kept in an `AtomicReference` and re-checked after it is set, so a cancel racing with a new attempt can't leak it.

**Retry budget.** Per-call `maxAttempts = 4` means an outage turns 1,000 requests/s into 4,000/s, just when the dependency is weakest. A `RetryBudget` is a token bucket shared by all calls to one dependency: every first attempt adds `ratio` tokens (for example 0.1, capped at `max`), every retry spends one. Over time retries are at most `ratio x requests` plus the starting tokens, so total load during an outage is about 1.1x, while a single unlucky request on a healthy service still gets its retries. The budget is checked last in `decide()`, so a token is spent only when a retry really happens (not for a non-retryable error or the last attempt). When the budget is empty the call fails with `RetryException.budgetExhausted() == true`, so callers can tell "dependency is down" from "this request kept failing". Methods are `synchronized`: the critical section is a few arithmetic operations. Tokens are doubles, so the check allows a tiny tolerance (ten times 0.1 is 0.9999999999999999); a throwing listener also gives its token back.

Not stated in the prompt (choices made here): the retryer never retries an `Error` or a cancellation; earlier failures are kept as suppressed exceptions; `maxElapsedMs = 0` means no deadline; jitter applies to every wait, including fixed delays. Idempotency is the caller's job: only wrap calls that are safe to repeat (or send an idempotency key).

## Code

`src/retryer/{base,fu1,fu2}/Retryer.java`. Tests in `test/retryer/`: exact delays through a fake sleeper, cap and overflow, jitter bounds, non-retryable errors, deadline with time spent inside the task, interrupts, Errors, listener calls, thread safety of one shared retryer, budget math and concurrency, an outage of 1,000 requests staying under 1.1x calls, async with a step-by-step scheduler (success, give up, deadline, budget, cancel while waiting, cancel in flight, rejected scheduler), and 300 concurrent async calls on a real executor.
