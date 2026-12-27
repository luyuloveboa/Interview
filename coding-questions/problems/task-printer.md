# Task Manager with Child Tasks

**Company tags:** `Rippling`

Source: Rippling technical screen and onsite, reported on PracHub: [Task Manager: validated addTask and filtered, sorted printTasks with child tasks](https://prachub.com/interview-questions/task-manager-validated-addtask-and-filtered-sorted-printtasks-with-child-tasks) (Nov 2, 2026), [Order tasks and subtasks around parent due dates](https://prachub.com/interview-questions/order-tasks-and-subtasks-around-parent-due-dates) (Nov 7, 2026), and the AI-assisted variant [Filter, sort and deduplicate tasks](https://prachub.com/interview-questions/ai-assisted-coding-filter-sort-and-deduplicate-tasks-in-a-task-manager) (Nov 1, 2026).

An in-memory task manager in Java with `addTask(Task)` and `printTasks()`. A task is a record `(id, description, dueDate, isPriorityTask, createdDate, assignee, done, parentTaskId)`; `dueDate = -1` means no due date, `parentTaskId = 0` means no parent. The interviewer gives one test case and expects you to treat every input as possibly bad and write your own edge cases.

| Version | Requirement |
|---------|-------------|
| base | Part 1: validate and add; `printTasks` shows tasks with no assignee that are not done, ordered by due date (−1 last), priority first, created date; lines `id: desc` or `id: desc: parentId: parentDesc` |
| FU1 | Part 2: each printed task also prints its children, same filter and order, recursively (format proposed: two spaces of indent per level) |
| FU2 | Follow-ups: a child due strictly earlier than its parent prints before the parent, others after, with whole subtrees moving as blocks; `markDone` / `assign` on immutable records; cache `printTasks` between changes |

## base

One `validate` method holds every check, so the policy is consistent: throw `IllegalArgumentException` with the reason and store nothing. Rejected: `null` task, `id <= 0`, duplicate id (rejecting is safer than overwriting, which would silently change an earlier task), `null` or blank description, `dueDate < -1`, `createdDate <= 0` (not in the statement but a deliberate test point), negative parent, a task that is its own parent, a parent that was never added. The description is trimmed; a `null` or blank assignee means "no assignee".

One reusable comparator: due date with −1 mapped to `Long.MAX_VALUE`, then `!isPriorityTask` (false sorts first), then created date, then id as the final tie-break so equal tasks print in a fixed order. `printTasks` filters, sorts and formats: O(n log n). The parent's description is printed even when the parent itself is filtered out.

## FU1

Children are a list per parent built from `parentTaskId` when a task is added, so `parentTaskId` and the child lists can never disagree (the "how do you keep them consistent" follow-up). Because a parent must exist before its child, the links form a forest and there are no cycles to detect.

Top level = visible tasks whose parent is absent **or not visible**. Without that second clause, a visible subtask of a done or assigned parent would never print. A promoted task keeps the base `id: desc: parentId: parentDesc` line so the reader still sees where it belongs. Under each printed task, its visible children print with the same comparator, indented two spaces per level, as `id: desc`. Each visible task prints exactly once. The walk is an explicit stack of `(id, depth)`, so deep chains do not hit Java's recursion limit. O(n log n).

## FU2

The Rippling screen's display rule: each parent's subtree is one block; inside it, the child blocks whose child is due **strictly earlier** than the parent come first, then the parent, then the other child blocks (equal dates go after). No due date counts as later than any date, so a dated child of an undated parent goes first and an undated child goes after. The rule applies recursively, and a grandchild stays inside its own parent's block even when its date is far from the grandparent's. Output is flat (an early child sits above its parent, so indentation would mislead) and every line uses the base format.

The stack holds two kinds of steps: `EXPAND id` splits the visible children into before/after groups (each in comparator order) and pushes, in reverse, the after blocks, `EMIT id`, and the before blocks; `EMIT id` prints the line. A 100,000-deep chain of earlier children works with no recursion.

`markDone(id)` and `assign(id, who)` build a new record and replace the map entry (records stay immutable). Any change sets the cached output to `null`; `printTasks` rebuilds only when stale and returns a copy, so repeated prints of an unchanged list cost O(n) instead of O(n log n). A change that leaves the record equal (marking a done task done again) keeps the cache.

Not stated in the prompt (choices made here; confirm with the interviewer): reject vs. overwrite a duplicate id, throw vs. skip invalid input, `0` as "no parent", the child output format, and promoting children of hidden parents. A description containing `": "` makes the line ambiguous to parse back; trimmed text is printed as is. For the AI-assisted "deduplicate" part, duplicates likely mean the same normalised description and due date under different ids: state the key and keep the first-added copy, preserving order. Other follow-ups to talk through: with millions of tasks and frequent prints, keep a `TreeSet` of visible tasks ordered by the comparator and update it on each change; for dependencies (a task can start only after others finish), use Kahn's topological sort with a priority queue on the comparator, and report a cycle when fewer than n tasks come out. For the AI-assisted variant, state the tie, missing-value and duplicate rules before prompting, and add one test per rule (for example, an undated task must sort last), since a generated comparator often puts −1 first.

## Code

`src/taskprint/{base,fu1,fu2}/TaskManager.java`. Tests in `test/taskprint/`: the prompt-style example, −1 ordering, priority and created-date ties, id tie-break, trimming, every validation rule and that rejected tasks are not stored, parent shown when hidden, empty and all-filtered lists, nested and promoted children, visible grandchild of a hidden child promoted, a 3,000-deep indented chain, 50,000 siblings, before/after/equal placement, subtree blocks, recursion inside blocks, undated parent and child, done/assign with cache refresh, returned-list copy, a 100,000-deep chain, and a random forest where every visible task prints once.
