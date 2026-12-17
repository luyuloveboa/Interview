package partnerrouting.fu2;

import java.util.*;
import java.util.function.Predicate;

/**
 * Follow-up: when the chosen bank declines, retry on the other available banks of the pool,
 * each bank at most once. Only the first pick counts toward the split (a retry is a fallback,
 * not new traffic); fallbacks go by weight, highest first, ties in config order starting just
 * after the first pick. If the charge callback throws, the exception propagates: the outcome is
 * unknown, and retrying on another bank could charge the customer twice. Availability is
 * re-checked before each retry. Methods that touch state are synchronized; the charge callback
 * (a network call) runs outside the lock.
 *
 * Part 2: percentage splits via smooth weighted round-robin (the nginx algorithm). Each pick:
 * every available bank adds its weight to its running score, the highest score wins (ties go to
 * config order) and the winner subtracts the total weight of the available banks. This is exact
 * over every full cycle while availability is stable (70/30 holds in each run of 10) and spreads
 * picks out (no 7 chase in a row).
 * A pool with no split gets equal weights, which gives Part 1's round-robin order.
 * An unavailable bank sits out and its share goes to the others in proportion to their weights.
 * When a bank's availability changes, only that bank's score goes back to 0 (in every pool that
 * holds it), so a returning bank does not catch up on the payments it missed and the other banks
 * keep their place in the cycle.
 */
public final class PartnerRouter {
    // [FU1 NEW]
    private static final class Pool {
        final List<String> banks;
        final int[] weight;
        final long[] score;
        Pool(List<String> banks, int[] weight) { this.banks = banks; this.weight = weight; this.score = new long[banks.size()]; }
    }

    private final Map<String, Pool> pools = new HashMap<>();
    private final Map<String, Boolean> available = new HashMap<>();

    /** splits: country -> currency -> bank -> percent; may be null or miss pools (equal split). */
    public PartnerRouter(Map<String, Map<String, List<String>>> partners,
                         Map<String, Map<String, Map<String, Integer>>> splits,
                         Map<String, Boolean> availability) {
        if (partners == null) throw new IllegalArgumentException("partner config is required");
        Map<String, Map<String, Integer>> splitByPool = new HashMap<>();          // [FU1 NEW]
        if (splits != null) for (var c : splits.entrySet()) {
            if (c.getValue() == null) throw new IllegalArgumentException("null split map for " + c.getKey());
            for (var cur : c.getValue().entrySet()) {
                if (cur.getValue() == null) throw new IllegalArgumentException("null split for " + c.getKey() + "/" + cur.getKey());
                Map<String, Integer> pct = new HashMap<>();
                cur.getValue().forEach((b, p) -> {
                    if (p == null) throw new IllegalArgumentException("null percent for " + b);
                    if (pct.put(bank(b), p) != null) throw new IllegalArgumentException("bank twice in split: " + b);
                });
                if (splitByPool.put(key(c.getKey(), cur.getKey()), pct) != null)
                    throw new IllegalArgumentException("split configured twice: " + c.getKey() + "/" + cur.getKey());
            }
        }
        for (var byCountry : partners.entrySet()) {
            if (byCountry.getValue() == null) throw new IllegalArgumentException("null currency map for " + byCountry.getKey());
            for (var byCurrency : byCountry.getValue().entrySet()) {
                if (byCurrency.getValue() == null || byCurrency.getValue().isEmpty())
                    throw new IllegalArgumentException("empty pool " + byCountry.getKey() + "/" + byCurrency.getKey());
                List<String> banks = new ArrayList<>();
                for (String b : byCurrency.getValue()) {
                    String bank = bank(b);
                    if (banks.contains(bank)) throw new IllegalArgumentException("bank listed twice in a pool: " + bank);
                    banks.add(bank);
                }
                String key = key(byCountry.getKey(), byCurrency.getKey());
                int[] w = weights(key, banks, splitByPool.remove(key));
                if (pools.putIfAbsent(key, new Pool(List.copyOf(banks), w)) != null)
                    throw new IllegalArgumentException("pool configured twice: " + key);
            }
        }
        if (!splitByPool.isEmpty()) throw new IllegalArgumentException("split for unknown pool: " + splitByPool.keySet());
        if (availability != null) availability.forEach(this::setAvailability);
    }

    // [FU1 NEW] every bank in the pool gets a positive percent and they add up to 100
    private static int[] weights(String key, List<String> banks, Map<String, Integer> pct) {
        int[] w = new int[banks.size()];
        if (pct == null) { Arrays.fill(w, 1); return w; }
        if (!pct.keySet().equals(new HashSet<>(banks)))
            throw new IllegalArgumentException("split banks " + pct.keySet() + " do not match pool " + key + " " + banks);
        int sum = 0;
        for (int i = 0; i < w.length; i++) {
            w[i] = pct.get(banks.get(i));
            if (w[i] <= 0) throw new IllegalArgumentException("percent must be > 0: " + banks.get(i));
            sum += w[i];
        }
        if (sum != 100) throw new IllegalArgumentException("split for " + key + " adds up to " + sum + ", not 100");
        return w;
    }

    public synchronized void setAvailability(String bankName, boolean isAvailable) {
        String b = bank(bankName);
        Boolean old = available.put(b, isAvailable);
        if (old == null ? !isAvailable : old != isAvailable)                     // [FU1 NEW] zero only that bank's score
            for (Pool p : pools.values()) {
                int i = p.banks.indexOf(b);
                if (i >= 0) p.score[i] = 0;
            }
    }

    public synchronized String route(String country, String currency) {
        String key = key(country, currency);
        Pool p = pools.get(key);
        if (p == null) throw new IllegalArgumentException("no partners for " + key);
        long total = 0;
        int best = -1;
        for (int i = 0; i < p.banks.size(); i++) {
            if (!available.getOrDefault(p.banks.get(i), true)) continue;
            p.score[i] += p.weight[i];
            total += p.weight[i];
            if (best < 0 || p.score[i] > p.score[best]) best = i;
        }
        if (best < 0) throw new IllegalStateException("no available bank for " + key);
        p.score[best] -= total;
        return p.banks.get(best);
    }

    // [FU2 NEW] bank = the bank that approved, or null when every bank declined
    public record Outcome(String bank, List<String> tried) {}

    // [FU2 NEW]
    public Outcome routeWithRetry(String country, String currency, Predicate<String> charge) {
        if (charge == null) throw new IllegalArgumentException("charge callback is required");
        List<String> fallback;
        String first;
        synchronized (this) {
            first = route(country, currency);
            Pool p = pools.get(key(country, currency));
            int n = p.banks.size(), f = p.banks.indexOf(first);
            List<Integer> idx = new ArrayList<>();
            for (int i = 0; i < n; i++) if (i != f) idx.add(i);
            // ties start just after the first pick and wrap, so retry load spreads like the first picks do
            idx.sort((a, b) -> p.weight[b] != p.weight[a] ? Integer.compare(p.weight[b], p.weight[a])
                    : Integer.compare((a - f + n) % n, (b - f + n) % n));
            fallback = new ArrayList<>();
            for (int i : idx) fallback.add(p.banks.get(i));
        }
        List<String> tried = new ArrayList<>();
        tried.add(first);
        if (charge.test(first)) return new Outcome(first, List.copyOf(tried));
        for (String b : fallback) {
            if (!isAvailable(b)) continue;                     // it may have gone down meanwhile
            tried.add(b);
            if (charge.test(b)) return new Outcome(b, List.copyOf(tried));
        }
        return new Outcome(null, List.copyOf(tried));
    }

    private synchronized boolean isAvailable(String bank) { return available.getOrDefault(bank, true); }

    static String key(String country, String currency) {
        if (country == null || currency == null || country.isBlank() || currency.isBlank())
            throw new IllegalArgumentException("country and currency are required");
        return country.trim().toUpperCase(Locale.ROOT) + "|" + currency.trim().toUpperCase(Locale.ROOT);
    }

    static String bank(String name) {
        if (name == null || name.isBlank()) throw new IllegalArgumentException("bank name is required");
        return name.trim().toLowerCase(Locale.ROOT);
    }
}
