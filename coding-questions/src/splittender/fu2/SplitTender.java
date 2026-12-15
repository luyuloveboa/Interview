package splittender.fu2;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;

/**
 * Split tender, parts 3 and 4: part 2's gift-card rules, plus a ZIP-code surcharge on the credit
 * remainder and refunds.
 *
 *   timestamp,REFUND,charge_id,refund_amount   ->  "cc_refund,gc_refund"
 *
 * Surcharge ranges are "start_zip-end_zip:rate" (inclusive, non-overlapping); an unmatched ZIP
 * pays rate 0. The surcharge must be a whole number of cents (otherwise the input is rejected).
 * A refund goes back to the credit card first, up to what that charge put on credit (surcharge
 * included, stored at charge time, never recomputed); the rest becomes a new non-expiring gift
 * card REFUND_&lt;charge_id&gt; for the charge's customer, if positive. Old gift cards are not refilled.
 */
public final class SplitTender {
    private SplitTender() {}

    static final long NEVER = Long.MAX_VALUE;

    static final class Card {
        final String id;
        final long validBefore;
        long balance;
        Card(String id, long balance, long validBefore) { this.id = id; this.balance = balance; this.validBefore = validBefore; }
    }

    private record Charge(String customer, long credit, long total) {}

    static final Comparator<Card> SPEND_ORDER =
            Comparator.<Card>comparingLong(c -> c.validBefore).thenComparing(c -> c.id);

    public static List<String> process(List<String> events, List<String> surchargeRates) {
        TreeMap<Integer, int[]> zipStart = new TreeMap<>();          // start zip -> {end zip}
        Map<Integer, BigDecimal> rateOf = new HashMap<>();
        parseRates(surchargeRates, zipStart, rateOf);

        Map<String, TreeSet<Card>> wallets = new HashMap<>();
        Set<String> cardIds = new HashSet<>();
        Map<String, Charge> charges = new HashMap<>();
        Set<String> refunded = new HashSet<>();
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
                    long validBefore = f.length == 6 && !f[5].isEmpty() ? number(f[5], raw) : NEVER;
                    if (!cardIds.add(card)) throw new IllegalArgumentException("duplicate card id: " + card);
                    addCard(wallets, customer, new Card(card, amount, validBefore), ts);
                    out.add("");
                }
                case "CHARGE" -> {
                    if (f.length != 6) throw bad(raw);
                    String charge = id(f[2], raw), customer = id(f[3], raw);
                    long amount = number(f[4], raw);
                    int zip = zip(f[5], raw);
                    if (charges.containsKey(charge)) throw new IllegalArgumentException("duplicate charge id: " + charge);
                    TreeMap<String, Long> debits = new TreeMap<>();
                    long rest = spend(wallets.get(customer), ts, amount, debits);
                    long credit = Math.addExact(rest, surcharge(rest, rate(zip, zipStart, rateOf), raw));
                    charges.put(charge, new Charge(customer, credit, Math.addExact(amount - rest, credit)));
                    out.add(format(credit, debits));
                }
                case "REFUND" -> {
                    if (f.length != 4) throw bad(raw);
                    String chargeId = id(f[2], raw);
                    long amount = number(f[3], raw);
                    Charge c = charges.get(chargeId);
                    if (c == null) throw new IllegalArgumentException("unknown charge: " + raw);
                    if (refunded.contains(chargeId)) throw new IllegalArgumentException("charge already refunded: " + raw);
                    if (amount > c.total) throw new IllegalArgumentException("refund exceeds amount paid: " + raw);
                    refunded.add(chargeId);
                    long cc = Math.min(amount, c.credit), gc = amount - cc;
                    if (gc > 0) {
                        String card = "REFUND_" + chargeId;
                        if (!cardIds.add(card)) throw new IllegalArgumentException("card id already used: " + card);
                        addCard(wallets, c.customer, new Card(card, gc, NEVER), ts);
                    }
                    out.add(cc + "," + gc);
                }
                default -> throw bad(raw);
            }
        }
        return out;
    }

    static void addCard(Map<String, TreeSet<Card>> wallets, String customer, Card card, long ts) {
        if (card.balance > 0 && ts < card.validBefore)
            wallets.computeIfAbsent(customer, k -> new TreeSet<>(SPEND_ORDER)).add(card);
    }

    static long spend(TreeSet<Card> wallet, long ts, long amount, Map<String, Long> debits) {
        if (wallet == null) return amount;
        while (!wallet.isEmpty() && wallet.first().validBefore <= ts) wallet.pollFirst();
        Iterator<Card> it = wallet.iterator();
        while (amount > 0 && it.hasNext()) {
            Card c = it.next();
            long used = Math.min(c.balance, amount);
            c.balance -= used;
            amount -= used;
            debits.put(c.id, used);
            if (c.balance == 0) it.remove();
        }
        return amount;
    }

    static long surcharge(long credit, BigDecimal rate, String raw) {
        try {
            return BigDecimal.valueOf(credit).multiply(rate).setScale(0, RoundingMode.UNNECESSARY).longValueExact();
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("surcharge is not a whole number of cents: " + raw);
        }
    }

    static BigDecimal rate(int zip, TreeMap<Integer, int[]> zipStart, Map<Integer, BigDecimal> rateOf) {
        Map.Entry<Integer, int[]> e = zipStart.floorEntry(zip);
        return e != null && zip <= e.getValue()[0] ? rateOf.get(e.getKey()) : BigDecimal.ZERO;
    }

    static void parseRates(List<String> lines, TreeMap<Integer, int[]> zipStart, Map<Integer, BigDecimal> rateOf) {
        if (lines == null) return;
        for (String line : lines) {
            if (line == null) throw new IllegalArgumentException("null surcharge range");
            String s = line.trim();
            int colon = s.indexOf(':'), dash = s.indexOf('-');
            if (colon < 0 || dash < 0 || dash > colon) throw new IllegalArgumentException("malformed surcharge range: " + line);
            int lo = zip(s.substring(0, dash).trim(), line), hi = zip(s.substring(dash + 1, colon).trim(), line);
            BigDecimal rate;
            try {
                rate = new BigDecimal(s.substring(colon + 1).trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("malformed surcharge range: " + line);
            }
            if (lo > hi || rate.signum() < 0) throw new IllegalArgumentException("malformed surcharge range: " + line);
            Map.Entry<Integer, int[]> before = zipStart.floorEntry(hi);
            if (before != null && before.getValue()[0] >= lo) throw new IllegalArgumentException("overlapping surcharge range: " + line);
            zipStart.put(lo, new int[]{hi});
            rateOf.put(lo, rate);
        }
    }

    static int zip(String s, String raw) {
        if (s.length() != 5) throw bad(raw);
        for (int i = 0; i < 5; i++) if (s.charAt(i) < '0' || s.charAt(i) > '9') throw bad(raw);
        return Integer.parseInt(s);
    }

    static String format(long credit, SortedMap<String, Long> debits) {
        StringBuilder sb = new StringBuilder().append(credit);
        debits.forEach((id, used) -> sb.append(',').append(id).append(':').append(used));
        return sb.toString();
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
