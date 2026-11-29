# Snapshot Social Graph

`follow` / `unfollow` 改的是当前工作状态；`createSnapshot()` 拍一个快照（id 从 0 开始）；之后可以查任何一个旧快照里的关注关系。
提示里说要能高效处理"成千上万个快照"。

| 版本 | 新增 |
|---|---|
| base | `isFollowing(follower, followee, snapId)` |
| FU1 | `getFollowers(user, snapId)`、`getFollowees(user, snapId)` |
| FU2 | `recommendUsers(user, snapId, k)`：朋友的朋友，按"被我关注的人里有几个关注了他"打分 |

## 思路

- **base：和 LeetCode 1146 Snapshot Array 一样的思路**
  - 每条关注边一个 `TreeMap<版本, 是否关注>`。修改写在**当前版本**（= 下一个快照的 id）上，同一版本里多次修改，最后一次为准。
  - `createSnapshot()` 只是计数器加一，O(1)，不复制任何东西。
  - `isFollowing(snapId)` = 这条边的 `floorEntry(snapId)`，O(log 修改次数)。
  - 不存在（还没创建）的快照返回 false。
- **FU1**：同一份历史再从被关注者一侧建一个索引（`in`），两边共享同一个 `TreeMap`，不复制。
  查询时遍历这个用户所有"曾经有过"的边，用 `floorEntry` 判断那个快照时是否存在。
- **FU2**：取 `userId` 在该快照的关注列表 F；对 F 里每个人，再取他们的关注列表，候选人计数加一；
  排除自己和已经在 F 里的；按分数降序、id 升序取前 k 个。

## 可以主动提的点

- 每次查询要扫"曾经有过"的边，边被反复关注、取关很多次也只占一项（历史在 `TreeMap` 里）。
- 如果边特别多、查询特别频繁，可以给每个用户的邻接表也做成"版本化"的结构，但对 10⁵ 次调用没有必要。
