package modallock.fu1;

import java.util.*;

/**
 * [FU1 NEW] Modal lock without starvation. Threads queue in arrival order. A thread may enter when
 * every thread ahead of it in the queue wants the same mode, and the lock is free or held in that
 * mode. So a run of same-mode waiters enters together (shared), but a newcomer of the current mode
 * can no longer jump past a waiter of another mode: it queues behind it, and the holders drain.
 *
 * Cost: a check walks the queue up to the thread's own entry, O(waiters); fine for a lock.
 * An interrupted waiter leaves the queue and wakes the others, since it may have been blocking them.
 */
public class FairModalLock {
    private final Deque<Waiter> queue = new ArrayDeque<>();
    private int holders = 0;
    private int mode = -1;

    /** A class, not a record: two waiters with the same mode must stay different (identity equals). */
    private static final class Waiter {
        final int mode;
        Waiter(int mode) { this.mode = mode; }
    }

    public synchronized void acquire(int m) throws InterruptedException {
        Waiter me = new Waiter(m);
        queue.add(me);
        try {
            while (!canEnter(me)) wait();
        } catch (InterruptedException e) {
            queue.remove(me);
            notifyAll();
            throw e;
        }
        queue.remove(me);
        mode = m;
        holders++;
        notifyAll();                                               // same-mode threads behind me may enter too
    }

    public synchronized void release(int m) {
        if (holders == 0 || mode != m) throw new IllegalStateException("not held in mode " + m);
        if (--holders == 0) notifyAll();
    }

    public synchronized int holders() {
        return holders;
    }

    public synchronized int waiting() {
        return queue.size();
    }

    private boolean canEnter(Waiter me) {
        if (holders > 0 && mode != me.mode) return false;
        for (Waiter w : queue) {
            if (w == me) return true;
            if (w.mode != me.mode) return false;
        }
        throw new IllegalStateException("waiter not queued");
    }
}
