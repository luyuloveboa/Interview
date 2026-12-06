# Design IP Range Iterator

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
2. **Key observation:** an IPv4 address *is* a 32-bit unsigned integer. Convert once, iterate on the integer, format
   on output. Java `int` is signed, so store it in a `long` — then going past `2³² − 1` is just a bigger number, not an
   overflow, and `hasNext()` becomes a simple comparison.
3. **Design** (`IPv4Iterator`):
   - `MAX = (1L << 32) - 1` (= 255.255.255.255), field `long cur`.
   - `parse(ip)`: for each octet `v = (v << 8) | Integer.parseInt(part)`.
   - `format(v)`: `(v >>> 24 & 255) + "." + (v >>> 16 & 255) + "." + (v >>> 8 & 255) + "." + (v & 255)`.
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
2. **Think in blocks, not bitmasks:** the block has `size = 1L << (32 - n)` addresses and starts at a multiple of
   `size`. `size` is a `long`, so `/0` (2³² addresses) needs no special case.
3. **Range:** `cur = parse(ip) / size * size` (round down to the block start = the network address; host bits in
   the input are dropped); `last = cur + size - 1`. `hasNext()` = `cur <= last`; `next()` returns `format(cur)` and
   `cur += step` (a `long`, so a block at the very top of the space can't overflow).
4. **Edge cases:** `/32` → one address; `/31` → two; `/0` → whole space from `0.0.0.0`; step larger than the block →
   just the network address.

### Example
`new CIDRIterator("192.168.1.0/28", 3)`:

| Item | Value |
|---|---|
| size | `1L << (32 - 28)` = 16 |
| network (`cur`) | `192.168.1.0 / 16 * 16` = `192.168.1.0` |
| `last` | `cur + 15` = `192.168.1.15` |
| outputs | `.0`, `.3`, `.6`, `.9`, `.12`, `.15`; then `cur = .18 > last` → `hasNext() = false` |

Host bits cleared: `("192.168.1.77/24", 100)` → network `192.168.1.0`, last `.255` → `.0`, `.100`, `.200`, done.

### Complexity
- Time: constructor O(L); `hasNext`, `next` O(1).
- Space: O(1).

## FU3: IPv6 (128-bit) with a step

### Thought process
1. 128 bits do not fit in a `long`, so use `BigInteger` (`MAX = 2¹²⁸ − 1`). (Alternative: two `long`s, high/low, with
   manual unsigned carry — faster but more error-prone.)
2. **Parse:** the format is 8 segments × 4 hex digits, so `startIp.replace(".", "")` is a 32-hex-digit number →
   `new BigInteger(hex, 16)`.
3. **Format:** `String.format("%032x", cur)` pads to 32 lowercase hex digits; insert a `.` every 4 characters.
4. `hasNext()` = `cur.compareTo(MAX) <= 0`; `next()` formats, then `cur = cur.add(step)`.
5. **Assumption:** each input segment has exactly 4 hex digits (zero-padded), as in the problem. A compressed form
   (`0.0.1` or `::`) would need per-segment parsing.

### Example
`new IPv6Iterator("0000.0000.0000.0000.0000.0000.0000.ffff", 1)`:

| `next()` # | `cur` (hex) | Output |
|---|---|---|
| 1 | `0x...0000ffff` | `0000.0000.0000.0000.0000.0000.0000.ffff` |
| 2 | `0x...00010000` (carry by `add`) | `0000.0000.0000.0000.0000.0000.0001.0000` |

Problem example: `ffff.(×7).fffd`, step 1 → `...fffd`, `...fffe`, `...ffff`, then `cur = 2¹²⁸ > MAX` → done.

### Complexity
- Time: constructor O(L) (L ≤ 39 chars); `hasNext` O(1); `next` O(1) — fixed 128-bit `BigInteger` add and
  32-character formatting.
- Space: O(1).

## Talking points
- Treat addresses as integers; do arithmetic on numbers and convert only at the boundary (parse / format).
- Use a wider type than the address (`long` for IPv4, `BigInteger` for IPv6) so stepping past either end is just a
  failed comparison, never an overflow — critical when `step` is close to `Integer.MAX_VALUE`.
- Pitfalls: `int` shift by 32 is a no-op (`1 << 32 == 1`, so compute the `/0` block size in `long`); the bitmask
  version (`mask = (MAX << (32 - n)) & MAX`, `cur = ip & mask`, `last = cur | ~mask & MAX`) is equivalent but has
  more places to go wrong; printing leading zeros (`010.000.000.009` must become
  `10.0.0.9`); signed `int` for octets ≥ 128; `>>>` vs `>>` when formatting.
- Every `next()` throws `NoSuchElementException` when `!hasNext()` (all four iterator kinds, tested), instead of
  returning a wrapped or out-of-range address; implementing `java.util.Iterator<String>` is then a one-line change.
- IPv6 without `BigInteger`: keep `hi`/`lo` longs and use `Long.compareUnsigned` / carry when `lo + step` wraps.
