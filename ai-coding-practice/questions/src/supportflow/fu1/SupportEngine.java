package supportflow.fu1;

import java.util.*;
import java.util.function.Predicate;

/**
 * Routes customer-support requests with ordered rules (first match wins, no match -> ESCALATE) and, for
 * AUTO_REFUND, actually issues the refund within limits:
 * <ul>
 *   <li>a refund never takes an order's total refunds above what was paid;</li>
 *   <li>per-order cap: automatic refunds on one order add up to at most {@code perOrderCapCents};</li>
 *   <li>per-customer daily cap: automatic refunds to one customer on one day add up to at most
 *       {@code dailyCapCents};</li>
 *   <li>partial refunds: a request asks for {@code refundCents}, which may be less than the order;
 *       several partial refunds on one order add up;</li>
 *   <li>idempotent by request id: handling the same request again returns the first outcome and refunds
 *       nothing more.</li>
 * </ul>
 * A refund that would break a limit is not trimmed to fit: the whole request goes to a human, with the reason.
 */
public class SupportEngine {
    public enum Tier { FREE, PRO, ENTERPRISE }

    public enum Action { AUTO_REPLY, ESCALATE, AUTO_REFUND }

    /** [FU1 CHANGED] adds customer, order, the refund asked for, and the day (e.g. epoch day). */
    public record Request(String id, String customerId, String orderId, String type, long orderAmountCents,
                          long refundCents, Tier tier, String text, long day) {}

    public record Rule(String name, Predicate<Request> when, Action action) {}

    public record Decision(Action action, String rule) {}

    /** [FU1 NEW] Final result of handling a request. {@code reason} says why a refund was escalated. */
    public record Outcome(Action action, String rule, long refundedCents, String reason) {}

    public record Limits(long perOrderCapCents, long dailyCapCents) {}   // [FU1 NEW]

    public static final String DEFAULT_RULE = "default";

    private final List<Rule> rules = new ArrayList<>();
    private final Limits limits;                                                   // [FU1 NEW]
    private final Map<String, Request> seen = new HashMap<>();                     // [FU1 NEW] request id -> request
    private final Map<String, Outcome> outcomes = new HashMap<>();                 // [FU1 NEW] request id -> outcome
    private final Map<String, Long> refundedByOrder = new HashMap<>();             // [FU1 NEW]
    private final Map<CustomerDay, Long> refundedByCustomerDay = new HashMap<>();  // [FU1 NEW]

    private record CustomerDay(String customerId, long day) {}                    // [FU1 NEW]

    public SupportEngine(Limits limits) {                                          // [FU1 NEW]
        if (limits.perOrderCapCents() < 0 || limits.dailyCapCents() < 0) throw new IllegalArgumentException("negative cap");
        this.limits = limits;
    }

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

    /**
     * Routes the request and carries out the action. Same request id again -> the stored outcome, no new
     * refund. The same id with a different payload is a caller bug and is rejected. [FU1 NEW]
     */
    public Outcome handle(Request req) {
        Objects.requireNonNull(req, "request");
        Request before = seen.get(req.id());
        if (before != null) {
            if (!before.equals(req)) throw new IllegalArgumentException("request id reused with a different payload: " + req.id());
            return outcomes.get(req.id());
        }
        Decision d = route(req);
        Outcome o = d.action() == Action.AUTO_REFUND
                ? refund(req, d.rule())
                : new Outcome(d.action(), d.rule(), 0, null);
        seen.put(req.id(), req);
        outcomes.put(req.id(), o);
        return o;
    }

    /** Checks every limit first, then records the refund, so a refused refund changes nothing. [FU1 NEW] */
    private Outcome refund(Request req, String rule) {
        long amount = req.refundCents();
        String problem = null;
        long onOrder = refundedByOrder.getOrDefault(req.orderId(), 0L);
        CustomerDay dayKey = new CustomerDay(req.customerId(), req.day());
        long today = refundedByCustomerDay.getOrDefault(dayKey, 0L);
        if (req.orderId() == null || req.customerId() == null) problem = "missing order or customer";
        else if (amount <= 0) problem = "refund amount must be positive";
        else if (onOrder + amount > req.orderAmountCents()) problem = "exceeds amount paid on order";
        else if (onOrder + amount > limits.perOrderCapCents()) problem = "exceeds per-order cap";
        else if (today + amount > limits.dailyCapCents()) problem = "exceeds customer daily cap";
        if (problem != null) return new Outcome(Action.ESCALATE, rule, 0, problem);

        refundedByOrder.put(req.orderId(), onOrder + amount);
        refundedByCustomerDay.put(dayKey, today + amount);
        return new Outcome(Action.AUTO_REFUND, rule, amount, null);
    }

    public long refundedOnOrder(String orderId) { return refundedByOrder.getOrDefault(orderId, 0L); }       // [FU1 NEW]

    public long refundedOnDay(String customerId, long day) {                                                // [FU1 NEW]
        return refundedByCustomerDay.getOrDefault(new CustomerDay(customerId, day), 0L);
    }

    // ---- condition helpers ----

    public static Predicate<Request> typeIs(String type) {
        return r -> r.type() != null && r.type().equalsIgnoreCase(type);
    }

    public static Predicate<Request> amountAtMost(long cents) { return r -> r.orderAmountCents() <= cents; }

    public static Predicate<Request> amountAbove(long cents) { return r -> r.orderAmountCents() > cents; }

    public static Predicate<Request> tierIn(Tier... tiers) {
        Set<Tier> set = tiers.length == 0 ? EnumSet.noneOf(Tier.class) : EnumSet.copyOf(Arrays.asList(tiers));
        return r -> set.contains(r.tier());
    }

    public static Predicate<Request> textContains(String word) {
        String w = word.toLowerCase(Locale.ROOT);
        return r -> r.text() != null && r.text().toLowerCase(Locale.ROOT).contains(w);
    }
}
