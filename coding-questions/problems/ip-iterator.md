# Design IP Range Iterator

**Company tags:** `OpenAI`

Design iterators (`hasNext()` / `next()`) that walk IP addresses given as strings. The first address returned is the
start address itself; iteration stops at the edge of the address space (or of the CIDR block). Output addresses are
in canonical form (IPv4 octets without leading zeros; IPv6 as 8 dot-separated 4-hex-digit lowercase segments).

| Version | New class |
|---|---|
| base | `IPv4Iterator(startIp)`: from `startIp` upward by 1 through `255.255.255.255` |
| FU1 | `ReverseIPv4Iterator(endIp, step)`: downward by `step`, stopping before going below `0.0.0.0` |
| FU2 | `CIDRIterator(cidr, step)`: from the block's network address upward by `step`, within the block |
| FU3 | `IPv6Iterator(startIp, step)`: 128-bit addresses `hhhh.hhhh.(×8)`, upward by `step` |

Each version's directory contains all earlier classes unchanged (`src/ipiterator/fuN/`) plus the new one.

## base: IPv4 forward iterator

### Thought process
1. **Naive:** keep four octets and increment the last one with manual carry (255 → 0, carry left). It works but the
   carry logic is fiddly and gets worse with steps and blocks.
2. **Key observation:** an IPv4 address *is* a number: a 4-digit number in **base 256** (each octet is one digit). Convert once, iterate on the integer, format
   on output. Java `int` is signed, so store it in a `long` — then going past `2³² − 1` is just a bigger number, not an
   overflow, and `hasNext()` becomes a simple comparison.
3. **Design** (`IPv4Iterator`):
   - `MAX = 256L * 256 * 256 * 256 - 1` (= 4294967295 = 255.255.255.255), field `long cur`.
   - `parse(ip)`: like reading decimal digits (`"123"` = `(1*10 + 2)*10 + 3`): for each octet `v = v * 256 + octet`.
   - `format(v)`: the reverse, peeling digits off the right: `v % 256` is the last octet, `v /= 256` drops it;
     repeat 4 times and join with `.`. No bit operations needed (they would be `<< 8`, `>>> 8`, `& 255`).
   - `hasNext()` = `cur <= MAX`; `next()` = `format(cur++)`.
4. **Edge cases:** input octets with leading zeros (`"010.000.000.009"`) parse fine and are printed as `10.0.0.9`;
   octets ≥ 128 are fine because of the `long`; starting at `255.255.255.255` yields exactly one address.
   `next()` checks `hasNext()` first and throws `NoSuchElementException` past the end, like `java.util.Iterator`.

### Example
`new IPv4Iterator("1.2.3.255")`:

| Step | `cur` (decimal) | Computation | Output |
|---|---|---|---|
| parse | 16909311 | 1·2²⁴ + 2·2¹⁶ + 3·2⁸ + 255 | |
| `next()` | 16909311 → 16909312 | format | `1.2.3.255` |
| `next()` | 16909312 → 16909313 | 16909312 = 1·2²⁴ + 2·2¹⁶ + 4·2⁸ + 0 | `1.2.4.0` (carry handled by arithmetic) |

Problem example: `"255.255.255.253"` → `.253`, `.254`, `.255`, then `cur = 2³²` > `MAX` → `hasNext() = false`.

### Complexity
L = length of the input string (≤ 15).
- Time: constructor O(L); `hasNext` O(1); `next` O(1) (fixed 4 octets).
- Space: O(1).

## FU1: reverse with a step

### Thought process
1. Same integer view (reuses `IPv4Iterator.parse` / `format`); `cur` starts at `parse(endIp)`, `next()` returns
   `format(cur)` then `cur -= step`.
2. Because `cur` and `step` are `long`, going below 0 just makes `cur` negative: `hasNext()` = `cur >= 0`.
   With `int`, `cur - step` could wrap around and never terminate correctly.
3. **Edge cases:** ending exactly at `0.0.0.0` (it is returned); a step that would jump below 0 stops before it;
   `step` up to `Integer.MAX_VALUE`.

### Example
`new ReverseIPv4Iterator("255.255.255.255", Integer.MAX_VALUE)` (step = 2147483647):

| `next()` # | `cur` before | Output | `cur` after |
|---|---|---|---|
| 1 | 4294967295 | `255.255.255.255` | 2147483648 |
| 2 | 2147483648 = 2³¹ | `128.0.0.0` | 1 |
| 3 | 1 | `0.0.0.1` | −2147483646 → `hasNext() = false` |

Problem example: `("10.0.0.5", 2)` → `10.0.0.5`, `10.0.0.3`, `10.0.0.1`, ...

### Complexity
- Time: constructor O(L); `hasNext`, `next` O(1).
- Space: O(1).

## FU2: CIDR block with a step

### Thought process
1. `"a.b.c.d/n"` means: the first n bits are the network; the block is every address sharing those bits.
2. **Think in blocks, not bitmasks:** the block has `size = 2^(32 - n)` addresses (a loop: `size *= 2`, `32 - n` times)
   and starts at a multiple of `size`. `size` is a `long`, so `/0` (2³² addresses) needs no special case.
3. **Range:** `cur = parse(ip) / size * size` (round down to the block start = the network address; host bits in
   the input are dropped); `last = cur + size - 1`. `hasNext()` = `cur <= last`; `next()` returns `format(cur)` and
   `cur += step` (a `long`, so a block at the very top of the space can't overflow).
4. **Edge cases:** `/32` → one address; `/31` → two; `/0` → whole space from `0.0.0.0`; step larger than the block →
   just the network address.

### Example
`new CIDRIterator("192.168.1.0/28", 3)`:

| Item | Value |
|---|---|
| size | `2^(32 - 28)` = 16 |
| network (`cur`) | `192.168.1.0 / 16 * 16` = `192.168.1.0` |
| `last` | `cur + 15` = `192.168.1.15` |
| outputs | `.0`, `.3`, `.6`, `.9`, `.12`, `.15`; then `cur = .18 > last` → `hasNext() = false` |

Host bits cleared: `("192.168.1.77/24", 100)` → network `192.168.1.0`, last `.255` → `.0`, `.100`, `.200`, done.

### Complexity
- Time: constructor O(L); `hasNext`, `next` O(1).
- Space: O(1).

## FU3: IPv6 (128-bit) with a step

### Thought process
1. 128 bits do not fit in a `long`. Instead of one big number, keep the address as **8 numbers**: `int[] seg`,
   one per segment, each 0..65535. That is an 8-digit number in **base 65536**, the same idea as IPv4 being base 256,
   just kept as separate digits. (Alternatives: `BigInteger`, or two `long`s with unsigned compare and manual carry.)
2. **Parse:** split on `.`, `seg[i] = Integer.parseInt(part, 16)` (`"00ff"` -> 255).
3. **Format:** `String.format("%04x", seg[i])` pads each segment to 4 lowercase hex digits; join with `.`.
4. **Step = column addition on paper:** start at the rightmost segment with `carry = step`;
   `sum = seg[i] + carry`, keep `sum % 65536` in the segment, move `sum / 65536` one segment left; stop when the
   carry is 0. `carry` and `sum` are `long`s, so `65535 + Integer.MAX_VALUE` can't overflow.
5. **End:** a carry left over after the leftmost segment means the next address is past `ffff.(×8)`, so set
   `done = true`. `hasNext()` = `!done`. No `MAX` constant needed.
6. **Assumption:** each input segment has exactly 4 hex digits (zero-padded), as in the problem. A compressed form
   (`::`) would need extra parsing.

### Example
`new IPv6Iterator("0000.0000.0000.0000.0000.0000.0000.ffff", 1)`:

| `next()` # | Output | Addition after it |
|---|---|---|
| 1 | `0000.0000.0000.0000.0000.0000.0000.ffff` | seg[7]: 65535 + 1 = 65536 -> keep 0, carry 1; seg[6]: 0 + 1 = 1, carry 0 |
| 2 | `0000.0000.0000.0000.0000.0000.0001.0000` | seg[7]: 0 + 1 = 1, carry 0 |

Problem example: `ffff.(×7).fffd`, step 1 → `...fffd`, `...fffe`, `...ffff`; adding 1 to `ffff.(×8)` carries
through all 8 segments and out of the leftmost one → `done`.

### Complexity
- Time: constructor O(L) (L ≤ 39 chars); `hasNext` O(1); `next` O(1): at most 8 segments to add, 8 to format.
- Space: O(1) (8 ints).

## Talking points
- Treat addresses as integers; do arithmetic on numbers and convert only at the boundary (parse / format).
- Never let the address overflow: IPv4 uses a wider type (`long`), IPv6 detects a carry out of the top segment, so
  stepping past either end is just "done", never a wrapped address — critical when `step` is close to
  `Integer.MAX_VALUE`.
- Pitfalls: compute the `/0` block size (2³² addresses) in a `long`, not an `int`; the bitmask
  version (`mask = (MAX << (32 - n)) & MAX`, `cur = ip & mask`, `last = cur | ~mask & MAX`) is equivalent but has
  more places to go wrong; printing leading zeros (`010.000.000.009` must become
  `10.0.0.9`); signed `int` for octets ≥ 128. Plain `* 256`, `/ 256`, `% 256` on a `long` avoids the shift
  pitfalls entirely (`1 << 32 == 1` for an `int`, `>>>` vs `>>`).
- Every `next()` throws `NoSuchElementException` when `!hasNext()` (all four iterator kinds, tested), instead of
  returning a wrapped or out-of-range address; implementing `java.util.Iterator<String>` is then a one-line change.
- IPv6 alternatives: `BigInteger` (`new BigInteger(hex, 16)`, `add`, `compareTo(MAX)`) is shortest if you know the API;
  two `long`s (`hi`/`lo`) need `Long.compareUnsigned` and a carry when `lo + step` wraps. The 8-segment array needs
  neither: just `%` and `/`.
