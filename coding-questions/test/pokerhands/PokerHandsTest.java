package pokerhands;

import java.util.*;
import java.util.function.Function;
import testutil.Check;

public class PokerHandsTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        base("base", pokerhands.base.PokerHands::strongestHands);
        base("FU1", pokerhands.fu1.PokerHands::strongestHands);
        base("FU2", pokerhands.fu2.PokerHands::strongestHands);
        randomVsReference();
        fu1();
        fu2();
    }

    static List<String> h(String s) { return List.of(s.split(" ")); }
    static List<List<String>> hs(String... s) { List<List<String>> l = new ArrayList<>(); for (String x : s) l.add(h(x)); return l; }

    static void base(String v, Function<List<List<String>>, List<Integer>> f) {
        Check.section("Poker hands " + v + ": strongestHands");
        Check.eq("ex1 pair beats high card", () -> f.apply(hs("2H 2D 5S 9C KD", "AC KH QS JC 9H")), List.of(0));
        Check.eq("ex2 6-high straight beats wheel and trips", () -> f.apply(hs("AH 2D 3C 4S 5H", "2S 3S 4D 5C 6H", "KH KD KC 7S 2D")), List.of(1));
        Check.eq("ex3 identical flushes tie", () -> f.apply(hs("2H 4H 6H 8H TH", "TS 8S 6S 4S 2S", "2C 4C 6C 8C 9C")), List.of(0, 1));
        Check.eq("single hand", () -> f.apply(hs("2H 3D 5S 9C KD")), List.of(0));
        Check.eq("straight flush beats four", () -> f.apply(hs("AS AH AD AC KS", "5D 6D 7D 8D 9D")), List.of(1));
        Check.eq("royal flush beats lower straight flush", () -> f.apply(hs("9H TH JH QH KH", "TS JS QS KS AS")), List.of(1));
        Check.eq("steel wheel is the lowest straight flush", () -> f.apply(hs("AC 2C 3C 4C 5C", "2D 3D 4D 5D 6D")), List.of(1));
        Check.eq("steel wheel still beats four of a kind", () -> f.apply(hs("AC 2C 3C 4C 5C", "KS KH KD KC 2S")), List.of(0));
        Check.eq("four: quad rank first", () -> f.apply(hs("3S 3H 3D 3C AS", "4S 4H 4D 4C 2S")), List.of(1));
        Check.eq("four: then kicker", () -> f.apply(hs("9S 9H 9D 9C 2S", "9S 9H 9D 9C 3H")), List.of(1));
        Check.eq("full house beats flush", () -> f.apply(hs("2H 4H 6H 8H AH", "3S 3H 3D 2C 2S")), List.of(1));
        Check.eq("full house: three's rank before pair's", () -> f.apply(hs("KS KH KD 2C 2S", "QS QH QD AC AS")), List.of(0));
        Check.eq("full house: then pair", () -> f.apply(hs("KS KH KD 2C 2S", "KS KH KC 3C 3S")), List.of(1));
        Check.eq("flush beats straight", () -> f.apply(hs("9S TH JD QC KS", "2C 3C 4C 5C 7C")), List.of(1));
        Check.eq("flush: fifth card decides", () -> f.apply(hs("AH KH QH JH 2H", "AS KS QS JS 3S")), List.of(1));
        Check.eq("broadway beats king-high straight", () -> f.apply(hs("9S TH JD QC KS", "TS JH QD KC AS")), List.of(1));
        Check.eq("no wraparound: QKA23 is high card", () -> f.apply(hs("QS KH AD 2C 3S", "2S 2H 4D 5C 7S")), List.of(1));
        Check.eq("wheel beats trips", () -> f.apply(hs("AH 2D 3C 4S 5H", "AS AC AD 7S 2C")), List.of(0));
        Check.eq("trips: then kickers", () -> f.apply(hs("7S 7H 7D AC 2S", "7S 7H 7C KC QS")), List.of(0));
        Check.eq("trips: second kicker decides", () -> f.apply(hs("7S 7H 7D AC 3S", "7C 7H 7D AS 2C")), List.of(0));
        Check.eq("two pair: higher pair", () -> f.apply(hs("AS AH 2D 2C 3S", "KS KH QD QC JS")), List.of(0));
        Check.eq("two pair: lower pair", () -> f.apply(hs("AS AH 3D 3C 2S", "AD AC 4D 4H 2H")), List.of(1));
        Check.eq("two pair: then fifth card", () -> f.apply(hs("AS AH 3D 3C 2S", "AD AC 3H 3S 4H")), List.of(1));
        Check.eq("pair: pair rank before kickers", () -> f.apply(hs("2S 2H AD KC QS", "3S 3H 4D 5C 6S")), List.of(1));
        Check.eq("pair: last kicker decides", () -> f.apply(hs("8S 8H AD KC 3S", "8D 8C AH KD 4S")), List.of(1));
        Check.eq("high card: last card decides", () -> f.apply(hs("AS KH QD JC 8S", "AH KS QC JD 9H")), List.of(1));
        Check.eq("suits never break ties, all four tie", () -> f.apply(hs("AS KS QH JH 9C", "AH KH QS JS 9D", "AD KD QC JC 9S", "AC KC QD JD 9H")), List.of(0, 1, 2, 3));
        Check.eq("same card in two hands is fine", () -> f.apply(hs("AS AH 2D 3C 4S", "AS KH QD JC 9S")), List.of(0));
        Check.eq("bad rank rejected", () -> { try { f.apply(hs("1S 2H 3D 4C 5S")); return "no error"; } catch (IllegalArgumentException e) { return "IAE"; } }, "IAE");
        Check.eq("bad suit rejected", () -> { try { f.apply(hs("AX 2H 3D 4C 5S")); return "no error"; } catch (IllegalArgumentException e) { return "IAE"; } }, "IAE");
        Check.eq("lower-case rejected", () -> { try { f.apply(hs("as 2H 3D 4C 5S")); return "no error"; } catch (IllegalArgumentException e) { return "IAE"; } }, "IAE");
        Check.eq("duplicate card in a hand rejected", () -> { try { f.apply(hs("AS AS 3D 4C 5S")); return "no error"; } catch (IllegalArgumentException e) { return "IAE"; } }, "IAE");
        Check.eq("four cards rejected", () -> { try { f.apply(hs("AS 2S 3D 4C")); return "no error"; } catch (IllegalArgumentException e) { return "IAE"; } }, "IAE");
        Check.eq("empty input rejected", () -> { try { f.apply(new ArrayList<>()); return "no error"; } catch (IllegalArgumentException e) { return "IAE"; } }, "IAE");
        Check.eq("1000 hands", () -> {
            List<List<String>> many = new ArrayList<>();
            for (int i = 0; i < 999; i++) many.add(h("2S 3H 4D 5C 7S"));
            many.add(h("2H 3D 4C 5S 7H"));
            return f.apply(many).size();
        }, 1000);
    }

    // ---- independent reference: classic list-of-keys comparison, written separately from the solution ----
    static final String R = "23456789TJQKA";

    static List<Integer> refKey(List<String> hand) {
        List<Integer> ranks = new ArrayList<>();
        Set<Character> suits = new HashSet<>();
        for (String c : hand) { ranks.add(R.indexOf(c.charAt(0)) + 2); suits.add(c.charAt(1)); }
        ranks.sort(Collections.reverseOrder());
        Map<Integer, Integer> cnt = new TreeMap<>(Collections.reverseOrder());
        for (int r : ranks) cnt.merge(r, 1, Integer::sum);
        boolean flush = suits.size() == 1;
        boolean distinct = cnt.size() == 5;
        Integer high = null;
        if (distinct && ranks.get(0) - ranks.get(4) == 4) high = ranks.get(0);
        if (distinct && ranks.equals(List.of(14, 5, 4, 3, 2))) high = 5;
        List<Integer> quads = new ArrayList<>(), trips = new ArrayList<>(), pairs = new ArrayList<>(), singles = new ArrayList<>();
        for (Map.Entry<Integer, Integer> e : cnt.entrySet()) {
            switch (e.getValue()) { case 4 -> quads.add(e.getKey()); case 3 -> trips.add(e.getKey()); case 2 -> pairs.add(e.getKey()); default -> singles.add(e.getKey()); }
        }
        List<Integer> k = new ArrayList<>();
        if (high != null && flush) { k.add(8); k.add(high); }
        else if (!quads.isEmpty()) { k.add(7); k.addAll(quads); k.addAll(singles); }
        else if (!trips.isEmpty() && !pairs.isEmpty()) { k.add(6); k.addAll(trips); k.addAll(pairs); }
        else if (flush) { k.add(5); k.addAll(ranks); }
        else if (high != null) { k.add(4); k.add(high); }
        else if (!trips.isEmpty()) { k.add(3); k.addAll(trips); k.addAll(singles); }
        else if (pairs.size() == 2) { k.add(2); k.addAll(pairs); k.addAll(singles); }
        else if (pairs.size() == 1) { k.add(1); k.addAll(pairs); k.addAll(singles); }
        else { k.add(0); k.addAll(ranks); }
        return k;
    }

    static int refCmp(List<String> a, List<String> b) {
        List<Integer> x = refKey(a), y = refKey(b);
        for (int i = 0; i < Math.min(x.size(), y.size()); i++) if (!x.get(i).equals(y.get(i))) return Integer.compare(x.get(i), y.get(i));
        return Integer.compare(x.size(), y.size());
    }

    static List<String> randomHand(Random rnd, boolean biased) {
        List<String> deck = new ArrayList<>();
        String ranks = biased ? "A2345TJQK" : R;
        String suits = biased && rnd.nextInt(3) == 0 ? "S" : "SHDC";
        for (char r : ranks.toCharArray()) for (char s : suits.toCharArray()) deck.add("" + r + s);
        Collections.shuffle(deck, rnd);
        return new ArrayList<>(deck.subList(0, 5));
    }

    static void randomVsReference() {
        Check.section("Poker hands: random hands vs an independent reference");
        Random rnd = new Random(20261224);
        int bad = 0;
        for (int t = 0; t < 4000 && bad == 0; t++) {
            int n = 1 + rnd.nextInt(6);
            List<List<String>> hands = new ArrayList<>();
            for (int i = 0; i < n; i++) hands.add(randomHand(rnd, t % 2 == 0));
            List<Integer> expected = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                boolean beaten = false;
                for (int j = 0; j < n; j++) if (refCmp(hands.get(j), hands.get(i)) > 0) beaten = true;
                if (!beaten) expected.add(i);
            }
            List<Integer> got = pokerhands.base.PokerHands.strongestHands(hands);
            if (!got.equals(expected)) { bad++; Check.eq("random " + hands, got, expected); }
            for (int i = 0; i < n && bad == 0; i++) for (int j = 0; j < n; j++) {
                int s = Integer.signum(Integer.compare(pokerhands.base.PokerHands.score(hands.get(i)), pokerhands.base.PokerHands.score(hands.get(j))));
                if (s != Integer.signum(refCmp(hands.get(i), hands.get(j)))) { bad++; Check.eq("pairwise " + hands.get(i) + " vs " + hands.get(j), s, Integer.signum(refCmp(hands.get(i), hands.get(j)))); break; }
            }
        }
        Check.eq("4000 random rounds agree", bad, 0);
    }

    static List<String> ranked(List<List<String>> hands) {
        List<String> out = new ArrayList<>();
        for (pokerhands.fu1.PokerHands.Ranked r : pokerhands.fu1.PokerHands.rankHands(hands)) out.add(r.index() + " " + r.category() + " #" + r.rank());
        return out;
    }

    static void fu1() {
        Check.section("Poker hands FU1: category and rank for each hand");
        Check.eq("ex2 ranked", () -> ranked(hs("AH 2D 3C 4S 5H", "2S 3S 4D 5C 6H", "KH KD KC 7S 2D")),
                List.of("1 straight #1", "0 straight #2", "2 three of a kind #3"));
        Check.eq("ties share a rank, next rank skips", () -> ranked(hs("2C 4C 6C 8C 9C", "2H 4H 6H 8H TH", "TS 8S 6S 4S 2S", "2S 3H 5D 7C 9S")),
                List.of("1 flush #1", "2 flush #1", "0 flush #3", "3 high card #4"));
        Check.eq("all nine categories named", () -> ranked(hs("2S 4H 6D 8C TS", "2S 2H 6D 8C TS", "2S 2H 6D 6C TS", "2S 2H 2D 8C TS",
                        "2S 3H 4D 5C 6S", "2S 4S 6S 8S TS", "2S 2H 2D 8C 8S", "2S 2H 2D 2C TS", "2S 3S 4S 5S 6S")),
                List.of("8 straight flush #1", "7 four of a kind #2", "6 full house #3", "5 flush #4", "4 straight #5",
                        "3 three of a kind #6", "2 two pair #7", "1 one pair #8", "0 high card #9"));
        Check.eq("single hand is rank 1", () -> ranked(hs("AS KH QD JC 9S")), List.of("0 high card #1"));
        Check.eq("all tied are rank 1, input order", () -> ranked(hs("AS KS QH JH 9C", "AH KH QS JS 9D", "AD KD QC JC 9S")),
                List.of("0 high card #1", "1 high card #1", "2 high card #1"));
        Check.eq("rank 1 hands match strongestHands (random)", () -> {
            Random rnd = new Random(7);
            for (int t = 0; t < 500; t++) {
                List<List<String>> hands = new ArrayList<>();
                int n = 1 + rnd.nextInt(8);
                for (int i = 0; i < n; i++) hands.add(randomHand(rnd, true));
                List<Integer> top = new ArrayList<>();
                for (pokerhands.fu1.PokerHands.Ranked r : pokerhands.fu1.PokerHands.rankHands(hands)) if (r.rank() == 1) top.add(r.index());
                Collections.sort(top);
                if (!top.equals(pokerhands.fu1.PokerHands.strongestHands(hands))) return "mismatch at " + t;
            }
            return "ok";
        }, "ok");
    }

    static void fu2() {
        Check.section("Poker hands FU2: Texas hold'em, best 5 of 7");
        java.util.function.BiFunction<String, String[], List<Integer>> w = (board, holes) -> {
            List<List<String>> hl = new ArrayList<>();
            for (String x : holes) hl.add(h(x));
            return pokerhands.fu2.PokerHands.holdemWinners(h(board), hl);
        };
        Check.eq("pocket aces beat king pair", () -> w.apply("2S 7H 9D JC 4S", new String[]{"AS AH", "KS KH"}), List.of(0));
        Check.eq("flush made with the board", () -> w.apply("2H 7H 9H JC 4S", new String[]{"AH 3H", "JS JD"}), List.of(0));
        Check.eq("board plays: everyone ties", () -> w.apply("TS JH QD KC AS", new String[]{"2C 3D", "4H 5S"}), List.of(0, 1));
        Check.eq("wheel from 7 cards", () -> w.apply("AS 2H 3D KC QS", new String[]{"4C 5D", "KD QH"}), List.of(0));
        Check.eq("higher straight chosen out of 7", () -> w.apply("3S 4H 5D 6C KS", new String[]{"2C 7D", "AH 2D"}), List.of(0));
        Check.eq("kicker from hole card decides", () -> w.apply("AS AH 7D 8C 2S", new String[]{"KD 3C", "QD 3H"}), List.of(0));
        Check.eq("kicker too low to play: tie", () -> w.apply("AS AH KD QC JS", new String[]{"2D 3C", "4D 5H"}), List.of(0, 1));
        Check.eq("full house with two trips on 7 cards", () -> w.apply("9S 9H 9D 4C 4S", new String[]{"4H 2D", "QS QH"}), List.of(1));
        Check.eq("straight flush hidden in 7", () -> w.apply("5H 6H 7H KS KD", new String[]{"8H 9H", "KH KC"}), List.of(0));
        Check.eq("card dealt twice rejected", () -> { try { w.apply("2S 7H 9D JC 4S", new String[]{"AS AH", "AS KH"}); return "no error"; } catch (IllegalArgumentException e) { return "IAE"; } }, "IAE");
        Check.eq("hole card on board rejected", () -> { try { w.apply("2S 7H 9D JC 4S", new String[]{"2S AH"}); return "no error"; } catch (IllegalArgumentException e) { return "IAE"; } }, "IAE");
        Check.eq("bad card on board rejected", () -> { try { w.apply("2S 7H 9D JC XX", new String[]{"AS AH"}); return "no error"; } catch (IllegalArgumentException e) { return "IAE"; } }, "IAE");
        Check.eq("FU2 copy of rankHands", () -> {
            List<String> out = new ArrayList<>();
            for (pokerhands.fu2.PokerHands.Ranked r : pokerhands.fu2.PokerHands.rankHands(hs("2S 2H 6D 8C TS", "2S 3S 4S 5S 6S", "2C 4C 6C 8C 9C", "AS KH QD JC 9S")))
                out.add(r.index() + " " + r.category() + " #" + r.rank());
            return out;
        }, List.of("1 straight flush #1", "2 flush #2", "0 one pair #3", "3 high card #4"));
        Check.eq("board must have 5 cards", () -> { try { w.apply("2S 7H 9D JC", new String[]{"AS AH"}); return "no error"; } catch (IllegalArgumentException e) { return "IAE"; } }, "IAE");
        Check.eq("best of 7 equals best over all 5-subsets of the reference (random)", () -> {
            Random rnd = new Random(99);
            for (int t = 0; t < 300; t++) {
                List<String> deck = new ArrayList<>();
                for (char r : R.toCharArray()) for (char s : "SHDC".toCharArray()) deck.add("" + r + s);
                Collections.shuffle(deck, rnd);
                int players = 2 + rnd.nextInt(5);
                List<String> board = deck.subList(0, 5);
                List<List<String>> holes = new ArrayList<>();
                for (int p = 0; p < players; p++) holes.add(deck.subList(5 + 2 * p, 7 + 2 * p));
                List<List<String>> bestHands = new ArrayList<>();
                for (List<String> hole : holes) {
                    List<String> seven = new ArrayList<>(board); seven.addAll(hole);
                    List<String> best = null;
                    for (int m = 0; m < 128; m++) if (Integer.bitCount(m) == 5) {
                        List<String> five = new ArrayList<>();
                        for (int i = 0; i < 7; i++) if ((m >> i & 1) == 1) five.add(seven.get(i));
                        if (best == null || refCmp(five, best) > 0) best = five;
                    }
                    bestHands.add(best);
                }
                List<Integer> exp = new ArrayList<>();
                for (int i = 0; i < players; i++) {
                    boolean beaten = false;
                    for (int j = 0; j < players; j++) if (refCmp(bestHands.get(j), bestHands.get(i)) > 0) beaten = true;
                    if (!beaten) exp.add(i);
                }
                if (!exp.equals(pokerhands.fu2.PokerHands.holdemWinners(board, holes))) return "mismatch at " + t;
            }
            return "ok";
        }, "ok");
    }
}
