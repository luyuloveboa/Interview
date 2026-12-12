package supportflow.base;

import java.util.*;
import java.util.function.Predicate;

/**
 * Routes customer-support requests to an action with an ordered list of rules: the first rule whose
 * condition matches decides. If no rule matches, the request goes to a human (ESCALATE), because the
 * safe default for an unknown case is a person, not an automatic refund.
 */
public class SupportEngine {
    public enum Tier { FREE, PRO, ENTERPRISE }

    public enum Action { AUTO_REPLY, ESCALATE, AUTO_REFUND }

    /** One incoming request. Amounts are in cents (long), never double. */
    public record Request(String id, String type, long orderAmountCents, Tier tier, String text) {}

    public record Rule(String name, Predicate<Request> when, Action action) {}

    /** What to do, and which rule said so ("default" when none matched). */
    public record Decision(Action action, String rule) {}

    public static final String DEFAULT_RULE = "default";

    private final List<Rule> rules = new ArrayList<>();

    /** Appends a rule; rules are tried in the order they were added. Names must be unique. */
    public SupportEngine addRule(String name, Predicate<Request> when, Action action) {
        Objects.requireNonNull(when, "when");
        Objects.requireNonNull(action, "action");
        if (name == null || name.isBlank() || name.equals(DEFAULT_RULE)) throw new IllegalArgumentException("bad rule name: " + name);
        for (Rule r : rules) if (r.name().equals(name)) throw new IllegalArgumentException("duplicate rule: " + name);
        rules.add(new Rule(name, when, action));
        return this;
    }

    public Decision route(Request req) {
        Objects.requireNonNull(req, "request");
        for (Rule r : rules) if (r.when().test(req)) return new Decision(r.action(), r.name());
        return new Decision(Action.ESCALATE, DEFAULT_RULE);
    }

    public List<String> ruleNames() {
        List<String> names = new ArrayList<>();
        for (Rule r : rules) names.add(r.name());
        return names;
    }

    // ---- small condition helpers; combine them with Predicate.and / or / negate ----

    public static Predicate<Request> typeIs(String type) {
        return r -> r.type() != null && r.type().equalsIgnoreCase(type);
    }

    public static Predicate<Request> amountAtMost(long cents) { return r -> r.orderAmountCents() <= cents; }

    public static Predicate<Request> amountAbove(long cents) { return r -> r.orderAmountCents() > cents; }

    public static Predicate<Request> tierIn(Tier... tiers) {
        Set<Tier> set = tiers.length == 0 ? EnumSet.noneOf(Tier.class) : EnumSet.copyOf(Arrays.asList(tiers));
        return r -> set.contains(r.tier());
    }

    /** Case-insensitive substring match on the request text; a null text never matches. */
    public static Predicate<Request> textContains(String word) {
        String w = word.toLowerCase(Locale.ROOT);
        return r -> r.text() != null && r.text().toLowerCase(Locale.ROOT).contains(w);
    }
}
