# Image Processor Job Service

**Company tags:** `Anthropic`

Source: Anthropic (Software Engineering Fundamentals), reported Dec 3, 2026

In-process service: `submit(image, ops)` returns a job id at once; `status`, `result`, `cancel`. All four must be safe from many client threads.

| Version | Requirement                                                                                                          |
|---------|----------------------------------------------------------------------------------------------------------------------|
| base    | One background worker, FIFO queue, explicit state machine, cancel queued vs running                                  |
| FU1     | Pool of N workers: no job runs twice or is lost, cooperative cancel, per-client ordering when needed, clean shutdown |
| FU2     | Follow-ups: large images delaying small ones, memory limits for queued images and results, pool sizing               |

## base

States QUEUED, RUNNING, SUCCEEDED, FAILED, CANCELLED. Every transition happens under the job's monitor, which settles both races: cancel vs dequeue (the worker's QUEUED-\>RUNNING check fails if cancel came first; cancelled jobs are skipped when reached) and cancel vs completion (the worker decides SUCCEEDED or CANCELLED under the lock, so CANCEL_REQUESTED always ends CANCELLED). Cancel of a running job is cooperative, checked between operations. `result` is non-blocking (throws if not done); `awaitResult` blocks with a timeout.

## FU1

The same job lock plus a shared BlockingQueue: each job goes to one worker. Start order stays FIFO; completion order is lost. `submitOrdered(clientId, ...)` restores per-client order with a lane: only the lane head is in the shared queue, and the next live job is queued when the head finishes. Shutdown counts unfinished jobs and stops workers only at zero, so no lane job is stranded; `shutdownNow` cancels queued jobs and requests cancel of running ones.

## FU2

Two FIFO queues by input size; workers take small first unless the oldest large job has waited `maxLargeWaitMillis` (aging, no starvation). Admission control rejects a submit that would push queued input bytes over a limit (an image bigger than the whole limit gets IllegalArgumentException, since retrying can never help). Finished jobs older than `retentionMillis` are evicted lazily, on `submit` or `evictExpired()`, from a FIFO in finish order; a production version would also run a timer and cap retained result bytes, evicting the oldest first, because time alone does not bound memory. An Error thrown by an operation fails that job and the worker carries on. The clock is injected for tests. Lanes from FU1 plug in at enqueue and are left out here to keep the file short.

## Code

Each version is complete on its own: `src/imagejobservice/{base,fu1,fu2}/ImageJobService.java`, tests in `test/imagejobservice/`.
