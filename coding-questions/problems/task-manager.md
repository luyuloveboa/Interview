# Design a Task Assignment System

任务的增改查，id 是 `taskId1`、`taskId2`……（同名同优先级也各有 id）。

| 版本 | 新增 |
|---|---|
| base | `addTask`、`updateTask`、`getTask`（`"name:<name>, priority:<priority>"`） |
| FU1 | `searchTasks(nameFilter, maxResults)`（区分大小写的子串）、`listTasksSorted(limit)`：优先级降序，再按创建顺序 |
| FU2 | `addUser(userId, quota)`、`assignTask(taskId, userId, finishTime)`：区间 `[timestamp, finishTime)`，受同时进行数 quota 限制；`getUserTasks` |
| FU3 | `completeTask`：提前完成并立即释放 quota；`getOverdueAssignments`：到期仍未完成的 |

## 思路

- **base**：`Map<id, Task>`，`Task` 记创建序号 `num`（排序时 `taskId2` 排在 `taskId10` 前面）。
- **FU1**：过滤后排序取前 n 个，两个方法共用一个 `top(ids, limit)`。
- **FU2**
  - 同一个 (task, user) 的区间不能重叠：`a.start < finish && start < a.end()`（半开区间，首尾相接不算重叠）。
  - quota：新区间里最忙的时刻，一定在新区间的起点或者某个已有分配的起点上（区间计数只在起点增加）。
    所以只检查这些点上有多少个分配在进行中，+1 后不能超过 quota。quota 0 永远分配不了。
- **FU3**：完成一个分配 = 把它的结束时间提前到完成时刻。`Assignment.end()` 改成"完成了就是 `completedAt`，
  否则是 `finishTime`"，quota 检查、`getUserTasks`、同对重叠检查都用 `end()`，**所以 FU3 只改了这一个方法**，
  再加两个新方法。过期 = 未完成且 `finishTime <= timestamp`，同一个任务可以出现多次。

## 题目没说清楚、代码里的选择

- 已完成的分配在"同一 (task, user) 不能重叠"的检查里也按提前后的区间算：完成之后可以马上再分配同一个任务。
