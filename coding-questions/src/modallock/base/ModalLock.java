package modallock.base;

/**
 * A lock with modes: any number of threads may hold it at the same time if they all use the same
 * mode; threads with a different mode wait until every holder has released. (A read-write lock
 * where both sides are "shared within the group".)
 *
 * One monitor: holders + current mode, wait() until the lock is free or already in my mode,
 * notifyAll() when the last holder leaves (waiters of either mode may now proceed).
 * Not fair: a steady stream of one mode can keep the other mode waiting forever.
 */
public class ModalLock {
    private int holders = 0;
    private int mode = -1;                                         // valid only while holders > 0

    public synchronized void acquire(int m) throws InterruptedException {
        while (holders > 0 && mode != m) wait();
        mode = m;
        holders++;
    }

    public synchronized void release(int m) {
        if (holders == 0 || mode != m) throw new IllegalStateException("not held in mode " + m);
        if (--holders == 0) notifyAll();
    }

    /** For tests and monitoring. */
    public synchronized int holders() {
        return holders;
    }
}
