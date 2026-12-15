package splittender;

import java.math.BigDecimal;
import java.util.*;

/**
 * Plain re-implementation of parts 2-4 used by the randomized tests: every charge re-sorts the
 * customer's whole card list instead of keeping a TreeSet. rates may be empty (part 2).
 */
public final class Brute {
    private Brute() {}

    static final class Card {
        String id, customer; long balance, validBefore;
    }

    public static List<String> run(List<String> events, List<String> rates) {
        List<Card> cards = new ArrayList<>();
        Map<String, long[]> charges = new HashMap<>();           // id -> {credit, total}
        Map<String, String> customerOf = new HashMap<>();
        List<String> out = new ArrayList<>();
        for (String e : events) {
            String[] f = e.split(",", -1);
            long ts = Long.parseLong(f[0]);
            switch (f[1]) {
                case "ADD_GIFTCARD" -> {
                    Card c = new Card();
                    c.customer = f[2]; c.id = f[3]; c.balance = Long.parseLong(f[4]);
                    c.validBefore = f.length > 5 && !f[5].isEmpty() ? Long.parseLong(f[5]) : Long.MAX_VALUE;
                    cards.add(c);
                    out.add("");
                }
                case "CHARGE" -> {
                    long amount = Long.parseLong(f[4]);
                    List<Card> mine = new ArrayList<>();
                    for (Card c : cards) if (c.customer.equals(f[3]) && ts < c.validBefore && c.balance > 0) mine.add(c);
                    mine.sort(Comparator.<Card>comparingLong(c -> c.validBefore).thenComparing(c -> c.id));
                    TreeMap<String, Long> used = new TreeMap<>();
                    long left = amount;
                    for (Card c : mine) {
                        if (left == 0) break;
                        long u = Math.min(left, c.balance);
                        c.balance -= u; left -= u; used.put(c.id, u);
                    }
                    long credit = left + surcharge(left, f[5], rates);
                    charges.put(f[2], new long[]{credit, amount - left + credit});
                    customerOf.put(f[2], f[3]);
                    StringBuilder sb = new StringBuilder().append(credit);
                    used.forEach((id, u) -> sb.append(',').append(id).append(':').append(u));
                    out.add(sb.toString());
                }
                default -> {                                             // REFUND
                    long amount = Long.parseLong(f[3]);
                    long[] c = charges.get(f[2]);
                    long cc = Math.min(amount, c[0]), gc = amount - cc;
                    if (gc > 0) {
                        Card card = new Card();
                        card.customer = customerOf.get(f[2]); card.id = "REFUND_" + f[2];
                        card.balance = gc; card.validBefore = Long.MAX_VALUE;
                        cards.add(card);
                    }
                    out.add(cc + "," + gc);
                }
            }
        }
        return out;
    }

    static long surcharge(long credit, String zip, List<String> rates) {
        int z = Integer.parseInt(zip);
        for (String r : rates) {
            String[] p = r.split("[-:]");
            if (Integer.parseInt(p[0]) <= z && z <= Integer.parseInt(p[1]))
                return BigDecimal.valueOf(credit).multiply(new BigDecimal(p[2])).longValueExact();
        }
        return 0;
    }

    /** Random events: customers c0..c2, cards with 2-digit-sorted ids, surcharge rates that give whole cents. */
    public static List<String> randomEvents(Random rnd, int n, boolean refunds) {
        List<String> ev = new ArrayList<>();
        List<String> openCharges = new ArrayList<>();
        Map<String, Long> totals = new HashMap<>();
        long ts = 0;
        int cardNo = 0, chargeNo = 0;
        for (int i = 0; i < n; i++) {
            ts += rnd.nextInt(3);
            int kind = rnd.nextInt(refunds ? 3 : 2);
            String cust = "c" + rnd.nextInt(3);
            if (kind == 0) {
                String vb = rnd.nextInt(3) == 0 ? "" : String.valueOf(ts + rnd.nextInt(12) - 2);
                if (!vb.isEmpty() && Long.parseLong(vb) < 0) vb = "0";
                ev.add(ts + ",ADD_GIFTCARD," + cust + ",g" + (10 + cardNo++) + "," + rnd.nextInt(50) * 100 + "," + vb);
            } else if (kind == 1 || openCharges.isEmpty()) {
                String id = "ch" + chargeNo++;
                long amount = rnd.nextInt(80) * 100L;
                String zip = String.format("%05d", rnd.nextInt(30000));
                ev.add(ts + ",CHARGE," + id + "," + cust + "," + amount + "," + zip);
                openCharges.add(id);
            } else {
                String id = openCharges.remove(rnd.nextInt(openCharges.size()));
                ev.add(ts + ",REFUND," + id + ",#");                      // amount filled in by the caller
            }
        }
        return ev;
    }
}
