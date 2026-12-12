# Design Card Game II

**Company tags:** `Scale AI`

A standard 52-card deck and four players. Design `Card` / `Suit` / `Rank` / `Deck` / `Player` / `Game` (all in one file:
the first five are nested inside `Game`) and implement
dealing, trick play and scoring. Cards print as `{rank value:SUIT}`, e.g. `{1:CLUBS}` = ace of clubs,
`{13:SPADES}` = king of spades.

| Version | Method |
|---|---|
| base | `dealAndSortHands()`: shuffle, deal 13 cards to each player, sort each hand by suit then rank, print |
| FU1 | `playTrickRounds()`: 13 tricks; players must follow the starter's suit if they can (else any card); highest card of the led suit wins and starts the next trick |
| FU2 | Scoring: 5 = 5 points, 10 = 10, K = 10. Print the points the winner took after every trick; `scoreAndPrintResults()` prints totals and the highest-scoring player(s) (all of them on a tie) |

## base: shuffle, deal, sort, print

### Thought process
1. Model the domain with **enums** so ordering comes for free:
   - `Suit { CLUBS, DIAMONDS, HEARTS, SPADES }`: declaration order = sort order.
   - `Rank { A, TWO, ..., TEN, J, Q, K }`: `A < 2 < ... < K`; `value()` = `ordinal() + 1` (1..13), used for printing.
2. `Card implements Comparable<Card>`: `compareTo` compares suit first, then rank (both via enum `compareTo`), so a
   hand sorts with plain `Collections.sort`. `toString()` = `"{" + rank.value() + ":" + suit + "}"`.
3. `Deck`: constructor builds all 52 cards (`for Suit, for Rank`) in an `ArrayList`; `shuffle(Random)` calls
   `Collections.shuffle(cards, random)`.
4. `Player`: `id` and `List<Card> hand`.
5. `Game.dealAndSortHands()`:
   - `deck.shuffle(random)`, clear every hand (so calling it twice re-deals instead of appending);
   - deal round-robin: card `i` goes to `players.get(i % players.size())`;
   - sort each hand and emit two lines per player: `"Player X: 13 cards"` and `"Player X: [..]"`;
   - `print(out)` writes the lines to stdout **and returns them**.
6. Testability: the constructor `Game(players, deck, Random)` takes a `Random`; a fixed seed reproduces the same game.
   The default constructor uses `new Random()`.
7. One file per version: `Suit` and `Rank` are nested enums, `Card` / `Player` / `Deck` are `public static` nested
   classes of `Game` (static: they do not need a `Game` instance). A small `main` builds Players 1..4 and a `Deck`,
   then calls `dealAndSortHands()` (FU1 adds `playTrickRounds()`, FU2 adds `scoreAndPrintResults()`).

### Example
`new Game(players 1..4, new Deck(), new Random(1)).dealAndSortHands()` (run output, first player):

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
1. State per trick (in `playTrickRounds()`): `starter` (index, starts at 0 = Player 1), `led` suit (`null` until the
   first card), current `best` card and `winner` index.
2. Each trick: for `k = 0..P-1`, player `p = (starter + k) % P` (clockwise) calls `play(player, led)`:
   - collect `legal` = cards in hand of the `led` suit; if empty (or `led == null` for the starter, since no card has
     suit `null`), `legal` = the whole hand;
   - pick `legal.get(random.nextInt(legal.size()))`, remove it from the hand, return it.
3. The first card sets `led`. A card can only win if it is of the led suit and its rank is higher than `best`
   (enum order, so A is lowest). The starter's card is always of the led suit, so a winner always exists.
4. Emit `"Player X played {..}"` per card and `"Player X wins the round"`; the winner becomes the next `starter`.
5. Loop while every player still has a card (`players.stream().noneMatch(p -> p.hand.isEmpty())`): with 4 players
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
1. `points(Card)` (static): `FIVE -> 5`, `TEN -> 10`, `K -> 10`, everything else 0. The whole deck is worth
   4*5 + 4*10 + 4*10 = **100**.
2. Each `Player` gets an `int score` field (no separate map: output walks `players`, so it is in player order).
   At the start of `playTrickRounds()` every player is set to 0.
3. Per trick: sum `points(c)` of all four cards into `points`; after `"Player X wins the round"` immediately emit
   `"Round winner took <points> points"`; `players.get(winner).score += points`.
4. `scoreAndPrintResults()`: `max` = `players.stream().mapToInt(p -> p.score).max().orElse(0)`; emit `"Player X: <score>"` for every player, then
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
- **Enum declaration order as sort order** removes custom comparators; `Rank.value()` decouples display (1..13) from
  ordering.
- **Inject `Random`** and **return the printed lines** instead of only printing: both make a randomized game
  deterministic and testable. The tests validate rules (follow suit, winner, points) rather than exact outputs.
- Separation of concerns: `Card`/`Deck`/`Player` hold data, `Game` holds rules; a `Strategy` interface for choosing a
  card would let you swap random play for a smarter bot.
- Optimization (not needed for 52 cards): keep each hand as `EnumMap<Suit, List<Card>>` so finding legal cards is
  O(1) and removal is cheap.
- Edge cases: tricks continue only while **every** player still has a card, so uneven hands (3 players: 18/17/17)
  stop after 17 tricks instead of asking an empty hand to play. `scoreAndPrintResults()` before `playTrickRounds()`
  reports everyone at 0 (all tied): scores start at 0, and `orElse(0)` covers an empty player list. Both are tested;
  `playTrickRounds()` before dealing plays zero tricks.
