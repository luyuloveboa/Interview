package cardgame2.fu2;

import java.util.*;

public class CardGame {
    static final String[] SUITS = {"CLUBS", "DIAMONDS", "HEARTS", "SPADES"};   // index order = sort order

    // A card is an int 0..51: suit = c / 13, rank = c % 13 (0 = A ... 12 = K). Int order = suit, then rank.
    private final List<List<Integer>> hands = new ArrayList<>();     // hands.get(p) = Player p+1's cards
    private final int[] scores;                                      // [FU2 NEW] points won so far
    private final Random random;

    /** Four players, random shuffle. */
    public CardGame() { this(4, new Random()); }

    /** Any player count; a seeded Random makes a game reproducible (tests use this). */
    public CardGame(int numPlayers, Random random) {
        for (int p = 0; p < numPlayers; p++) hands.add(new ArrayList<>());
        scores = new int[numPlayers];
        this.random = random;
    }

    /** Shuffle, deal round-robin (13 each), sort every hand by suit then rank, print. Returns the printed lines. */
    public List<String> dealAndSortHands() {
        List<Integer> deck = new ArrayList<>();
        for (int c = 0; c < 52; c++) deck.add(c);
        Collections.shuffle(deck, random);
        for (List<Integer> h : hands) h.clear();
        for (int i = 0; i < deck.size(); i++) hands.get(i % hands.size()).add(deck.get(i));
        List<String> out = new ArrayList<>();
        for (int p = 0; p < hands.size(); p++) {
            List<Integer> h = hands.get(p);
            Collections.sort(h);
            List<String> shown = new ArrayList<>();
            for (int c : h) shown.add(card(c));
            out.add("Player " + (p + 1) + ": " + h.size() + " cards");
            out.add("Player " + (p + 1) + ": " + shown);
        }
        return print(out);
    }

    /**
     * 13 tricks. The starter plays a random card; the others (clockwise) must follow the starter's suit
     * if they can (any card of it), else play any card. Highest card of the starter's suit wins and starts next.
     */
    public List<String> playTrickRounds() {
        List<String> out = new ArrayList<>();
        Arrays.fill(scores, 0);                                      // [FU2 NEW]
        int n = hands.size(), starter = 0;                           // any player may start; we use Player 1
        // Stop when anyone runs out: with 3 players the 52 cards deal 18/17/17, so hands can differ in size.
        while (n > 0 && hands.stream().noneMatch(List::isEmpty)) {
            int led = -1, best = -1, winner = -1;                    // led = suit of the starter's card
            int points = 0;                                          // [FU2 NEW]
            for (int k = 0; k < n; k++) {
                int p = (starter + k) % n;
                int c = play(hands.get(p), led);
                points += points(c);                                 // [FU2 NEW]
                if (led == -1) led = c / 13;
                out.add("Player " + (p + 1) + " played " + card(c));
                if (c / 13 == led && c > best) { best = c; winner = p; }   // same suit: int order = rank order
            }
            out.add("Player " + (winner + 1) + " wins the round");
            out.add("Round winner took " + points + " points");     // [FU2 NEW] right after each trick
            scores[winner] += points;
            starter = winner;
        }
        return print(out);
    }

    /** A random legal card: of the led suit if the player has one (led == -1: the starter, anything). */
    private int play(List<Integer> hand, int led) {
        List<Integer> legal = new ArrayList<>();
        for (int c : hand) if (c / 13 == led) legal.add(c);
        if (legal.isEmpty()) legal = hand;
        Integer c = legal.get(random.nextInt(legal.size()));
        hand.remove(c);                                              // Integer: removes by value, not by index
        return c;
    }

    /** [FU2 NEW] Final standings and the winner(s), after playTrickRounds(). */
    public List<String> scoreAndPrintResults() {
        List<String> out = new ArrayList<>();
        int max = Arrays.stream(scores).max().orElse(0);            // before playTrickRounds(): all 0
        for (int p = 0; p < scores.length; p++) out.add("Player " + (p + 1) + ": " + scores[p]);
        for (int p = 0; p < scores.length; p++)
            if (scores[p] == max) out.add("Player " + (p + 1) + " has the highest points");   // ties: all of them
        return print(out);
    }

    /** [FU2 NEW] 5 -> 5, 10 -> 10, K -> 10, others 0. */
    public static int points(int c) {
        int rank = c % 13 + 1;                                       // 1..13
        return rank == 5 ? 5 : rank == 10 || rank == 13 ? 10 : 0;
    }

    /** 0 -> "{1:CLUBS}" (ace of clubs); 51 -> "{13:SPADES}" (king of spades). */
    public static String card(int c) { return "{" + (c % 13 + 1) + ":" + SUITS[c / 13] + "}"; }

    static List<String> print(List<String> lines) {
        for (String l : lines) System.out.println(l);
        return lines;
    }
}
