package expensepolicy;

import java.time.LocalDate;
import java.util.*;
import testutil.Check;

public class ExpensePolicyTest {
    public static void main(String[] args) { run(); }

    public static void run() {
        base();
        fu1Precedence();
        fu1Limits();
        fu2Parser();
        fu2ParserErrors();
        fu2Explain();
    }

    static String error(Runnable r) {
        try { r.run(); return "no error"; } catch (RuntimeException e) { return e.getClass().getSimpleName(); }
    }

    static String message(Runnable r) {
        try { r.run(); return "no error"; } catch (RuntimeException e) { return e.getMessage(); }
    }

    // ---------------- base ----------------

    static void base() {
        Check.section("base: per-category max, blocked merchants / categories");
        var p = new expensepolicy.base.PolicyEngine()
                .setMaxPerTransaction("Meals", 5000)
                .blockMerchant("Lucky Casino")
                .blockCategory("gambling");
        Check.eq("under the limit", p.evaluate(new expensepolicy.base.PolicyEngine.Expense("1", "e1", "meals", "Cafe", 4999)).toString(),
                "Result[decision=APPROVE, reasons=[]]");
        Check.eq("exactly at the limit", p.evaluate(new expensepolicy.base.PolicyEngine.Expense("2", "e1", "MEALS", "Cafe", 5000)).decision().toString(), "APPROVE");
        Check.eq("over the limit", p.evaluate(new expensepolicy.base.PolicyEngine.Expense("3", "e1", "meals", "Cafe", 5001)).reasons(),
                List.of("amount 5001 over meals limit 5000"));
        Check.eq("no limit for category", p.evaluate(new expensepolicy.base.PolicyEngine.Expense("4", "e1", "travel", "Air", 999999)).decision().toString(), "APPROVE");
        Check.eq("all reasons, not only the first", p.evaluate(new expensepolicy.base.PolicyEngine.Expense("5", "e1", "Gambling", " lucky casino ", 10)).reasons(),
                List.of("category gambling is blocked", "merchant lucky casino is blocked"));
        Check.eq("zero amount", p.evaluate(new expensepolicy.base.PolicyEngine.Expense("6", "e1", "meals", "Cafe", 0)).reasons(),
                List.of("amount must be positive"));
        Check.eq("blank merchant", error(() -> p.evaluate(new expensepolicy.base.PolicyEngine.Expense("7", "e1", "meals", " ", 10))), "IllegalArgumentException");
        Check.eq("negative limit", error(() -> p.setMaxPerTransaction("x", -1)), "IllegalArgumentException");
    }

    // ---------------- FU1 ----------------

    static final LocalDate D1 = LocalDate.of(2026, 3, 5), D2 = LocalDate.of(2026, 3, 6), APR = LocalDate.of(2026, 4, 1);

    static expensepolicy.fu1.PolicyEngine.Expense x1(String id, String emp, String team, String cat, String merchant, long amt, LocalDate d) {
        return new expensepolicy.fu1.PolicyEngine.Expense(id, emp, team, cat, merchant, amt, d);
    }

    static void fu1Precedence() {
        Check.section("FU1: most specific scope wins");
        var C = expensepolicy.fu1.PolicyEngine.Scope.COMPANY;
        var T = expensepolicy.fu1.PolicyEngine.Scope.TEAM;
        var E = expensepolicy.fu1.PolicyEngine.Scope.EMPLOYEE;
        var MAX = expensepolicy.fu1.PolicyEngine.Kind.MAX_PER_TXN;
        var BLOCK = expensepolicy.fu1.PolicyEngine.Kind.CATEGORY_BLOCKED;
        var p = new expensepolicy.fu1.PolicyEngine()
                .addRule(C, null, MAX, "meals", 5000)
                .addRule(T, "eng", MAX, "meals", 8000)
                .addRule(E, "bob", MAX, "meals", 2000)
                .addRule(C, null, BLOCK, "gambling", 1)
                .addRule(E, "ann", BLOCK, "gambling", 0)
                .addRule(T, "sales", BLOCK, "travel", 1);
        Check.eq("company limit for others", p.evaluate(x1("1", "zed", "ops", "meals", "Cafe", 6000, D1)).decision().toString(), "REJECT");
        Check.eq("team loosens", p.evaluate(x1("2", "amy", "eng", "meals", "Cafe", 6000, D1)).decision().toString(), "APPROVE");
        Check.eq("employee tightens even inside the loose team", p.evaluate(x1("3", "bob", "eng", "meals", "Cafe", 3000, D1)).reasons(),
                List.of("amount 3000 over per-transaction limit (employee bob MAX_PER_TXN meals=2000)"));
        Check.eq("employee allow beats company block", p.evaluate(x1("4", "ann", "ops", "gambling", "Casino", 10, D1)).decision().toString(), "APPROVE");
        Check.eq("company block for others", p.evaluate(x1("5", "zed", "ops", "gambling", "Casino", 10, D1)).reasons(),
                List.of("category gambling is blocked (company CATEGORY_BLOCKED gambling=1)"));
        Check.eq("team block applies only to that team", p.evaluate(x1("6", "zed", "ops", "travel", "Air", 10, D1)).decision().toString(), "APPROVE");
        Check.eq("team block", p.evaluate(x1("7", "sam", "sales", "travel", "Air", 10, D1)).decision().toString(), "REJECT");
        Check.eq("resolve picks employee", String.valueOf(p.resolve("bob", "eng", MAX, "meals")), "employee bob MAX_PER_TXN meals=2000");
        Check.eq("resolve: nothing", String.valueOf(p.resolve("bob", "eng", MAX, "travel")), "null");
        Check.eq("resolve normalizes the subject", String.valueOf(p.resolve("Bob", "eng", MAX, " Meals ")), "employee bob MAX_PER_TXN meals=2000");
        Check.eq("an expense category of * is refused (would double count)", error(() -> p.evaluate(x1("8", "zed", "ops", "*", "Cafe", 10, D1))),
                "IllegalArgumentException");
        p.addRule(T, "eng", MAX, "meals", 9000);
        Check.eq("same setting replaces", String.valueOf(p.resolve("amy", "eng", MAX, "meals")), "team eng MAX_PER_TXN meals=9000");
        Check.eq("company rule with a who", error(() -> p.addRule(C, "x", MAX, "meals", 1)), "IllegalArgumentException");
        Check.eq("team rule without a who", error(() -> p.addRule(T, null, MAX, "meals", 1)), "IllegalArgumentException");
        Check.eq("block with *", error(() -> p.addRule(C, null, BLOCK, "*", 1)), "IllegalArgumentException");
        Check.eq("block value 2", error(() -> p.addRule(C, null, BLOCK, "x", 2)), "IllegalArgumentException");
    }

    static void fu1Limits() {
        Check.section("FU1: daily / monthly limits over history");
        var C = expensepolicy.fu1.PolicyEngine.Scope.COMPANY;
        var T = expensepolicy.fu1.PolicyEngine.Scope.TEAM;
        var p = new expensepolicy.fu1.PolicyEngine()
                .addRule(C, null, expensepolicy.fu1.PolicyEngine.Kind.DAILY_LIMIT, "meals", 6000)
                .addRule(C, null, expensepolicy.fu1.PolicyEngine.Kind.DAILY_LIMIT, "*", 10000)
                .addRule(C, null, expensepolicy.fu1.PolicyEngine.Kind.MONTHLY_LIMIT, "*", 15000)
                .addRule(T, "eng", expensepolicy.fu1.PolicyEngine.Kind.DAILY_LIMIT, "meals", 9000);
        Check.eq("first meal", p.submit(x1("m1", "zed", "ops", "meals", "Cafe", 4000, D1)).decision().toString(), "APPROVE");
        Check.eq("evaluate does not record", p.evaluate(x1("m2", "zed", "ops", "meals", "Cafe", 2000, D1)).decision().toString(), "APPROVE");
        Check.eq("2000 more reaches 6000 exactly", p.submit(x1("m2", "zed", "ops", "meals", "Cafe", 2000, D1)).decision().toString(), "APPROVE");
        Check.eq("one cent over daily meals", p.submit(x1("m3", "zed", "ops", "meals", "Cafe", 1, D1)).reasons(),
                List.of("daily spend 6000+1 over limit (company DAILY_LIMIT meals=6000)"));
        Check.eq("rejected one not counted", p.spentOn("zed", "meals", D1), 6000L);
        Check.eq("other category still fits the * daily limit", p.submit(x1("t1", "zed", "ops", "taxi", "Cab", 4000, D1)).decision().toString(), "APPROVE");
        Check.eq("* daily limit counts all categories", p.submit(x1("t2", "zed", "ops", "taxi", "Cab", 1, D1)).reasons(),
                List.of("daily spend 10000+1 over limit (company DAILY_LIMIT *=10000)"));
        Check.eq("new day resets daily", p.submit(x1("t3", "zed", "ops", "taxi", "Cab", 5000, D2)).decision().toString(), "APPROVE");
        Check.eq("but monthly is 15000 total", p.submit(x1("t4", "zed", "ops", "taxi", "Cab", 1, D2)).reasons(),
                List.of("monthly spend 15000+1 over limit (company MONTHLY_LIMIT *=15000)"));
        Check.eq("new month resets monthly", p.submit(x1("t5", "zed", "ops", "taxi", "Cab", 5000, APR)).decision().toString(), "APPROVE");
        Check.eq("limits are per employee", p.submit(x1("m4", "amy", "ops", "meals", "Cafe", 6000, D1)).decision().toString(), "APPROVE");
        Check.eq("team rule gives eng a larger daily meals limit", p.submit(x1("m5", "ed", "eng", "meals", "Cafe", 8500, D1)).decision().toString(), "APPROVE");
        Check.eq("approved id twice", error(() -> p.submit(x1("m1", "zed", "ops", "meals", "Cafe", 1, D2))), "IllegalArgumentException");
        Check.eq("every broken limit is reported (daily meals, daily *, monthly *)", p.submit(x1("m6", "zed", "ops", "meals", "Cafe", 7000, D1)).reasons().size(), 3);
    }

    // ---------------- FU2 ----------------

    static final String CONFIG = String.join("\n",
            "# company defaults",
            "company max meals 75.00",
            "company max * 2000",
            "company daily * 500.5   # trailing comment",
            "company block-category gambling",
            "company block-merchant \"Lucky Star Casino\"",
            "",
            "team eng max meals 100",
            "employee \"e 7\" allow-category gambling",
            "employee e9 max meals 0.5");

    static expensepolicy.fu2.PolicyEngine.Expense x2(String id, String emp, String team, String cat, String merchant, long amt) {
        return new expensepolicy.fu2.PolicyEngine.Expense(id, emp, team, cat, merchant, amt, D1);
    }

    static void fu2Parser() {
        Check.section("FU2: config parser");
        var p = expensepolicy.fu2.PolicyEngine.fromConfig(CONFIG);
        var MAX = expensepolicy.fu2.PolicyEngine.Kind.MAX_PER_TXN;
        Check.eq("dollars to cents", p.resolve("zed", "ops", MAX, "meals").value(), 7500L);
        Check.eq("one decimal", p.resolve("zed", "ops", expensepolicy.fu2.PolicyEngine.Kind.DAILY_LIMIT, "*").value(), 50050L);
        Check.eq("half a dollar", p.resolve("e9", "ops", MAX, "meals").value(), 50L);
        Check.eq("team rule", p.resolve("amy", "eng", MAX, "meals").source(), "line 8: team eng max meals 100");
        Check.eq("quoted merchant with spaces", p.evaluate(x2("1", "zed", "ops", "meals", "lucky star casino", 100)).fired(),
                List.of("line 6: company block-merchant \"Lucky Star Casino\""));
        Check.eq("quoted employee id", p.evaluate(x2("2", "E 7", "ops", "gambling", "Bingo", 100)).decision().toString(), "APPROVE");
        Check.eq("empty config", expensepolicy.fu2.PolicyEngine.fromConfig("").evaluate(x2("3", "a", null, "x", "y", 1)).decision().toString(), "APPROVE");
        Check.eq("CRLF and comments only", expensepolicy.fu2.PolicyEngine.fromConfig("# hi\r\n  \r\ncompany max meals 1\r\n")
                .resolve("a", null, MAX, "meals").value(), 100L);
        Check.eq("tokenizer: escapes", expensepolicy.fu2.PolicyEngine.tokenize("a \"b \\\"c\\\" d\" e#x", 1), List.of("a", "b \"c\" d", "e"));
        Check.eq("tokenizer: # inside quotes", expensepolicy.fu2.PolicyEngine.tokenize("\"#1 shop\" x", 1), List.of("#1 shop", "x"));
    }

    static void fu2ParserErrors() {
        Check.section("FU2: config errors carry line numbers");
        Check.eq("unknown scope", message(() -> expensepolicy.fu2.PolicyEngine.fromConfig("company max a 1\ndept x max a 1")),
                "line 2: expected company, team or employee, got 'dept'");
        Check.eq("unknown verb", message(() -> expensepolicy.fu2.PolicyEngine.fromConfig("company maxx a 1")), "line 1: unknown verb 'maxx'");
        Check.eq("missing amount", message(() -> expensepolicy.fu2.PolicyEngine.fromConfig("company max a")), "line 1: missing an amount");
        Check.eq("missing team id", message(() -> expensepolicy.fu2.PolicyEngine.fromConfig("team")), "line 1: missing a team id");
        Check.eq("bad amount", message(() -> expensepolicy.fu2.PolicyEngine.fromConfig("company max a 1.234")), "line 1: bad amount '1.234'");
        Check.eq("negative amount", message(() -> expensepolicy.fu2.PolicyEngine.fromConfig("company max a -1")), "line 1: bad amount '-1'");
        Check.eq("extra token", message(() -> expensepolicy.fu2.PolicyEngine.fromConfig("company block-category a 1")), "line 1: unexpected '1'");
        Check.eq("unterminated quote", message(() -> expensepolicy.fu2.PolicyEngine.fromConfig("company block-merchant \"abc")), "line 1: unterminated quote");
        Check.eq("duplicate", message(() -> expensepolicy.fu2.PolicyEngine.fromConfig("company max a 1\n\ncompany max A 2")),
                "line 3: duplicate rule, first set on line 1");
        Check.eq("block *", message(() -> expensepolicy.fu2.PolicyEngine.fromConfig("company block-category *")), "line 1: blocks need a concrete subject");
        Check.eq("empty quoted name", message(() -> expensepolicy.fu2.PolicyEngine.fromConfig("company block-merchant \"\"")), "line 1: name is required");
        Check.eq("error type", error(() -> expensepolicy.fu2.PolicyEngine.fromConfig("x")), "ConfigException");
    }

    static void fu2Explain() {
        Check.section("FU2: explanation of which rule fired");
        var p = expensepolicy.fu2.PolicyEngine.fromConfig(CONFIG);
        var ok = p.evaluate(x2("1", "amy", "eng", "meals", "Cafe", 9000));
        Check.eq("approve lists the rules that were checked", ok.explain(), String.join("\n",
                "APPROVE",
                "  ok   meals per transaction 9000 / 10000 <- line 8: team eng max meals 100",
                "  ok   total per transaction 9000 / 200000 <- line 3: company max * 2000",
                "  ok   total daily 0+9000 / 50050 <- line 4: company daily * 500.5   # trailing comment"));
        var bad = p.evaluate(x2("2", "zed", "ops", "gambling", "Lucky Star Casino", 300000));
        Check.eq("reject explains every failure", bad.explain(), String.join("\n",
                "REJECT",
                "  FAIL category gambling blocked <- line 5: company block-category gambling",
                "  FAIL merchant lucky star casino blocked <- line 6: company block-merchant \"Lucky Star Casino\"",
                "  FAIL total per transaction 300000 / 200000 <- line 3: company max * 2000",
                "  FAIL total daily 0+300000 / 50050 <- line 4: company daily * 500.5   # trailing comment"));
        Check.eq("allowed shows the overriding rule", p.evaluate(x2("3", "e 7", "ops", "gambling", "Bingo", 100)).findings().get(0).toString(),
                "ok   category gambling allowed <- line 9: employee \"e 7\" allow-category gambling");
        p.submit(x2("4", "zed", "ops", "meals", "Cafe", 7500));
        Check.eq("approved history counted, still fits", p.evaluate(x2("5", "zed", "ops", "meals", "Cafe", 7500)).reasons(),
                List.of());
        p.submit(x2("6", "zed", "ops", "taxi", "Cab", 35000));
        Check.eq("daily total now fails", p.evaluate(x2("7", "zed", "ops", "taxi", "Cab", 7551)).reasons(),
                List.of("total daily 42500+7551 / 50050"));
        var api = new expensepolicy.fu2.PolicyEngine().addRule(expensepolicy.fu2.PolicyEngine.Scope.TEAM, "Ops",
                expensepolicy.fu2.PolicyEngine.Kind.MAX_PER_TXN, "meals", 100);
        Check.eq("API-made rules get a source", api.evaluate(x2("8", "zed", "ops", "meals", "Cafe", 101)).fired(),
                List.of("team ops MAX_PER_TXN meals=100"));
        Check.eq("category * refused", error(() -> p.submit(x2("10", "zed", "ops", "*", "Cafe", 10))), "IllegalArgumentException");
        Check.eq("nothing recorded for it", p.spentOn("zed", "*", D1), 42500L);
        Check.eq("built-in amount check", p.evaluate(x2("9", "zed", "ops", "taxi", "Cab", -5)).fired().get(0), "built-in");
    }
}
