# Design Worker Management System (OfficeManager)

记录员工进出办公室，统计工作时长和薪资。`registerWorker` 的时间戳递增：在外面就是进入，在里面就是离开。
只有离开后（完整的一段）才计入时长和薪资。

| 版本 | 新增 |
|---|---|
| base | `addWorker`、`registerWorker`、`get`（总时长） |
| FU1 | `topNWorkers(n, position)`：时长降序、id 升序，`"id1(t1), id2(t2)"` |
| FU2 | `promote`：新职位和薪资从 startTimestamp 之后**第一次进入**开始生效；`calcSalary(start, end)` |
| FU3 | `setDoublePaid(start, end)`：这段时间双倍工资，重叠的只算双倍 |

## 思路

- **base**：每个员工记 `enteredAt`（null = 不在办公室）和完成的总时长。
- **FU1**：按职位过滤后排序。排名用的时长走 `rankTime()`，base/FU1 是总时长。
- **FU2**
  - 晋升先存成"待生效"（pending）；进入办公室时如果 `timestamp >= startTimestamp` 就生效：换职位、换薪资、
    当前职位的时长清零。还有待生效的晋升时再调用 `promote` 返回 `invalid_request`。
  - `topNWorkers` 只看**当前职位**的时长（`rankTime()` 改成 `positionTime`，FU2 唯一改动的旧代码）；`get` 仍然是所有职位的总时长。
  - 每段完成的 session 存 `{start, end, 当时的薪资}`；`calcSalary` 对每段取和 `[start, end]` 的交集长度 × 薪资。
- **FU3**：计算时把双倍时段排序合并成不重叠的区间，每段 session 跟它们的交集再付一遍薪资。

## 题目里有问题的地方

- FU1 例子第一次 `topNWorkers` 的输出逗号后有两个空格，其他输出都是一个；代码统一用 `", "`。
- FU3 例子的 Input 两行是乱的（重复了 FU2 的输出），测试按它的解释重建了操作序列。
- "没有任何该职位员工有时间记录时返回空串"这句有歧义；FU2 的例子 `John(0)` 说明 0 时长的员工也要列出，
  所以代码只在没有这个职位的员工时返回 `""`。
