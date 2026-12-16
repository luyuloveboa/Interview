# Biased Coin Random Number Generator

**Base:** `getRandom01Biased()` returns 0 with probability `p` (0 < p < 1). Implement `getRandom01Uniform()`, which returns independent fair bits.

**FU1:** using only `getRandom01Uniform()`, implement `getRandom0NUniform(n)`, which returns a uniform value in `0..n-1` (1 ≤ n ≤ 10⁶) and terminates with probability 1.

## Base: von Neumann trick
Flip twice. `P(01) = p(1−p) = P(10)`, so on a mismatch return the first flip. On `00` or `11`, discard both flips and retry.
- **Why the outputs are independent:** each output uses only its own fresh flips.
- **Cost:** expected flips per bit are `1 / (p(1−p))`, which is 4 at p = 0.5 and 6.25 at p = 0.2.
- **Pitfall:** take the flips as non-overlapping pairs. Sliding one flip at a time would correlate the outputs.

## FU1: rejection sampling
Let `k = bits(n−1)`. Read `k` fair bits as a number `x` in `[0, 2^k)`, and return `x` if `x < n`; otherwise retry.
- **Why it's uniform:** each value has probability `1/2^k` per round.
- **Cost:** because `2^k < 2n`, a round succeeds with probability above 1/2, so fewer than 2 rounds (`2k` bits) are expected.
- `n = 1` gives `k = 0` and returns 0 without drawing any bits.
- **Pitfall:** `x % n` is biased unless `n` is a power of two.

## 中文讲解
- **Base（冯·诺依曼）：** 每次抛两次硬币。`01` 和 `10` 的概率都是 `p(1−p)`，所以出现不同时返回第一次的结果；出现 `00` 或 `11` 就丢掉重抛。每个输出都用全新的两次抛掷，所以输出之间相互独立。期望抛掷次数是 `1/(p(1−p))`。
- **FU1（拒绝采样）：** 取 `k` 位公平随机位，拼成 `[0, 2^k)` 中的数 `x`，`x < n` 就返回，否则重来。每个值每轮的概率都是 `1/2^k`，所以均匀。因为 `2^k < 2n`，每轮成功率超过一半，期望少于两轮。不能用 `x % n`，除非 `n` 是 2 的幂，否则会有偏差。
