# Design Card Game II

A standard 52-card deck and four players. Write a single `CardGame` class (constructor `CardGame()`) and implement
dealing, trick play and scoring. Cards print as `{rank value:SUIT}`, e.g. `{1:CLUBS}` = ace of clubs,
`{13:SPADES}` = king of spades.

| Version | Method |
|---|---|
| base | `dealAndSortHands()`: shuffle, deal 13 cards to each player, sort each hand by suit then rank, print |
| FU1 | `playTrickRounds()`: 13 tricks; players must follow the starter's suit if they can (else any card); highest card of the led suit wins and starts the next trick |
| FU2 | Scoring: 5 = 5 points, 10 = 10, K = 10. Print the points the winner took after every trick; `scoreAndPrintResults()` prints totals and the highest-scoring player(s) (all of them on a tie) |

## base: shuffle, deal, sort, print

### Thought process
1. Everything lives in one `CardGame` class (same style as Card Game III). A card is a plain **int 0..51**:
   `suit = c / 13` (index into `SUITS = {CLUBS, DIAMONDS, HEARTS, SPADES}`), `rank = c % 13` (0 = A ... 12 = K).
   Because the suit is the high "digit", **int order = suit first, then rank**, so a hand sorts with plain
   `Collections.sort` and no comparator.
2. `card(c)` (static) formats it: `"{" + (c % 13 + 1) + ":" + SUITS[c / 13] + "}"`, so `0` -> `{1:CLUBS}`,
   `51` -> `{13:SPADES}`.
3. State: `List<List<Integer>> hands` (`hands.get(p)` = Player `p+1`) and a `Random`.
   Constructors: `CardGame()` (4 players, `new Random()`) and `CardGame(numPlayers, Random)`.
4. `dealAndSortHands()`:
   - build the deck `0..51` in an `ArrayList`, `Collections.shuffle(deck, random)`, clear every hand (so calling it
     twice re-deals instead of appending);
   - deal round-robin: card `i` goes to `hands.get(i % hands.size())`;
   - sort each hand and emit two lines per player: `"Player X: 13 cards"` and `"Player X: [..]"`;
   - `print(out)` writes the lines to stdout **and returns them**.
5. Testability: `CardGame(numPlayers, Random)` takes a `Random`; a fixed seed reproduces the same game.

### Example
`new CardGame(4, new Random(1)).dealAndSortHands()` (run output, first player):

```
Player 1: 13 cards
Player 1: [{1:CLUBS}, {2:CLUBS}, {3:CLUBS}, {9:CLUBS}, {12:CLUBS}, {11:DIAMONDS}, {13:DIAMONDS},
           {2:HEARTS}, {3:HEARTS}, {5:HEARTS}, {6:HEARTS}, {6:SPADES}, {7:SPADES}]
```

Clubs come before diamonds before hearts before spades, and within a suit the ace (1) is lowest. The other three
players get the other 39 cards, 13 each, with no card dealt twice.

### Complexity
Let `N` = 52 cards, `P` = 4 players (`N / P` = 13 cards per hand).
- Time: shuffle O(N), deal O(N), sort P hands O(P * (N/P) log(N/P)) = O(N log(N/P)), print O(N). Overall
  O(N log N), a constant for a real deck.
- Space: O(N) for the deck, the hands and the output lines.

## FU1: play 13 tricks

### Thought process
1. State per trick (in `playTrickRounds()`): `starter` (index, starts at 0 = Player 1), `led` suit (`-1` until the
   first card), current `best` card and `winner` index.
2. Each trick: for `k = 0..P-1`, player `p = (starter + k) % P` (clockwise) calls `play(hands.get(p), led)`:
   - collect `legal` = cards in hand with `c / 13 == led`; if empty (or `led == -1` for the starter, since no card
     has suit `-1`), `legal` = the whole hand;
   - pick `legal.get(random.nextInt(legal.size()))` as an `Integer`, remove it from the hand **by value**
     (`hand.remove(Integer)`, not `remove(int index)`), return it.
3. The first card sets `led`. A card can only win if it is of the led suit and `c > best`: within one suit the int
   order is the rank order (A lowest). The starter's card is always of the led suit, so a winner always exists.
4. Emit `"Player X played {..}"` per card and `"Player X wins the round"`; the winner becomes the next `starter`.
5. Loop while every player still has a card (`hands.stream().noneMatch(List::isEmpty)`): with 4 players
   that is 13 tricks; with uneven hands (3 players) it stops when the shortest hand runs out.
6. Validation in tests: an independent checker replays the output against the dealt hands and fails if a player plays
   out of turn, plays a card they don't hold, doesn't follow suit while holding it, or the winner line is wrong
   (200+ random seeds, plus a negative test proving it catches a non-follower).

### Example
Seed 1, hands as above. First three tricks (run output):

| Trick | Starter | Plays (in order) | Led | Winner |
|---|---|---|---|---|
| 1 | P1 | P1 3C, P2 5C, P3 4C, P4 7C | CLUBS | P4 (7 is the highest club) |
| 2 | P4 | P4 5D, P1 KD, P2 7D, P3 QD | DIAMONDS | P1 (K = 13) |
| 3 | P1 | P1 2C, P2 6C, P3 8C, P4 **A of SPADES** | CLUBS | P3 (8C) |

In trick 3, P4 had played their only club (7C) in trick 1, so `legal` for clubs was empty and P4 could play any card;
the off-suit ace cannot win.

### Complexity
- Time: each `play` scans the hand (O(N/P)) and removes a card from an `ArrayList` (O(N/P)); there are N plays, so
  O(N * N/P) = O(N^2 / P) total, about 52 * 13 operations. Lines emitted: O(N).
- Space: O(N/P) for the `legal` list per play, O(N) for the output.

## FU2: scoring

### Thought process
1. `points(c)` (static): with `rank = c % 13 + 1`, `5 -> 5`, `10 -> 10`, `13 (K) -> 10`, everything else 0. The whole deck is worth
   4*5 + 4*10 + 4*10 = **100**.
2. One `int[] scores` (index = player), so output walks it in player order.
   At the start of `playTrickRounds()` it is reset to 0 (`Arrays.fill`).
3. Per trick: sum `points(c)` of all four cards into `points`; after `"Player X wins the round"` immediately emit
   `"Round winner took <points> points"`; `scores[winner] += points`.
4. `scoreAndPrintResults()`: `max` = `Arrays.stream(scores).max().orElse(0)`; emit `"Player X: <score>"` for every player, then
   `"Player X has the highest points"` for **every** player whose score equals `max` (ties list all).
5. Tests verify per-trick points, totals summing to 100, the exact standings lines and a real tie (searched over
   seeds), over 300 random games.

### Example
Seed 1 again (run output):
- Trick 1: 3C + 5C + 4C + 7C -> only 5C scores -> `Round winner took 5 points` (P4: 5).
- Trick 2: 5D + KD + 7D + QD -> 5 + 10 -> `Round winner took 15 points` (P1: 15).
- Trick 3: 2C + 6C + 8C + AS -> `Round winner took 0 points` (P3: 0).
- ... after 13 tricks, `scoreAndPrintResults()` prints:

```
Player 1: 20
Player 2: 25
Player 3: 30
Player 4: 25
Player 3 has the highest points
```
20 + 25 + 30 + 25 = 100.

### Complexity
- Time: `points` O(1); scoring adds O(1) per card, so `playTrickRounds` stays O(N^2 / P);
  `scoreAndPrintResults` O(P).
- Space: O(1) extra (one int per player), plus O(N) output lines.

## Talking points
- **Int encoding `suit * 13 + rank`** makes the natural int order equal the sort order (suit, then rank), so no
  comparator is needed; `card(c)` decouples display (1..13) from storage (0..12).
- **Inject `Random`** and **return the printed lines** instead of only printing: both make a randomized game
  deterministic and testable. The tests validate rules (follow suit, winner, points) rather than exact outputs.
- One class keeps the interview answer short. If asked to "design" it, split out `Card` (with `Suit`/`Rank` enums),
  `Deck` and `Player` for data and keep the rules in `CardGame`; a `Strategy` interface for choosing a
  card would let you swap random play for a smarter bot.
- Optimization (not needed for 52 cards): keep each hand as one list per suit (`List<Integer>[4]`) so finding legal cards is
  O(1) and removal is cheap.
- Edge cases: tricks continue only while **every** player still has a card, so uneven hands (3 players: 18/17/17)
  stop after 17 tricks instead of asking an empty hand to play. `scoreAndPrintResults()` before `playTrickRounds()`
  reports everyone at 0 (all tied): scores start at 0, and `orElse(0)` covers zero players. Both are tested;
  `playTrickRounds()` before dealing plays zero tricks.
