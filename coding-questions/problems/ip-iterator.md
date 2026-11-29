# Design IP Range Iterator

| 版本 | 新增的类 |
|---|---|
| base | `IPv4Iterator(startIp)`：从 startIp 一直往上到 `255.255.255.255` |
| FU1 | `ReverseIPv4Iterator(endIp, step)`：往下，每次减 step，到 `0.0.0.0` 为止 |
| FU2 | `CIDRIterator(cidr, step)`：从网络地址开始，在这个 CIDR 块里每次加 step |
| FU3 | `IPv6Iterator(startIp, step)`：8 段 4 位十六进制，128 位，每次加 step |

每个版本的目录里包含之前所有的类（不改动），再加一个新类。

## 思路

- 把地址当成一个整数：IPv4 是 32 位无符号数，用 `long` 存。`parse` 每段左移 8 位拼起来；`format` 右移取每个字节。
  用 `long` 的好处是越界不会溢出：`cur++` 超过 `2³² - 1`、`cur -= step` 变成负数，都只是 `hasNext()` 变成 false。
- **FU2**：前缀 n 的掩码是左边 n 个 1：`(MAX << (32 - n)) & MAX`（n = 0 时掩码是 0，单独处理，
  因为 Java 里移位 32 位等于不移）。网络地址 = `ip & mask`（输入的主机位会被清掉），最后一个地址 = `network | ~mask`。
- **FU3**：128 位超过 `long`，用 `BigInteger`。解析时去掉点、按十六进制读；输出时 `%032x` 补齐 32 位再每 4 位加一个点。

## 容易错的地方

- `/0`：移位 32 位在 Java 里不起作用，要单独处理。
- 输出不要前导零（`10.0.0.9`，不是 `010.000.000.009`）。
- step 很大（接近 `Integer.MAX_VALUE`）时，`int` 加法会溢出，所以游标用 `long` / `BigInteger`。
