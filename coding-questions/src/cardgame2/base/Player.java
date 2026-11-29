package cardgame2.base;

import java.util.*;

public class Player {
    public final int id;
    public final List<Card> hand = new ArrayList<>();

    public Player(int id) { this.id = id; }
}
