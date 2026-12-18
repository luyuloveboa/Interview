package imagejobservice.fu2;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * Follow-ups on top of the Part 2 pool: memory limits, retention, big jobs vs small jobs.
 *
 * 1. Small jobs stuck behind big ones. Two FIFO queues by input size (bytes <= threshold is
 *    "small"). Workers take small jobs first, but if the oldest large job has waited at
 *    least maxLargeWaitMillis it goes next (aging), so large jobs cannot starve.
 *    Per-client lanes from Part 2 are left out here to keep the file short; they plug in
 *    unchanged at enqueue().
 * 2. Memory for queued images. Admission control: a submit that would push the bytes of
 *    queued inputs above maxQueuedBytes is rejected with RejectedExecutionException
 *    (the caller retries later). An image bigger than the whole limit gets
 *    IllegalArgumentException, since a retry can never succeed. Bytes are released when a
 *    job leaves QUEUED; a cancelled entry stays in its deque until a worker skips it.
 * 3. Memory for results. Finished jobs are kept for retentionMillis after they finish, then
 *    dropped (status/result then throw NoSuchElementException). Finished jobs sit in a FIFO
 *    in finish order, so eviction is amortized O(1); it runs on submit and on evictExpired().
 * 4. Pool sizing (discussion): CPU-bound resize work -> about one worker per core; more only
 *    adds context switches and memory for in-flight images. If steps also wait on I/O,
 *    workers ~ cores x (1 + wait/compute).
 *
 * State machine and cancellation are unchanged: transitions only under the job monitor.
 * Lock order: job monitor before queueLock, never the reverse.
 * The clock is injected (milliseconds) so aging and retention are testable.
 *
 * Markers, compared with FU1: [FU2 NEW] = added, [FU2 CHANGED] = FU1 code modified.
 * [FU2 REMOVED] from FU1 to keep the file short: submitOrdered + Lane + advanceLane (plug back in
 * at enqueue), shutdownNow, the POISON stop marker and the stopped flag.
 * Unmarked code is the same as FU1 (State, status, result, awaitResult, outcome, jobDone).
 */
public final class ImageJobService implements AutoCloseable {

    public enum State {
        QUEUED, RUNNING, SUCCEEDED, FAILED, CANCELLED;

        public boolean isTerminal() {
            return this == SUCCEEDED || this == FAILED || this == CANCELLED;
        }
    }

    public enum CancelResult { CANCELLED, CANCEL_REQUESTED, ALREADY_FINISHED }

    public record Image(int width, int height, byte[] pixels) {
        public Image {                                          // [FU2 NEW] size must be known for admission control
            Objects.requireNonNull(pixels, "pixels");
        }

        int bytes() {                                           // [FU2 NEW]
            return pixels.length;
        }
    }

    @FunctionalInterface
    public interface Operation {
        Image apply(Image in);
    }

    public static final class JobFailedException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        JobFailedException(String jobId, Throwable cause) {
            super("job " + jobId + " failed", cause);
        }
    }

    /** [FU2 NEW] Pool size, small/large threshold, aging, memory limit, retention. */
    public record Config(int workers, long smallJobMaxBytes, long maxLargeWaitMillis,
                         long maxQueuedBytes, long retentionMillis) {
        public Config {
            if (workers < 1) throw new IllegalArgumentException("workers must be >= 1");
            if (smallJobMaxBytes < 0 || maxLargeWaitMillis < 0 || maxQueuedBytes < 1 || retentionMillis < 0) {
                throw new IllegalArgumentException("bad config");
            }
        }
    }

    private static final class Job {
        final String id;
        final List<Operation> ops;
        final long bytes;         // [FU2 NEW] input size, counted in queuedBytes while QUEUED
        final boolean large;      // [FU2 NEW] which queue it went to
        final long enqueuedAt;    // [FU2 NEW] for aging
        Image input;              // ([FU2 REMOVED] lane field)
        State state = State.QUEUED;
        boolean cancelRequested;
        Image result;
        Throwable error;
        long finishedAt;          // [FU2 NEW] for retention

        Job(String id, Image input, List<Operation> ops, boolean large, long enqueuedAt) {
            this.id = id;
            this.input = input;
            this.ops = ops;
            this.bytes = input.bytes();
            this.large = large;
            this.enqueuedAt = enqueuedAt;
        }
    }

    private final Config config;                                 // [FU2 NEW]
    private final LongSupplier clock;                            // [FU2 NEW] injected for tests
    private final Map<String, Job> jobs = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<Job> finished = new ConcurrentLinkedQueue<>(); // [FU2 NEW] finish order, for eviction
    private final AtomicLong nextId = new AtomicLong();
    private final AtomicLong queuedBytes = new AtomicLong();     // [FU2 NEW] admission control
    private final List<Thread> workers = new ArrayList<>();

    // [FU2 CHANGED] FU1's one BlockingQueue -> two deques under a lock, so a worker can choose small vs large
    private final ReentrantLock queueLock = new ReentrantLock();
    private final Condition workAvailable = queueLock.newCondition();
    private final ArrayDeque<Job> small = new ArrayDeque<>();   // guarded by queueLock
    private final ArrayDeque<Job> large = new ArrayDeque<>();   // guarded by queueLock
    private boolean stopping;                                    // [FU2 CHANGED] replaces POISON; guarded by queueLock

    private final Object life = new Object();
    private boolean accepting = true;   // guarded by life
    private int unfinished;             // guarded by life

    /** [FU2 CHANGED] takes a Config and a clock instead of workerCount. */
    public ImageJobService(Config config, LongSupplier clockMillis) {
        this.config = config;
        this.clock = clockMillis;
        for (int i = 0; i < config.workers(); i++) {
            Thread t = new Thread(this::workLoop, "image-worker-" + i);
            t.setDaemon(true);
            workers.add(t);
            t.start();
        }
    }

    /** [FU2 CHANGED] evicts expired results, checks the memory limit, picks the small or large queue. */
    public String submit(Image image, List<Operation> ops) {
        Objects.requireNonNull(image, "image");
        List<Operation> steps = List.copyOf(ops);
        evictExpired();                                                  // [FU2 NEW]
        synchronized (life) {
            if (!accepting) throw new RejectedExecutionException("service is shut down");
            if (image.bytes() > config.maxQueuedBytes()) {               // [FU2 NEW] can never fit
                throw new IllegalArgumentException("image of " + image.bytes()
                        + " bytes can never fit under maxQueuedBytes=" + config.maxQueuedBytes());
            }
            boolean isLarge = image.bytes() > config.smallJobMaxBytes(); // [FU2 NEW]
            Job job = new Job("job-" + nextId.incrementAndGet(), image, steps, isLarge, clock.getAsLong());
            queueLock.lock();
            try {
                if (job.bytes > config.maxQueuedBytes() - queuedBytes.get()) { // [FU2 NEW] full; written this way so it cannot overflow
                    throw new RejectedExecutionException("queue is full: " + queuedBytes.get() + " bytes waiting");
                }
                queuedBytes.addAndGet(job.bytes);                         // [FU2 NEW]
                jobs.put(job.id, job);
                unfinished++;
                (isLarge ? large : small).addLast(job);                   // [FU2 CHANGED] was queue.add(job)
                workAvailable.signal();                                   // [FU2 NEW] wake one waiting worker
            } finally {
                queueLock.unlock();
            }
            return job.id;
        }
    }

    public State status(String jobId) {
        Job job = find(jobId);
        synchronized (job) {
            return job.state;
        }
    }

    public Image result(String jobId) {
        Job job = find(jobId);
        synchronized (job) {
            return outcome(job);
        }
    }

    public Image awaitResult(String jobId, long timeout, TimeUnit unit)
            throws InterruptedException, TimeoutException {
        Job job = find(jobId);
        long deadline = System.nanoTime() + unit.toNanos(timeout);
        synchronized (job) {
            while (!job.state.isTerminal()) {
                long left = deadline - System.nanoTime();
                if (left <= 0) throw new TimeoutException("job " + jobId + " is " + job.state);
                TimeUnit.NANOSECONDS.timedWait(job, left);
            }
            return outcome(job);
        }
    }

    public CancelResult cancel(String jobId) {
        Job job = find(jobId);
        synchronized (job) {
            switch (job.state) {
                case QUEUED -> {
                    job.input = null;
                    queuedBytes.addAndGet(-job.bytes);                    // [FU2 NEW] free its queued bytes now
                    finish(job, State.CANCELLED, null, null);
                }
                case RUNNING -> {
                    job.cancelRequested = true;
                    return CancelResult.CANCEL_REQUESTED;
                }
                default -> {
                    return CancelResult.ALREADY_FINISHED;
                }
            }
        }
        jobDone(); // the cancelled entry stays in its deque; the worker that reaches it skips it
        return CancelResult.CANCELLED;
    }

    /** [FU2 NEW] Drops finished jobs older than the retention period. */
    public void evictExpired() {
        long now = clock.getAsLong();
        while (true) {
            Job head = finished.peek();
            if (head == null || now - head.finishedAt < config.retentionMillis()) return;
            if (finished.remove(head)) jobs.remove(head.id);
        }
    }

    /** [FU2 NEW] Bytes of input images waiting in the queues (for tests and metrics). */
    public long queuedBytes() {
        return queuedBytes.get();
    }

    /** [FU2 CHANGED] stops workers with the stopping flag + signalAll instead of POISON jobs. */
    public void shutdown() throws InterruptedException {
        synchronized (life) {
            accepting = false;
            while (unfinished > 0) life.wait();
        }
        queueLock.lock();
        try {
            stopping = true;
            workAvailable.signalAll();
        } finally {
            queueLock.unlock();
        }
        for (Thread t : workers) t.join();
    }

    @Override
    public void close() {
        try {
            shutdown();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void workLoop() {
        while (true) {
            Job job;
            try {
                job = take();                                    // [FU2 CHANGED] was queue.take()
            } catch (InterruptedException e) {
                return;
            }
            if (job == null) return;                             // [FU2 CHANGED] null = stopping (was POISON)
            run(job);                                            // ([FU2 REMOVED] advanceLane)
        }
    }

    /** [FU2 NEW] Blocking take over the two deques; null once stopping and both are empty. */
    private Job take() throws InterruptedException {
        queueLock.lock();
        try {
            while (true) {
                Job j = pick();
                if (j != null) return j;
                if (stopping) return null;
                workAvailable.await();
            }
        } finally {
            queueLock.unlock();
        }
    }

    /** [FU2 NEW] Small first, unless the oldest large job has waited long enough (aging). Caller holds queueLock. */
    private Job pick() {
        Job oldestLarge = large.peekFirst();
        if (oldestLarge != null
                && (small.isEmpty() || clock.getAsLong() - oldestLarge.enqueuedAt >= config.maxLargeWaitMillis())) {
            return large.pollFirst();
        }
        return small.pollFirst();
    }

    private void run(Job job) {
        Image current;
        synchronized (job) {
            if (job.state != State.QUEUED) return; // cancelled while queued
            job.state = State.RUNNING;
            current = job.input;
            job.input = null;
            queuedBytes.addAndGet(-job.bytes);                   // [FU2 NEW] no longer queued
        }
        try {
            for (Operation op : job.ops) {
                synchronized (job) {
                    if (job.cancelRequested) {
                        finish(job, State.CANCELLED, null, null);
                        break;
                    }
                }
                current = Objects.requireNonNull(op.apply(current), "operation returned null");
            }
            synchronized (job) {
                if (!job.state.isTerminal()) {
                    if (job.cancelRequested) finish(job, State.CANCELLED, null, null);
                    else finish(job, State.SUCCEEDED, current, null);
                }
            }
        } catch (RuntimeException | Error e) {
            // An Error (say OutOfMemoryError on a huge image) fails this job only; the worker
            // keeps running and the bookkeeping below still happens, so nothing hangs.
            synchronized (job) {
                if (job.cancelRequested) finish(job, State.CANCELLED, null, null);
                else finish(job, State.FAILED, null, e);
            }
        }
        jobDone();
    }

    private void jobDone() {
        synchronized (life) {
            if (--unfinished == 0) life.notifyAll();
        }
    }

    /** Caller holds the job's monitor. [FU2 CHANGED] also records finishedAt and appends to finished; no longer static. */
    private void finish(Job job, State terminal, Image result, Throwable error) {
        job.state = terminal;
        job.result = result;
        job.error = error;
        synchronized (finished) { // [FU2 NEW] keep the FIFO in finish-time order across workers
            job.finishedAt = clock.getAsLong();
            finished.add(job);
        }
        job.notifyAll();
    }

    private static Image outcome(Job job) {
        return switch (job.state) {
            case SUCCEEDED -> job.result;
            case FAILED -> throw new JobFailedException(job.id, job.error);
            case CANCELLED -> throw new CancellationException("job " + job.id + " was cancelled");
            default -> throw new IllegalStateException("job " + job.id + " is " + job.state);
        };
    }

    private Job find(String jobId) {
        Job job = jobs.get(jobId);
        if (job == null) throw new NoSuchElementException("unknown or expired job: " + jobId); // [FU2 CHANGED] may be evicted
        return job;
    }
}
