# Design Persistent Key-Value Store

只存字符串的 KV store，`shutdown()` 把整个状态写成**自定义二进制格式**存到 `Medium`（不能用 Java 序列化或 JSON），
`restore()` 读回来、完全替换内存里的数据。shutdown 之后 get / put 都要抛错。

| 版本 | 存储 |
|---|---|
| base | `Medium` 保存一个 blob |
| FU1 | 每个文件 / 分片最多 `sizeLimit` 字节，blob 要拆成多片存，读的时候按顺序拼回来 |

## 格式

```
[count: int]
[keyLength: int][key: UTF-8 bytes][valueLength: int][value: UTF-8 bytes]   × count
```

- 整数用大端 4 字节（`ByteBuffer`）。**长度按字节算**（UTF-8 编码之后），所以中文、emoji、空字符串、
  任何分隔符（`:`、`,`、`\n`、`\0`……）都能原样恢复——用长度前缀而不是分隔符，就不用转义。
- `restore()`：blob 为 null 或空 → 空 store；否则先清空再读。

## FU1

- 拆分放在 `InMemoryMedium(sizeLimit)` 里：`saveBlob` 按 `sizeLimit` 切成多片（整体替换上一次的所有分片），
  `getBlob` 按顺序拼接。**`KVStore` 一行都不用改**：它始终只读写一个逻辑上的字节流。
- 题目允许修改 `InMemoryMedium`；如果分片是真实的文件，可以用 `part-0000`、`part-0001`… 命名，
  或者额外写一个清单（分片数、总长度、校验和），读的时候就能发现缺片或损坏。

## 要提的点

- 为什么不用分隔符：键值本身可能包含任意字符，分隔符需要转义，长度前缀更简单也更快。
- 想更省空间可以用变长整数（varint）编码长度。
