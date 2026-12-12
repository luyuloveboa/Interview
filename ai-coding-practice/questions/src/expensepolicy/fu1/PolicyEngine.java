package expensepolicy.fu1;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.*;

/**
 * Corporate card policy with company / team / employee rules and spend limits over time.
 *
 * <p>A rule sets one setting: (kind, subject) -> value, e.g. (MAX_PER_TXN, "meals") -> 5000. Precedence:
 * for each setting the most specific scope that defines it wins (EMPLOYEE, then the employee's TEAM, then
 * COMPANY), so an employee rule can loosen or tighten a company rule. Blocks use value 1 = blocked,
 * 0 = allowed, so "allow" at a narrower scope overrides "block" at a wider one.
 *
 * <p>Limits (MAX_PER_TXN, DAILY_LIMIT, MONTHLY_LIMIT) take a category or "*" (all categories together);
 * both the category's limit and the "*" limit are checked, each resolved on its own. Daily and monthly
 * limits are per employee (a team rule gives each member that limit, not a shared pool), over approved
 * expenses only; months are calendar months.
 */
public class PolicyEngine {
    public enum Decision { APPROVE, REJECT }

    public enum Scope { EMPLOYEE, TEAM, COMPANY }                                       // [FU1 NEW] most specific first

    public enum Kind { MAX_PER_TXN, DAILY_LIMIT, MONTHLY_LIMIT, CATEGORY_BLOCKED, MERCHANT_BLOCKED }  // [FU1 NEW]

    /** [FU1 CHANGED] adds team and date. */
    public record Expense(String id, String employee, String team, String category, String merchant,
                          long amountCents, LocalDate date) {}

    public record Result(Decision decision, List<String> reasons) {}

    /** [FU1 NEW] {@code who} is the team or employee id, null for COMPANY. */
    public record Rule(Scope scope, String who, Kind kind, String subject, long value) {
        @Override public String toString() {
            return scope.name().toLowerCase(Locale.ROOT) + (who == null ? "" : " " + who) + " " + kind + " " + subject + "=" + value;
        }
    }

    public static final String ALL = "*";

    private record Key(Scope scope, String who, Kind kind, String subject) {}           // [FU1 NEW]

    private record SpendKey(String employee, String subject, String period) {}           // [FU1 NEW]

    private final Map<Key, Rule> rules = new HashMap<>();                               // [FU1 CHANGED]
    private final Map<SpendKey, Long> spent = new HashMap<>();                           // [FU1 NEW] running totals
    private final Set<String> approvedIds = new HashSet<>();                             // [FU1 NEW]

    /** Adds a rule, replacing one with the same scope, who, kind and subject. [FU1 NEW] */
    public PolicyEngine addRule(Scope scope, String who, Kind kind, String subject, long value) {
        Objects.requireNonNull(scope, "scope");
        Objects.requireNonNull(kind, "kind");
        if ((scope == Scope.COMPANY) != (who == null)) throw new IllegalArgumentException("who must be null exactly for COMPANY rules");
        if (value < 0) throw new IllegalArgumentException("negative value");
        boolean block = kind == Kind.CATEGORY_BLOCKED || kind == Kind.MERCHANT_BLOCKED;
        if (block && value > 1) throw new IllegalArgumentException("block value must be 0 or 1");
        String subj = ALL.equals(subject) ? ALL : norm(subject);
        if (block && subj.equals(ALL)) throw new IllegalArgumentException("blocks need a concrete subject");
        String w = who == null ? null : norm(who);
        rules.put(new Key(scope, w, kind, subj), new Rule(scope, w, kind, subj, value));
        return this;
    }

    /** The rule that applies to this employee for (kind, subject), or null. [FU1 NEW] */
    public Rule resolve(String employee, String team, Kind kind, String subject) {
        String subj = ALL.equals(subject) ? ALL : norm(subject);                      // same keys as addRule
        Rule r = rules.get(new Key(Scope.EMPLOYEE, norm(employee), kind, subj));
        if (r == null && team != null) r = rules.get(new Key(Scope.TEAM, norm(team), kind, subj));
        if (r == null) r = rules.get(new Key(Scope.COMPANY, null, kind, subj));
        return r;
    }

    /** Pure check: does not record anything. */
    public Result evaluate(Expense e) {
        Objects.requireNonNull(e, "expense");
        List<String> reasons = new ArrayList<>();
        String cat = norm(e.category()), merchant = norm(e.merchant());
        long amt = e.amountCents();
        if (cat.equals(ALL)) throw new IllegalArgumentException("'*' is reserved for all-category limits, not a category");
        if (amt <= 0) reasons.add("amount must be positive");
        Rule r = resolve(e.employee(), e.team(), Kind.CATEGORY_BLOCKED, cat);
        if (r != null && r.value() == 1) reasons.add("category " + cat + " is blocked (" + r + ")");
        r = resolve(e.employee(), e.team(), Kind.MERCHANT_BLOCKED, merchant);
        if (r != null && r.value() == 1) reasons.add("merchant " + merchant + " is blocked (" + r + ")");
        for (String subject : List.of(cat, ALL)) {                                     // [FU1 NEW] category, then all
            r = resolve(e.employee(), e.team(), Kind.MAX_PER_TXN, subject);
            if (r != null && amt > r.value()) reasons.add("amount " + amt + " over per-transaction limit (" + r + ")");
            r = resolve(e.employee(), e.team(), Kind.DAILY_LIMIT, subject);
            if (r != null) {
                long before = spent.getOrDefault(new SpendKey(norm(e.employee()), subject, day(e)), 0L);
                if (before + amt > r.value()) reasons.add("daily spend " + before + "+" + amt + " over limit (" + r + ")");
            }
            r = resolve(e.employee(), e.team(), Kind.MONTHLY_LIMIT, subject);
            if (r != null) {
                long before = spent.getOrDefault(new SpendKey(norm(e.employee()), subject, month(e)), 0L);
                if (before + amt > r.value()) reasons.add("monthly spend " + before + "+" + amt + " over limit (" + r + ")");
            }
        }
        return new Result(reasons.isEmpty() ? Decision.APPROVE : Decision.REJECT, List.copyOf(reasons));
    }

    /** Evaluates and, if approved, adds the expense to the history the limits count. [FU1 NEW] */
    public Result submit(Expense e) {
        if (approvedIds.contains(e.id())) throw new IllegalArgumentException("expense already approved: " + e.id());
        Result res = evaluate(e);
        if (res.decision() == Decision.APPROVE) {
            approvedIds.add(e.id());
            String emp = norm(e.employee()), cat = norm(e.category());
            for (String subject : List.of(cat, ALL)) {
                spent.merge(new SpendKey(emp, subject, day(e)), e.amountCents(), Long::sum);
                spent.merge(new SpendKey(emp, subject, month(e)), e.amountCents(), Long::sum);
            }
        }
        return res;
    }

    /** Approved spend of an employee in a category (or "*") on a day. [FU1 NEW] */
    public long spentOn(String employee, String subject, LocalDate date) {
        return spent.getOrDefault(new SpendKey(norm(employee), ALL.equals(subject) ? ALL : norm(subject), date.toString()), 0L);
    }

    private static String day(Expense e) { return Objects.requireNonNull(e.date(), "date").toString(); }      // "2026-03-05"

    private static String month(Expense e) { return YearMonth.from(Objects.requireNonNull(e.date(), "date")).toString(); }  // "2026-03"

    static String norm(String s) {
        if (s == null || s.isBlank()) throw new IllegalArgumentException("name is required");
        return s.trim().toLowerCase(Locale.ROOT);
    }
}
