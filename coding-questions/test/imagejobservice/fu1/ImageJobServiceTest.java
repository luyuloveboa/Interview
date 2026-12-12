package imagejobservice.fu1;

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
        Check.section("fu1");
        Check.eq("fu1: workersRunInParallel", () -> { try { workersRunInParallel(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("fu1: startOrderIsFifoWithOneWorker", () -> { try { startOrderIsFifoWithOneWorker(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("fu1: orderedLaneRunsSerially", () -> { try { orderedLaneRunsSerially(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("fu1: cancelledWaitingLaneJobIsSkipped", () -> { try { cancelledWaitingLaneJobIsSkipped(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("fu1: cancelledLaneHeadAdvancesLane", () -> { try { cancelledLaneHeadAdvancesLane(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("fu1: cancelRunningInPool", () -> { try { cancelRunningInPool(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("fu1: gracefulShutdownFinishesLanes", () -> { try { gracefulShutdownFinishesLanes(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("fu1: shutdownNowCancelsQueued", () -> { try { shutdownNowCancelsQueued(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("fu1: concurrentClientsNoDoubleRun", () -> { try { concurrentClientsNoDoubleRun(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("fu1: errorFailsJobAndWorkerSurvives", () -> { try { errorFailsJobAndWorkerSurvives(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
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

    static void workersRunInParallel() throws Exception {
        try (ImageJobService s = new ImageJobService(4)) {
            CyclicBarrier barrier = new CyclicBarrier(4);
            List<String> ids = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                ids.add(s.submit(IMG, List.of(in -> {
                    try {
                        barrier.await(5, TimeUnit.SECONDS); // only passes if 4 run at once
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                    return in;
                })));
            }
            for (String id : ids) s.awaitResult(id, 10, TimeUnit.SECONDS);
        }
        passed++;
    }

    static void startOrderIsFifoWithOneWorker() throws Exception {
        try (ImageJobService s = new ImageJobService(1)) {
            List<Integer> log = Collections.synchronizedList(new ArrayList<>());
            List<String> ids = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                final int n = i;
                ids.add(s.submit(IMG, List.of(in -> { log.add(n); return in; })));
            }
            for (String id : ids) s.awaitResult(id, 5, TimeUnit.SECONDS);
            eq(List.of(0, 1, 2, 3, 4, 5, 6, 7, 8, 9), log, "FIFO start");
        }
        passed++;
    }

    static void orderedLaneRunsSerially() throws Exception {
        try (ImageJobService s = new ImageJobService(4)) {
            List<String> log = Collections.synchronizedList(new ArrayList<>());
            AtomicInteger inFlightA = new AtomicInteger();
            List<String> ids = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                final int n = i;
                ids.add(s.submitOrdered("A", IMG, List.of(in -> {
                    if (inFlightA.incrementAndGet() != 1) throw new IllegalStateException("overlap in lane A");
                    try {
                        Thread.sleep(1);
                    } catch (InterruptedException e) {
                        throw new IllegalStateException(e);
                    }
                    log.add("A" + n);
                    inFlightA.decrementAndGet();
                    return in;
                })));
                ids.add(s.submitOrdered("B", IMG, List.of(in -> in)));
                ids.add(s.submit(IMG, List.of(in -> in)));
            }
            for (String id : ids) s.awaitResult(id, 10, TimeUnit.SECONDS);
            List<String> expected = new ArrayList<>();
            for (int i = 0; i < 20; i++) expected.add("A" + i);
            eq(expected, log, "lane A in submission order, never overlapping");
        }
        passed++;
    }

    static void cancelledWaitingLaneJobIsSkipped() throws Exception {
        try (ImageJobService s = new ImageJobService(2)) {
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            AtomicInteger a2 = new AtomicInteger();
            String a1 = s.submitOrdered("A", IMG, List.of(await(started, release)));
            String a2id = s.submitOrdered("A", IMG, List.of(in -> { a2.incrementAndGet(); return in; }));
            String a3 = s.submitOrdered("A", IMG, List.of(in -> in));
            started.await();
            eq(ImageJobService.CancelResult.CANCELLED, s.cancel(a2id), "waiting job cancelled");
            release.countDown();
            s.awaitResult(a1, 5, TimeUnit.SECONDS);
            s.awaitResult(a3, 5, TimeUnit.SECONDS);
            eq(0, a2.get(), "skipped");
        }
        passed++;
    }

    static void cancelledLaneHeadAdvancesLane() throws Exception {
        try (ImageJobService s = new ImageJobService(1)) {
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            String blocker = s.submit(IMG, List.of(await(started, release)));
            started.await();
            String a1 = s.submitOrdered("A", IMG, List.of(in -> in)); // head, sits in shared queue
            String a2 = s.submitOrdered("A", IMG, List.of(in -> in)); // waiting in the lane
            eq(ImageJobService.CancelResult.CANCELLED, s.cancel(a1), "head cancelled while queued");
            release.countDown();
            s.awaitResult(blocker, 5, TimeUnit.SECONDS);
            eq(IMG, s.awaitResult(a2, 5, TimeUnit.SECONDS), "lane advanced past the cancelled head");
        }
        passed++;
    }

    static void cancelRunningInPool() throws Exception {
        try (ImageJobService s = new ImageJobService(3)) {
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            AtomicInteger step2 = new AtomicInteger();
            String id = s.submit(IMG, List.of(await(started, release), in -> { step2.incrementAndGet(); return in; }));
            started.await();
            eq(ImageJobService.CancelResult.CANCEL_REQUESTED, s.cancel(id), "requested");
            release.countDown();
            expect(CancellationException.class, () -> s.awaitResult(id, 5, TimeUnit.SECONDS));
            eq(0, step2.get(), "no further steps");
        }
        passed++;
    }

    static void gracefulShutdownFinishesLanes() throws Exception {
        ImageJobService s = new ImageJobService(2);
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 30; i++) ids.add(s.submitOrdered("C" + (i % 3), IMG, List.of(in -> in)));
        s.shutdown();
        for (String id : ids) eq(ImageJobService.State.SUCCEEDED, s.status(id), "every lane job ran");
        expect(RejectedExecutionException.class, () -> s.submit(IMG, List.of()));
        passed++;
    }

    static void shutdownNowCancelsQueued() throws Exception {
        ImageJobService s = new ImageJobService(1);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        String running = s.submit(IMG, List.of(await(started, release), in -> in));
        List<String> queued = new ArrayList<>();
        for (int i = 0; i < 5; i++) queued.add(s.submit(IMG, List.of(in -> in)));
        started.await();
        CompletableFuture<List<String>> f = CompletableFuture.supplyAsync(() -> {
            try {
                return s.shutdownNow();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        });
        for (String q : queued) {
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (s.status(q) != ImageJobService.State.CANCELLED) {
                if (System.nanoTime() > end) throw new AssertionError("not cancelled: " + q);
                Thread.onSpinWait();
            }
        }
        release.countDown();
        List<String> cancelled = f.get(10, TimeUnit.SECONDS);
        eq(new HashSet<>(queued), new HashSet<>(cancelled), "queued jobs reported");
        eq(ImageJobService.State.CANCELLED, s.status(running), "running job stopped at step boundary");
        passed++;
    }

    static void concurrentClientsNoDoubleRun() throws Exception {
        try (ImageJobService s = new ImageJobService(4)) {
            ConcurrentHashMap<String, AtomicInteger> runs = new ConcurrentHashMap<>();
            ExecutorService pool = Executors.newFixedThreadPool(8);
            List<Future<List<String>>> fs = new ArrayList<>();
            for (int t = 0; t < 8; t++) {
                final int tid = t;
                fs.add(pool.submit(() -> {
                    List<String> mine = new ArrayList<>();
                    for (int i = 0; i < 200; i++) {
                        String key = tid + ":" + i;
                        runs.put(key, new AtomicInteger());
                        ImageJobService.Operation op = in -> { runs.get(key).incrementAndGet(); return in; };
                        String id = (i % 2 == 0) ? s.submit(IMG, List.of(op))
                                                 : s.submitOrdered("client" + tid, IMG, List.of(op));
                        mine.add(id);
                        if (i % 5 == 0) s.cancel(id);
                    }
                    return mine;
                }));
            }
            List<String> all = new ArrayList<>();
            for (Future<List<String>> f : fs) all.addAll(f.get(30, TimeUnit.SECONDS));
            pool.shutdown();
            for (String id : all) {
                try {
                    s.awaitResult(id, 10, TimeUnit.SECONDS);
                } catch (CancellationException ignored) {
                    // fine
                }
            }
            for (Map.Entry<String, AtomicInteger> e : runs.entrySet()) {
                if (e.getValue().get() > 1) throw new AssertionError("ran twice: " + e.getKey());
            }
        }
        passed++;
    }

    interface Body {
        void run() throws Exception;
    }

    static void errorFailsJobAndWorkerSurvives() throws Exception {
        // close() must return: before the fix an Error killed the worker and shutdown hung.
        try (ImageJobService s = new ImageJobService(2)) {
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
