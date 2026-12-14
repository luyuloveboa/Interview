# Card Range Obfuscation

**Company tags:** `Stripe`

Source: Stripe online assessment, reported Dec 5, 2026 (1point3acres). The follow-ups below are practice extensions, not part of the reported prompt.

A BIN is the first 6 digits of a card; its range is every 16-digit number `BIN0000000000` to `BIN9999999999`. The card metadata API returns n lines `start,end,brand` (inclusive 10-digit offsets inside that range) that may leave gaps, which fraudsters could probe. Return intervals that cover the whole range with no gaps, sorted by start, as `fullStart,fullEnd,brand` (16-digit numbers).

Gap rule used here: a gap belongs to the interval just before it; a gap before the first interval belongs to the first interval; the last interval runs to `9999999999`. (The reported sample output leaves the two outer gaps unfilled, which contradicts the full-coverage requirement; confirm with the interviewer.)

```
777777
1000000000,3999999999,VISA
4000000000,5999999999,MASTERCARD
->
7777770000000000,7777773999999999,VISA
7777774000000000,7777779999999999,MASTERCARD
```

| Version | Requirement |
|---------|-------------|
| base    | Intervals don't overlap: sort, extend each end to the next start - 1 |
| FU1     | Intervals may overlap; a later line wins; merge same-brand neighbours after filling |
| FU2     | Many BINs: `put(bin, lines)` replaces a BIN, `brandOf(card)` in O(log n) |

## base

Parse and validate every line, sort by start, reject overlaps. The first interval starts at 0, each interval ends at the next start - 1, the last ends at `9999999999`. O(n log n) time, O(n) space.

## FU1

Keep disjoint painted pieces in a `TreeMap<start, (end, brand)>`. Painting `[s, e]`: trim the piece that sticks in from the left (and keep its tail past `e` if it covers the whole new line), keep the part of the last inside piece that sticks out past `e`, clear every key in `[s, e]`, insert the new piece. Each line adds at most 3 pieces and each piece is removed once, so O(n log n) total. Then fill gaps as in base and merge same-brand neighbours.

## FU2

One `TreeMap` over full 16-digit numbers (they fit in a `long`). A BIN is the key block `[BIN*10^10, BIN*10^10 + 9999999999]`, so replacing it is one `subMap(...).clear()` after the new lines validate. `brandOf` is `floorEntry` plus an end check; an unknown BIN gives `null`.

## Code

`src/cardrange/base/CardRangeFiller.java`, `src/cardrange/fu1/CardRangeFiller.java`, `src/cardrange/fu2/CardRangeFiller.java` (same filler as FU1) and `src/cardrange/fu2/CardRangeIndex.java`. Tests in `test/cardrange/`: examples and edge cases (offset 0, `9999999999`, single point, contained and edge overlaps, empty input, bad input), plus randomized comparison against a cell-by-cell brute force (`Brute.java`) for every version.
