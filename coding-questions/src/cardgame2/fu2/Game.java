package cardgame2.fu2;

import java.util.*;

public class Game {
    final List<Player> players;
    final Deck deck;
    final Random random;
    final Map<Integer, Integer> score = new LinkedHashMap<>();       // [FU2 NEW] player id -> points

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
        for (Player p : players) score.put(p.id, 0);                 // [FU2 NEW]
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
            score.merge(players.get(winner).id, points, Integer::sum);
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
        for (Player p : players) score.putIfAbsent(p.id, 0);         // called before playTrickRounds(): everyone has 0
        if (score.isEmpty()) return print(out);                      // no players
        int max = Collections.max(score.values());
        for (Map.Entry<Integer, Integer> e : score.entrySet()) out.add("Player " + e.getKey() + ": " + e.getValue());
        for (Map.Entry<Integer, Integer> e : score.entrySet())
            if (e.getValue() == max) out.add("Player " + e.getKey() + " has the highest points");   // ties: all of them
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
}
