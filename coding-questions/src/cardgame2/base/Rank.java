package cardgame2.base;

/** A < 2 < ... < 10 < J < Q < K; value() is 1..13 (used when printing). */
public enum Rank {
    A, TWO, THREE, FOUR, FIVE, SIX, SEVEN, EIGHT, NINE, TEN, J, Q, K;

    public int value() { return ordinal() + 1; }
}
