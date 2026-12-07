package cardgame2;

import java.io.OutputStream;
import java.io.PrintStream;
import java.util.*;
import java.util.function.Supplier;
import java.util.regex.*;
import testutil.Check;

public class CardGame2Test {
    public static void main(String[] args) { run(); }

    public static void run() {
        base();
        fu1();
        fu2();
    }

    /** Runs f with System.out muted (the game prints every line). */
    static <T> T quiet(Supplier<T> f) {
        PrintStream old = System.out;
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
        try { return f.get(); } finally { System.setOut(old); }
    }

    static final Pattern CARD = Pattern.compile("\\{(\\d+):(CLUBS|DIAMONDS|HEARTS|SPADES)\\}");
    static final List<String> SUITS = List.of("CLUBS", "DIAMONDS", "HEARTS", "SPADES");

    /** Parses dealAndSortHands() output into 4 hands of {rank, suitIndex}; "" or an error message. */
    static String checkDeal(List<String> out, List<List<int[]>> hands) {
        if (out.size() != 8) return "expected 8 lines, got " + out.size();
        Set<String> seen = new HashSet<>();
        for (int p = 0; p < 4; p++) {
            if (!out.get(2 * p).equals("Player " + (p + 1) + ": 13 cards")) return "bad header: " + out.get(2 * p);
            String line = out.get(2 * p + 1);
            if (!line.startsWith("Player " + (p + 1) + ": [") || !line.endsWith("]")) return "bad hand line: " + line;
            List<int[]> hand = new ArrayList<>();
            Matcher m = CARD.matcher(line);
            while (m.find()) {
                int r = Integer.parseInt(m.group(1)), s = SUITS.indexOf(m.group(2));
                if (r < 1 || r > 13) return "bad rank " + r;
                if (!seen.add(r + ":" + s)) return "card dealt twice: " + m.group();
                hand.add(new int[]{r, s});
            }
            if (hand.size() != 13) return "player " + (p + 1) + " has " + hand.size() + " cards";
            for (int i = 1; i < 13; i++) {
                int[] a = hand.get(i - 1), b = hand.get(i);
                if (a[1] > b[1] || (a[1] == b[1] && a[0] > b[0])) return "player " + (p + 1) + " hand not sorted at " + i;
            }
            hands.add(hand);
        }
        return seen.size() == 52 ? "" : "only " + seen.size() + " distinct cards";
    }

    /** Checks playTrickRounds() output against the dealt hands; also returns the points per player in pts. */
    static String checkTricks(List<String> out, List<List<int[]>> hands, boolean scoring, int[] pts) {
        List<List<int[]>> h = new ArrayList<>();
        for (List<int[]> x : hands) h.add(new ArrayList<>(x));
        int per = scoring ? 6 : 5, idx = 0, starter = 0;
        if (out.size() != 13 * per) return "expected " + 13 * per + " lines, got " + out.size();
        Pattern played = Pattern.compile("Player (\\d) played \\{(\\d+):(\\w+)\\}");
        for (int t = 0; t < 13; t++) {
            int led = -1, bestRank = -1, winner = -1, points = 0;
            for (int k = 0; k < 4; k++) {
                Matcher m = played.matcher(out.get(idx++));
                if (!m.matches()) return "bad play line: " + out.get(idx - 1);
                int p = Integer.parseInt(m.group(1)) - 1, r = Integer.parseInt(m.group(2)), s = SUITS.indexOf(m.group(3));
                if (p != (starter + k) % 4) return "trick " + (t + 1) + ": player " + (p + 1) + " played out of turn";
                int[] card = null;
                for (int[] c : h.get(p)) if (c[0] == r && c[1] == s) card = c;
                if (card == null) return "trick " + (t + 1) + ": player " + (p + 1) + " doesn't hold that card";
                if (k > 0 && s != led) for (int[] c : h.get(p)) if (c[1] == led) return "trick " + (t + 1) + ": player " + (p + 1) + " didn't follow suit";
                h.get(p).remove(card);
                if (k == 0) led = s;
                if (s == led && r > bestRank) { bestRank = r; winner = p; }
                points += r == 5 ? 5 : r == 10 || r == 13 ? 10 : 0;
            }
            if (!out.get(idx++).equals("Player " + (winner + 1) + " wins the round")) return "trick " + (t + 1) + ": wrong winner line " + out.get(idx - 1);
            if (scoring) {
                if (!out.get(idx++).equals("Round winner took " + points + " points")) return "trick " + (t + 1) + ": wrong points line " + out.get(idx - 1);
                pts[winner] += points;
            }
            starter = winner;
        }
        for (List<int[]> x : h) if (!x.isEmpty()) return "cards left over";
        return "";
    }

    static List<cardgame2.base.Game.Player> players0() {
        List<cardgame2.base.Game.Player> l = new ArrayList<>();
        for (int i = 1; i <= 4; i++) l.add(new cardgame2.base.Game.Player(i));
        return l;
    }

    static void base() {
        Check.section("Card game II: base (deal and sort)");
        Check.eq("main() runs a full deal", () -> quiet(() -> { cardgame2.base.Game.main(new String[0]); return "ok"; }), "ok");
        Check.eq("Card format: ace of clubs", () -> new cardgame2.base.Game.Card(cardgame2.base.Game.Suit.CLUBS, cardgame2.base.Game.Rank.A).toString(), "{1:CLUBS}");
        Check.eq("Card format: king of spades", () -> new cardgame2.base.Game.Card(cardgame2.base.Game.Suit.SPADES, cardgame2.base.Game.Rank.K).toString(), "{13:SPADES}");
        Check.eq("Card format: ten of hearts", () -> new cardgame2.base.Game.Card(cardgame2.base.Game.Suit.HEARTS, cardgame2.base.Game.Rank.TEN).toString(), "{10:HEARTS}");
        Check.eq("deck has 52 distinct cards", () -> {
            Set<String> s = new HashSet<>();
            for (cardgame2.base.Game.Card c : new cardgame2.base.Game.Deck().cards) s.add(c.toString());
            return s.size();
        }, 52);
        Check.eq("sort order: suit first, then A < 2 < ... < K", () -> {
            List<cardgame2.base.Game.Card> l = new ArrayList<>(List.of(
                    new cardgame2.base.Game.Card(cardgame2.base.Game.Suit.DIAMONDS, cardgame2.base.Game.Rank.A),
                    new cardgame2.base.Game.Card(cardgame2.base.Game.Suit.CLUBS, cardgame2.base.Game.Rank.K),
                    new cardgame2.base.Game.Card(cardgame2.base.Game.Suit.CLUBS, cardgame2.base.Game.Rank.A)));
            Collections.sort(l);
            return l.toString();
        }, "[{1:CLUBS}, {13:CLUBS}, {1:DIAMONDS}]");
        Check.eq("seed 1: valid deal", () -> quiet(() -> checkDeal(new cardgame2.base.Game(players0(), new cardgame2.base.Game.Deck(), new Random(1)).dealAndSortHands(), new ArrayList<>())), "");
        Check.eq("same seed, same deal", () -> quiet(() -> new cardgame2.base.Game(players0(), new cardgame2.base.Game.Deck(), new Random(5)).dealAndSortHands()
                .equals(new cardgame2.base.Game(players0(), new cardgame2.base.Game.Deck(), new Random(5)).dealAndSortHands())), true);
        Check.eq("different seeds, different deals", () -> quiet(() -> new cardgame2.base.Game(players0(), new cardgame2.base.Game.Deck(), new Random(5)).dealAndSortHands()
                .equals(new cardgame2.base.Game(players0(), new cardgame2.base.Game.Deck(), new Random(6)).dealAndSortHands())), false);
        Check.eq("500 random deals are all valid", () -> quiet(() -> {
            for (int seed = 0; seed < 500; seed++) {
                String err = checkDeal(new cardgame2.base.Game(players0(), new cardgame2.base.Game.Deck(), new Random(seed)).dealAndSortHands(), new ArrayList<>());
                if (!err.isEmpty()) return "seed " + seed + ": " + err;
            }
            return "ok";
        }), "ok");
        Check.eq("the shuffle is not trivial (P1 doesn't always get all clubs)", () -> quiet(() ->
                new cardgame2.base.Game(players0(), new cardgame2.base.Game.Deck(), new Random(3)).dealAndSortHands().get(1)
                        .equals("Player 1: [{1:CLUBS}, {2:CLUBS}, {3:CLUBS}, {4:CLUBS}, {5:CLUBS}, {6:CLUBS}, {7:CLUBS}, {8:CLUBS}, {9:CLUBS}, {10:CLUBS}, {11:CLUBS}, {12:CLUBS}, {13:CLUBS}]")), false);
    }

    static List<cardgame2.fu1.Game.Player> players1() {
        List<cardgame2.fu1.Game.Player> l = new ArrayList<>();
        for (int i = 1; i <= 4; i++) l.add(new cardgame2.fu1.Game.Player(i));
        return l;
    }

    static String playFu1(int seed) {
        return quiet(() -> {
            cardgame2.fu1.Game g = new cardgame2.fu1.Game(players1(), new cardgame2.fu1.Game.Deck(), new Random(seed));
            List<List<int[]>> hands = new ArrayList<>();
            String err = checkDeal(g.dealAndSortHands(), hands);
            return err.isEmpty() ? checkTricks(g.playTrickRounds(), hands, false, new int[4]) : err;
        });
    }

    static void fu1() {
        Check.section("Card game II: FU1 (13 tricks)");
        Check.eq("main() runs a deal and 13 tricks", () -> quiet(() -> { cardgame2.fu1.Game.main(new String[0]); return "ok"; }), "ok");
        for (int seed : new int[]{1, 2, 3, 4, 5}) Check.eq("seed " + seed + ": every trick follows the rules", () -> playFu1(seed), "");
        Check.eq("first trick is started by Player 1", () -> quiet(() -> {
            cardgame2.fu1.Game g = new cardgame2.fu1.Game(players1(), new cardgame2.fu1.Game.Deck(), new Random(9));
            g.dealAndSortHands();
            return g.playTrickRounds().get(0).startsWith("Player 1 played");
        }), true);
        Check.eq("13 'wins the round' lines", () -> quiet(() -> {
            cardgame2.fu1.Game g = new cardgame2.fu1.Game(players1(), new cardgame2.fu1.Game.Deck(), new Random(10));
            g.dealAndSortHands();
            return (int) g.playTrickRounds().stream().filter(l -> l.endsWith("wins the round")).count();
        }), 13);
        Check.eq("hands are empty afterwards", () -> quiet(() -> {
            List<cardgame2.fu1.Game.Player> ps = players1();
            cardgame2.fu1.Game g = new cardgame2.fu1.Game(ps, new cardgame2.fu1.Game.Deck(), new Random(11));
            g.dealAndSortHands();
            g.playTrickRounds();
            return ps.stream().allMatch(p -> p.hand.isEmpty());
        }), true);
        Check.eq("the validator catches a player who doesn't follow suit", () -> {
            List<List<int[]>> hands = new ArrayList<>();
            for (int p = 0; p < 4; p++) {
                List<int[]> hand = new ArrayList<>();
                for (int r = 1; r <= 13; r++) hand.add(new int[]{r, p});      // player p holds every card of suit p
                hands.add(hand);
            }
            hands.get(1).set(0, new int[]{1, 0});                         // swap: P2 also holds the ace of clubs
            hands.get(0).set(0, new int[]{1, 1});
            List<String> out = new ArrayList<>(List.of("Player 1 played {2:CLUBS}", "Player 2 played {2:DIAMONDS}"));
            return checkTricks(out, hands, false, new int[4]).isEmpty();
        }, false);
        Check.eq("200 random games all follow the rules", () -> {
            for (int seed = 100; seed < 300; seed++) { String e = playFu1(seed); if (!e.isEmpty()) return "seed " + seed + ": " + e; }
            return "ok";
        }, "ok");
    }

    static List<cardgame2.fu2.Game.Player> players2() {
        List<cardgame2.fu2.Game.Player> l = new ArrayList<>();
        for (int i = 1; i <= 4; i++) l.add(new cardgame2.fu2.Game.Player(i));
        return l;
    }

    /** Plays a full FU2 game and checks every line; returns "" or the first problem. */
    static String playFu2(int seed) {
        return quiet(() -> {
            cardgame2.fu2.Game g = new cardgame2.fu2.Game(players2(), new cardgame2.fu2.Game.Deck(), new Random(seed));
            List<List<int[]>> hands = new ArrayList<>();
            String err = checkDeal(g.dealAndSortHands(), hands);
            if (!err.isEmpty()) return err;
            int[] pts = new int[4];
            err = checkTricks(g.playTrickRounds(), hands, true, pts);
            if (!err.isEmpty()) return err;
            List<String> res = g.scoreAndPrintResults();
            int max = Arrays.stream(pts).max().getAsInt(), sum = Arrays.stream(pts).sum();
            if (sum != 100) return "points add up to " + sum;
            List<String> exp = new ArrayList<>();
            for (int p = 0; p < 4; p++) exp.add("Player " + (p + 1) + ": " + pts[p]);
            for (int p = 0; p < 4; p++) if (pts[p] == max) exp.add("Player " + (p + 1) + " has the highest points");
            return res.equals(exp) ? "" : "results " + res + " expected " + exp;
        });
    }

    static void fu2() {
        Check.section("Card game II: FU2 (scoring)");
        Check.eq("main() runs a full game with scoring", () -> quiet(() -> { cardgame2.fu2.Game.main(new String[0]); return "ok"; }), "ok");
        Check.eq("scoring before any trick: everyone 0, all tied", () -> quiet(() ->
                new cardgame2.fu2.Game(players2(), new cardgame2.fu2.Game.Deck(), new Random(1)).scoreAndPrintResults().get(0)), "Player 1: 0");
        Check.eq("3 players (hands 18/17/17): 17 tricks, then it stops", () -> quiet(() -> {
            List<cardgame2.fu2.Game.Player> ps = new ArrayList<>(players2().subList(0, 3));
            cardgame2.fu2.Game g = new cardgame2.fu2.Game(ps, new cardgame2.fu2.Game.Deck(), new Random(5));
            g.dealAndSortHands();
            long tricks = g.playTrickRounds().stream().filter(l -> l.endsWith("wins the round")).count();
            return tricks + " tricks, " + ps.get(0).hand.size() + " card left";
        }), "17 tricks, 1 card left");
        Check.eq("5 is worth 5", () -> cardgame2.fu2.Game.points(new cardgame2.fu2.Game.Card(cardgame2.fu2.Game.Suit.CLUBS, cardgame2.fu2.Game.Rank.FIVE)), 5);
        Check.eq("10 is worth 10", () -> cardgame2.fu2.Game.points(new cardgame2.fu2.Game.Card(cardgame2.fu2.Game.Suit.CLUBS, cardgame2.fu2.Game.Rank.TEN)), 10);
        Check.eq("K is worth 10", () -> cardgame2.fu2.Game.points(new cardgame2.fu2.Game.Card(cardgame2.fu2.Game.Suit.CLUBS, cardgame2.fu2.Game.Rank.K)), 10);
        Check.eq("A and Q are worth 0", () -> cardgame2.fu2.Game.points(new cardgame2.fu2.Game.Card(cardgame2.fu2.Game.Suit.CLUBS, cardgame2.fu2.Game.Rank.A))
                + cardgame2.fu2.Game.points(new cardgame2.fu2.Game.Card(cardgame2.fu2.Game.Suit.CLUBS, cardgame2.fu2.Game.Rank.Q)), 0);
        for (int seed : new int[]{1, 2, 3}) Check.eq("seed " + seed + ": points per trick, standings and winner", () -> playFu2(seed), "");
        Check.eq("a tie lists every top player", () -> quiet(() -> {
            for (int seed = 0; seed < 5000; seed++) {
                cardgame2.fu2.Game g = new cardgame2.fu2.Game(players2(), new cardgame2.fu2.Game.Deck(), new Random(seed));
                g.dealAndSortHands();
                g.playTrickRounds();
                List<String> res = g.scoreAndPrintResults();
                if (res.stream().filter(l -> l.endsWith("highest points")).count() > 1) return playFu2(seed).isEmpty() ? "ok" : playFu2(seed);
            }
            return "no tie found";
        }), "ok");
        Check.eq("300 random games all score correctly", () -> {
            for (int seed = 1000; seed < 1300; seed++) { String e = playFu2(seed); if (!e.isEmpty()) return "seed " + seed + ": " + e; }
            return "ok";
        }, "ok");
        Check.eq("total points are always 100 (4x5 + 4x10 + 4x10)", () -> quiet(() -> {
            cardgame2.fu2.Game g = new cardgame2.fu2.Game(players2(), new cardgame2.fu2.Game.Deck(), new Random(77));
            g.dealAndSortHands();
            g.playTrickRounds();
            return g.scoreAndPrintResults().stream().filter(l -> l.matches("Player \\d: \\d+")).mapToInt(l -> Integer.parseInt(l.substring(10))).sum();
        }), 100);
    }
}
