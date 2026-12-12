package supportflow;

import java.util.*;
import testutil.Check;

public class SupportFlowTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        base();
        fu1();
        fu2States();
        fu2Payments();
        fu2Audit();
    }

    static String error(Runnable r) {
        try { r.run(); return "no error"; } catch (RuntimeException e) { return e.getClass().getSimpleName(); }
    }

    // ---------------- base ----------------

    static void base() {
        Check.section("base: ordered rules, first match wins");
        var e = new supportflow.base.SupportEngine();
        e.addRule("fraud words", supportflow.base.SupportEngine.textContains("chargeback"), supportflow.base.SupportEngine.Action.ESCALATE)
         .addRule("small refund", supportflow.base.SupportEngine.typeIs("refund").and(supportflow.base.SupportEngine.amountAtMost(5000)),
                 supportflow.base.SupportEngine.Action.AUTO_REFUND)
         .addRule("vip", supportflow.base.SupportEngine.tierIn(supportflow.base.SupportEngine.Tier.ENTERPRISE), supportflow.base.SupportEngine.Action.ESCALATE)
         .addRule("faq", supportflow.base.SupportEngine.typeIs("shipping_status"), supportflow.base.SupportEngine.Action.AUTO_REPLY);
        var FREE = supportflow.base.SupportEngine.Tier.FREE;
        var ENT = supportflow.base.SupportEngine.Tier.ENTERPRISE;
        Check.eq("small refund", e.route(new supportflow.base.SupportEngine.Request("1", "refund", 4999, FREE, "broken")).toString(),
                "Decision[action=AUTO_REFUND, rule=small refund]");
        Check.eq("amount at the boundary is included", e.route(new supportflow.base.SupportEngine.Request("2", "REFUND", 5000, FREE, "")).action().toString(),
                "AUTO_REFUND");
        Check.eq("big refund falls through to default", e.route(new supportflow.base.SupportEngine.Request("3", "refund", 5001, FREE, "x")).toString(),
                "Decision[action=ESCALATE, rule=default]");
        Check.eq("earlier rule wins over later", e.route(new supportflow.base.SupportEngine.Request("4", "refund", 100, FREE, "I will file a CHARGEBACK")).rule(),
                "fraud words");
        Check.eq("vip before faq", e.route(new supportflow.base.SupportEngine.Request("5", "shipping_status", 0, ENT, "where?")).rule(), "vip");
        Check.eq("faq", e.route(new supportflow.base.SupportEngine.Request("6", "shipping_status", 0, FREE, "where?")).action().toString(), "AUTO_REPLY");
        Check.eq("null text and null type do not crash", e.route(new supportflow.base.SupportEngine.Request("7", null, 0, FREE, null)).rule(), "default");
        Check.eq("no rules -> escalate", new supportflow.base.SupportEngine().route(new supportflow.base.SupportEngine.Request("8", "refund", 1, FREE, "")).action().toString(),
                "ESCALATE");
        Check.eq("duplicate rule name", error(() -> e.addRule("vip", r -> true, supportflow.base.SupportEngine.Action.AUTO_REPLY)), "IllegalArgumentException");
        Check.eq("reserved name", error(() -> e.addRule("default", r -> true, supportflow.base.SupportEngine.Action.AUTO_REPLY)), "IllegalArgumentException");
        Check.eq("rule order kept", e.ruleNames(), List.of("fraud words", "small refund", "vip", "faq"));
    }

    // ---------------- FU1 ----------------

    static supportflow.fu1.SupportEngine.Request r1(String id, String cust, String order, long paid, long refund, long day) {
        return new supportflow.fu1.SupportEngine.Request(id, cust, order, "refund", paid, refund,
                supportflow.fu1.SupportEngine.Tier.PRO, "item broken", day);
    }

    static void fu1() {
        Check.section("FU1: refunds with limits, idempotent, partial");
        var e = new supportflow.fu1.SupportEngine(new supportflow.fu1.SupportEngine.Limits(8000, 10000));
        e.addRule("refunds", supportflow.fu1.SupportEngine.typeIs("refund"), supportflow.fu1.SupportEngine.Action.AUTO_REFUND);
        e.addRule("faq", supportflow.fu1.SupportEngine.typeIs("faq"), supportflow.fu1.SupportEngine.Action.AUTO_REPLY);

        Check.eq("partial refund", e.handle(r1("a", "c1", "o1", 10000, 3000, 1)).toString(),
                "Outcome[action=AUTO_REFUND, rule=refunds, refundedCents=3000, reason=null]");
        Check.eq("second partial on same order", e.handle(r1("b", "c1", "o1", 10000, 5000, 1)).refundedCents(), 5000L);
        Check.eq("order total 8000 = cap", e.refundedOnOrder("o1"), 8000L);
        Check.eq("one cent over per-order cap -> human", e.handle(r1("c", "c1", "o1", 10000, 1, 2)).toString(),
                "Outcome[action=ESCALATE, rule=refunds, refundedCents=0, reason=exceeds per-order cap]");
        Check.eq("escalated refund changed nothing", e.refundedOnOrder("o1"), 8000L);
        Check.eq("cannot refund more than paid", e.handle(r1("d", "c2", "o2", 500, 600, 1)).reason(), "exceeds amount paid on order");
        Check.eq("exactly what was paid", e.handle(r1("e", "c2", "o3", 600, 600, 1)).refundedCents(), 600L);

        Check.eq("idempotent: same id returns the first outcome", e.handle(r1("a", "c1", "o1", 10000, 3000, 1)).refundedCents(), 3000L);
        Check.eq("idempotent: nothing refunded twice", e.refundedOnOrder("o1"), 8000L);
        Check.eq("same id, different payload -> rejected", error(() -> e.handle(r1("a", "c1", "o1", 10000, 2000, 1))), "IllegalArgumentException");
        Check.eq("escalation is also idempotent", e.handle(r1("c", "c1", "o1", 10000, 1, 2)).action().toString(), "ESCALATE");

        Check.eq("daily cap: c1 has 8000 on day 1", e.refundedOnDay("c1", 1), 8000L);
        Check.eq("daily cap: 2000 more fits exactly", e.handle(r1("f", "c1", "o4", 5000, 2000, 1)).refundedCents(), 2000L);
        Check.eq("daily cap: 1 more on day 1 -> human", e.handle(r1("g", "c1", "o4", 5000, 1, 1)).reason(), "exceeds customer daily cap");
        Check.eq("next day the cap resets", e.handle(r1("h", "c1", "o4", 5000, 1, 2)).refundedCents(), 1L);
        Check.eq("cap is per customer", e.handle(r1("i", "c9", "o9", 5000, 4000, 1)).refundedCents(), 4000L);

        Check.eq("zero refund amount -> human", e.handle(r1("j", "c1", "o5", 5000, 0, 3)).reason(), "refund amount must be positive");
        Check.eq("missing order -> human", e.handle(r1("k", "c1", null, 5000, 10, 3)).reason(), "missing order or customer");
        var faq = new supportflow.fu1.SupportEngine.Request("l", "c1", "o1", "faq", 0, 0, supportflow.fu1.SupportEngine.Tier.FREE, "?", 1);
        Check.eq("non-refund actions refund nothing", e.handle(faq).toString(),
                "Outcome[action=AUTO_REPLY, rule=faq, refundedCents=0, reason=null]");
    }

    // ---------------- FU2 ----------------

    static List<Long> sleeps;

    static supportflow.fu2.SupportEngine engine(supportflow.fu2.SupportEngine.FakePaymentClient pay, int attempts) {
        sleeps = new ArrayList<>();
        List<Long> s = sleeps;
        var e = new supportflow.fu2.SupportEngine(new supportflow.fu2.SupportEngine.Limits(8000, 10000), pay,
                new supportflow.fu2.SupportEngine.RetryPolicy(attempts, 100, 350), ms -> s.add(ms));
        e.addRule("refunds", supportflow.fu2.SupportEngine.typeIs("refund"), supportflow.fu2.SupportEngine.Action.AUTO_REFUND);
        e.addRule("faq", supportflow.fu2.SupportEngine.typeIs("faq"), supportflow.fu2.SupportEngine.Action.AUTO_REPLY);
        e.addRule("angry", supportflow.fu2.SupportEngine.textContains("lawyer"), supportflow.fu2.SupportEngine.Action.ESCALATE);
        return e;
    }

    static supportflow.fu2.SupportEngine.Request r2(String id, String type, String order, long paid, long refund, String text) {
        return new supportflow.fu2.SupportEngine.Request(id, "c1", order, type, paid, refund,
                supportflow.fu2.SupportEngine.Tier.FREE, text, 1);
    }

    static void fu2States() {
        Check.section("FU2: ticket states");
        var pay = new supportflow.fu2.SupportEngine.FakePaymentClient();
        var e = engine(pay, 3);
        Check.eq("faq resolves itself", e.submit(r2("t1", "faq", null, 0, 0, "hours?")).state().toString(), "RESOLVED");
        Check.eq("angry -> escalated", e.submit(r2("t2", "other", null, 0, 0, "my lawyer")).toString(),
                "TicketView[id=t2, state=ESCALATED, action=ESCALATE, rule=angry, refundedCents=0, reason=rule angry]");
        Check.eq("refund without order -> pending info", e.submit(r2("t3", "refund", null, 5000, 0, "broken")).state().toString(), "PENDING_INFO");
        Check.eq("no payment call while pending", pay.calls(), 0);
        Check.eq("info arrives -> refunded and resolved", e.provideInfo("t3", "o1", 1500).toString(),
                "TicketView[id=t3, state=RESOLVED, action=AUTO_REFUND, rule=refunds, refundedCents=1500, reason=refunded 1500]");
        Check.eq("payment used the ticket id as key", pay.refunded(), Map.of("t3", 1500L));
        Check.eq("info on a resolved ticket", error(() -> e.provideInfo("t3", "o1", 10)), "IllegalStateException");
        Check.eq("human resolves escalated", e.resolveByHuman("t2", "called customer").state().toString(), "RESOLVED");
        Check.eq("resolved is final", error(() -> e.escalate("t2", "again")), "IllegalStateException");
        Check.eq("resolveByHuman needs ESCALATED", error(() -> e.resolveByHuman("t1", "x")), "IllegalStateException");
        Check.eq("unknown ticket", error(() -> e.get("nope")), "NoSuchElementException");

        e.submit(r2("t4", "refund", null, 5000, 0, "broken"));
        Check.eq("still missing after info -> pending again", e.provideInfo("t4", null, 0).state().toString(), "PENDING_INFO");
        Check.eq("human can take a pending ticket", e.escalate("t4", "customer called in").state().toString(), "ESCALATED");

        Check.eq("submit is idempotent", e.submit(r2("t3", "refund", null, 5000, 0, "broken")).refundedCents(), 1500L);
        Check.eq("idempotent submit paid once", pay.calls(), 1);
        Check.eq("same id, other payload", error(() -> e.submit(r2("t3", "faq", null, 0, 0, ""))), "IllegalArgumentException");
        Check.eq("limits still apply", e.submit(r2("t5", "refund", "o1", 9000, 7000, "")).reason(), "exceeds per-order cap");
    }

    static void fu2Payments() {
        Check.section("FU2: flaky payment client, retries");
        var pay = new supportflow.fu2.SupportEngine.FakePaymentClient().then(
                supportflow.fu2.SupportEngine.FakePaymentClient.Step.FAIL_RETRYABLE,
                supportflow.fu2.SupportEngine.FakePaymentClient.Step.FAIL_RETRYABLE);
        var e = engine(pay, 4);
        Check.eq("two 503s then success", e.submit(r2("p1", "refund", "o1", 5000, 1000, "")).state().toString(), "RESOLVED");
        Check.eq("three calls", pay.calls(), 3);
        Check.eq("exponential backoff", sleeps, List.of(100L, 200L));
        Check.eq("refunded once", pay.refunded(), Map.of("p1", 1000L));

        var pay2 = new supportflow.fu2.SupportEngine.FakePaymentClient().then(
                supportflow.fu2.SupportEngine.FakePaymentClient.Step.TIMEOUT_AFTER_SUCCESS);
        var e2 = engine(pay2, 3);
        Check.eq("lost response, retry with same key", e2.submit(r2("p2", "refund", "o2", 5000, 700, "")).refundedCents(), 700L);
        Check.eq("provider applied it once", pay2.refunded(), Map.of("p2", 700L));
        Check.eq("limits counted once", e2.refundedOnOrder("o2"), 700L);

        var pay3 = new supportflow.fu2.SupportEngine.FakePaymentClient().then(
                supportflow.fu2.SupportEngine.FakePaymentClient.Step.FAIL_FINAL);
        var e3 = engine(pay3, 5);
        var t3 = e3.submit(r2("p3", "refund", "o3", 5000, 900, ""));
        Check.eq("declined -> human", t3.state() + " / " + t3.reason(), "ESCALATED / payment declined: card account closed");
        Check.eq("no retry on a final error", pay3.calls(), 1);
        Check.eq("declined refund gives the limits back", e3.refundedOnOrder("o3") + "," + e3.refundedOnDay("c1", 1), "0,0");

        var F = supportflow.fu2.SupportEngine.FakePaymentClient.Step.FAIL_RETRYABLE;
        var pay4 = new supportflow.fu2.SupportEngine.FakePaymentClient().then(F, F, F, F, F);
        var e4 = engine(pay4, 4);
        var t4 = e4.submit(r2("p4", "refund", "o4", 5000, 300, ""));
        Check.eq("out of attempts -> unknown", t4.reason(), "payment status unknown: 503 unavailable");
        Check.eq("stopped at maxAttempts", pay4.calls(), 4);
        Check.eq("backoff capped", sleeps, List.of(100L, 200L, 350L));
        Check.eq("unknown outcome keeps the reservation", e4.refundedOnOrder("o4"), 300L);
        var pay5 = new supportflow.fu2.SupportEngine.FakePaymentClient().then(F);
        var e5 = new supportflow.fu2.SupportEngine(new supportflow.fu2.SupportEngine.Limits(8000, 10000), pay5,
                new supportflow.fu2.SupportEngine.RetryPolicy(3, 100, 350), ms -> { throw new InterruptedException(); });
        e5.addRule("refunds", supportflow.fu2.SupportEngine.typeIs("refund"), supportflow.fu2.SupportEngine.Action.AUTO_REFUND);
        var t5 = e5.submit(r2("p5", "refund", "o5", 5000, 400, ""));
        boolean flag = Thread.interrupted();                       // read and clear, so later checks run normally
        Check.eq("interrupted backoff -> unknown, no more attempts", t5.reason() + " / " + pay5.calls(), "payment status unknown: interrupted / 1");
        Check.eq("interrupt flag restored", flag, true);
        Check.eq("interrupted: reservation kept", e5.refundedOnOrder("o5"), 400L);
        Check.eq("bad retry policy", error(() -> new supportflow.fu2.SupportEngine.RetryPolicy(0, 1, 1)), "IllegalArgumentException");
    }

    static void fu2Audit() {
        Check.section("FU2: audit log");
        var pay = new supportflow.fu2.SupportEngine.FakePaymentClient().then(
                supportflow.fu2.SupportEngine.FakePaymentClient.Step.FAIL_RETRYABLE);
        var e = engine(pay, 3);
        e.submit(r2("a1", "refund", null, 5000, 0, ""));
        e.submit(r2("a2", "faq", null, 0, 0, ""));
        e.provideInfo("a1", "o1", 250);
        List<String> lines = new ArrayList<>();
        for (var x : e.audit("a1")) lines.add(x.toString());
        Check.eq("a1 trail", lines, List.of(
                "#1 a1 CREATED refund",
                "#2 a1 ROUTED refunds -> AUTO_REFUND",
                "#3 a1 STATE OPEN->PENDING_INFO (need order id and refund amount)",
                "#7 a1 INFO order=o1 refund=250",
                "#8 a1 STATE PENDING_INFO->OPEN",
                "#9 a1 ROUTED refunds -> AUTO_REFUND",
                "#10 a1 PAY_ATTEMPT 1 amount=250",
                "#11 a1 PAY_ERROR retryable: 503 unavailable",
                "#12 a1 PAY_ATTEMPT 2 amount=250",
                "#13 a1 PAY_OK attempt 2",
                "#14 a1 STATE OPEN->RESOLVED (refunded 250)"));
        Check.eq("global log has every entry in order", e.audit().size(), 14);
        Check.eq("a2 trail", e.audit("a2").size(), 3);
        Check.eq("log is read-only", error(() -> e.audit().clear()), "UnsupportedOperationException");
        int before = e.audit().size();
        e.submit(r2("a2", "faq", null, 0, 0, ""));
        Check.eq("idempotent resubmit adds no audit lines", e.audit().size(), before);
    }
}
