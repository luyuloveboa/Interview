package splittender.fu1;

import java.util.*;

/**
 * Split tender, part 2: several gift cards per customer, with expiry.
 *
 * A card is usable at time T only if T < valid_before (empty valid_before = never expires);
 * at or after expiry its balance is void. Spending order: expiring cards by (valid_before,
 * card id), then non-expiring cards by card id; each card is drained before the next.
 * Output lists debited cards sorted by card id (string order), not spending order.
 *
 * Each customer's cards sit in a TreeSet in spending order, so expired cards are always at the
 * front and drained cards are dropped as they empty: a charge costs O((d + 1) log n) for d
 * cards touched.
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

    static final Comparator<Card> SPEND_ORDER =
            Comparator.<Card>comparingLong(c -> c.validBefore).thenComparing(c -> c.id);

    public static List<String> process(List<String> events) {
        Map<String, TreeSet<Card>> wallets = new HashMap<>();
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
                    long validBefore = f.length == 6 && !f[5].isEmpty() ? number(f[5], raw) : NEVER;
                    if (!cardIds.add(card)) throw new IllegalArgumentException("duplicate card id: " + card);
                    if (amount > 0 && ts < validBefore)            // empty or already expired cards can never be spent
                        wallets.computeIfAbsent(customer, k -> new TreeSet<>(SPEND_ORDER))
                               .add(new Card(card, amount, validBefore));
                    out.add("");
                }
                case "CHARGE" -> {
                    if (f.length != 6) throw bad(raw);
                    String charge = id(f[2], raw), customer = id(f[3], raw);
                    long amount = number(f[4], raw);
                    if (!chargeIds.add(charge)) throw new IllegalArgumentException("duplicate charge id: " + charge);
                    TreeMap<String, Long> debits = new TreeMap<>();
                    long left = spend(wallets.get(customer), ts, amount, debits);
                    out.add(format(left, debits));
                }
                default -> throw bad(raw);
            }
        }
        return out;
    }

    /** Spends up to {@code amount} from the wallet at time {@code ts}; returns what is left for credit. */
    static long spend(TreeSet<Card> wallet, long ts, long amount, Map<String, Long> debits) {
        if (wallet == null) return amount;
        while (!wallet.isEmpty() && wallet.first().validBefore <= ts) wallet.pollFirst();   // void expired cards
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
