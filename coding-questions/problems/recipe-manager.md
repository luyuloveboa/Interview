# Design Recipe Management System

菜谱的增删改查。菜谱名不区分大小写唯一；id 是 `recipe1`、`recipe2`……，删除后不复用。

| 版本 | 新增 |
|---|---|
| base | `addRecipe`、`getRecipe`、`updateRecipe`、`deleteRecipe` |
| FU1 | `searchRecipesByIngredient`（整串、不区分大小写匹配）、`listRecipes("ingredient_count" / "name")` |
| FU2 | `addUser`、`editRecipe(userId, ...)`：注册用户可以编辑任何菜谱 |
| FU3 | `versionRecipe`（编辑历史）、`rollbackRecipe(id, version)`：恢复到某个版本，并记一条新版本 |

## 思路

- **base**：`Map<id, Recipe>` + `Map<小写名字, id>`，名字查重 O(1)。
  `updateRecipe` 走一个私有的 `apply()`：新名字只允许跟自己冲突（同名不同大小写也算自己）。
  存列表时复制一份，调用方之后再改自己的列表也不会影响已存的菜谱。
- **FU1**：查询时扫一遍再排序。id 的比较按数字后缀，所以 `recipe2 < recipe10`。
  按名字排序用原始名字的字典序（`'Z' < 'a'`）。
- **FU2**：一个 `Set<userId>`，`editRecipe` = 用户已注册 && `apply()`。
- **FU3**：`apply()` 多一个 `editor` 参数（`"system"`、userId 或 `"rollback"`），成功时追加一个 `Version` 对象。
  rollback 就是用目标版本的内容再调用一次 `apply(..., "rollback")`，所以名字冲突检查、追加新版本都是现成的。
  - 历史存成对象，只在 `versionRecipe` 里格式化成字符串；不要靠拆分格式化后的字符串来恢复，
    名字里有 `:` 就会拆错。
  - 历史放在 `Recipe` 里，删除菜谱时一起删掉，题目要求删除后视为不存在。

## 可以主动提的点

- 每次搜索和列表都要扫全部菜谱。调用次数很多时，可以维护 `Map<小写配料, Set<id>>` 的倒排索引，
  以及两个按排序规则组织的 `TreeSet`；代价是增、改、删时都要同步更新。
- 失败的 update / edit / rollback 不产生新版本。
