package imagejobservice.base;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

/**
 * In-process image job service, Part 1: one worker, FIFO queue (Anthropic, reported Dec 2026).
 *
 * API: submit -> job id; status; result (non-blocking) and awaitResult (blocking); cancel.
 *
 * State machine (terminal states have no way out):
 *   QUEUED  -> RUNNING    worker takes the job
 *   QUEUED  -> CANCELLED  cancel before the worker takes it
 *   RUNNING -> SUCCEEDED  all operations done, no cancel requested
 *   RUNNING -> FAILED     an operation threw, no cancel requested
 *   RUNNING -> CANCELLED  cancel was requested; the worker stops at the next operation
 *                         boundary (cooperative: we never interrupt an operation)
 *
 * Single source of truth: each Job's fields are changed only while holding that job's
 * monitor, so every transition is atomic. That settles the two races:
 * - cancel vs dequeue: the worker moves QUEUED->RUNNING under the lock; if cancel got
 *   there first the job is CANCELLED and the worker skips it. Cancelled jobs stay in the
 *   queue until reached (O(1) cancel); their input is released right away.
 * - cancel vs completion: the worker decides SUCCEEDED/CANCELLED under the lock after the
 *   last operation. A cancel that returned CANCEL_REQUESTED therefore always ends CANCELLED.
 *
 * result() on a job that is not finished throws IllegalStateException; on FAILED it throws
 * JobFailedException; on CANCELLED it throws CancellationException.
 */
public final class ImageJobService implements AutoCloseable {

    public enum State {
        QUEUED, RUNNING, SUCCEEDED, FAILED, CANCELLED;

        public boolean isTerminal() {
            return this == SUCCEEDED || this == FAILED || this == CANCELLED;
        }
    }

    public enum CancelResult { CANCELLED, CANCEL_REQUESTED, ALREADY_FINISHED }

    /** Image payload. The service never mutates it; operations return new images. */
    public record Image(int width, int height, byte[] pixels) {}

    /** One processing step, e.g. resize or rotate. Throws a RuntimeException on failure. */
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

    private static final class Job {
        final String id;
        final List<Operation> ops;
        Image input;              // released once the job leaves QUEUED
        State state = State.QUEUED;
        boolean cancelRequested;
        Image result;
        Throwable error;

        Job(String id, Image input, List<Operation> ops) {
            this.id = id;
            this.input = input;
            this.ops = ops;
        }
    }

    private static final Job POISON = new Job("poison", null, List.of());

    private final Map<String, Job> jobs = new ConcurrentHashMap<>();
    private final BlockingQueue<Job> queue = new LinkedBlockingQueue<>();
    private final AtomicLong nextId = new AtomicLong();
    private final Object submitLock = new Object();
    private boolean accepting = true;          // guarded by submitLock
    private final Thread worker;

    public ImageJobService() {
        worker = new Thread(this::workLoop, "image-worker");
        worker.setDaemon(true);
        worker.start();
    }

    public String submit(Image image, List<Operation> ops) {
        Objects.requireNonNull(image, "image");
        List<Operation> steps = List.copyOf(ops);
        synchronized (submitLock) { // so no job can be queued behind the shutdown marker
            if (!accepting) throw new RejectedExecutionException("service is shut down");
            Job job = new Job("job-" + nextId.incrementAndGet(), image, steps);
            jobs.put(job.id, job);
            queue.add(job);
            return job.id;
        }
    }

    public State status(String jobId) {
        Job job = find(jobId);
        synchronized (job) {
            return job.state;
        }
    }

    /** Non-blocking. */
    public Image result(String jobId) {
        Job job = find(jobId);
        synchronized (job) {
            return outcome(job);
        }
    }

    /** Blocks until the job is terminal or the timeout passes. */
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
                    job.state = State.CANCELLED;
                    job.input = null;
                    job.notifyAll();
                    return CancelResult.CANCELLED;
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
    }

    /** Graceful: stop accepting, finish everything already queued, stop the worker. */
    public void shutdown() throws InterruptedException {
        synchronized (submitLock) {
            if (accepting) {
                accepting = false;
                queue.add(POISON);
            }
        }
        worker.join();
    }

    /** Same as shutdown(); if interrupted while waiting, restores the interrupt flag. */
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
                job = queue.take();
            } catch (InterruptedException e) {
                return;
            }
            if (job == POISON) return;
            run(job);
        }
    }

    private void run(Job job) {
        Image current;
        synchronized (job) {
            if (job.state != State.QUEUED) return; // cancelled while queued
            job.state = State.RUNNING;
            current = job.input;
            job.input = null;
        }
        try {
            for (Operation op : job.ops) {
                synchronized (job) {
                    if (job.cancelRequested) {
                        finish(job, State.CANCELLED, null, null);
                        return;
                    }
                }
                current = Objects.requireNonNull(op.apply(current), "operation returned null");
            }
        } catch (RuntimeException | Error e) {
            // An Error (say OutOfMemoryError on a huge image) fails this job only; the worker
            // keeps running and the bookkeeping below still happens, so nothing hangs.
            synchronized (job) {
                if (job.cancelRequested) finish(job, State.CANCELLED, null, null);
                else finish(job, State.FAILED, null, e);
            }
            return;
        }
        synchronized (job) {
            if (job.cancelRequested) finish(job, State.CANCELLED, null, null);
            else finish(job, State.SUCCEEDED, current, null);
        }
    }

    /** Caller holds the job's monitor. */
    private static void finish(Job job, State terminal, Image result, Throwable error) {
        job.state = terminal;
        job.result = result;
        job.error = error;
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
        if (job == null) throw new NoSuchElementException("unknown job: " + jobId);
        return job;
    }
}
