package partnerrouting.base;

import java.util.*;

/**
 * Part 1: round-robin over the partner banks of one (country, currency) pool, skipping banks
 * that are unavailable right now. Each pool keeps its own pointer; after a pick it points just
 * past the chosen bank; a skipped bank rejoins the rotation in its normal order (no catch-up burst).
 * Country/currency codes match case-insensitively (upper-cased), bank names too (lower-cased).
 * A bank missing from the availability list is available.
 */
public final class PartnerRouter {
    private final Map<String, List<String>> pools = new HashMap<>();   // "US|USD" -> banks in config order
    private final Map<String, Integer> next = new HashMap<>();         // pool -> index to try first
    private final Map<String, Boolean> available = new HashMap<>();    // bank -> availability

    public PartnerRouter(Map<String, Map<String, List<String>>> partners, Map<String, Boolean> availability) {
        if (partners == null) throw new IllegalArgumentException("partner config is required");
        for (var byCountry : partners.entrySet()) {
            if (byCountry.getValue() == null) throw new IllegalArgumentException("null currency map for " + byCountry.getKey());
            for (var byCurrency : byCountry.getValue().entrySet()) {
                List<String> banks = new ArrayList<>();
                Set<String> seen = new HashSet<>();
                if (byCurrency.getValue() == null || byCurrency.getValue().isEmpty())
                    throw new IllegalArgumentException("empty pool " + byCountry.getKey() + "/" + byCurrency.getKey());
                for (String b : byCurrency.getValue()) {
                    String bank = bank(b);
                    if (!seen.add(bank)) throw new IllegalArgumentException("bank listed twice in a pool: " + bank);
                    banks.add(bank);
                }
                String key = key(byCountry.getKey(), byCurrency.getKey());
                if (pools.putIfAbsent(key, List.copyOf(banks)) != null)
                    throw new IllegalArgumentException("pool configured twice: " + key);
                next.put(key, 0);
            }
        }
        if (availability != null) availability.forEach(this::setAvailability);
    }

    public void setAvailability(String bankName, boolean isAvailable) {
        available.put(bank(bankName), isAvailable);
    }

    public String route(String country, String currency) {
        String key = key(country, currency);
        List<String> banks = pools.get(key);
        if (banks == null) throw new IllegalArgumentException("no partners for " + key);
        int n = banks.size(), start = next.get(key);
        for (int i = 0; i < n; i++) {
            int idx = (start + i) % n;
            String b = banks.get(idx);
            if (available.getOrDefault(b, true)) {
                next.put(key, (idx + 1) % n);
                return b;
            }
        }
        throw new IllegalStateException("no available bank for " + key);
    }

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
