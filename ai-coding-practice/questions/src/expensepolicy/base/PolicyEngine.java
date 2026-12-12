package expensepolicy.base;

import java.util.*;

/**
 * Corporate card policy: per-category maximum per transaction, blocked merchants and blocked categories.
 * {@link #evaluate} returns APPROVE, or REJECT with every reason that applies (not only the first), so the
 * employee can fix everything at once. Category and merchant names are matched case-insensitively.
 */
public class PolicyEngine {
    public enum Decision { APPROVE, REJECT }

    /** Amounts are in cents. */
    public record Expense(String id, String employee, String category, String merchant, long amountCents) {}

    public record Result(Decision decision, List<String> reasons) {}

    private final Map<String, Long> maxPerTxn = new HashMap<>();
    private final Set<String> blockedMerchants = new HashSet<>();
    private final Set<String> blockedCategories = new HashSet<>();

    public PolicyEngine setMaxPerTransaction(String category, long cents) {
        if (cents < 0) throw new IllegalArgumentException("negative limit");
        maxPerTxn.put(norm(category), cents);
        return this;
    }

    public PolicyEngine blockMerchant(String merchant) {
        blockedMerchants.add(norm(merchant));
        return this;
    }

    public PolicyEngine blockCategory(String category) {
        blockedCategories.add(norm(category));
        return this;
    }

    public Result evaluate(Expense e) {
        Objects.requireNonNull(e, "expense");
        List<String> reasons = new ArrayList<>();
        String cat = norm(e.category()), merchant = norm(e.merchant());
        if (e.amountCents() <= 0) reasons.add("amount must be positive");
        if (blockedCategories.contains(cat)) reasons.add("category " + cat + " is blocked");
        if (blockedMerchants.contains(merchant)) reasons.add("merchant " + merchant + " is blocked");
        Long max = maxPerTxn.get(cat);
        if (max != null && e.amountCents() > max)
            reasons.add("amount " + e.amountCents() + " over " + cat + " limit " + max);
        return new Result(reasons.isEmpty() ? Decision.APPROVE : Decision.REJECT, List.copyOf(reasons));
    }

    static String norm(String s) {
        if (s == null || s.isBlank()) throw new IllegalArgumentException("name is required");
        return s.trim().toLowerCase(Locale.ROOT);
    }
}
