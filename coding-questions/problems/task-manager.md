# Design a Task Assignment System

**Company tags:** `Anthropic`

An in-memory `TaskManager`. Every method takes a `timestamp`. Tasks have a name and an integer priority; ids are
`taskId1`, `taskId2`, ... (two tasks with the same name and priority still get different ids). Later versions add
users with a concurrency quota and time-bounded assignments.

| Version | Requirement |
|---|---|
| base | `addTask`, `updateTask`, `getTask` (`"name:<name>, priority:<priority>"`, `""` if missing) |
| FU1 | `searchTasks(nameFilter, maxResults)` (case-sensitive substring), `listTasksSorted(limit)`: priority descending, then creation order |
| FU2 | `addUser(userId, quota)`, `assignTask(taskId, userId, finishTime)`: interval `[timestamp, finishTime)`, at most `quota` concurrent; `getUserTasks` |
| FU3 | `completeTask`: finish early and free the quota slot immediately; `getOverdueAssignments`: reached `finishTime` without completion |

## base: CRUD

### Thought process
1. A `Map<String, Task> tasks` keyed by id is all that is needed; there is no uniqueness rule on names. It is a
   `LinkedHashMap`, so iterating it visits tasks in creation order (FU1 relies on that for ties).
2. `Task` holds just `name` and `priority`; the id is the map key.
3. `addTask`: id `"taskId" + (++created)`. `updateTask`: false if missing, else overwrite both fields
   (a no-op update still returns true). `getTask`: formatted string or `""`.
4. Edge cases: ids are exact strings (`taskid1` != `taskId1`); names may contain any characters (`"a b, c:d"`).

### Example
Test "ex": `addTask("deploy",3)` -> taskId1, `addTask("test",5)` -> taskId2, `addTask("deploy",3)` -> taskId3;
`getTask(taskId1)` = `name:deploy, priority:3`; `getTask(taskId99)` = `""`;
`updateTask(taskId1, "deploy-v2", 4)` = true -> `getTask(taskId1)` = `name:deploy-v2, priority:4`;
`updateTask(taskId99, ...)` = false.

### Complexity
Let n = number of tasks, s = name length.
- Time: every operation O(1) expected (plus O(s) to copy/format the name).
- Space: O(n · s).

## FU1: search and sorted listing

### Thought process
1. Both queries are "filter, sort by priority descending (ties: creation order), take the first k", so they share `top(ids, limit)`.
2. `searchTasks`: collect ids whose `name.contains(nameFilter)` (case-sensitive; `""` matches everything), then `top`.
3. `listTasksSorted`: `top` over all ids.
4. `top`: `limit <= 0` -> empty list; otherwise sort with
   `comparingInt(-priority)` and return a copy of the first `min(limit, size)`.
5. **Ties need no comparator:** the ids come from the `LinkedHashMap` in creation order and `List.sort` is stable, so
   equal priorities keep creation order and `taskId2` comes before `taskId10`. (Comparing the id strings would put
   `taskId10` first.)

### Example
Test "edge": 11 tasks `job1..job11`, priority 7 for job2 and job10, 1 otherwise.

| Call | Matches | Sorted (prio, creation n) | Result |
|---|---|---|---|
| `listTasksSorted(3)` | all | (7,2), (7,10), (1,1), (1,3), ... | `[taskId2, taskId10, taskId1]` |
| `searchTasks("", 2)` | all | same | `[taskId2, taskId10]` |
| `searchTasks("job1", 10)` | job1, job10, job11 | (7,10), (1,1), (1,11) | `[taskId10, taskId1, taskId11]` |
| `searchTasks("job", -5)` | | | `[]` |

After `updateTask(taskId11, "job11", 100)`, `listTasksSorted(2)` = `[taskId11, taskId2]`.

### Complexity
Let n = number of tasks, m = number of matches, s = name length, f = filter length.
- Time: `searchTasks` O(n · s · f) worst case for `contains` + O(m log m) sort; `listTasksSorted` O(n log n).
- Space: O(n) for the id list being sorted (plus the sort's buffer).

## FU2: users, assignments and quota

### Thought process
1. Data: `Map<String, User> users`; `User` has `quota` and `List<Assignment> assignments`;
   `Assignment(taskId, start, finish)` is active on the half-open interval `[start, end())`, `activeAt(t) = start <= t < end()`.
   `addUser` returns false for an existing id (the old quota stays).
2. `assignTask(ts, task, user, finish)` rejects if the task or user is unknown, then two checks:
   - **Same pair must not overlap**: for an existing assignment of the same task to the same user,
     overlap iff `a.start < finish && ts < a.end()`. Half-open, so `[10,20)` and `[20,30)` only touch and are allowed.
   - **Quota**: the number of active assignments at every moment of `[ts, finish)` plus 1 must stay `<= quota`.
3. Key observation for the quota check: the active count, as a function of time, only **increases at an interval's
   start**. So its maximum over `[ts, finish)` is reached at `ts` itself or at some existing start `a.start` with
   `ts < a.start < finish`. The code collects those candidate points and counts `activeAt(p)` at each.
   (Checking only `ts` is wrong: an assignment starting later inside the new interval can push the count over.)
4. `quota = 0` can never be satisfied (`0 + 1 > 0`). `getUserTasks(ts, user)` = tasks of assignments active at `ts`,
   in insertion order.

### Example
Test "edge", user `u` with quota 2:

| Call | Candidate points -> active count | Result |
|---|---|---|
| `assign(10, t1, u, 20)` | {10} -> 0 | true |
| `assign(15, t1, u, 25)` | same pair overlaps [10,20) | false |
| `assign(20, t1, u, 30)` | touches only; {20} -> 0 | true |
| `assign(0, t2, u, 100)` | {0}->0, {10}->1, {20}->1 (the two t1 intervals never overlap) | true |
| `assign(5, t3, u, 12)` | {5}->1 (t2), {10}->2 (t1,t2) -> 3 > 2 | false |
| `assign(0, t3, u, 10)` | {0}->1 (t2) | true (ends exactly when t1 starts) |
| `getUserTasks(9)` | | `[taskId2, taskId3]` |
| `getUserTasks(10)` | | `[taskId1, taskId2]` |

The example's case: alice (quota 2) has t1 `[10,20)` and t2 `[10,30)`; `assign(10, t3, alice, 15)`: at 10 the count is 2 -> false.

### Complexity
Let a = number of assignments of the user.
- Time: `assignTask` O(a) for the pair check + O(a) candidate points × O(a) counting = **O(a²)**; `getUserTasks` O(a); `addUser` O(1).
- Space: O(total assignments) persistent; O(a) temporary for the candidate points.

## FU3: complete early and overdue

### Thought process
1. Completing an assignment = moving its end earlier to the completion time. Add `Integer completedAt` (null = not
   completed) and change only `Assignment.end()` to `completedAt != null ? completedAt : finish`.
2. Because the quota check, `getUserTasks` and the same-pair overlap check all go through `end()` / `activeAt()`,
   **this one method is the only changed old code**; the two new methods sit on top of it.
3. `completeTask(ts, task, user)`: find the first not-completed assignment of that pair with `activeAt(ts)` and set
   `completedAt = ts`. So completing before the start, at/after `finish` (exclusive), or twice returns false.
4. `getOverdueAssignments(ts, user)`: assignments with `completedAt == null && finish <= ts`, in insertion order;
   the same task can appear more than once.
5. Choice: a completed assignment also uses its shortened interval in the same-pair overlap check, so the same task can
   be reassigned to the same user right after completion.

### Example
Test "ex", alice quota 2:

| t | Call | State | Result |
|---|---|---|---|
| 10 | assign t1 [10,20), t2 [10,30) | 2 active | true, true |
| 15 | `completeTask(t1)` | t1 end -> 15 | true |
| 15 | `completeTask(t1)` again | already completed | false |
| 16 | assign t3 [16,25) | at 16: only t2 active -> 1+1 <= 2 | true |
| 25 | `completeTask(t2)` | t2 active at 25 (finish 30) -> end 25 | true |
| 25 | `getOverdueAssignments` | t3: not completed, 25 <= 25 | `[taskId3]` |
| 30 | `getOverdueAssignments` | t2 completed, so still only t3 | `[taskId3]` |

Test "edge" ends with `getOverdueAssignments(19)` = `[taskId2, taskId1, taskId1]`: t2 `[12,15)`, t1 `[15,18)`, t1 `[18,19)`,
none completed (the first t1 `[10,12)` was completed and is excluded).

### Complexity
Let a = number of assignments of the user.
- Time: `completeTask` O(a); `getOverdueAssignments` O(a); `assignTask` still O(a²); `end()` O(1).
- Space: one extra field per assignment, O(1) each; O(total assignments) overall.

## Talking points
- The O(a²) quota check can be a sweep: collect `(start, +1)` and `(end, -1)` events of intervals overlapping the new one,
  sort (ends before starts at the same time, because intervals are half-open), and track the running max — O(a log a).
  With a `TreeMap<time, delta>` per user you get O(a) per query without sorting.
- Assignments are never deleted, so `a` grows forever; old ones (`end() <= now`) could be pruned for quota purposes, but
  `getOverdueAssignments` still needs non-completed expired ones — keep them in a separate list.
- `-priority` in the comparator overflows for `Integer.MIN_VALUE`; `Comparator.comparingInt(p).reversed()` or
  `Integer.compare(b, a)` avoids it.
- Search/list scan all tasks; for many queries, keep a `TreeSet` ordered by (priority desc, creation number) and update it on
  `updateTask` (remove, change, re-insert).
- Half-open intervals make "touching" intervals non-overlapping everywhere: pair check, quota and `completeTask` at `finish`.
