# Modal Lock

**Company tags:** `OpenAI`

> The statement is reconstructed from candidate reports. Confirm how modes are represented and whether
> release with the wrong mode should throw.

`acquire(mode)` / `release(mode)`. Any number of threads may hold the lock at the same time if they all use
the same mode; a thread with another mode waits until every holder has released.

| Version | Requirement |
|---|---|
| base | Correct mutual exclusion between modes, sharing within a mode |
| FU1 | Fair: a waiting mode can never starve |

## base

### Thought process
1. State: `holders` and `mode` (meaningful while `holders > 0`), guarded by one monitor.
2. `acquire`: `while (holders > 0 && mode != m) wait();` then take the mode and `holders++`. Always a `while`
   loop (spurious wake-ups, and another mode may have won the race).
3. `release`: check the mode, `holders--`, and `notifyAll()` when it reaches 0 (waiters of any mode may now
   proceed). `notify()` would wake one waiter of possibly the wrong mode and lose the others.
4. Problem: while mode 1 is held, new mode-1 threads keep entering, so a mode-2 waiter can wait forever.

## FU1: fair

### Thought process
1. Queue waiters in arrival order. A waiter may enter when every waiter ahead of it has the same mode, and
   the lock is free or held in its mode.
2. So a run of same-mode waiters at the front enters together (still shared), and a newcomer of the held
   mode queues behind a waiter of another mode instead of jumping in. The holders drain, the other mode
   goes next.
3. Waiters are a class, not a record: two waiters with the same mode must be different queue entries.
4. On interrupt, leave the queue and `notifyAll()`: the waiter may have been blocking the ones behind it.
5. With `ReentrantLock` you could give each waiter its own `Condition` to avoid waking everyone; `notifyAll`
   is simpler and fine for a lock with few waiters.

### Complexity
`acquire` O(waiters) per check (walks the queue up to its own entry).
