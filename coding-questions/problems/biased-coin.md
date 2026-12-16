# Biased Coin Random Number Generator

**Base:** `getRandom01Biased()` returns 0 with probability `p` (0 < p < 1). Implement `getRandom01Uniform()`, which returns independent fair bits.

**FU1:** using only `getRandom01Uniform()`, implement `getRandom0NUniform(n)`, which returns a uniform value in `0..n-1` (1 ≤ n ≤ 10⁶) and terminates with probability 1.

## Base: von Neumann trick
Flip twice. `P(01) = p(1−p) = P(10)`, so on a mismatch return the first flip. On `00` or `11`, discard both flips and retry.
- **Why the outputs are independent:** each output uses only its own fresh flips.
- **Cost:** expected flips per bit are `1 / (p(1−p))`, which is 4 at p = 0.5 and 6.25 at p = 0.2.
- **Pitfall:** take the flips as non-overlapping pairs. Sliding one flip at a time would correlate the outputs.

## FU1: rejection that reuses the leftover (Fast Dice Roller)
Keep a value `v` that is uniform in `[0, c)`, starting with `v = 0, c = 1`.
- One fair coin doubles the range: `2v + coin` is uniform in `[0, 2c)`.
- Once `c ≥ n`: if `v < n`, return it. Otherwise `v − n` is still uniform in `[0, c − n)`, so keep it instead of starting over.
- **Why it's uniform:** by that invariant, whenever we return, `v` is uniform in `[0, n)`.
- **Cost:** about log₂ n coins per draw. For n = 513 that is about 11, versus about 20 when every rejection starts fresh with 10 new bits.
- `n = 1` returns 0 without a coin. `c < 2n ≤ 2·10⁶`, so `long` can't overflow.
- **Pitfalls:** `x % n` is biased unless `n` is a power of two. Halving the range by coin flips is biased when the range has odd size.

**In the interview:** "I keep `v` uniform in `[0, c)`. Each coin doubles the range. When the range covers `n`, I return `v` if it's below `n`. Otherwise `v − n` is still uniform in the leftover range, so I keep it instead of starting over. It's correct by that invariant, and it uses about log₂ n coins."

## 中文讲解
- **Base（冯·诺依曼）：** 每次抛两次硬币。`01` 和 `10` 的概率都是 `p(1−p)`，所以出现不同时返回第一次的结果；出现 `00` 或 `11` 就丢掉重抛。每个输出都用全新的两次抛掷，所以输出之间相互独立。期望抛掷次数是 `1/(p(1−p))`。
- **FU1（拒绝时保留剩余随机性）：** 维护 `v` 在 `[0, c)` 上均匀，初始 `v = 0, c = 1`。每抛一枚公平硬币，`v = 2v + coin`、`c = 2c`，范围翻倍且仍然均匀。当 `c ≥ n` 时：`v < n` 就返回；否则 `v − n` 在 `[0, c − n)` 上仍然均匀，保留下来继续用，而不是从头再来。根据这个不变量，返回时 `v` 在 `[0, n)` 上均匀。每次大约用 log₂ n 枚硬币（n = 513 时约 11 枚，每次拒绝都从头开始则约 20 枚）。不能用 `x % n`，除非 `n` 是 2 的幂。
