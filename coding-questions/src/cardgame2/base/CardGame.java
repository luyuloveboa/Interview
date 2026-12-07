package cardgame2.base;

import java.util.*;

public class CardGame {
    static final String[] SUITS = {"CLUBS", "DIAMONDS", "HEARTS", "SPADES"};   // index order = sort order

    // A card is an int 0..51: suit = c / 13, rank = c % 13 (0 = A ... 12 = K). Int order = suit, then rank.
    private final List<List<Integer>> hands = new ArrayList<>();     // hands.get(p) = Player p+1's cards
    private final Random random;

    /** Four players, random shuffle. */
    public CardGame() { this(4, new Random()); }

    /** Any player count; a seeded Random makes a game reproducible (tests use this). */
    public CardGame(int numPlayers, Random random) {
        for (int p = 0; p < numPlayers; p++) hands.add(new ArrayList<>());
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

    /** 0 -> "{1:CLUBS}" (ace of clubs); 51 -> "{13:SPADES}" (king of spades). */
    public static String card(int c) { return "{" + (c % 13 + 1) + ":" + SUITS[c / 13] + "}"; }

    static List<String> print(List<String> lines) {
        for (String l : lines) System.out.println(l);
        return lines;
    }
}
