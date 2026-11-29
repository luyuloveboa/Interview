package cardgame3.fu2;

import java.util.*;

public class CardGame {
    static final String RANKS = "23456789TJQKA";                     // index = strength ("10" is stored as "T")

    private final List<List<String>> hands = List.of(new ArrayList<>(), new ArrayList<>());
    private int dealt = 0;
    private final List<String> decisions = new ArrayList<>();        // [FU2 NEW] events, in call order
    private final Boolean[] folded = new Boolean[2];                 // [FU2 NEW] null = not decided yet

    public CardGame() {}

    /** Alternates Player 1, Player 2, Player 1, ... */
    public String dealCard(String card) {
        int p = dealt++ % 2;
        hands.get(p).add(card);
        return "Player " + (p + 1) + " dealt " + card;
    }

    /** [FU2 NEW] Called once per player, after the fourth deal. */
    public void setFoldDecision(int playerId, boolean fold) {
        folded[playerId - 1] = fold;
        decisions.add("Player " + playerId + (fold ? " folds" : " continues"));
    }

    public List<String> checkResult() {
        List<String> res = new ArrayList<>(decisions);               // [FU2 CHANGED] decisions first
        for (int p = 0; p < 2; p++) res.add("Player " + (p + 1) + " hand: " + hands.get(p).toString());
        boolean f1 = Boolean.TRUE.equals(folded[0]), f2 = Boolean.TRUE.equals(folded[1]);
        if (f1 && f2) res.add("No winner");                          // [FU2 NEW]
        else if (f1 || f2) res.add("Winner: Player " + (f1 ? 2 : 1)); // [FU2 NEW] the other one wins, 2 cards each
        else {
            int c = compare(strength(hands.get(0)), strength(hands.get(1)));
            res.add(c > 0 ? "Winner: Player 1" : c < 0 ? "Winner: Player 2" : "Draw");
        }
        return res;
    }

    /**
     * Hand strength as a list compared element by element: [category, ranks that break ties...].
     * Three of a kind = [3, rank]; flush = [2, ranks high to low]; pair = [1, pair rank, kicker];
     * high card = [0, ranks high to low].
     */
    static List<Integer> strength(List<String> hand) {
        List<Integer> r = new ArrayList<>();
        for (String c : hand) r.add(rank(c));
        r.sort(Comparator.reverseOrder());
        if (r.get(0).equals(r.get(2))) return List.of(3, r.get(0));
        if (hand.stream().map(c -> c.charAt(c.length() - 1)).distinct().count() == 1)   // same suit
            return List.of(2, r.get(0), r.get(1), r.get(2));         // distinct cards of one suit: never a pair
        if (r.get(0).equals(r.get(1))) return List.of(1, r.get(0), r.get(2));
        if (r.get(1).equals(r.get(2))) return List.of(1, r.get(1), r.get(0));
        return List.of(0, r.get(0), r.get(1), r.get(2));
    }

    static int compare(List<Integer> a, List<Integer> b) {
        for (int i = 0; i < Math.min(a.size(), b.size()); i++) if (!a.get(i).equals(b.get(i))) return Integer.compare(a.get(i), b.get(i));
        return 0;
    }

    /** "10H" -> rank of "10"; "QS" -> rank of "Q". The suit is the last character. */
    static int rank(String card) {
        String r = card.substring(0, card.length() - 1);
        return RANKS.indexOf(r.equals("10") ? "T" : r);
    }
}
