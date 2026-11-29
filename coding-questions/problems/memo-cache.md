# Design Durable Function Call Cache

用 LRU 缓存包一层函数调用（memoization）：同样的输入直接返回缓存的结果。参数和返回值都可以序列化成 JSON，
`func_name` 唯一标识一个函数。原题是 Python（`*args, **kwargs`），这里是 Java 版：
`callFunc(CachedFunction func, List<Object> args, Map<String, Object> kwargs)`。

| 版本 | 要求 | 类 |
|---|---|---|
| base | 实现 `createCacheKey(funcName, args, kwargs)`：确定、可哈希，kwargs 顺序不影响结果 | `FunctionCallCache` |
| FU1 | 持久化：每次访问往 `file_path` 追加一行 JSON；重启后重放日志，恢复缓存的值和 LRU 顺序 | `DurableFunctionCallCache` |

共享的辅助类（在 `src/memocache/`）：
- `CachedFunction`：被缓存的函数，`name()` 就是题目里的 `func_name`。
- `InMemoryFileSystem`：模拟的持久化存储，`appendLine` / `readLines`，在多个缓存对象之间共享。
- `Json`：一个很小的 JSON 实现。Java 没有内置 JSON；面试环境如果有 Jackson / Gson，直接用库即可
  （Jackson 打开 `ORDER_MAP_ENTRIES_BY_KEYS` 就能得到同样的规范形式）。

## 思路

- **base：key = `[funcName, args, kwargs]` 的规范 JSON**
  - `Json.stringify` 在每一层都按 key 排序 map，所以 kwargs（以及参数里嵌套的 map）顺序不影响结果。
  - JSON 自带类型和结构：`"1"` 和 `1` 不同；用一个三元素列表把 args 和 kwargs 分开，
    `f("a", page=1)` 和 `f("a", 1)` 也就不会撞上。用逗号拼接字符串做 key 会被 `"a,b"` 和 `"a","b"` 骗。
  - 结果是 `String`：不可变、可哈希，可以直接做 `HashMap` 的 key。
  - LRU 用 `LinkedHashMap(..., accessOrder = true)` + `removeEldestEntry`。
- **FU1：只追加的日志（write-ahead log 的思路）**
  - 每次访问（命中和未命中都算）追加一行 `{"key": <key>, "value": <结果>}`。写入代价只和这一条记录有关，
    跟缓存大小无关，满足"不能每次都把整个缓存重写一遍"。
  - 恢复：从旧到新重放。每条记录都把这个 key 挪到"最近使用"的位置（先 `remove` 再 `put`），
    所以最后一次出现决定它的值和位置；超过容量时 LRU map 自动淘汰。
  - 解析失败的行（写到一半就崩溃了）直接跳过，继续往下重放。
  - `file_path` 为空或 `file_system` 为 null 时，就是普通的内存缓存。

## 可以主动提的点

- 日志会一直变长。可以定期做 compaction：把当前缓存（最多 `capacity` 条，按 LRU 顺序）写成一个新文件，
  再替换旧日志；只在日志长度超过比如 `2 × capacity` 时做，摊下来每次操作仍然是 O(1)。
- 真实的持久化还要考虑每次追加后 `fsync`（或批量 fsync），以及用校验和发现损坏的行。
