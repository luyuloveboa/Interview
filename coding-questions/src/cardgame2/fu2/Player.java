package cardgame2.fu2;

import java.util.*;

public class Player {
    public final int id;
    public final List<Card> hand = new ArrayList<>();
    int score;                                                       // [FU2 NEW] points won so far

    public Player(int id) { this.id = id; }
}
