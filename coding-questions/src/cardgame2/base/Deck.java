package cardgame2.base;

import java.util.*;

public class Deck {
    public final List<Card> cards = new ArrayList<>();

    public Deck() {
        for (Suit s : Suit.values()) for (Rank r : Rank.values()) cards.add(new Card(s, r));
    }

    public void shuffle(Random random) { Collections.shuffle(cards, random); }
}
