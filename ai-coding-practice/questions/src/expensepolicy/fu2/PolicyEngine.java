package expensepolicy.fu2;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.*;

/**
 * Corporate card policy with company / team / employee rules (most specific scope wins per setting),
 * per-transaction, daily and monthly limits, rules loaded from a small text config, and an explanation of
 * which rule decided each check.
 *
 * <p>Config: one rule per line, {@code #} starts a comment, names with spaces go in double quotes.
 * <pre>
 *   company max meals 75.00            # per transaction, dollars with up to 2 decimals
 *   company max * 2000                 # "*" = all categories together
 *   company daily * 500
 *   company monthly meals 1000
 *   company block-category gambling
 *   company block-merchant "Lucky Star Casino"
 *   team eng max meals 100
 *   employee e7 allow-category gambling
 * </pre>
 * Grammar: {@code scope [who] verb subject [amount]}, scope = company | team ID | employee ID,
 * verb = max | daily | monthly (need an amount) | block-category | allow-category | block-merchant |
 * allow-merchant. Errors carry the line number. The same setting twice in one file is an error.
 */
public class PolicyEngine {
    public enum Decision { APPROVE, REJECT }

    public enum Scope { EMPLOYEE, TEAM, COMPANY }

    public enum Kind { MAX_PER_TXN, DAILY_LIMIT, MONTHLY_LIMIT, CATEGORY_BLOCKED, MERCHANT_BLOCKED }

    public record Expense(String id, String employee, String team, String category, String merchant,
                          long amountCents, LocalDate date) {}

    /** [FU2 CHANGED] {@code source} says where the rule came from, e.g. "line 7: team eng max meals 100". */
    public record Rule(Scope scope, String who, Kind kind, String subject, long value, String source) {}

    /** [FU2 NEW] One check that a rule decided: which rule, whether it passed, and the numbers. */
    public record Finding(boolean passed, String check, String rule) {
        @Override public String toString() { return (passed ? "ok   " : "FAIL ") + check + " <- " + rule; }
    }

    /** [FU2 CHANGED] carries every finding; reasons() and fired() are views of it. */
    public record Result(Decision decision, List<Finding> findings) {
        public List<String> reasons() {
            List<String> out = new ArrayList<>();
            for (Finding f : findings) if (!f.passed()) out.add(f.check());
            return out;
        }

        /** Sources of the rules that caused a rejection. */
        public List<String> fired() {
            List<String> out = new ArrayList<>();
            for (Finding f : findings) if (!f.passed()) out.add(f.rule());
            return out;
        }

        public String explain() {
            StringBuilder sb = new StringBuilder(decision.toString());
            for (Finding f : findings) sb.append('\n').append("  ").append(f);
            return sb.toString();
        }
    }

    /** [FU2 NEW] A config error, with its 1-based line number. */
    public static final class ConfigException extends RuntimeException {
        public final int line;

        ConfigException(int line, String message) {
            super("line " + line + ": " + message);
            this.line = line;
        }
    }

    public static final String ALL = "*";
    private static final String BUILT_IN = "built-in";

    private record Key(Scope scope, String who, Kind kind, String subject) {}

    private record SpendKey(String employee, String subject, String period) {}

    private final Map<Key, Rule> rules = new HashMap<>();
    private final Map<SpendKey, Long> spent = new HashMap<>();
    private final Set<String> approvedIds = new HashSet<>();

    // ---------------- config parser ----------------                                  [FU2 NEW]

    public static PolicyEngine fromConfig(String text) {
        PolicyEngine engine = new PolicyEngine();
        Map<Key, Integer> firstLine = new HashMap<>();
        String[] lines = text.split("\r?\n", -1);
        for (int i = 0; i < lines.length; i++) {
            int lineNo = i + 1;
            List<String> t = tokenize(lines[i], lineNo);
            if (t.isEmpty()) continue;
            int p = 0;
            Scope scope = switch (t.get(p++)) {
                case "company" -> Scope.COMPANY;
                case "team" -> Scope.TEAM;
                case "employee" -> Scope.EMPLOYEE;
                default -> throw new ConfigException(lineNo, "expected company, team or employee, got '" + t.get(0) + "'");
            };
            String who = null;
            if (scope != Scope.COMPANY) who = need(t, p++, lineNo, "a " + scope.name().toLowerCase(Locale.ROOT) + " id");
            String verb = need(t, p++, lineNo, "a verb");
            String subject = need(t, p++, lineNo, "a category or merchant");
            Kind kind;
            long value;
            switch (verb) {
                case "max", "daily", "monthly" -> {
                    kind = verb.equals("max") ? Kind.MAX_PER_TXN : verb.equals("daily") ? Kind.DAILY_LIMIT : Kind.MONTHLY_LIMIT;
                    value = parseCents(need(t, p++, lineNo, "an amount"), lineNo);
                }
                case "block-category", "allow-category" -> { kind = Kind.CATEGORY_BLOCKED; value = verb.startsWith("block") ? 1 : 0; }
                case "block-merchant", "allow-merchant" -> { kind = Kind.MERCHANT_BLOCKED; value = verb.startsWith("block") ? 1 : 0; }
                default -> throw new ConfigException(lineNo, "unknown verb '" + verb + "'");
            }
            if (p < t.size()) throw new ConfigException(lineNo, "unexpected '" + t.get(p) + "'");
            String source = "line " + lineNo + ": " + lines[i].strip();
            Rule rule;
            try {
                rule = engine.add(scope, who, kind, subject, value, source);
            } catch (IllegalArgumentException e) {
                throw new ConfigException(lineNo, e.getMessage());
            }
            Integer before = firstLine.putIfAbsent(new Key(rule.scope(), rule.who(), kind, rule.subject()), lineNo);
            if (before != null) throw new ConfigException(lineNo, "duplicate rule, first set on line " + before);
        }
        return engine;
    }

    /** Splits on whitespace; "double quotes" keep spaces (\" and \\ escapes); # outside quotes ends the line. */
    public static List<String> tokenize(String line, int lineNo) {
        List<String> out = new ArrayList<>();
        int i = 0, n = line.length();
        while (i < n) {
            char c = line.charAt(i);
            if (Character.isWhitespace(c)) { i++; continue; }
            if (c == '#') break;
            StringBuilder sb = new StringBuilder();
            if (c == '"') {
                i++;
                while (true) {
                    if (i >= n) throw new ConfigException(lineNo, "unterminated quote");
                    char q = line.charAt(i++);
                    if (q == '"') break;
                    if (q == '\\') {
                        if (i >= n) throw new ConfigException(lineNo, "unterminated quote");
                        q = line.charAt(i++);
                    }
                    sb.append(q);
                }
                if (i < n && !Character.isWhitespace(line.charAt(i)) && line.charAt(i) != '#')
                    throw new ConfigException(lineNo, "expected a space after the closing quote");
            } else {
                while (i < n && !Character.isWhitespace(line.charAt(i)) && line.charAt(i) != '#') {
                    if (line.charAt(i) == '"') throw new ConfigException(lineNo, "quote inside a word");
                    sb.append(line.charAt(i++));
                }
            }
            out.add(sb.toString());
        }
        return out;
    }

    /** "75", "75.5", "75.05" -> cents. No floating point. */
    static long parseCents(String s, int lineNo) {
        if (!s.matches("\\d{1,13}(\\.\\d{1,2})?")) throw new ConfigException(lineNo, "bad amount '" + s + "'");
        int dot = s.indexOf('.');
        if (dot < 0) return Long.parseLong(s) * 100;
        String frac = (s.substring(dot + 1) + "0").substring(0, 2);
        return Long.parseLong(s.substring(0, dot)) * 100 + Long.parseLong(frac);
    }

    private static String need(List<String> t, int p, int lineNo, String what) {
        if (p >= t.size()) throw new ConfigException(lineNo, "missing " + what);
        return t.get(p);
    }

    // ---------------- rules ----------------

    public PolicyEngine addRule(Scope scope, String who, Kind kind, String subject, long value) {
        add(scope, who, kind, subject, value, null);
        return this;
    }

    private Rule add(Scope scope, String who, Kind kind, String subject, long value, String source) {
        Objects.requireNonNull(scope, "scope");
        Objects.requireNonNull(kind, "kind");
        if ((scope == Scope.COMPANY) != (who == null)) throw new IllegalArgumentException("who must be null exactly for COMPANY rules");
        if (value < 0) throw new IllegalArgumentException("negative value");
        boolean block = kind == Kind.CATEGORY_BLOCKED || kind == Kind.MERCHANT_BLOCKED;
        if (block && value > 1) throw new IllegalArgumentException("block value must be 0 or 1");
        String subj = ALL.equals(subject) ? ALL : norm(subject);
        if (block && subj.equals(ALL)) throw new IllegalArgumentException("blocks need a concrete subject");
        String w = who == null ? null : norm(who);
        if (source == null)                                                           // [FU2 NEW] describe API-made rules
            source = scope.name().toLowerCase(Locale.ROOT) + (w == null ? "" : " " + w) + " " + kind + " " + subj + "=" + value;
        Rule r = new Rule(scope, w, kind, subj, value, source);
        rules.put(new Key(scope, w, kind, subj), r);
        return r;
    }

    public Rule resolve(String employee, String team, Kind kind, String subject) {
        String subj = ALL.equals(subject) ? ALL : norm(subject);                      // same keys as addRule
        Rule r = rules.get(new Key(Scope.EMPLOYEE, norm(employee), kind, subj));
        if (r == null && team != null) r = rules.get(new Key(Scope.TEAM, norm(team), kind, subj));
        if (r == null) r = rules.get(new Key(Scope.COMPANY, null, kind, subj));
        return r;
    }

    // ---------------- evaluation ----------------

    /** Pure check. Every rule that applies adds a finding, passed or failed. [FU2 CHANGED] */
    public Result evaluate(Expense e) {
        Objects.requireNonNull(e, "expense");
        List<Finding> fs = new ArrayList<>();
        String emp = norm(e.employee()), cat = norm(e.category()), merchant = norm(e.merchant());
        long amt = e.amountCents();
        if (cat.equals(ALL)) throw new IllegalArgumentException("'*' is reserved for all-category limits, not a category");
        if (amt <= 0) fs.add(new Finding(false, "amount " + amt + " must be positive", BUILT_IN));

        Rule r = resolve(emp, e.team(), Kind.CATEGORY_BLOCKED, cat);
        if (r != null) fs.add(new Finding(r.value() == 0, "category " + cat + (r.value() == 1 ? " blocked" : " allowed"), r.source()));
        r = resolve(emp, e.team(), Kind.MERCHANT_BLOCKED, merchant);
        if (r != null) fs.add(new Finding(r.value() == 0, "merchant " + merchant + (r.value() == 1 ? " blocked" : " allowed"), r.source()));

        for (String subject : List.of(cat, ALL)) {
            String label = subject.equals(ALL) ? "total" : subject;
            r = resolve(emp, e.team(), Kind.MAX_PER_TXN, subject);
            if (r != null) fs.add(new Finding(amt <= r.value(), label + " per transaction " + amt + " / " + r.value(), r.source()));
            r = resolve(emp, e.team(), Kind.DAILY_LIMIT, subject);
            if (r != null) {
                long before = spent.getOrDefault(new SpendKey(emp, subject, day(e)), 0L);
                fs.add(new Finding(before + amt <= r.value(), label + " daily " + before + "+" + amt + " / " + r.value(), r.source()));
            }
            r = resolve(emp, e.team(), Kind.MONTHLY_LIMIT, subject);
            if (r != null) {
                long before = spent.getOrDefault(new SpendKey(emp, subject, month(e)), 0L);
                fs.add(new Finding(before + amt <= r.value(), label + " monthly " + before + "+" + amt + " / " + r.value(), r.source()));
            }
        }
        boolean ok = true;
        for (Finding f : fs) ok &= f.passed();
        return new Result(ok ? Decision.APPROVE : Decision.REJECT, List.copyOf(fs));
    }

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

    public long spentOn(String employee, String subject, LocalDate date) {
        return spent.getOrDefault(new SpendKey(norm(employee), ALL.equals(subject) ? ALL : norm(subject), date.toString()), 0L);
    }

    private static String day(Expense e) { return Objects.requireNonNull(e.date(), "date").toString(); }

    private static String month(Expense e) { return YearMonth.from(Objects.requireNonNull(e.date(), "date")).toString(); }

    static String norm(String s) {
        if (s == null || s.isBlank()) throw new IllegalArgumentException("name is required");
        return s.trim().toLowerCase(Locale.ROOT);
    }
}
