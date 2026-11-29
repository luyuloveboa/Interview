# Fault-Tolerant Work Queue

任务按 `taskIds` 顺序排在 ready 队列里。`reserve` 取出队首并给一个租约（lease），租约在 `now + leaseDuration`
到期（到期那一刻就已经无效）。租约内 `complete` 成功；`fail` 或到期则重试（还有次数就排回队尾）或进死信队列（DLQ）。
没有后台线程：**每个带 `now` 的方法先处理所有到期时间 ≤ now 的租约**，按到期时间、再按 token 排序。

| 版本 | 新增 |
|---|---|
| base | `reserve`、`complete`、`fail`、`getDeadLetterTaskIds` |
| FU1 | 依赖（DAG）：所有直接前置任务都成功完成后才变成 ready；一次完成放出多个任务时按 `taskIds` 顺序 |

## 思路

- **base**
  - 每个任务记状态、已用次数、当前 token 和到期时间。token 全局递增。
  - **到期顺序不需要堆**：所有租约都是 `now + leaseDuration`，而 `now` 不减，所以租约按发放顺序到期，
    这正好就是"到期时间、再 token"的顺序。用一个 FIFO 队列存发放过的租约即可。
  - 已经 complete / fail 的租约不从队列里删，**懒删除**：到期出队时只要它不再是这个任务的当前 token，就跳过。
  - `complete` / `fail` 只认当前 token，且 `now < expiresAt`。过期的 token 在 `expire(now)` 里已经被处理掉，
    再用就是 stale，返回 false 且不改任务。
  - 显式失败和到期走同一个 `retryOrDeadLetter()`。
- **FU1**：每个任务记"还差几个前置没完成"（入度）和后继列表。成功完成时给后继减一，减到 0 的收集起来、
  按 `taskIds` 里的下标排序后依次放进 ready 队列。失败、到期、进 DLQ 都不算完成，后继一直保持 blocked，
  不需要额外处理。复杂度 O(任务数 + 依赖数)。

## 容易错的地方

- 到期时间相同的多个租约，按 token 小的先处理，所以它先排回 ready 队列。
- 租约在 `expiresAt` 那一刻就无效了：`complete(..., now = expiresAt)` 返回 false。
- 被 blocked 的任务从来没有被 reserve 过，对它 `complete` 返回 false。
