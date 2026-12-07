package cardgame2.fu2;

import java.util.*;

public class Game {
    /** Declaration order = sort order: CLUBS < DIAMONDS < HEARTS < SPADES. */
    public enum Suit { CLUBS, DIAMONDS, HEARTS, SPADES }

    /** A < 2 < ... < 10 < J < Q < K; value() is 1..13 (used when printing). */
    public enum Rank {
        A, TWO, THREE, FOUR, FIVE, SIX, SEVEN, EIGHT, NINE, TEN, J, Q, K;

        public int value() { return ordinal() + 1; }
    }

    public static class Card implements Comparable<Card> {
        public final Suit suit;
        public final Rank rank;

        public Card(Suit suit, Rank rank) { this.suit = suit; this.rank = rank; }

        /** By suit, then by rank. */
        @Override public int compareTo(Card o) {
            return suit != o.suit ? suit.compareTo(o.suit) : rank.compareTo(o.rank);
        }

        /** "{1:CLUBS}" = ace of clubs. */
        @Override public String toString() { return "{" + rank.value() + ":" + suit + "}"; }
    }

    public static class Player {
        public final int id;
        public final List<Card> hand = new ArrayList<>();
        int score;                                                   // [FU2 NEW] points won so far

        public Player(int id) { this.id = id; }
    }

    public static class Deck {
        public final List<Card> cards = new ArrayList<>();

        public Deck() {
            for (Suit s : Suit.values()) for (Rank r : Rank.values()) cards.add(new Card(s, r));
        }

        public void shuffle(Random random) { Collections.shuffle(cards, random); }
    }

    final List<Player> players;
    final Deck deck;
    final Random random;

    public Game(List<Player> players, Deck deck) { this(players, deck, new Random()); }

    /** A seeded Random makes a game reproducible (tests use this). */
    public Game(List<Player> players, Deck deck, Random random) {
        this.players = players;
        this.deck = deck;
        this.random = random;
    }

    /** Shuffle, deal round-robin (13 each), sort every hand by suit then rank, print. Returns the printed lines. */
    public List<String> dealAndSortHands() {
        deck.shuffle(random);
        for (Player p : players) p.hand.clear();
        for (int i = 0; i < deck.cards.size(); i++) players.get(i % players.size()).hand.add(deck.cards.get(i));
        List<String> out = new ArrayList<>();
        for (Player p : players) {
            Collections.sort(p.hand);
            out.add("Player " + p.id + ": " + p.hand.size() + " cards");
            out.add("Player " + p.id + ": " + p.hand);
        }
        return print(out);
    }

    /**
     * 13 tricks. The starter plays a random card; the others (clockwise) must follow the starter's suit
     * if they can (any card of it), else play any card. Highest card of the starter's suit wins and starts next.
     */
    public List<String> playTrickRounds() {
        List<String> out = new ArrayList<>();
        for (Player p : players) p.score = 0;                        // [FU2 NEW]
        int starter = 0;                                             // any player may start; we use Player 1
        // Stop when anyone runs out: with 3 players the 52 cards deal 18/17/17, so hands can differ in size.
        while (!players.isEmpty() && players.stream().noneMatch(p -> p.hand.isEmpty())) {
            Suit led = null;
            int winner = -1;
            Card best = null;
            int points = 0;                                          // [FU2 NEW]
            for (int k = 0; k < players.size(); k++) {
                int p = (starter + k) % players.size();
                Card c = play(players.get(p), led);
                points += points(c);                                 // [FU2 NEW]
                if (led == null) led = c.suit;
                out.add("Player " + players.get(p).id + " played " + c);
                if (c.suit == led && (best == null || c.rank.compareTo(best.rank) > 0)) { best = c; winner = p; }
            }
            out.add("Player " + players.get(winner).id + " wins the round");
            out.add("Round winner took " + points + " points");     // [FU2 NEW] right after each trick
            players.get(winner).score += points;
            starter = winner;
        }
        return print(out);
    }

    /** A random legal card: of the led suit if the player has one (led == null: the starter, anything). */
    private Card play(Player p, Suit led) {
        List<Card> legal = new ArrayList<>();
        for (Card c : p.hand) if (c.suit == led) legal.add(c);
        if (legal.isEmpty()) legal = p.hand;
        Card c = legal.get(random.nextInt(legal.size()));
        p.hand.remove(c);
        return c;
    }

    /** [FU2 NEW] Final standings and the winner(s), after playTrickRounds(). */
    public List<String> scoreAndPrintResults() {
        List<String> out = new ArrayList<>();
        int max = players.stream().mapToInt(p -> p.score).max().orElse(0);   // before playTrickRounds(): all 0
        for (Player p : players) out.add("Player " + p.id + ": " + p.score);
        for (Player p : players)
            if (p.score == max) out.add("Player " + p.id + " has the highest points");   // ties: all of them
        return print(out);
    }

    /** [FU2 NEW] 5 -> 5, 10 -> 10, K -> 10, others 0. */
    public static int points(Card c) {
        return c.rank == Rank.FIVE ? 5 : c.rank == Rank.TEN || c.rank == Rank.K ? 10 : 0;
    }

    static List<String> print(List<String> lines) {
        for (String l : lines) System.out.println(l);
        return lines;
    }

    public static void main(String[] args) {
        List<Player> players = Arrays.asList(new Player(1), new Player(2), new Player(3), new Player(4));
        Game game = new Game(players, new Deck());
        game.dealAndSortHands();                                     // 4 players, 13 sorted cards each
        game.playTrickRounds();                                      // 13 tricks, winner and points of each
        game.scoreAndPrintResults();                                 // totals and the highest scorer(s)
    }
}
