package imagejobservice.fu2;

import testutil.Check;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public final class ImageJobServiceTest {
    private static int passed = 0;

    public static void main(String[] args) { run(); }

    /** Runs every test method of this version; each is one check. */
    public static void run() {
        Check.section("fu2");
        Check.eq("fu2: smallJobsGoFirst", () -> { try { smallJobsGoFirst(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("fu2: agedLargeJobGoesFirst", () -> { try { agedLargeJobGoesFirst(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("fu2: admissionControlByQueuedBytes", () -> { try { admissionControlByQueuedBytes(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("fu2: retentionDropsOldResults", () -> { try { retentionDropsOldResults(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("fu2: cancelAndFailureStillWork", () -> { try { cancelAndFailureStillWork(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("fu2: concurrentNoDoubleRunAndBytesBalance", () -> { try { concurrentNoDoubleRunAndBytesBalance(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("fu2: errorFailsJobAndWorkerSurvives", () -> { try { errorFailsJobAndWorkerSurvives(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("fu2: imageLargerThanLimitIsIllegal", () -> { try { imageLargerThanLimitIsIllegal(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
    }

    static ImageJobService.Image img(int bytes) {
        return new ImageJobService.Image(1, bytes, new byte[bytes]);
    }

    static ImageJobService.Config cfg(int workers, long maxQueued, long retention) {
        return new ImageJobService.Config(workers, 10, 1_000, maxQueued, retention);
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

    static ImageJobService.Operation log(List<String> out, String name) {
        return in -> { out.add(name); return in; };
    }

    static void smallJobsGoFirst() throws Exception {
        AtomicLong now = new AtomicLong(0);
        try (ImageJobService s = new ImageJobService(cfg(1, 1_000_000, 60_000), now::get)) {
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            List<String> order = Collections.synchronizedList(new ArrayList<>());
            String b = s.submit(img(1), List.of(await(started, release)));
            started.await();
            String l1 = s.submit(img(100), List.of(log(order, "L1")));
            String s1 = s.submit(img(5), List.of(log(order, "S1")));
            String s2 = s.submit(img(5), List.of(log(order, "S2")));
            release.countDown();
            for (String id : List.of(b, l1, s1, s2)) s.awaitResult(id, 5, TimeUnit.SECONDS);
            eq(List.of("S1", "S2", "L1"), order, "small first while the large job is young");
        }
        passed++;
    }

    static void agedLargeJobGoesFirst() throws Exception {
        AtomicLong now = new AtomicLong(0);
        try (ImageJobService s = new ImageJobService(cfg(1, 1_000_000, 60_000), now::get)) {
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            List<String> order = Collections.synchronizedList(new ArrayList<>());
            String b = s.submit(img(1), List.of(await(started, release)));
            started.await();
            String l1 = s.submit(img(100), List.of(log(order, "L1")));
            String s1 = s.submit(img(5), List.of(log(order, "S1")));
            String s2 = s.submit(img(5), List.of(log(order, "S2")));
            now.set(1_000); // L1 has waited maxLargeWaitMillis
            release.countDown();
            for (String id : List.of(b, l1, s1, s2)) s.awaitResult(id, 5, TimeUnit.SECONDS);
            eq(List.of("L1", "S1", "S2"), order, "aging lets the large job through");
        }
        passed++;
    }

    static void admissionControlByQueuedBytes() throws Exception {
        AtomicLong now = new AtomicLong(0);
        try (ImageJobService s = new ImageJobService(cfg(1, 10, 60_000), now::get)) {
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            String b = s.submit(img(8), List.of(await(started, release)));
            started.await();
            eq(0L, s.queuedBytes(), "running job's bytes are no longer queued");
            String a = s.submit(img(4), List.of());
            s.submit(img(4), List.of());
            eq(8L, s.queuedBytes(), "two queued");
            expect(RejectedExecutionException.class, () -> s.submit(img(4), List.of()));
            s.cancel(a);
            eq(4L, s.queuedBytes(), "cancel frees bytes");
            s.submit(img(4), List.of()); // fits again
            release.countDown();
            s.awaitResult(b, 5, TimeUnit.SECONDS);
        }
        passed++;
    }

    static void retentionDropsOldResults() throws Exception {
        AtomicLong now = new AtomicLong(0);
        try (ImageJobService s = new ImageJobService(cfg(1, 1_000, 100), now::get)) {
            String id = s.submit(img(1), List.of());
            s.awaitResult(id, 5, TimeUnit.SECONDS);
            now.set(99);
            s.evictExpired();
            eq(ImageJobService.State.SUCCEEDED, s.status(id), "still kept");
            now.set(100);
            s.evictExpired();
            expect(NoSuchElementException.class, () -> s.status(id));
        }
        passed++;
    }

    static void cancelAndFailureStillWork() throws Exception {
        AtomicLong now = new AtomicLong(0);
        try (ImageJobService s = new ImageJobService(cfg(2, 1_000, 60_000), now::get)) {
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            AtomicInteger step2 = new AtomicInteger();
            String run = s.submit(img(1), List.of(await(started, release), in -> { step2.incrementAndGet(); return in; }));
            started.await();
            eq(ImageJobService.CancelResult.CANCEL_REQUESTED, s.cancel(run), "requested");
            release.countDown();
            expect(CancellationException.class, () -> s.awaitResult(run, 5, TimeUnit.SECONDS));
            eq(0, step2.get(), "stopped");
            String bad = s.submit(img(1), List.of(in -> { throw new IllegalStateException("decode"); }));
            expect(ImageJobService.JobFailedException.class, () -> s.awaitResult(bad, 5, TimeUnit.SECONDS));
        }
        passed++;
    }

    static void concurrentNoDoubleRunAndBytesBalance() throws Exception {
        AtomicLong now = new AtomicLong(0);
        try (ImageJobService s = new ImageJobService(cfg(4, Long.MAX_VALUE, 60_000), now::get)) {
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
                        String id = s.submit(img(i % 2 == 0 ? 5 : 50),
                            List.of(in -> { runs.get(key).incrementAndGet(); return in; }));
                        mine.add(id);
                        if (i % 4 == 0) s.cancel(id);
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
            for (AtomicInteger c : runs.values()) if (c.get() > 1) throw new AssertionError("ran twice");
            eq(0L, s.queuedBytes(), "every byte released");
        }
        passed++;
    }

    interface Body {
        void run() throws Exception;
    }

    static void errorFailsJobAndWorkerSurvives() throws Exception {
        // close() must return: before the fix an Error killed the worker and shutdown hung.
        try (ImageJobService s = new ImageJobService(cfg(1, 1_000_000, 60_000), System::currentTimeMillis)) {
            String id = s.submit(img(4), List.of(in -> { throw new AssertionError("decoder bug"); }));
            try {
                s.awaitResult(id, 5, TimeUnit.SECONDS);
                throw new IllegalStateException("expected failure");
            } catch (ImageJobService.JobFailedException e) {
                eq("decoder bug", e.getCause().getMessage(), "error kept as cause");
            }
            eq(ImageJobService.State.FAILED, s.status(id), "failed, not stuck RUNNING");
            String next = s.submit(img(4), List.of());
            s.awaitResult(next, 5, TimeUnit.SECONDS);
        }
        passed++;
    }

    static void imageLargerThanLimitIsIllegal() throws Exception {
        try (ImageJobService s = new ImageJobService(cfg(1, 10, 60_000), System::currentTimeMillis)) {
            expect(IllegalArgumentException.class, () -> s.submit(img(11), List.of()));
            eq(0L, s.queuedBytes(), "nothing admitted");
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
