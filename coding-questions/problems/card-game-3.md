# Design Card Game III

Two players are dealt cards alternately (`dealCard(card)`: Player 1, Player 2, Player 1, ...), three cards each; then
`checkResult()` prints both hands and the winner (or `Draw`). A card is rank + one suit letter, e.g. `"8H"`, `"QS"`,
`"10S"`. Ranks go `2 < 3 < ... < 10 < J < Q < K < A`; suits never break ties.

| Version | Hand categories (strongest first) |
|---|---|
| base | three of a kind > pair > high card |
| FU1 | three of a kind > **flush** (three cards of one suit) > pair > high card |
| FU2 | After two cards each, both players choose fold / continue: one folds -> the other wins; both fold -> no winner; both continue -> one more card each, then compare |

## base: three of a kind > pair > high card

### Thought process
1. Naive idea: a chain of `if`s comparing the two hands case by case (both trips? one trip? both pairs? which pair is
   higher? then kickers...). The number of cases explodes and is easy to get wrong.
2. Key observation: encode each hand as a **strength vector** `[category, tie-break ranks...]` and compare two vectors
   lexicographically. The first differing position decides; fully equal means a draw.
3. Implementation in `CardGame`:
   - `RANKS = "23456789TJQKA"`: the index of a rank is its strength (`2` -> 0, `A` -> 12).
   - `rank(card)`: drop the last character (the suit); `"10"` is the only two-character rank and maps to `"T"`.
   - `dealCard`: `p = dealt++ % 2`, append to `hands.get(p)` (two `ArrayList<String>`), return
     `"Player p+1 dealt card"`.
   - `strength(hand)`: map to ranks, sort descending, then
     - all equal (`r0 == r2` after sorting) -> `[2, rank]` (three of a kind)
     - `r0 == r1` -> `[1, pairRank, kicker=r2]`; `r1 == r2` -> `[1, pairRank=r1, kicker=r0]`
     - else -> `[0, r0, r1, r2]` (high card, compared from the top)
   - `compare(a, b)`: element-by-element over `min(a.size(), b.size())`; vectors of the same category have the same
     length, and different categories already differ at index 0.
   - `checkResult()`: lines `"Player 1 hand: [..]"`, `"Player 2 hand: [..]"`, then `"Winner: Player 1"`,
     `"Winner: Player 2"` or `"Draw"`.
4. Edge cases: a higher pair wins before the kicker is looked at; equal ranks with different suits is a `Draw`;
   `10` sorts between `9` and `J`.

### Example
Problem example: deal `8H, 8C, 8S, 8D, KH, QS`.

| Call | Output | P1 hand | P2 hand |
|---|---|---|---|
| dealCard 8H | Player 1 dealt 8H | [8H] | [] |
| dealCard 8C | Player 2 dealt 8C | [8H] | [8C] |
| dealCard 8S | Player 1 dealt 8S | [8H, 8S] | [8C] |
| dealCard 8D | Player 2 dealt 8D | [8H, 8S] | [8C, 8D] |
| dealCard KH | Player 1 dealt KH | [8H, 8S, KH] | [8C, 8D] |
| dealCard QS | Player 2 dealt QS | [8H, 8S, KH] | [8C, 8D, QS] |

`checkResult`: P1 ranks sorted `[K=11, 8=6, 8=6]` -> `r1 == r2` -> `[1, 6, 11]`. P2 `[Q=10, 6, 6]` -> `[1, 6, 10]`.
Index 0 equal (both pairs), index 1 equal (pair of 8s), index 2: 11 > 10 -> `Winner: Player 1`.

### Complexity
Hands have a constant number of cards (3), so with `d` = cards dealt:
- Time: `dealCard` O(1); `checkResult` O(1) (sorting 3 ranks, comparing vectors of length <= 4).
- Space: O(d) = O(1) for the two hands; O(1) per strength vector.

## FU1: add flush between three of a kind and pair

### Thought process
1. Only `strength` changes. New categories: three of a kind `[3, rank]` (`[FU1 CHANGED] 2 -> 3`), flush
   `[2, r0, r1, r2]`, pair `[1, ...]`, high card `[0, ...]`.
2. Flush test (`[FU1 NEW]`): the set of last characters (suits) has size 1
   (`hand.stream().map(c -> c.charAt(c.length() - 1)).distinct().count() == 1`).
3. Order of checks: three of a kind first, then flush, then pair. Why is "flush before pair" safe without checking for
   a pair? Distinct cards of the same suit must have distinct ranks, so **a flush can never also be a pair** (and
   never three of a kind). Two flushes compare from the top card down, like high card.
4. Edge cases: two cards of a suit is not a flush; `10D JD QD` is a flush (the suit is still the last char of `"10D"`).

### Example
Problem example: deal `2H, 9C, 6H, 9D, JH, AS` -> P1 `[2H, 6H, JH]`, P2 `[9C, 9D, AS]`.
- P1 ranks sorted `[J=9, 6=4, 2=0]`; not three of a kind; suits {H} -> flush -> `[2, 9, 4, 0]`.
- P2 ranks sorted `[A=12, 9=7, 9=7]`; not trips; suits {C, D, S} -> not flush; `r1 == r2` -> `[1, 7, 12]`.
- Index 0: 2 > 1 -> `Winner: Player 1` (in base P2 would win with the pair of 9s).

### Complexity
- Time: still O(1) per call (the suit set has at most 3 elements).
- Space: O(1) extra.

## FU2: fold / continue after two cards each

### Thought process
1. New state: `List<String> decisions` (events in call order) and `boolean[] folded` (not decided yet = `false`).
2. `setFoldDecision(playerId, fold)` (`[FU2 NEW]`): set `folded[playerId - 1]` and append
   `"Player X folds"` / `"Player X continues"`. The order of these lines is the **call order**, not player order
   (tested: P2 deciding first is printed first).
3. `checkResult()` (`[FU2 CHANGED]`): start from the decision lines, then the two hands (only 2 cards each if someone
   folded, because no more cards were dealt), then:
   - both folded -> `"No winner"`;
   - exactly one folded -> the other wins, **regardless of cards** (folding with the better cards still loses);
   - neither folded -> the third cards were dealt; compare with the FU1 `strength` (flush still counts).
4. `dealCard` is unchanged: the caller deals the third cards after both continue.
5. Edge case: "never decided" is `false`, the same as continue, so the base-style flow without any decisions still
   works. (A `Boolean[]` with `null` for "undecided" would need a null-safe check and changes nothing.)

### Example
Problem example: deal `8H, 8C, 8S, 8D`; `setFoldDecision(1, false)`; `setFoldDecision(2, true)`; `checkResult()`.

| Step | decisions | folded |
|---|---|---|
| after 4 deals | [] | [null, null] |
| setFoldDecision(1, false) | ["Player 1 continues"] | [false, null] |
| setFoldDecision(2, true) | [..., "Player 2 folds"] | [false, true] |

Output: `Player 1 continues`, `Player 2 folds`, `Player 1 hand: [8H, 8S]`, `Player 2 hand: [8C, 8D]`,
`Winner: Player 1` (f1 = false, f2 = true -> the non-folder wins).

Both continue: deal `2H, AC, 3S, AD`, both continue, deal `2S, KC` -> P1 `[2H, 3S, 2S]` = `[1, 0, 1]`, P2
`[AC, AD, KC]` = `[1, 12, 11]` -> `Winner: Player 2`.

### Complexity
- Time: `setFoldDecision` O(1); `checkResult` O(1) (at most 2 decision lines + constant work).
- Space: O(1) extra (two decision strings, a 2-element array).

## Talking points
- The **strength-vector** pattern generalizes to real poker (5 cards, more categories): group ranks by count, sort
  groups by (count, rank), prepend the category. The test's reference implementation does exactly that and is checked
  against the solution on 4000 random deals per version.
- A single packed integer works too: `category * 16^3 + r0 * 16^2 + r1 * 16 + r2` (the test reference uses base 16).
- Rank parsing pitfall: `"10"` is two characters, so take everything except the last char rather than `charAt(0)`.
- Why the flush check needs no pair guard: distinct cards of one suit have distinct ranks.
- Robustness extensions not required by the tests: validate duplicate cards, reject a fourth card per player, reject
  `setFoldDecision` before four cards are dealt or called twice for the same player.
