package cardgame3;

import java.lang.reflect.Method;
import java.util.*;
import testutil.Check;

public class CardGame3Test {
    public static void main(String[] args) { run(); }

    public static void run() {
        base();
        fu1();
        fu2();
        randomVsReference();
    }

    static Object call(Object t, String name, Object... args) {
        for (Method m : t.getClass().getMethods())
            if (m.getName().equals(name) && m.getParameterCount() == args.length) {
                try { return m.invoke(t, args); }
                catch (ReflectiveOperationException e) { throw new RuntimeException(e.getCause() != null ? e.getCause() : e); }
            }
        throw new IllegalArgumentException(name);
    }

    /** Deals the cards and returns only checkResult()'s last line (the result). */
    static String result(Object game, String... cards) {
        for (String c : cards) call(game, "dealCard", c);
        @SuppressWarnings("unchecked") List<String> r = (List<String>) call(game, "checkResult");
        return r.get(r.size() - 1);
    }

    static void b(String name, String expected, String... cards) { Check.eq(name, () -> result(new cardgame3.base.CardGame(), cards), expected); }
    static void f1(String name, String expected, String... cards) { Check.eq(name, () -> result(new cardgame3.fu1.CardGame(), cards), expected); }

    static void base() {
        Check.section("Card game III: base (three of a kind > pair > high card)");
        Check.eq("ex: deal events and result", () -> {
            cardgame3.base.CardGame g = new cardgame3.base.CardGame();
            List<String> out = new ArrayList<>();
            for (String c : new String[]{"8H", "8C", "8S", "8D", "KH", "QS"}) out.add(g.dealCard(c));
            out.addAll(g.checkResult());
            return out;
        }, List.of("Player 1 dealt 8H", "Player 2 dealt 8C", "Player 1 dealt 8S", "Player 2 dealt 8D", "Player 1 dealt KH", "Player 2 dealt QS",
                "Player 1 hand: [8H, 8S, KH]", "Player 2 hand: [8C, 8D, QS]", "Winner: Player 1"));
        b("three of a kind beats a pair", "Winner: Player 2", "AH", "2C", "AS", "2D", "KH", "2S");
        b("higher three of a kind", "Winner: Player 1", "9H", "3C", "9S", "3D", "9D", "3S");
        b("pair beats high card", "Winner: Player 1", "2H", "AC", "2S", "KD", "3H", "QS");
        b("higher pair wins before kicker", "Winner: Player 2", "5H", "6C", "5S", "6D", "AH", "2S");
        b("high card: compare from the top", "Winner: Player 1", "AH", "KC", "4S", "QD", "3H", "JS");
        b("high card: second card decides", "Winner: Player 2", "AH", "AC", "9S", "JD", "2H", "3S");
        b("high card: third card decides", "Winner: Player 1", "AH", "AC", "KS", "KD", "4H", "3S");
        b("equal strength: draw (suits don't matter)", "Draw", "AH", "AC", "KS", "KD", "4H", "4S");
        b("10 is a two-character rank", "Winner: Player 2", "9H", "10C", "8S", "2D", "7H", "3S");
        b("10 ranks below J", "Winner: Player 1", "JH", "10C", "2S", "9D", "3H", "4S");
    }

    static void fu1() {
        Check.section("Card game III: FU1 (flush)");
        f1("ex", "Winner: Player 1", "2H", "9C", "6H", "9D", "JH", "AS");
        f1("three of a kind beats a flush", "Winner: Player 2", "2H", "7C", "6H", "7D", "JH", "7S");
        f1("flush beats a pair", "Winner: Player 1", "2C", "AH", "5C", "AD", "9C", "KS");
        f1("flush beats high card", "Winner: Player 2", "AH", "2S", "KC", "5S", "QD", "7S");
        f1("both flushes: higher top card", "Winner: Player 1", "AH", "KS", "2H", "QS", "3H", "JS");
        f1("both flushes: second card decides", "Winner: Player 2", "AH", "AS", "2H", "KS", "3H", "2S");
        f1("both flushes, same ranks: draw", "Draw", "AH", "AS", "KH", "KS", "QH", "QS");
        f1("two of a suit is not a flush", "Winner: Player 1", "3H", "2S", "3C", "9D", "4H", "8S");
        f1("10 inside a flush", "Winner: Player 1", "10D", "9S", "JD", "8S", "QD", "7S");
        f1("pair rules unchanged", "Winner: Player 1", "8H", "8C", "8S", "8D", "KH", "QS");
    }

    static void fu2() {
        Check.section("Card game III: FU2 (fold after two cards each)");
        Check.eq("ex: P1 continues, P2 folds", () -> {
            cardgame3.fu2.CardGame g = new cardgame3.fu2.CardGame();
            for (String c : new String[]{"8H", "8C", "8S", "8D"}) g.dealCard(c);
            g.setFoldDecision(1, false);
            g.setFoldDecision(2, true);
            return g.checkResult();
        }, List.of("Player 1 continues", "Player 2 folds", "Player 1 hand: [8H, 8S]", "Player 2 hand: [8C, 8D]", "Winner: Player 1"));
        Check.eq("both fold: no winner", () -> fold(true, true, false), List.of("Player 1 folds", "Player 2 folds", "Player 1 hand: [2H, 3S]", "Player 2 hand: [AC, AD]", "No winner"));
        Check.eq("P1 folds even with the better cards", () -> last(fold(true, false, false)), "Winner: Player 2");
        Check.eq("decisions are reported in call order", () -> fold(false, true, true).subList(0, 2), List.of("Player 2 folds", "Player 1 continues"));
        Check.eq("both continue: third cards dealt, then compared", () -> {
            cardgame3.fu2.CardGame g = new cardgame3.fu2.CardGame();
            for (String c : new String[]{"2H", "AC", "3S"}) g.dealCard(c);
            g.dealCard("AD");
            g.setFoldDecision(1, false);
            g.setFoldDecision(2, false);
            g.dealCard("2S");
            g.dealCard("KC");
            return g.checkResult();
        }, List.of("Player 1 continues", "Player 2 continues", "Player 1 hand: [2H, 3S, 2S]", "Player 2 hand: [AC, AD, KC]", "Winner: Player 2"));
        Check.eq("both continue: flush still counts", () -> continueBoth("2H", "AC", "6H", "AD", "JH", "KS"), "Winner: Player 1");
        Check.eq("both continue: draw", () -> continueBoth("AH", "AS", "KH", "KS", "4C", "4D"), "Draw");
        Check.eq("both continue: three of a kind", () -> continueBoth("7H", "AS", "7C", "AD", "7D", "KS"), "Winner: Player 1");
        Check.eq("P2 folds with the better cards", () -> {
            cardgame3.fu2.CardGame g = new cardgame3.fu2.CardGame();
            for (String c : new String[]{"2H", "AC", "3S", "AD"}) g.dealCard(c);
            g.setFoldDecision(1, false);
            g.setFoldDecision(2, true);
            return last(g.checkResult());
        }, "Winner: Player 1");
        Check.eq("deal events unchanged", () -> new cardgame3.fu2.CardGame().dealCard("10S"), "Player 1 dealt 10S");
    }

    static List<String> fold(boolean p1, boolean p2, boolean p2First) {
        cardgame3.fu2.CardGame g = new cardgame3.fu2.CardGame();
        for (String c : new String[]{"2H", "AC", "3S", "AD"}) g.dealCard(c);
        if (p2First) { g.setFoldDecision(2, p2); g.setFoldDecision(1, p1); }
        else { g.setFoldDecision(1, p1); g.setFoldDecision(2, p2); }
        return g.checkResult();
    }

    static String continueBoth(String... cards) {
        cardgame3.fu2.CardGame g = new cardgame3.fu2.CardGame();
        for (int i = 0; i < 4; i++) g.dealCard(cards[i]);
        g.setFoldDecision(1, false);
        g.setFoldDecision(2, false);
        g.dealCard(cards[4]);
        g.dealCard(cards[5]);
        return last(g.checkResult());
    }

    static String last(List<String> l) { return l.get(l.size() - 1); }

    // ---- reference: group ranks by count, sort groups by (count, rank) ----
    static final List<String> R = List.of("2", "3", "4", "5", "6", "7", "8", "9", "10", "J", "Q", "K", "A");

    static long score(List<String> hand, boolean flushRule) {
        Map<Integer, Integer> cnt = new TreeMap<>();
        for (String c : hand) cnt.merge(R.indexOf(c.substring(0, c.length() - 1)), 1, Integer::sum);
        List<int[]> groups = new ArrayList<>();
        for (Map.Entry<Integer, Integer> e : cnt.entrySet()) groups.add(new int[]{e.getValue(), e.getKey()});
        groups.sort((a, b) -> a[0] != b[0] ? b[0] - a[0] : b[1] - a[1]);
        int cat = groups.get(0)[0] == 3 ? 3 : groups.get(0)[0] == 2 ? 1 : 0;
        boolean flush = hand.stream().map(c -> c.substring(c.length() - 1)).distinct().count() == 1;
        if (flushRule && flush && cat == 0) cat = 2;
        if (!flushRule && cat == 3) cat = 2;
        long s = cat;
        for (int[] g : groups) for (int i = 0; i < g[0]; i++) s = s * 16 + g[1];
        for (int i = hand.size(); i < 3; i++) s *= 16;
        return s;
    }

    static void randomVsReference() {
        Check.section("Card game III: random deals vs reference");
        Random r = new Random(141);
        List<String> deck = new ArrayList<>();
        for (String rank : R) for (String suit : List.of("C", "D", "H", "S")) deck.add(rank + suit);
        for (int v = 0; v < 2; v++) {
            int bad = 0;
            String first = null;
            for (int it = 0; it < 4000; it++) {
                Collections.shuffle(deck, r);
                List<String> cards = deck.subList(0, 6);
                List<String> h1 = List.of(cards.get(0), cards.get(2), cards.get(4)), h2 = List.of(cards.get(1), cards.get(3), cards.get(5));
                long a = score(h1, v == 1), b2 = score(h2, v == 1);
                String exp = a > b2 ? "Winner: Player 1" : a < b2 ? "Winner: Player 2" : "Draw";
                Object g = v == 0 ? new cardgame3.base.CardGame() : new cardgame3.fu1.CardGame();
                String got = result(g, cards.toArray(new String[0]));
                if (!got.equals(exp) && bad++ == 0) first = cards + ": expected " + exp + ", got " + got;
            }
            String name = (v == 0 ? "base" : "FU1") + ": random deals";
            if (bad == 0) Check.eq(name, 0, 0);
            else Check.fail(name, bad + " wrong. First: " + first);
        }
    }
}
