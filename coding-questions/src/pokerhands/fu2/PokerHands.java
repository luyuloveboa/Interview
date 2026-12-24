package pokerhands.fu2;

import java.util.*;

/**
 * OpenAI technical screen: return the indices of every five-card poker hand that no other hand beats.
 *
 * A card is a rank from "23456789TJQKA" followed by a suit from "SHDC". Suits never break ties.
 * Each hand is reduced to one int score, so comparing two hands is comparing two ints:
 *   bits 20..23 = category (0 high card .. 8 straight flush), then five 4-bit tie-break ranks.
 *
 * FU1 (from the question's title, "by category and rank each"): name each hand's category and rank every
 * hand, 1 = strongest; tied hands share a rank and the next rank skips (1, 1, 3), like a leaderboard.
 *
 * FU2 (own extension, the usual next step): Texas hold'em. Five shared board cards and two hole cards per
 * player; each player plays the best 5 of their 7 cards. All cards come from one deck, so no card repeats.
 */
public final class PokerHands {
    static final String RANKS = "23456789TJQKA";                   // index + 2 = rank value (2..14)
    static final String SUITS = "SHDC";

    public static final int HIGH_CARD = 0, ONE_PAIR = 1, TWO_PAIR = 2, THREE_OF_A_KIND = 3, STRAIGHT = 4,
            FLUSH = 5, FULL_HOUSE = 6, FOUR_OF_A_KIND = 7, STRAIGHT_FLUSH = 8;

    static final String[] NAMES = {"high card", "one pair", "two pair", "three of a kind", "straight",   // [FU1 NEW]
            "flush", "full house", "four of a kind", "straight flush"};

    /** One hand's result: its input index, category name and rank (1 = strongest). */
    public record Ranked(int index, String category, int rank) {}  // [FU1 NEW]

    private PokerHands() {}

    /**
     * [FU1 NEW] Every hand with its category and rank, strongest first (ties by input index).
     * Sort indices by score descending; a hand's rank is 1 + the number of hands strictly stronger,
     * which is its position in the sorted list unless it ties the hand before it. O(n log n).
     */
    public static List<Ranked> rankHands(List<List<String>> hands) {
        if (hands == null || hands.isEmpty()) throw new IllegalArgumentException("need at least one hand");
        int n = hands.size();
        int[] scores = new int[n];
        for (int i = 0; i < n; i++) scores[i] = score(hands.get(i));
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < n; i++) order.add(i);
        order.sort((a, b) -> scores[a] != scores[b] ? Integer.compare(scores[b], scores[a]) : a - b);
        List<Ranked> out = new ArrayList<>();
        int rank = 0;
        for (int pos = 0; pos < n; pos++) {
            int i = order.get(pos);
            if (pos == 0 || scores[i] != scores[order.get(pos - 1)]) rank = pos + 1;   // ties keep the earlier rank
            out.add(new Ranked(i, categoryName(scores[i]), rank));
        }
        return out;
    }

    /**
     * [FU2 NEW] Indices of the players whose best five of seven no other player beats, ascending.
     * There are only C(7,5) = 21 five-card subsets, so trying them all with score() is simple and fast:
     * O(21 * players). Writing a direct 7-card evaluator is faster but much easier to get wrong.
     */
    public static List<Integer> holdemWinners(List<String> board, List<List<String>> holes) {
        if (board == null || board.size() != 5) throw new IllegalArgumentException("the board has 5 cards");
        if (holes == null || holes.isEmpty()) throw new IllegalArgumentException("need at least one player");
        Set<String> deck = new HashSet<>(board);
        if (deck.size() != 5) throw new IllegalArgumentException("duplicate card on the board");
        int[] best = new int[holes.size()];
        int top = Integer.MIN_VALUE;
        for (int p = 0; p < holes.size(); p++) {
            List<String> hole = holes.get(p);
            if (hole == null || hole.size() != 2) throw new IllegalArgumentException("player " + p + " needs 2 hole cards");
            for (String c : hole)
                if (!deck.add(c)) throw new IllegalArgumentException("card dealt twice: " + c);   // one deck
            List<String> seven = new ArrayList<>(board);
            seven.addAll(hole);
            best[p] = bestOfSeven(seven);
            top = Math.max(top, best[p]);
        }
        List<Integer> out = new ArrayList<>();
        for (int p = 0; p < best.length; p++) if (best[p] == top) out.add(p);
        return out;
    }

    /** [FU2 NEW] The best score over the 21 ways to leave out two of the seven cards. */
    static int bestOfSeven(List<String> seven) {
        int best = Integer.MIN_VALUE;
        for (int skipA = 0; skipA < 7; skipA++)
            for (int skipB = skipA + 1; skipB < 7; skipB++) {
                List<String> five = new ArrayList<>(5);
                for (int i = 0; i < 7; i++) if (i != skipA && i != skipB) five.add(seven.get(i));
                best = Math.max(best, score(five));
            }
        return best;
    }

    /** [FU1 NEW] The category name from a score (the top 4 bits). */
    public static String categoryName(int score) {
        return NAMES[score >>> 20];
    }

    /** Zero-based indices of every hand that no other hand beats, ascending. */
    public static List<Integer> strongestHands(List<List<String>> hands) {
        if (hands == null || hands.isEmpty()) throw new IllegalArgumentException("need at least one hand");
        int[] scores = new int[hands.size()];
        int best = Integer.MIN_VALUE;
        for (int i = 0; i < hands.size(); i++) {
            scores[i] = score(hands.get(i));
            best = Math.max(best, scores[i]);
        }
        List<Integer> out = new ArrayList<>();
        for (int i = 0; i < scores.length; i++) if (scores[i] == best) out.add(i);
        return out;
    }

    /** Higher score = stronger hand; equal scores tie. */
    public static int score(List<String> hand) {
        if (hand == null || hand.size() != 5) throw new IllegalArgumentException("a hand has exactly 5 cards: " + hand);
        int[] count = new int[15];                                  // count[rank], rank 2..14
        Set<String> seen = new HashSet<>();
        char suit = 0;
        boolean flush = true;
        for (String c : hand) {
            if (c == null || c.length() != 2 || RANKS.indexOf(c.charAt(0)) < 0 || SUITS.indexOf(c.charAt(1)) < 0)
                throw new IllegalArgumentException("bad card: " + c);
            if (!seen.add(c)) throw new IllegalArgumentException("duplicate card in one hand: " + c);
            count[RANKS.indexOf(c.charAt(0)) + 2]++;
            if (suit == 0) suit = c.charAt(1);
            else if (c.charAt(1) != suit) flush = false;
        }
        // Ranks ordered by (count desc, rank desc): e.g. full house K K K 7 7 -> [K, 7]. This one order is
        // exactly the tie-break order every category needs (the four, the three, the pairs, then kickers).
        List<Integer> groups = new ArrayList<>();
        for (int r = 14; r >= 2; r--) if (count[r] > 0) groups.add(r);
        groups.sort((a, b) -> count[b] != count[a] ? count[b] - count[a] : b - a);   // stable, ranks already desc

        int straightHigh = 0;
        if (groups.size() == 5) {
            if (groups.get(0) - groups.get(4) == 4) straightHigh = groups.get(0);
            else if (groups.equals(List.of(14, 5, 4, 3, 2))) straightHigh = 5;    // A2345: the ace plays low
        }

        int category;
        List<Integer> keys = groups;
        if (straightHigh > 0) {
            category = flush ? STRAIGHT_FLUSH : STRAIGHT;
            keys = List.of(straightHigh);                           // only the high card matters
        } else if (flush) category = FLUSH;
        else {
            int top = count[groups.get(0)];
            int second = groups.size() > 1 ? count[groups.get(1)] : 0;
            if (top == 4) category = FOUR_OF_A_KIND;
            else if (top == 3) category = second == 2 ? FULL_HOUSE : THREE_OF_A_KIND;
            else if (top == 2) category = second == 2 ? TWO_PAIR : ONE_PAIR;
            else category = HIGH_CARD;
        }
        int s = category;
        for (int i = 0; i < 5; i++) s = (s << 4) | (i < keys.size() ? keys.get(i) : 0);
        return s;
    }
}
