# Cloud Storage System

扁平的文件存储：没有目录，`/` 只是名字里的普通字符，每个名字就是一个文件。

| 版本 | 新增 |
|---|---|
| base | `addFile(name, size)`、`copyFile(from, to)`、`getFileSize(name)`（不存在返回 -1） |
| FU1 | `findFile(prefix, suffix)`：返回 `"name(size)"`，大小降序，相同大小按名字字典序 |
| FU2 | 多用户：`addUser(userId, capacity)`、`addFileBy(userId, name, size)` 返回剩余容量、`updateCapacity` 超了就删最大的文件；`addFile` 算 `"admin"` 的，不限容量；`copyFile` 保留 owner |
| FU3 | `compressFile(userId, name)`：换成 `name.COMPRESSED`，大小减半；`decompressFile(userId, name.COMPRESSED)`：还原，大小翻倍 |

## 思路

- **base**：`Map<name, FileInfo>`。复制就是用新名字放一份同样大小的。
- **FU1**：题目说扫描全部文件就可以：过滤 `startsWith(prefix) && endsWith(suffix)`，再用 `BY_SIZE_DESC`（大小降序、名字升序）排序。
- **FU2**
  - `FileInfo` 加 `owner`。`User` 存 `capacity`、`used`，再加一个按 `BY_SIZE_DESC` 排序的 `TreeSet<FileInfo>`。
  - 所有增删都走 `put()` / `remove()` 两个方法，`files`、用户的 `used` 和 `TreeSet` 一起更新，不会漏掉。
  - `"admin"` 不放进 `users`：`users.get(owner) == null` 就是 admin，不检查容量。
  - `copyFile` 的副本归原文件的 owner，所以要检查 owner 的剩余容量（样例里第二次复制失败就是这个原因）。
  - `updateCapacity`：`while (used > capacity) remove(files.first())`，每删一个 O(log n)。
- **FU3**：压缩 = `remove(name)` + `put(name.COMPRESSED, size / 2)`；解压反过来。
  压缩只会变小，所以一定放得下；解压要多用 `size`（压缩后的大小）的空间，放不下或者原名已存在就失败。

## 题目没说清楚、代码里的选择

- `"admin"` 不是普通用户：`addUser("admin")` 返回 false；`addFileBy`、`updateCapacity`、`compressFile`、`decompressFile` 用 `"admin"` 都返回 -1（剩余容量没法用 int 表示"无限"）。admin 的文件只能用 `addFile` 加，也不能压缩。
- 容量是"总大小 ≤ capacity"，正好用满可以，剩余 0。
- `compressFile` 时如果 `name.COMPRESSED` 已经存在（比如复制出来的），返回 -1，不覆盖。
- `decompressFile` 的名字不以 `.COMPRESSED` 结尾时返回 -1（题目保证不会发生）。
- 题面里 `getFilesize` 和 `getFileSize` 两种写法都有，代码用 `getFileSize`。
- 名字区分大小写；前缀和后缀可以重叠（`findFile("/ab", "b")` 能匹配 `/ab`）。
- FU1 写的大小上限是 2×10⁹，超过 int；方法签名是 int，所以按 int 处理，用户的总用量用 long 存。
