package friendrec.fu2;

import java.util.*;
import java.util.concurrent.locks.*;

/**
 * [FU2 NEW] Thread-safe FriendRec with one read-write lock.
 *
 * Writes (friendship changes, blocks, requests) take the write lock. recommend() takes the read lock
 * when the user is cached, so cache hits run in parallel; a miss fills the cache under the write lock.
 * Between dropping the read lock and taking the write lock another thread may have filled it; that is
 * harmless because FriendRec.recommendWithScores re-checks.
 *
 * One lock keeps every patch atomic: an update touches the cache entries of many users, so per-user
 * locks would need ordering to avoid deadlock and readers could see half a patch.
 */
public class ConcurrentFriendRec {
    private final FriendRec inner = new FriendRec();
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();

    public void addFriendship(int a, int b, int weight) { write(() -> inner.addFriendship(a, b, weight)); }
    public void addFriendship(int a, int b) { write(() -> inner.addFriendship(a, b)); }
    public boolean removeFriendship(int a, int b) {
        lock.writeLock().lock();
        try {
            return inner.removeFriendship(a, b);
        } finally {
            lock.writeLock().unlock();
        }
    }
    public void block(int user, int target) { write(() -> inner.block(user, target)); }
    public void sendRequest(int from, int to) { write(() -> inner.sendRequest(from, to)); }

    public List<Integer> recommend(int user, int k) {
        lock.readLock().lock();
        try {
            if (inner.isCached(user)) return inner.recommend(user, k);   // hit: read-only
        } finally {
            lock.readLock().unlock();
        }
        lock.writeLock().lock();                                    // miss: fill under the write lock
        try {
            return inner.recommend(user, k);
        } finally {
            lock.writeLock().unlock();
        }
    }

    public List<FriendRec.Rec> recommendUncached(int user, int k) {
        lock.readLock().lock();
        try {
            return inner.recommendUncached(user, k);
        } finally {
            lock.readLock().unlock();
        }
    }

    private void write(Runnable r) {
        lock.writeLock().lock();
        try {
            r.run();
        } finally {
            lock.writeLock().unlock();
        }
    }
}
