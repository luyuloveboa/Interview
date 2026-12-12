# Scheduled Employee Changes · system design

**Company tags:** `Rippling`

> Summary: keep the existing employee row and the existing EmployeeHistory table; a scheduled change is a history row with an effective date and a server-assigned revision. Reads are correct at the boundary on their own (they overlay changes that are due but not yet folded in), so the job that folds them into the row (every few minutes) can be late or run twice without any API reader seeing a wrong title. Backdated changes are just history rows with a past date, plus an event that tells payroll.

## The prompt

An HR web app stores one row per employee (name, title, department, manager, salary) behind `GET /employees/{id}` and `PATCH /employees/{id}`, which apply at once. Add: an admin schedules a change that takes effect on a future date ("title becomes Director on Jan 1"). Show scheduled and past changes in the History tab. Part 2: how a change becomes effective. Part 3: backdated changes. In the AI-assisted variant, about 20 minutes are left to code the backend and tests.

Assumptions to confirm: the effective date is a calendar date in the company's time zone; fields are manager, department, salary, title; several fields can change in one submission; cancel of a pending change is in scope for the API version and out of scope for the UI version; payroll learns of applied and backdated changes through the existing event bus (if not, history rows are the audit trail and payroll polls them).

## Scale

- 50k companies, 20M employees; a few hundred thousand changes scheduled per day
- Employee reads ~5k/s at peak (profile pages, org chart, other services)
- The spike: annual review cycles put ~2M changes on the same January 1

These numbers fit one relational database (sharded by company if it already is). No new storage system is needed.

## Data model

The prompt says to reuse EmployeeHistory, so a scheduled change is a history row:

    employee_history(
      id, company_id, employee_id,
      field,                 -- title | department | manager_id | salary
      new_value,
      effective_date,        -- calendar date, company time zone
      revision,              -- server sequence, taken after locking the employee row; never a client clock
      status,                -- PENDING | APPLIED | CANCELLED | FAILED
      created_by, created_at, cancelled_by, cancelled_at)
    index (employee_id, field, effective_date, revision)
    index (status, company_id, effective_date) -- for the applier, per company time zone

Every write (schedule, PATCH, cancel, apply) first locks the employee row with `SELECT ... FOR UPDATE` and only then takes the revision, so revision order is commit order.

When the feature ships, I turn the existing EmployeeHistory entries into APPLIED rows at their own dates, with the lowest revisions, and use the hire date only for a field that has no history. Then history alone can answer "what was it on date D."

One submission with three fields writes three rows with the same revision. Per-field rows make the same-day rule simple: for each field, the row with the highest revision wins; rows for different fields never overwrite each other.

```mermaid
flowchart LR
  UI[Edit tab / History tab] --> API[Employee API]
  API --> DB[(employees + employee_history)]
  Cron[Existing job runner] --> Applier[Applier job]
  Applier --> DB
  DB --> Outbox[(outbox table)]
  Outbox --> Relay[Relay] --> Bus[Existing event bus]
  Bus --> Payroll[Payroll]
```

## Deep dive 1 · Apply at write time or at read time?

**The question:** what does a reader see at 00:01 on January 1 if the job that updates rows has not run yet, or failed?

**Write time only:** a job updates `employees` when the date comes. Reads stay a single row lookup, but every reader is wrong until the job finishes, and a failed job leaves wrong data with no error anywhere.

**Read time only:** every read folds history into the current state. Always correct, but every reader of the table (reports, search indexing, exports) must change, and each read does more work.

**Chosen: both, with clear roles.**

1.  One rule decides every field: among rows that are not CANCELLED or FAILED and have `effective_date <= today(company tz)`, the winner is the row with the largest `(effective_date, revision)`. The row in `employees` is only a cache of this rule. The API read path runs it and always returns the winner's `new_value`, whatever its status; it never trusts the row for a field that has history. One indexed query on a handful of rows, so there is no gap between reading the row and reading history for the applier to commit into. So the API is right at the boundary whether or not the job ran, and an older pending row can never cover a newer applied one.
2.  The applier folds due rows into `employees` shortly after midnight in each company's time zone, so readers that query the table directly are right within minutes, and the row usually agrees with the overlay.
3.  Every code path that reads the row today goes through one repository function; I list them (profile, org chart, search indexer, exports) and switch them to it. Direct table readers that can't move are told the row may lag by the job's delay.

**Changes due now are written like a PATCH:** a direct PATCH, and any scheduled change whose effective date is today or earlier (a backdated one), is written as an APPLIED history row with a new revision, the row update (by the rule above) and an outbox row, all in one transaction. So the applier only ever handles future rows that become due. A PATCH wins for today. A pending change for a later date still applies on its date; the UI shows "a change to this field is scheduled for Jan 1" when the admin edits, so nobody is surprised.

**Trade-off:** I chose an overlay on reads plus a background fold, over pure write-time application, because correctness at midnight no longer depends on a job; pure write-time is better when every reader hits the raw table and minutes of lag are fine; I'd switch if the overlay query showed up in read latency.

**In the interview:** "Per field, the latest row by effective date then revision wins; reads apply that rule, so they are right at midnight even if the job is late, and the job just updates the cached row."

## Deep dive 2 · Applying changes safely

**Applier:** runs every few minutes from the existing job runner. Every run selects all `PENDING` rows with `effective_date <= today(company tz)`, using the `(status, company_id, effective_date)` index, not only companies whose date just moved, so a row committed a moment after midnight is still caught on the next run. An alert fires if any due row stays PENDING for more than an hour. Rows come in batches, grouped by employee. Per employee, in one transaction:

1.  `SELECT ... FOR UPDATE` the employee row.
2.  For each field with due rows, set it to the winner from the rule in deep dive 1 (not "the last pending row"). A pending Jan 1 row that a PATCH on Jan 1 already beat (same date, higher revision) changes nothing in the row.
3.  `UPDATE employee_history SET status = 'APPLIED' WHERE id IN (...) AND status = 'PENDING'` for every due row, winners and losers alike; losers still produce an event.
4.  Insert one outbox row per applied change, keyed by the change id.

**Run twice, or a stale worker:** step 3 only moves rows that are still PENDING, inside the same transaction that holds the row lock. A second worker blocks on the lock, then finds nothing pending and does nothing. A cancel also locks the employee row and checks `status = 'PENDING'`, so cancel and apply cannot both win.

**Downstream (payroll):** the outbox row is written in the same transaction as the change, so there is no "applied but never announced." A relay publishes outbox rows to the event bus the company already runs (or the consumers poll the outbox if there is none). Delivery is at least once; consumers dedupe on the change id, so the effect happens once.

**The January 1 spike:** 2M rows due on one date. The time zones spread it over a few hours (most companies sit in a few zones), and per company it is a batch job of short transactions. Reads are already correct through the overlay, so a slow fold is a lag, not an error. The event fan-out is the part to watch: payroll gets 2M events, and I let it consume at its own pace.

**Validation on writes:** unknown employee or field → 404/422; effective date before hire date or after termination → 422; cancelling a change that is no longer PENDING, or whose effective date has arrived (readers already see it, even if the applier has not run) → 409. A change that took effect is corrected with a new row (deep dive 3). Recording a termination cancels that employee's pending changes dated after it, in the same transaction. A manager change that would create a reporting loop is checked against the org chart as it will be on that date and on every later date with a pending manager change, and checked again at apply time, because a backdated change can still slip in between. A loop found at apply time marks the change FAILED (the read rule skips FAILED rows) and alerts the admin. For the minutes between midnight and the applier, the overlay can show such a change; I accept that, because the schedule-time check makes it very rare.

**Trade-off:** I chose a row lock plus a conditional status update over a distributed lock for the applier, because the database already gives me mutual exclusion per employee; a distributed lock is better when the work spans several databases; I'd switch if apply moved off the employee DB.

**In the interview:** "The applier locks the employee row and flips PENDING to APPLIED in one transaction, so running it twice does nothing; an outbox row in that transaction tells payroll, at least once, deduped by change id."

## Deep dive 3 · Backdated changes and history

**Why it is mostly free:** history is already the source of truth, keyed by effective date. A backdated change ("salary should have been 120k since Oct 1") is a new row with a past effective date and a new revision. It is due already, so it is applied in the write transaction, like a PATCH (deep dive 1).

**Computing state on any date:** the same rule as deep dive 1, with D in place of today: per field, among rows that are not CANCELLED or FAILED, the latest `effective_date <= D`, ties broken by revision. That one rule answers "current state," "what was the title on March 3," and "what will it be on Jan 1." The existing row is a cache of this rule for today.

**Later changes stay in place:** if a title change was effective Nov 1 and a backdated title change is effective Oct 1, the Nov 1 row still wins for today. Recompute per field, never by replaying "the last write wins."

**Audit trail:** rows are never edited or deleted. A correction is a new row; a cancel sets status and who did it. `created_at` records when we learned it; `effective_date` records when it is true. That is the two-time history auditors ask for, in one table.

**Downstream:** the outbox event carries the field, `effective_date`, `revision`, a `retroactive` flag and the field's winning value as of today. A losing change (a PATCH already beat it, or a later-dated row covers it) still sends an event, and events can arrive out of order, so consumers keep the highest `(effective_date, revision)` they have seen per field and apply the same rule as deep dive 1. Payroll owns the money: it computes the back pay or the clawback for the closed periods.

**Trade-off:** I chose to store per-field effective-dated rows and compute state from them, over keeping full snapshots per date, because backdated changes and "state on date X" become one query; snapshots are better when most reads are full profiles as of past dates; I'd switch if such reads dominated.

**In the interview:** "History is keyed by effective date, so a backdated change is just an earlier row; state on any date is the latest row per field, and payroll gets a retroactive event."

## Tests to write (AI-assisted variant)

Order them on a timeline with an injected clock:

1.  Before, on and after the effective date (00:00 in the company zone, and 23:59 the day before)
2.  Two same-day submissions: different fields combine; the same field, later revision wins
3.  Direct edit while a change is pending; direct edit on the effective date itself
4.  Cancel pending (200), cancel applied (409), cancel twice, cancel on the effective date before the applier ran (409)
5.  Validation: unknown employee, unknown field, date before hire, date after termination; a termination cancels pending changes dated after it
6.  Backdated change: accepted, applied in the write transaction, event has `retroactive=true`; a backdated change older than an already applied one leaves the current value alone
7.  Applier run twice gives the same result; applier late (read is still right); applier commits mid-read (read still returns the new value)
8.  A losing change's event delivered after the winner's leaves the consumer's value unchanged
