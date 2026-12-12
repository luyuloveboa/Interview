package modallock;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import testutil.Check;

public class ModalLockTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        try {
            for (boolean fair : new boolean[]{false, true}) {
                basics(fair);
                stress(fair);
            }
            starvation();
            fairness();
            interrupt();
        } catch (Exception e) {
            Check.fail("unexpected", e.toString());
        }
    }

    /** Common view of both locks for the shared tests. */
    interface Lock { void acquire(int m) throws InterruptedException; void release(int m); int holders(); default int waiting() { return -1; } }

    static Lock make(boolean fair) {
        if (fair) {
            var l = new modallock.fu1.FairModalLock();
            return new Lock() { public void acquire(int m) throws InterruptedException { l.acquire(m); } public void release(int m) { l.release(m); } public int holders() { return l.holders(); } public int waiting() { return l.waiting(); } };
        }
        var l = new modallock.base.ModalLock();
        return new Lock() { public void acquire(int m) throws InterruptedException { l.acquire(m); } public void release(int m) { l.release(m); } public int holders() { return l.holders(); } };
    }

    static Thread start(Runnable r) {
        Thread t = new Thread(r);
        t.setDaemon(true);
        t.start();
        return t;
    }

    /** Waits until the thread blocks in wait() (or ends), so tests can order events without sleeps. */
    static void awaitBlocked(Thread t) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (t.getState() != Thread.State.WAITING && t.isAlive() && System.currentTimeMillis() < deadline) Thread.sleep(1);
    }

    static String err(Runnable r) {
        try { r.run(); return "no exception"; }
        catch (RuntimeException e) { return e.getClass().getSimpleName(); }
    }

    static void basics(boolean fair) throws Exception {
        String tag = fair ? "FU1 " : "base ";
        Check.section(tag + "basics");
        Lock lock = make(fair);
        lock.acquire(1);
        lock.acquire(1);                                           // same mode: shared
        Check.eq(tag + "two holders in one mode", lock.holders(), 2);
        AtomicBoolean entered = new AtomicBoolean();
        Thread other = start(() -> { try { lock.acquire(2); entered.set(true); } catch (InterruptedException ignored) {} });
        awaitBlocked(other);
        Check.eq(tag + "other mode waits", entered.get(), false);
        lock.release(1);
        awaitBlocked(other);
        Check.eq(tag + "still waits with one holder left", entered.get(), false);
        Check.eq(tag + "release in wrong mode", err(() -> lock.release(2)), "IllegalStateException");
        lock.release(1);
        other.join(2000);
        Check.eq(tag + "enters after the last release", entered.get(), true);
        Check.eq(tag + "held by the other mode", lock.holders(), 1);
        lock.release(2);
        Check.eq(tag + "release when free", err(() -> lock.release(2)), "IllegalStateException");
        Check.eq(tag + "free again", lock.holders(), 0);
    }

    /** Many threads, random modes: never two modes inside at once, and all finish. */
    static void stress(boolean fair) throws Exception {
        String tag = fair ? "FU1 " : "base ";
        Check.section(tag + "stress");
        Lock lock = make(fair);
        int[] inside = new int[3];
        AtomicInteger violations = new AtomicInteger(), maxShared = new AtomicInteger(), done = new AtomicInteger();
        Object guard = new Object();
        List<Thread> ts = new ArrayList<>();
        for (int t = 0; t < 12; t++) {
            final int seed = t;
            ts.add(start(() -> {
                Random r = new Random(seed);
                try {
                    for (int i = 0; i < 300; i++) {
                        int m = r.nextInt(3);
                        lock.acquire(m);
                        synchronized (guard) {
                            inside[m]++;
                            for (int o = 0; o < 3; o++) if (o != m && inside[o] > 0) violations.incrementAndGet();
                            maxShared.accumulateAndGet(inside[m], Math::max);
                        }
                        if (r.nextInt(4) == 0) Thread.yield();
                        synchronized (guard) { inside[m]--; }
                        lock.release(m);
                    }
                    done.incrementAndGet();
                } catch (InterruptedException ignored) {}
            }));
        }
        for (Thread t : ts) t.join(10000);
        Check.eq(tag + "all 12 threads finished", done.get(), 12);
        Check.eq(tag + "modes never overlap", violations.get(), 0);
        Check.eq(tag + "lock free at the end", lock.holders(), 0);
    }

    /**
     * Mode 1 is held, mode 2 waits, then a new mode-1 thread arrives.
     * Unfair lock: the newcomer joins at once, so mode 2 can starve. Fair lock: it queues behind 2.
     */
    static String newcomerJoins(boolean fair) throws Exception {
        Lock lock = make(fair);
        lock.acquire(1);
        AtomicBoolean twoIn = new AtomicBoolean(), newcomerIn = new AtomicBoolean();
        Thread two = start(() -> { try { lock.acquire(2); twoIn.set(true); } catch (InterruptedException ignored) {} });
        awaitBlocked(two);
        Thread newcomer = start(() -> { try { lock.acquire(1); newcomerIn.set(true); } catch (InterruptedException ignored) {} });
        awaitBlocked(newcomer);                                    // ends (joined) or parks in wait() (queued)
        String result = !newcomer.isAlive() || newcomerIn.get() ? "joined"
                : newcomer.getState() == Thread.State.WAITING ? "queued" : "undecided";
        if (fair) Check.eq("FU1 both waiters queued", lock.waiting(), 2);
        if (newcomerIn.get()) lock.release(1);                     // let the unfair case finish
        lock.release(1);
        two.join(2000);
        String order = twoIn.get() ? "2 entered" : "2 stuck";
        if (twoIn.get()) lock.release(2);
        newcomer.join(2000);
        return result + ", " + order + ", newcomer " + (newcomerIn.get() ? "entered" : "stuck");
    }

    static void starvation() throws Exception {
        Check.section("base: unfair");
        Check.eq("newcomer of the held mode jumps past a waiter", newcomerJoins(false), "joined, 2 entered, newcomer entered");
    }

    static void fairness() throws Exception {
        Check.section("FU1: fair");
        Check.eq("newcomer queues behind the other mode", newcomerJoins(true), "queued, 2 entered, newcomer entered");

        // queue: [2, 2, 1, 2] behind a mode-1 holder -> the two 2s enter together, then 1, then the last 2
        var lock = new modallock.fu1.FairModalLock();
        lock.acquire(1);
        List<String> log = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch release = new CountDownLatch(1);
        List<Thread> ts = new ArrayList<>();
        int[] modes = {2, 2, 1, 2};
        for (int i = 0; i < modes.length; i++) {
            final int m = modes[i], id = i;
            Thread t = start(() -> {
                try {
                    lock.acquire(m);
                    log.add("in" + id);
                    if (id < 2) release.await();                   // the first two 2s hold until told
                    log.add("out" + id);
                    lock.release(m);
                } catch (InterruptedException ignored) {}
            });
            awaitBlocked(t);
            ts.add(t);
        }
        Check.eq("all four queued", lock.waiting(), 4);
        lock.release(1);
        long deadline = System.currentTimeMillis() + 2000;
        while (log.size() < 2 && System.currentTimeMillis() < deadline) Thread.sleep(1);
        Thread.sleep(50);
        Check.eq("the first two (mode 2) enter together, nobody else", new TreeSet<>(log), new TreeSet<>(List.of("in0", "in1")));
        Check.eq("two holders", lock.holders(), 2);
        release.countDown();
        for (Thread t : ts) t.join(2000);
        int out01 = Math.max(log.indexOf("out0"), log.indexOf("out1"));
        Check.eq("mode 1 enters only after both 2s left", log.indexOf("in2") > out01, true);
        Check.eq("the last 2 waits for the 1", log.indexOf("in3") > log.indexOf("out2"), true);
    }

    static void interrupt() throws Exception {
        Check.section("FU1: interrupted waiter");
        var lock = new modallock.fu1.FairModalLock();
        lock.acquire(1);
        AtomicReference<String> outcome = new AtomicReference<>("none");
        Thread blocker = start(() -> { try { lock.acquire(2); outcome.set("entered"); } catch (InterruptedException e) { outcome.set("interrupted"); } });
        awaitBlocked(blocker);
        AtomicBoolean behindIn = new AtomicBoolean();
        Thread behind = start(() -> { try { lock.acquire(1); behindIn.set(true); } catch (InterruptedException ignored) {} });
        awaitBlocked(behind);
        Check.eq("mode-1 newcomer waits behind the mode-2 waiter", behindIn.get(), false);
        blocker.interrupt();
        blocker.join(2000);
        behind.join(2000);
        Check.eq("waiter got InterruptedException", outcome.get(), "interrupted");
        Check.eq("the thread it blocked is let in", behindIn.get(), true);
        Check.eq("queue empty", lock.waiting(), 0);
        Check.eq("two mode-1 holders", lock.holders(), 2);
    }
}
