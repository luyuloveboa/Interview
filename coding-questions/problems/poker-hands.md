# Strongest Five-Card Poker Hands

**Company tags:** `OpenAI`

Source: OpenAI technical screen, reported on [PracHub](https://prachub.com/coding-questions/find-the-strongest-five-card-poker-hands-by-category-and-rank) (Dec 8, 2026; page updated Dec 15, 2026). The page lists no follow-ups; FU1 follows the question's title ("rank each"), FU2 is our own extension.

`strongestHands(hands)`: each hand is five cards, a rank from `23456789TJQKA` and a suit from `SHDC` (`"TH"` = ten of hearts). Return the zero-based indices of every hand that no other hand beats, ascending. Suits never break ties. 1 to 1000 hands; each hand has 5 distinct cards, but a card may appear in several hands.

| Version | Requirement |
|---------|-------------|
| base | Categories strongest first: straight flush, four of a kind, full house, flush, straight, three of a kind, two pair, one pair, high card. Ace high in `TJQKA`, low in `A2345` (high card 5); `QKA23` is not a straight. Return every tied best hand |
| FU1 | `rankHands`: each hand's category name and rank, 1 = strongest; tied hands share a rank and the next rank skips (1, 1, 3) |
| FU2 | Texas hold'em: 5 shared board cards plus 2 hole cards per player, best 5 of 7; one deck, so no card repeats anywhere. Return the winners |

## base

The usual first attempt is a chain of `if`s comparing two hands case by case. Instead turn each hand into one key and compare keys. Here the key is a single `int`: the category in bits 20-23, then five 4-bit tie-break ranks (ranks 2..14 fit in 4 bits). Comparing hands is comparing ints, and the winners are the indices whose score equals the maximum.

Building the key: count each rank, then list the distinct ranks ordered by (count desc, rank desc). `K K K 7 7` gives `[K, 7]`, `A A 3 3 2` gives `[A, 3, 2]`, a high-card hand gives its five ranks descending. That one order is exactly the tie-break order of every category, so no category needs its own rule. Straights are the exception: with 5 distinct ranks, max - min = 4, or exactly `A 5 4 3 2`; the only key is the high card (5 for the wheel). Flush = one suit. The category comes from the two largest counts (4 = quads; 3 + 2 = full house; 3 = trips; 2 + 2 = two pair; 2 = pair). Check straight and flush before the counts, since a straight flush beats quads.

Validation rejects a hand that isn't 5 cards, a bad rank or suit (lower case too) and a card repeated in one hand. O(n) for n hands.

## FU1

Sort the indices by score descending (ties by index). A hand's rank is 1 + the number of strictly stronger hands, which is its position in the sorted list unless it ties the hand before it, in which case it keeps that hand's rank. The category name is the top 4 bits of the score. O(n log n). Dense ranking (1, 1, 2) is the other common choice; confirm with the interviewer.

## FU2

Each player has 7 cards and plays the best 5. There are only C(7,5) = 21 ways to drop two cards, so score all 21 with the base evaluator and keep the maximum: O(21 × players), reusing code that is already tested. A direct 7-card evaluator (count ranks and suits once over 7 cards) is faster and is what a poker engine does, but it has many more edge cases (two trips make a full house, a 6-card flush keeps its top 5, a straight inside a flush). Because all cards come from one deck, a card seen twice on the board or among the holes is an error.

## Code

`src/pokerhands/{base,fu1,fu2}/PokerHands.java`. Tests in `test/pokerhands/PokerHandsTest.java`: the three examples, every category and every tie-break key, wheel and steel wheel, no wraparound, suits never breaking ties, invalid input, 1000 hands, 4000 random rounds against an independent list-of-keys reference (winners and every pairwise comparison), FU1 rank ties and all nine names, FU2 hold'em cases and 300 random deals against a brute-force best-of-7 reference.
