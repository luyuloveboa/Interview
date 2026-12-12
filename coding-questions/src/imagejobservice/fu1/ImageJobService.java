package imagejobservice.fu1;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Part 2: a pool of N workers.
 *
 * What stays the same: the per-job state machine and the rule that every transition
 * happens under the job's monitor. A BlockingQueue hands each element to exactly one
 * taker, and the QUEUED->RUNNING check under the lock makes "no job runs twice" hold
 * even if a job were somehow offered twice. Nothing is lost: a job leaves the queue only
 * into a worker, which always drives it to a terminal state.
 *
 * Ordering with N workers:
 * - Kept: jobs START in submission order (FIFO queue).
 * - Lost: completion order, and "job 2 sees the effects of job 1".
 * - Restored when needed: submitOrdered(clientId, ...) puts jobs on a per-client lane.
 *   Only the lane's head is in the shared queue; when it reaches a terminal state the next
 *   job of that lane is queued. So one client's ordered jobs run one at a time in
 *   submission order, while different clients still run in parallel.
 *
 * Cancellation: unchanged and cooperative (checked between operations). A queued lane job
 * that is cancelled is simply skipped when the lane advances.
 *
 * Shutdown:
 * - shutdown(): stop accepting, let every accepted job (including lane jobs not yet
 *   queued) finish, then stop the workers.
 * - shutdownNow(): stop accepting, cancel every queued job, request cancel of running
 *   ones, wait for workers to reach a step boundary, stop. Returns the ids cancelled while queued.
 * We count unfinished jobs; workers are stopped only when the count is zero, so no lane
 * job can be queued behind the stop markers.
 *
 * Lock order: lanes monitor before a job monitor, never the reverse.
 */
public final class ImageJobService implements AutoCloseable {

    public enum State {
        QUEUED, RUNNING, SUCCEEDED, FAILED, CANCELLED;

        public boolean isTerminal() {
            return this == SUCCEEDED || this == FAILED || this == CANCELLED;
        }
    }

    public enum CancelResult { CANCELLED, CANCEL_REQUESTED, ALREADY_FINISHED }

    public record Image(int width, int height, byte[] pixels) {}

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
        final String lane;        // null for unordered jobs
        Image input;
        State state = State.QUEUED;
        boolean cancelRequested;
        Image result;
        Throwable error;

        Job(String id, Image input, List<Operation> ops, String lane) {
            this.id = id;
            this.input = input;
            this.ops = ops;
            this.lane = lane;
        }
    }

    private static final class Lane {
        final ArrayDeque<Job> waiting = new ArrayDeque<>(); // not yet in the shared queue
    }

    private static final Job POISON = new Job("poison", null, List.of(), null);

    private final Map<String, Job> jobs = new ConcurrentHashMap<>();
    private final BlockingQueue<Job> queue = new LinkedBlockingQueue<>();
    private final Map<String, Lane> lanes = new HashMap<>();   // guarded by itself; a lane exists while it has an active head
    private final AtomicLong nextId = new AtomicLong();
    private final List<Thread> workers = new ArrayList<>();

    private final Object life = new Object();
    private boolean accepting = true;   // guarded by life
    private int unfinished;             // guarded by life
    private boolean stopped;            // guarded by life

    public ImageJobService(int workerCount) {
        if (workerCount < 1) throw new IllegalArgumentException("workerCount must be >= 1");
        for (int i = 0; i < workerCount; i++) {
            Thread t = new Thread(this::workLoop, "image-worker-" + i);
            t.setDaemon(true);
            workers.add(t);
            t.start();
        }
    }

    public String submit(Image image, List<Operation> ops) {
        Job job = admit(image, ops, null);
        queue.add(job);
        return job.id;
    }

    /** Jobs submitted with the same clientId run one at a time, in submission order. */
    public String submitOrdered(String clientId, Image image, List<Operation> ops) {
        Objects.requireNonNull(clientId, "clientId");
        Job job = admit(image, ops, clientId);
        synchronized (lanes) {
            Lane lane = lanes.get(clientId);
            if (lane == null) {
                lanes.put(clientId, new Lane());
                queue.add(job);                // becomes the active head
            } else {
                lane.waiting.addLast(job);
            }
        }
        return job.id;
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
        boolean cancelledWhileQueued;
        synchronized (job) {
            switch (job.state) {
                case QUEUED -> {
                    finish(job, State.CANCELLED, null, null);
                    job.input = null;
                    cancelledWhileQueued = true;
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
        if (cancelledWhileQueued) jobDone();
        // A cancelled lane head is still in the shared queue; the worker that reaches it
        // skips it and advances the lane. Cancelled waiting jobs are skipped on advance.
        return CancelResult.CANCELLED;
    }

    public void shutdown() throws InterruptedException {
        synchronized (life) {
            accepting = false;
            while (unfinished > 0) life.wait();
        }
        stopWorkers();
    }

    public List<String> shutdownNow() throws InterruptedException {
        synchronized (life) {
            accepting = false;
        }
        List<String> cancelled = new ArrayList<>();
        // Pass 1: request cancel of running jobs first, so they stop at their next step
        // boundary no matter where they sit in the map's iteration order.
        for (Job job : jobs.values()) {
            boolean running;
            synchronized (job) {
                running = job.state == State.RUNNING;
            }
            if (running) cancel(job.id);
        }
        // Pass 2: queued -> CANCELLED now; a job that started meanwhile gets a cancel request.
        for (Job job : jobs.values()) {
            if (cancel(job.id) == CancelResult.CANCELLED) cancelled.add(job.id);
        }
        synchronized (life) {
            while (unfinished > 0) life.wait();
        }
        stopWorkers();
        return cancelled;
    }

    @Override
    public void close() {
        try {
            shutdown();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private Job admit(Image image, List<Operation> ops, String lane) {
        Objects.requireNonNull(image, "image");
        List<Operation> steps = List.copyOf(ops);
        synchronized (life) {
            if (!accepting) throw new RejectedExecutionException("service is shut down");
            unfinished++;
            Job job = new Job("job-" + nextId.incrementAndGet(), image, steps, lane);
            jobs.put(job.id, job);
            return job;
        }
    }

    private void stopWorkers() throws InterruptedException {
        synchronized (life) {
            if (!stopped) {
                stopped = true;
                for (int i = 0; i < workers.size(); i++) queue.add(POISON);
            }
        }
        for (Thread t : workers) t.join();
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
            if (job.lane != null) advanceLane(job.lane);
        }
    }

    private void run(Job job) {
        Image current;
        synchronized (job) {
            if (job.state != State.QUEUED) return; // cancelled while queued (already counted done)
            job.state = State.RUNNING;
            current = job.input;
            job.input = null;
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

    /** The lane's active head reached a terminal state: queue the next live job, or retire the lane. */
    private void advanceLane(String laneId) {
        synchronized (lanes) {
            Lane lane = lanes.get(laneId);
            if (lane == null) return;
            Job next;
            while ((next = lane.waiting.pollFirst()) != null) {
                boolean live;
                synchronized (next) {
                    live = next.state == State.QUEUED;
                }
                if (live) {
                    queue.add(next);
                    return;
                }
            }
            lanes.remove(laneId);
        }
    }

    private void jobDone() {
        synchronized (life) {
            if (--unfinished == 0) life.notifyAll();
        }
    }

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
