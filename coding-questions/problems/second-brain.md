# Design Note-Taking System (SecondBrainSystem)

内存里的笔记系统。标题不区分大小写唯一、不能为空；id 是 `note1`、`note2`……，删除后不复用。
`getNote` 返回 `"<noteId>|<title>|<content>|<createdAt>|<updatedAt>|<workspace>"`。

| 版本 | 新增 |
|---|---|
| base | `createNote`、`getNote`、`updateNote`、`deleteNote` |
| FU1 | 双向链接：一整行正好是 `[[title]]` 才算链接；`getOutgoingLinks`、`getIncomingLinks`（查询时解析，排除自己） |
| FU2 | 工作区：`createWorkspace`（容量）、`moveToWorkspace`、`getWorkspaceNotes`；`"default"` 表示未分配 |
| FU3 | `mergeNotes(target, source)`：内容拼接，链接到 source 的改为链接到 target；`getNoteAt`：历史状态 |

## 思路

- **base**：`Map<id, Note>` + `Map<小写标题, id>`，标题查重 O(1)。更新时新标题只允许跟自己冲突。
- **FU1**：链接在**查询时**解析（`resolve(title)`），所以改名、删除之后结果自动正确，不需要维护链接表。
  `links(note)` 逐行找 `[[...]]`，解析、去重、去掉自己；出链就是它，入链 = 其他笔记的 `links()` 里包含我。
  结果按 noteId **字符串**排序（`note10 < note2`，题目说的是 lexicographically）。
- **FU2**：每个工作区存容量和成员集合；笔记上记当前工作区（默认 `"default"`）。
  - 移到 `"default"` 总是成功（笔记存在的话）；已在目标工作区、目标不存在、目标满了都返回 false。
  - 删除笔记时自动退出工作区，释放容量。
  - `createWorkspace("default")` 返回 false：`"default"` 不是真的工作区。
- **FU3**
  - 合并：`resolve()` 先查真实标题，查不到再查一个"合并别名" `Map<小写标题, id>`。合并时把 source 的标题指向 target，
    之前指向 source 的别名也改指 target（A 并进 B、B 再并进 C，`[[A]]` 会指向 C）。
    被合并掉的标题仍然被占用：`createNote`、`updateNote` 用 `resolve(title) != null` 查重（真实标题或仍有效的别名）。target 被删除后，它的别名不再解析，这些标题也就可以再用了。
  - 历史：每个 noteId 一个 `TreeMap<时间, Version>`，创建、修改、移动工作区、合并、删除都写一条（删除写 null），
    `floorEntry(at)` 查询。`Version` 是不可变快照，字符串直接共享，不复制内容。
    **移动工作区也要记录**，因为 `getNoteAt` 返回的状态里有工作区。

## 题目没说清楚、代码里的选择

- 链接里的标题是原样比较（不 trim）：`[[ alpha ]]` 不匹配 `alpha`；`[[alpha]] `（行尾有空格）也不算链接。
- 被合并掉的标题归 target 所有，不能再用来创建或改名（官方样例：merge 之后 `createNote("Note B")` 返回 `""`）；target 删除后才释放。
