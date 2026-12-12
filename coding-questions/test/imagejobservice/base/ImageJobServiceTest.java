package imagejobservice.base;

import testutil.Check;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

public final class ImageJobServiceTest {
    private static int passed = 0;
    static final ImageJobService.Image IMG = new ImageJobService.Image(2, 2, new byte[4]);

    public static void main(String[] args) { run(); }

    /** Runs every test method of this version; each is one check. */
    public static void run() {
        Check.section("base");
        Check.eq("base: fifoOrderAndResult", () -> { try { fifoOrderAndResult(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("base: cancelQueuedNeverRuns", () -> { try { cancelQueuedNeverRuns(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("base: cancelRunningStopsAtNextStep", () -> { try { cancelRunningStopsAtNextStep(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("base: cancelAfterFinish", () -> { try { cancelAfterFinish(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("base: failureIsReported", () -> { try { failureIsReported(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("base: resultBeforeDoneAndTimeout", () -> { try { resultBeforeDoneAndTimeout(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("base: unknownJob", () -> { try { unknownJob(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("base: gracefulShutdownDrainsQueue", () -> { try { gracefulShutdownDrainsQueue(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("base: cancelVersusCompletionRace", () -> { try { cancelVersusCompletionRace(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("base: concurrentClients", () -> { try { concurrentClients(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("base: errorFailsJobAndWorkerSurvives", () -> { try { errorFailsJobAndWorkerSurvives(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
    }

    static ImageJobService.Operation record(List<String> log, String name) {
        return in -> {
            log.add(name);
            return new ImageJobService.Image(in.width() + 1, in.height(), in.pixels());
        };
    }

    static ImageJobService.Operation await(CountDownLatch started, CountDownLatch release) {
        return in -> {
            started.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            return in;
        };
    }

    static void fifoOrderAndResult() throws Exception {
        try (ImageJobService s = new ImageJobService()) {
            List<String> log = Collections.synchronizedList(new ArrayList<>());
            List<String> ids = new ArrayList<>();
            for (int i = 0; i < 5; i++) ids.add(s.submit(IMG, List.of(record(log, "j" + i), record(log, "j" + i))));
            for (String id : ids) eq(4, s.awaitResult(id, 5, TimeUnit.SECONDS).width(), "two resizes");
            eq(List.of("j0", "j0", "j1", "j1", "j2", "j2", "j3", "j3", "j4", "j4"), log, "FIFO, one at a time");
            eq(ImageJobService.State.SUCCEEDED, s.status(ids.get(0)), "status");
        }
        passed++;
    }

    static void cancelQueuedNeverRuns() throws Exception {
        try (ImageJobService s = new ImageJobService()) {
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            AtomicInteger ran = new AtomicInteger();
            String blocker = s.submit(IMG, List.of(await(started, release)));
            String victim = s.submit(IMG, List.of(in -> { ran.incrementAndGet(); return in; }));
            started.await();
            eq(ImageJobService.State.QUEUED, s.status(victim), "queued behind blocker");
            eq(ImageJobService.CancelResult.CANCELLED, s.cancel(victim), "cancel queued");
            eq(ImageJobService.CancelResult.ALREADY_FINISHED, s.cancel(victim), "second cancel");
            release.countDown();
            s.awaitResult(blocker, 5, TimeUnit.SECONDS);
            String after = s.submit(IMG, List.of());
            s.awaitResult(after, 5, TimeUnit.SECONDS); // worker has passed the cancelled job
            eq(0, ran.get(), "cancelled job never ran");
            expect(CancellationException.class, () -> s.result(victim));
        }
        passed++;
    }

    static void cancelRunningStopsAtNextStep() throws Exception {
        try (ImageJobService s = new ImageJobService()) {
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            AtomicInteger secondStep = new AtomicInteger();
            String id = s.submit(IMG, List.of(await(started, release), in -> { secondStep.incrementAndGet(); return in; }));
            started.await();
            eq(ImageJobService.State.RUNNING, s.status(id), "running");
            eq(ImageJobService.CancelResult.CANCEL_REQUESTED, s.cancel(id), "requested");
            release.countDown();
            expect(CancellationException.class, () -> s.awaitResult(id, 5, TimeUnit.SECONDS));
            eq(0, secondStep.get(), "stopped before step 2");
            eq(ImageJobService.State.CANCELLED, s.status(id), "cancelled");
        }
        passed++;
    }

    static void cancelAfterFinish() throws Exception {
        try (ImageJobService s = new ImageJobService()) {
            String id = s.submit(IMG, List.of());
            s.awaitResult(id, 5, TimeUnit.SECONDS);
            eq(ImageJobService.CancelResult.ALREADY_FINISHED, s.cancel(id), "too late");
            eq(ImageJobService.State.SUCCEEDED, s.status(id), "unchanged");
        }
        passed++;
    }

    static void failureIsReported() throws Exception {
        try (ImageJobService s = new ImageJobService()) {
            String id = s.submit(IMG, List.of(in -> { throw new IllegalArgumentException("bad crop"); }));
            try {
                s.awaitResult(id, 5, TimeUnit.SECONDS);
                throw new AssertionError("expected failure");
            } catch (ImageJobService.JobFailedException e) {
                eq("bad crop", e.getCause().getMessage(), "cause");
            }
            eq(ImageJobService.State.FAILED, s.status(id), "failed");
            String next = s.submit(IMG, List.of());
            eq(IMG, s.awaitResult(next, 5, TimeUnit.SECONDS), "worker survived the failure");
        }
        passed++;
    }

    static void resultBeforeDoneAndTimeout() throws Exception {
        try (ImageJobService s = new ImageJobService()) {
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            String id = s.submit(IMG, List.of(await(started, release)));
            started.await();
            expect(IllegalStateException.class, () -> s.result(id));
            expect(TimeoutException.class, () -> s.awaitResult(id, 20, TimeUnit.MILLISECONDS));
            release.countDown();
            s.awaitResult(id, 5, TimeUnit.SECONDS);
        }
        passed++;
    }

    static void unknownJob() throws Exception {
        try (ImageJobService s = new ImageJobService()) {
            expect(NoSuchElementException.class, () -> s.status("nope"));
            expect(NoSuchElementException.class, () -> s.cancel("nope"));
        }
        passed++;
    }

    static void gracefulShutdownDrainsQueue() throws Exception {
        ImageJobService s = new ImageJobService();
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 20; i++) ids.add(s.submit(IMG, List.of(in -> in)));
        s.shutdown();
        for (String id : ids) eq(ImageJobService.State.SUCCEEDED, s.status(id), "drained");
        expect(RejectedExecutionException.class, () -> s.submit(IMG, List.of()));
        s.shutdown(); // idempotent
        passed++;
    }

    static void cancelVersusCompletionRace() throws Exception {
        try (ImageJobService s = new ImageJobService()) {
            for (int i = 0; i < 300; i++) {
                CountDownLatch started = new CountDownLatch(1);
                CountDownLatch release = new CountDownLatch(1);
                String id = s.submit(IMG, List.of(await(started, release)));
                started.await();
                release.countDown(); // completion and cancel now race
                ImageJobService.CancelResult r = s.cancel(id);
                try {
                    s.awaitResult(id, 5, TimeUnit.SECONDS);
                } catch (CancellationException ignored) {
                    // checked below
                }
                ImageJobService.State st = s.status(id);
                if (r == ImageJobService.CancelResult.CANCEL_REQUESTED) eq(ImageJobService.State.CANCELLED, st, "requested => cancelled");
                else eq(ImageJobService.State.SUCCEEDED, st, "finished first => succeeded");
            }
        }
        passed++;
    }

    static void concurrentClients() throws Exception {
        try (ImageJobService s = new ImageJobService()) {
            int threads = 8;
            int perThread = 100;
            ConcurrentHashMap<String, AtomicInteger> runs = new ConcurrentHashMap<>();
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            List<Future<List<String>>> fs = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                final int tid = t;
                fs.add(pool.submit(() -> {
                    List<String> mine = new ArrayList<>();
                    for (int i = 0; i < perThread; i++) {
                        String key = tid + ":" + i;
                        runs.put(key, new AtomicInteger());
                        String id = s.submit(IMG, List.of(in -> { runs.get(key).incrementAndGet(); return in; }));
                        mine.add(id);
                        if (i % 3 == 0) s.cancel(id);
                    }
                    return mine;
                }));
            }
            List<String> all = new ArrayList<>();
            for (Future<List<String>> f : fs) all.addAll(f.get(30, TimeUnit.SECONDS));
            pool.shutdown();
            int done = 0;
            for (String id : all) {
                try {
                    s.awaitResult(id, 10, TimeUnit.SECONDS);
                } catch (CancellationException ignored) {
                    // fine
                }
                if (s.status(id).isTerminal()) done++;
            }
            eq(threads * perThread, done, "every job terminal");
            for (AtomicInteger c : runs.values()) if (c.get() > 1) throw new AssertionError("job ran twice");
        }
        passed++;
    }

    interface Body {
        void run() throws Exception;
    }

    static void errorFailsJobAndWorkerSurvives() throws Exception {
        // close() must return: before the fix an Error killed the worker and shutdown hung.
        try (ImageJobService s = new ImageJobService()) {
            String id = s.submit(IMG, List.of(in -> { throw new AssertionError("decoder bug"); }));
            try {
                s.awaitResult(id, 5, TimeUnit.SECONDS);
                throw new IllegalStateException("expected failure");
            } catch (ImageJobService.JobFailedException e) {
                eq("decoder bug", e.getCause().getMessage(), "error kept as cause");
            }
            eq(ImageJobService.State.FAILED, s.status(id), "failed, not stuck RUNNING");
            String next = s.submit(IMG, List.of());
            s.awaitResult(next, 5, TimeUnit.SECONDS);
        }
        passed++;
    }

    static void expect(Class<? extends Throwable> type, Body body) {
        try {
            body.run();
        } catch (Throwable t) {
            if (type.isInstance(t)) return;
            throw new AssertionError("expected " + type.getSimpleName() + " but got " + t, t);
        }
        throw new AssertionError("expected " + type.getSimpleName());
    }

    static void eq(Object expected, Object actual, String what) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError(what + ": expected " + expected + " but was " + actual);
        }
    }
}
