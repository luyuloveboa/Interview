package cardgame2.base;

public class Card implements Comparable<Card> {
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
