# Expense Policy

**Company tags:** `Rippling`

> The statement is reconstructed from candidate reports; the rule kinds, the precedence rule, whether team
> limits are pooled and the config syntax may differ. Confirm them first.

A corporate card expense has an employee, a category, a merchant and an amount (cents). Evaluate it against
policies and return APPROVE or REJECT with reasons.

| Version | Requirement |
|---|---|
| base | Max per transaction by category; blocked merchants and categories; REJECT lists every reason |
| FU1 | Company / team / employee rules, most specific wins; daily and monthly spend limits over approved history |
| FU2 | Rules from a small text config (write the parser, line-numbered errors); explain which rule decided each check |

## base

### Thought process
1. Three lookups: `Map<category, max>`, `Set<merchant>`, `Set<category>`; names normalized (trim, lower case).
2. Collect all reasons instead of returning on the first, so the employee can fix everything at once.
3. No limit for a category means no check. Amount <= 0 is rejected.

### Complexity
O(1) per evaluation.

## FU1: precedence and spend limits

### Thought process
1. Generalize every policy to a **setting**: `(kind, subject) -> value`. Kinds: MAX_PER_TXN, DAILY_LIMIT,
   MONTHLY_LIMIT, CATEGORY_BLOCKED, MERCHANT_BLOCKED (1 = blocked, 0 = allowed). A rule sets one setting at one
   scope. Rules are stored by `(scope, who, kind, subject)`.
2. Resolution per setting: employee rule, else the employee's team rule, else company. This is "most specific
   wins": an employee "allow gambling" beats a company block, and an employee max of 20 beats a team max of 80
   in both directions.
3. Limits take a category or `*` (all categories). Both are checked and each resolves independently, so
   "meals daily 60, total daily 100" works without a special case. `*` is therefore refused as an expense
   category (it would be counted twice), and `resolve` normalizes its subject the same way `addRule` does.
4. History: `submit` = `evaluate` + record if approved. Running totals keyed by `(employee, subject, period)`
   with period = the date (`2026-03-05`) or the calendar month (`2026-03`): O(1) per check instead of scanning
   history. Only approved expenses count. Team limits apply to each member (say it; a pooled team budget is a
   different key).

### Complexity
`evaluate` O(1) (a constant number of map lookups); `submit` O(1); memory O(employees x subjects x periods).

## FU2: config parser and explanations

### Thought process
1. Line-based grammar, simpler than JSON and easy to diff:
   `scope [who] verb subject [amount]`, `#` comments, double-quoted names with spaces (`\"`, `\\` escapes).
   A hand-written tokenizer (one pass over characters) plus a small switch per token position.
2. Amounts parsed with a regex `\d{1,13}(\.\d{1,2})?` straight into cents: never `Double.parseDouble` for money.
3. Errors are `ConfigException(line, message)`: unknown scope / verb, missing or extra tokens, bad amount,
   unterminated quote, the same setting twice (reported with the first line). Rule validation errors from the
   engine are re-thrown with the line number.
4. Each rule keeps `source` ("line 8: team eng max meals 100"). `evaluate` records a `Finding` for every rule
   that applied (passed or failed) with the numbers (`total daily 42500+7551 / 50050`), so `explain()` answers
   "which rule fired" for rejections and "which rules were checked" for approvals.

### Complexity
Parsing O(config length); evaluation unchanged.

## Running it as an AI-assisted round
- Split first: the setting model `(scope, who, kind, subject) -> value` and its resolution order (decide and
  write these yourself), evaluation, running totals, tokenizer, line parser, tests.
- Prompt: "Java 17. Rules live in `Map<Key(scope, who, kind, subject), Rule>`. Write `resolve(...)` (EMPLOYEE,
  else TEAM, else COMPANY) and `evaluate(Expense)` checking blocks and, for the category and `*`, the
  per-transaction, daily and monthly limits from totals keyed by (employee, subject, period). Collect all failures."
- Prompt: "Tokenize one config line: whitespace-separated words, double-quoted strings with `\"` and `\\` escapes,
  `#` comment outside quotes, ConfigException(lineNo, msg) on an unterminated quote; then a test per case."
- Check: doubles for money, "1.5" parsed as 105 cents, "strictest wins" instead of "most specific wins",
  rejected expenses counted in history, "last 30 days" where calendar months were agreed.
- Say out loud: most specific wins (it can loosen), team limits per member, calendar months, a line grammar
  instead of full JSON, duplicates are errors rather than last-wins.
