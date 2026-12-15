package splittender.base;

import java.util.*;

/**
 * Split tender, part 1: each customer has at most one gift card; a charge spends the gift card
 * first and puts the rest on the credit card.
 *
 * Events (chronological, comma-separated):
 *   timestamp,ADD_GIFTCARD,customer_id,card_id,amount[,valid_before]   ->  ""
 *   timestamp,CHARGE,charge_id,customer_id,amount,zip_code             ->  "credit[,card:used]"
 * valid_before is accepted and ignored in this part. Amounts are non-negative integer cents.
 */
public final class SplitTender {
    private SplitTender() {}

    private static final class Card {
        final String id;
        long balance;
        Card(String id, long balance) { this.id = id; this.balance = balance; }
    }

    public static List<String> process(List<String> events) {
        Map<String, Card> cardOf = new HashMap<>();        // customer -> active card
        Set<String> cardIds = new HashSet<>(), chargeIds = new HashSet<>();
        List<String> out = new ArrayList<>();
        long lastTs = Long.MIN_VALUE;
        for (String raw : events) {
            String[] f = fields(raw);
            if (f.length < 2) throw bad(raw);
            long ts = number(f[0], raw);
            if (ts < lastTs) throw new IllegalArgumentException("events out of order: " + raw);
            lastTs = ts;
            switch (f[1]) {
                case "ADD_GIFTCARD" -> {
                    if (f.length != 5 && f.length != 6) throw bad(raw);
                    String customer = id(f[2], raw), card = id(f[3], raw);
                    long amount = number(f[4], raw);
                    if (!cardIds.add(card)) throw new IllegalArgumentException("duplicate card id: " + card);
                    if (f.length == 6 && !f[5].isEmpty()) number(f[5], raw);   // validated, not used in this part
                    if (amount == 0) { out.add(""); continue; }               // an empty card is never spent
                    Card old = cardOf.get(customer);
                    if (old != null && old.balance > 0)
                        throw new IllegalArgumentException("customer already has an active gift card: " + raw);
                    cardOf.put(customer, new Card(card, amount));
                    out.add("");
                }
                case "CHARGE" -> {
                    if (f.length != 6) throw bad(raw);
                    String charge = id(f[2], raw), customer = id(f[3], raw);
                    long amount = number(f[4], raw);
                    if (!chargeIds.add(charge)) throw new IllegalArgumentException("duplicate charge id: " + charge);
                    Card c = cardOf.get(customer);
                    long used = c == null ? 0 : Math.min(c.balance, amount);
                    StringBuilder sb = new StringBuilder().append(amount - used);
                    if (used > 0) {
                        c.balance -= used;
                        sb.append(',').append(c.id).append(':').append(used);
                    }
                    out.add(sb.toString());
                }
                default -> throw bad(raw);
            }
        }
        return out;
    }

    static String[] fields(String raw) {
        if (raw == null) throw new IllegalArgumentException("null event");
        String[] f = raw.split(",", -1);
        for (int i = 0; i < f.length; i++) f[i] = f[i].trim();
        return f;
    }

    static long number(String s, String raw) {
        try {
            long v = Long.parseLong(s);
            if (v < 0) throw bad(raw);
            return v;
        } catch (NumberFormatException e) {
            throw bad(raw);
        }
    }

    static String id(String s, String raw) {
        if (s.isEmpty()) throw bad(raw);
        return s;
    }

    static IllegalArgumentException bad(String raw) {
        return new IllegalArgumentException("malformed event: " + raw);
    }
}
