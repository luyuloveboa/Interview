package notificationsender.fu2;

import testutil.Check;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

public final class NotificationSenderTest {
    private static int passed = 0;

    public static void main(String[] args) { run(); }

    /** Runs every test method of this version; each is one check. */
    public static void run() {
        Check.section("fu2");
        Check.eq("fu2: singleThreadMatchesBase", () -> { try { singleThreadMatchesBase(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("fu2: concurrentSendsNeverExceedCaps", () -> { try { concurrentSendsNeverExceedCaps(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("fu2: lateTimestampRecordedAtUserClock", () -> { try { lateTimestampRecordedAtUserClock(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("fu2: idleUsersAreDropped", () -> { try { idleUsersAreDropped(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("fu2: sweepDropsQuietUsers", () -> { try { sweepDropsQuietUsers(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("fu2: rejectedFirstSendLeavesNoState", () -> { try { rejectedFirstSendLeavesNoState(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("fu2: sweepMovesClockSoLateSendsCannotRefill", () -> { try { sweepMovesClockSoLateSendsCannotRefill(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("fu2: droppedUserKeepsClockThroughWatermark", () -> { try { droppedUserKeepsClockThroughWatermark(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
        Check.eq("fu2: lateSendRejectedAtOwnTimeIsJudgedAtClock", () -> { try { lateSendRejectedAtOwnTimeIsJudgedAtClock(); } catch (Exception e) { throw new RuntimeException(e); } return "ok"; }, "ok");
    }

    static void singleThreadMatchesBase() {
        NotificationSender s = new NotificationSender(NotificationSender.defaultRules());
        eq(true, s.send(1, 101, 5, 0), "1");
        eq(true, s.send(1, 102, 5, 10), "2");
        eq(true, s.send(1, 103, 5, 20), "3");
        eq(false, s.send(1, 104, 5, 30), "promo cap");
        eq(true, s.send(1, 105, 6, 40), "other promo");
        eq(4, s.get(1, 50).size(), "four accepted");
        eq(true, s.send(1, 106, 5, 86_410), "window moved");
        eq(3, s.get(1, 86_410).size(), "20, 40, 86410");
        passed++;
    }

    static void concurrentSendsNeverExceedCaps() throws Exception {
        NotificationSender s = new NotificationSender(NotificationSender.defaultRules());
        int threads = 16;
        int perThread = 200;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger acceptedUser1 = new AtomicInteger();
        AtomicInteger acceptedPromo7 = new AtomicInteger();
        List<Future<?>> fs = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            final int tid = t;
            fs.add(pool.submit(() -> {
                start.await();
                for (int i = 0; i < perThread; i++) {
                    long promo = (i % 2 == 0) ? 7 : 100 + tid;
                    if (s.send(1, tid * 10_000L + i, promo, 1_000)) {
                        acceptedUser1.incrementAndGet();
                        if (promo == 7) acceptedPromo7.incrementAndGet();
                    }
                    s.send(2 + tid, i, 1, 1_000); // other users, in parallel
                }
                return null;
            }));
        }
        start.countDown();
        for (Future<?> f : fs) f.get(30, TimeUnit.SECONDS);
        pool.shutdown();
        eq(10, acceptedUser1.get(), "user cap exactly reached, never exceeded");
        if (acceptedPromo7.get() > 3) throw new AssertionError("promo 7 over cap: " + acceptedPromo7.get());
        eq(10, s.get(1, 1_000).size(), "history agrees");
        for (int t = 0; t < threads; t++) eq(3, s.get(2 + t, 1_000).size(), "each other user capped at 3");
        passed++;
    }

    static void lateTimestampRecordedAtUserClock() {
        NotificationSender s = new NotificationSender(NotificationSender.defaultRules());
        s.send(1, 1, 1, 1_000);
        eq(true, s.send(1, 2, 1, 900), "late send accepted");
        List<long[]> got = s.get(1, 1_000);
        eq(1_000L, got.get(1)[0], "recorded at the user's clock, not 900");
        passed++;
    }

    static void idleUsersAreDropped() {
        NotificationSender s = new NotificationSender(NotificationSender.defaultRules());
        s.send(1, 1, 1, 0);
        eq(1, s.trackedUsers(), "one user");
        eq(0, s.get(1, 86_400).size(), "expired");
        eq(0, s.trackedUsers(), "dropped once empty");
        passed++;
    }

    static void sweepDropsQuietUsers() {
        NotificationSender s = new NotificationSender(NotificationSender.defaultRules());
        for (int u = 0; u < 100; u++) s.send(u, u, 1, u);
        s.send(1_000, 1, 1, 90_000);
        eq(101, s.trackedUsers(), "all present");
        s.sweep(90_000);
        eq(1, s.trackedUsers(), "only the recent user remains");
        passed++;
    }

    static void rejectedFirstSendLeavesNoState() {
        NotificationSender s = new NotificationSender(List.of(
            new NotificationSender.Rule(86_400, 10, 3, Map.of(5L, 0))));
        eq(false, s.send(9, 1, 5, 0), "blocked promotion");
        eq(0, s.trackedUsers(), "no empty state kept");
        passed++;
    }

    static void sweepMovesClockSoLateSendsCannotRefill() {
        NotificationSender s = new NotificationSender(NotificationSender.defaultRules());
        s.send(1, 1, 5, 0);
        s.send(1, 2, 5, 50_000);
        s.sweep(86_401); // evicts the t=0 send
        eq(true, s.send(1, 3, 5, 50_001), "recorded at 86401");
        eq(true, s.send(1, 4, 5, 50_002), "recorded at 86401");
        eq(false, s.send(1, 5, 5, 50_003), "3 promo-5 sends in the window now");
        // History check: every recorded send is at or after 50000, so 3 in any window.
        for (long[] r : s.get(1, 86_401)) {
            if (r[0] < 50_000) throw new AssertionError("evicted record still counted: " + r[0]);
        }
        passed++;
    }

    static void droppedUserKeepsClockThroughWatermark() {
        NotificationSender s = new NotificationSender(NotificationSender.defaultRules());
        s.send(1, 1, 5, 0);
        s.send(1, 2, 5, 0);
        s.send(1, 3, 5, 0);
        eq(0, s.get(1, 86_400).size(), "window empty");
        eq(0, s.trackedUsers(), "user dropped");
        eq(true, s.send(1, 4, 5, 100), "accepted, but recorded at the watermark");
        List<long[]> w = s.get(1, 100);
        eq(1, w.size(), "one record");
        eq(86_400L, w.get(0)[0], "clamped to the drop watermark, not back inside the old window");
        passed++;
    }

    static void lateSendRejectedAtOwnTimeIsJudgedAtClock() {
        NotificationSender s = new NotificationSender(NotificationSender.defaultRules());
        s.send(1, 1, 5, 100);
        s.send(1, 2, 5, 100);
        s.send(1, 3, 5, 100);
        eq(true, s.send(1, 4, 6, 86_500), "advances clock past the promo-5 sends");
        // At its own time 200 this would be the 4th promo-5 send; judged at 86500 it is the 1st.
        eq(true, s.send(1, 5, 5, 200), "lenient by the delay, as documented");
        passed++;
    }

    static void eq(Object expected, Object actual, String what) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError(what + ": expected " + expected + " but was " + actual);
        }
    }
}
