package cardgame2.base;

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

    static List<String> print(List<String> lines) {
        for (String l : lines) System.out.println(l);
        return lines;
    }

    public static void main(String[] args) {
        List<Player> players = Arrays.asList(new Player(1), new Player(2), new Player(3), new Player(4));
        Game game = new Game(players, new Deck());
        game.dealAndSortHands();                                     // 4 players, 13 sorted cards each
    }
}
