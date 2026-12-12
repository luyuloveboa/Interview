package supportflow.fu2;

import java.util.*;
import java.util.function.Predicate;

/**
 * Support requests become tickets that move through states:
 * <pre>
 *   OPEN -> PENDING_INFO | ESCALATED | RESOLVED
 *   PENDING_INFO -> OPEN (info arrived) | ESCALATED (a human takes it)
 *   ESCALATED -> RESOLVED (a human closes it)
 *   RESOLVED is final
 * </pre>
 * Routing is unchanged (ordered rules, first match wins, no match -> ESCALATE). An AUTO_REFUND without an
 * order id or refund amount waits in PENDING_INFO. A refund checks the limits from FU1, reserves the amount,
 * then calls a flaky {@link PaymentClient}, retrying retryable errors with exponential backoff and always
 * with the same idempotency key (the ticket id), so a retry after a lost response cannot pay twice.
 * Every step is appended to an audit log.
 *
 * Single-threaded by design: the payment call and its backoff sleeps would otherwise run under a lock.
 */
public class SupportEngine {
    public enum Tier { FREE, PRO, ENTERPRISE }

    public enum Action { AUTO_REPLY, ESCALATE, AUTO_REFUND }

    public enum State { OPEN, PENDING_INFO, ESCALATED, RESOLVED }                         // [FU2 NEW]

    public record Request(String id, String customerId, String orderId, String type, long orderAmountCents,
                          long refundCents, Tier tier, String text, long day) {}

    public record Rule(String name, Predicate<Request> when, Action action) {}

    public record Decision(Action action, String rule) {}

    public record Limits(long perOrderCapCents, long dailyCapCents) {}

    /** [FU2 NEW] How hard to retry: delay before attempt n+1 is min(maxDelay, baseDelay * 2^(n-1)). */
    public record RetryPolicy(int maxAttempts, long baseDelayMs, long maxDelayMs) {
        public RetryPolicy {
            if (maxAttempts < 1 || baseDelayMs < 0 || maxDelayMs < baseDelayMs) throw new IllegalArgumentException("bad retry policy");
        }
    }

    /** [FU2 NEW] Read-only snapshot of a ticket (replaces FU1's Outcome). */
    public record TicketView(String id, State state, Action action, String rule, long refundedCents, String reason) {}

    /** [FU2 NEW] One audit line, e.g. "#3 r1 STATE OPEN->RESOLVED". */
    public record AuditEntry(long seq, String ticketId, String event, String detail) {
        @Override public String toString() { return "#" + seq + " " + ticketId + " " + event + (detail.isEmpty() ? "" : " " + detail); }
    }

    // ---- payment client: interface + deterministic fake ----                          [FU2 NEW]

    public interface PaymentClient {
        /** Refunds {@code cents} on the order. The provider must apply one key at most once. */
        void refund(String idempotencyKey, String orderId, long cents) throws PaymentException;
    }

    public static final class PaymentException extends Exception {
        public final boolean retryable;

        public PaymentException(String message, boolean retryable) {
            super(message);
            this.retryable = retryable;
        }
    }

    public interface Sleeper { void sleep(long ms) throws InterruptedException; }

    /** Scripted fake: each call takes the next step (OK when the script is empty). Dedupes by key like a real provider. */
    public static final class FakePaymentClient implements PaymentClient {
        public enum Step { OK, FAIL_RETRYABLE, FAIL_FINAL, TIMEOUT_AFTER_SUCCESS }

        private final Deque<Step> script = new ArrayDeque<>();
        private final Map<String, Long> refunded = new LinkedHashMap<>();
        private int calls;

        public FakePaymentClient then(Step... steps) {
            script.addAll(Arrays.asList(steps));
            return this;
        }

        @Override public void refund(String key, String orderId, long cents) throws PaymentException {
            calls++;
            Step step = script.isEmpty() ? Step.OK : script.poll();
            switch (step) {
                case OK -> refunded.putIfAbsent(key, cents);
                case FAIL_RETRYABLE -> throw new PaymentException("503 unavailable", true);
                case FAIL_FINAL -> throw new PaymentException("card account closed", false);
                case TIMEOUT_AFTER_SUCCESS -> {                    // money moved, but the response was lost
                    refunded.putIfAbsent(key, cents);
                    throw new PaymentException("timeout", true);
                }
            }
        }

        public int calls() { return calls; }

        public Map<String, Long> refunded() { return Collections.unmodifiableMap(refunded); }
    }

    // ---- engine state ----

    private static final Map<State, Set<State>> ALLOWED = new EnumMap<>(State.class);    // [FU2 NEW]
    static {
        ALLOWED.put(State.OPEN, EnumSet.of(State.PENDING_INFO, State.ESCALATED, State.RESOLVED));
        ALLOWED.put(State.PENDING_INFO, EnumSet.of(State.OPEN, State.ESCALATED));
        ALLOWED.put(State.ESCALATED, EnumSet.of(State.RESOLVED));
        ALLOWED.put(State.RESOLVED, EnumSet.noneOf(State.class));
    }

    private static final class Ticket {                                                  // [FU2 NEW]
        final Request original;
        Request current;
        State state = State.OPEN;
        Action action;
        String rule, reason;
        long refunded;

        Ticket(Request r) { original = r; current = r; }
    }

    private record CustomerDay(String customerId, long day) {}

    public static final String DEFAULT_RULE = "default";

    private final List<Rule> rules = new ArrayList<>();
    private final Limits limits;
    private final PaymentClient payments;                                                // [FU2 NEW]
    private final RetryPolicy retry;                                                     // [FU2 NEW]
    private final Sleeper sleeper;                                                       // [FU2 NEW]
    private final Map<String, Ticket> tickets = new HashMap<>();                         // [FU2 CHANGED] replaces seen/outcomes
    private final Map<String, Long> refundedByOrder = new HashMap<>();
    private final Map<CustomerDay, Long> refundedByCustomerDay = new HashMap<>();
    private final List<AuditEntry> audit = new ArrayList<>();                            // [FU2 NEW]

    public SupportEngine(Limits limits, PaymentClient payments, RetryPolicy retry, Sleeper sleeper) {  // [FU2 CHANGED]
        if (limits.perOrderCapCents() < 0 || limits.dailyCapCents() < 0) throw new IllegalArgumentException("negative cap");
        this.limits = limits;
        this.payments = Objects.requireNonNull(payments);
        this.retry = Objects.requireNonNull(retry);
        this.sleeper = Objects.requireNonNull(sleeper);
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

    // ---- workflow ----

    /** Opens a ticket for the request and runs it as far as it can go. Idempotent by request id. [FU2 CHANGED] */
    public TicketView submit(Request req) {
        Objects.requireNonNull(req, "request");
        Ticket existing = tickets.get(req.id());
        if (existing != null) {
            if (!existing.original.equals(req)) throw new IllegalArgumentException("request id reused with a different payload: " + req.id());
            return view(existing);
        }
        Ticket t = new Ticket(req);
        tickets.put(req.id(), t);
        log(t, "CREATED", req.type());
        process(t);
        return view(t);
    }

    /** Supplies the missing order id / refund amount; the ticket goes back to OPEN and is routed again. [FU2 NEW] */
    public TicketView provideInfo(String ticketId, String orderId, long refundCents) {
        Ticket t = ticket(ticketId);
        requireState(t, State.PENDING_INFO);
        Request r = t.current;
        t.current = new Request(r.id(), r.customerId(), orderId, r.type(), r.orderAmountCents(), refundCents,
                r.tier(), r.text(), r.day());
        log(t, "INFO", "order=" + orderId + " refund=" + refundCents);
        move(t, State.OPEN, null);
        process(t);
        return view(t);
    }

    /** A person takes over a ticket that is OPEN or PENDING_INFO. [FU2 NEW] */
    public TicketView escalate(String ticketId, String reason) {
        Ticket t = ticket(ticketId);
        move(t, State.ESCALATED, reason);
        return view(t);
    }

    /** A person closes an escalated ticket. [FU2 NEW] */
    public TicketView resolveByHuman(String ticketId, String note) {
        Ticket t = ticket(ticketId);
        requireState(t, State.ESCALATED);
        move(t, State.RESOLVED, note);
        return view(t);
    }

    public TicketView get(String ticketId) { return view(ticket(ticketId)); }

    private void process(Ticket t) {
        Decision d = route(t.current);
        t.action = d.action();
        t.rule = d.rule();
        log(t, "ROUTED", d.rule() + " -> " + d.action());
        switch (d.action()) {
            case AUTO_REPLY -> move(t, State.RESOLVED, "auto reply sent");
            case ESCALATE -> move(t, State.ESCALATED, "rule " + d.rule());
            case AUTO_REFUND -> {
                if (t.current.orderId() == null || t.current.refundCents() <= 0) move(t, State.PENDING_INFO, "need order id and refund amount");
                else refund(t);
            }
        }
    }

    private void refund(Ticket t) {
        Request req = t.current;
        long amount = req.refundCents();
        long onOrder = refundedByOrder.getOrDefault(req.orderId(), 0L);
        CustomerDay dayKey = new CustomerDay(req.customerId(), req.day());
        long today = refundedByCustomerDay.getOrDefault(dayKey, 0L);
        String problem = null;
        if (req.customerId() == null) problem = "missing customer";
        else if (onOrder + amount > req.orderAmountCents()) problem = "exceeds amount paid on order";
        else if (onOrder + amount > limits.perOrderCapCents()) problem = "exceeds per-order cap";
        else if (today + amount > limits.dailyCapCents()) problem = "exceeds customer daily cap";
        if (problem != null) {
            log(t, "LIMIT", problem);
            move(t, State.ESCALATED, problem);
            return;
        }
        // [FU2 NEW] reserve before paying, so the limits hold even while the call is in flight
        refundedByOrder.put(req.orderId(), onOrder + amount);
        refundedByCustomerDay.put(dayKey, today + amount);

        String lastError = null;
        boolean definitelyNotPaid = false;
        for (int attempt = 1; attempt <= retry.maxAttempts(); attempt++) {
            log(t, "PAY_ATTEMPT", attempt + " amount=" + amount);
            try {
                payments.refund(t.original.id(), req.orderId(), amount);   // same key on every attempt
                t.refunded = amount;
                log(t, "PAY_OK", "attempt " + attempt);
                move(t, State.RESOLVED, "refunded " + amount);
                return;
            } catch (PaymentException e) {
                lastError = e.getMessage();
                log(t, "PAY_ERROR", (e.retryable ? "retryable: " : "final: ") + lastError);
                if (!e.retryable) { definitelyNotPaid = true; break; }
                if (attempt == retry.maxAttempts()) break;
                long delay = retry.baseDelayMs();                     // base * 2^(attempt-1), capped, no overflow
                for (int i = 1; i < attempt && delay < retry.maxDelayMs(); i++) delay *= 2;
                delay = Math.min(delay, retry.maxDelayMs());
                try {
                    sleeper.sleep(delay);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    lastError = "interrupted";
                    break;
                }
            }
        }
        if (definitelyNotPaid) {                                   // declined: nothing moved, give the limits back
            refundedByOrder.put(req.orderId(), refundedByOrder.get(req.orderId()) - amount);
            refundedByCustomerDay.put(dayKey, refundedByCustomerDay.get(dayKey) - amount);
            move(t, State.ESCALATED, "payment declined: " + lastError);
        } else {                                                   // maybe paid: keep the reservation, a human checks
            move(t, State.ESCALATED, "payment status unknown: " + lastError);
        }
    }

    // ---- helpers ----

    private void move(Ticket t, State to, String reason) {
        if (!ALLOWED.get(t.state).contains(to)) throw new IllegalStateException("ticket " + t.original.id() + ": " + t.state + " -> " + to + " not allowed");
        log(t, "STATE", t.state + "->" + to + (reason == null ? "" : " (" + reason + ")"));
        t.state = to;
        t.reason = reason;
    }

    private static void requireState(Ticket t, State s) {
        if (t.state != s) throw new IllegalStateException("ticket " + t.original.id() + " is " + t.state + ", expected " + s);
    }

    private Ticket ticket(String id) {
        Ticket t = tickets.get(id);
        if (t == null) throw new NoSuchElementException("no ticket " + id);
        return t;
    }

    private void log(Ticket t, String event, String detail) {
        audit.add(new AuditEntry(audit.size() + 1, t.original.id(), event, detail == null ? "" : detail));
    }

    private static TicketView view(Ticket t) {
        return new TicketView(t.original.id(), t.state, t.action, t.rule, t.refunded, t.reason);
    }

    public List<AuditEntry> audit() { return Collections.unmodifiableList(new ArrayList<>(audit)); }   // [FU2 NEW]

    public List<AuditEntry> audit(String ticketId) {                                                    // [FU2 NEW]
        List<AuditEntry> out = new ArrayList<>();
        for (AuditEntry e : audit) if (e.ticketId().equals(ticketId)) out.add(e);
        return Collections.unmodifiableList(out);
    }

    public long refundedOnOrder(String orderId) { return refundedByOrder.getOrDefault(orderId, 0L); }

    public long refundedOnDay(String customerId, long day) {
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
