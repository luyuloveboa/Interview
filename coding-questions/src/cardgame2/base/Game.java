package cardgame2.base;

import java.util.*;

public class Game {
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
}
