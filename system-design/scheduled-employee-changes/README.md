# Scheduled Employee Changes · system design, step by step

**Company tags:** `Rippling`

PDF: [scheduled-employee-changes.pdf](scheduled-employee-changes.pdf)

> Part 2 · Design: keep the existing employee row and the existing EmployeeHistory table; a scheduled change is a history row with an effective date and a server-assigned revision. Reads are correct at the boundary on their own (they overlay changes that are due but not yet folded in), so the job that folds them into the row (every few minutes) can be late or run twice without any API reader seeing a wrong title. Backdated changes are just history rows with a past date, plus an event that tells payroll.

## Part 1 · Requirements, API and data model

### Functional requirements

Core requirements (an HR web app already stores one row per employee behind `GET /employees/{id}` and `PATCH /employees/{id}`, which apply at once; in the AI-assisted variant, about 20 minutes are left to code the backend and tests; confirm the assumptions with the interviewer):

1. An admin schedules a change that takes effect on a future date ("title becomes Director on Jan 1"); the effective date is a calendar date in the company's time zone; fields are manager, department, salary, title; several fields can change in one submission
2. The History tab shows scheduled and past changes
3. (Interview prompt, part 2) a scheduled change becomes effective on its date
4. (Interview prompt, part 3) backdated changes
5. Cancel a pending change (in scope for the API version)

Out of scope: cancel in the UI version. Payroll learns of applied and backdated changes through the existing event bus (if not, payroll polls the outbox table)

### Non-functional requirements

- **Correct at the boundary:** at 00:01 on the effective date, every API reader sees the new value whether or not the job that updates rows has run, or failed
- **Safe to retry:** applying a change twice, or a stale worker, changes nothing; cancel and apply cannot both win
- **Downstream once in effect:** payroll hears of every applied and backdated change (at least once, deduped by change id), never "applied but never announced"
- **Auditable:** history rows are never deleted and their values are never edited (only status and who cancelled change); we can answer "what was it on date D"
- **Scale:** 50k companies, 20M employees; a few hundred thousand changes scheduled per day; employee reads \~5k/s at peak (profile pages, org chart, other services); the spike: annual review cycles put \~2M changes on the same January 1. These numbers fit one relational database (sharded by company if it already is). No new storage system is needed

### API

**Core**

- POST /employees/{id}/changes {effective_date, fields: title / department / manager_id / salary} → one change row per field, same revision; a date of today or earlier is applied at once (DD1, DD3)
- GET /employees/{id} → current state, from the read rule in DD1 (right at the boundary)
- PATCH /employees/{id} → applies at once, written as an APPLIED history row (DD1)
- GET /employees/{id}/history → scheduled and past changes with status, for the History tab
- DELETE /employees/{id}/changes/{change_id} → cancel; 409 when the change is no longer PENDING or its effective date has arrived (DD2)

**Below the line**

- State on any date D (DD3): the same read rule with D in place of today
- Errors: unknown employee or field → 404/422; effective date before hire date or after termination → 422 (DD2)

Auth: company admins, as the app already does

### Entities

**Core**

- **company** (existing row): company_id, time_zone (defines today(company tz))
- **employee** (existing row): company_id, name, title, department, manager, salary, hire_date, termination_date; becomes a cache of history for today (DD1)
- **employee_history** (existing table, reused): one row per field change: field, new_value, effective_date, revision (a server sequence taken after locking the employee row, never a client clock; DD1), status (PENDING / APPLIED / CANCELLED / FAILED; FAILED is set only by the reporting-loop check under If there's time), created_by, created_at, cancelled_by, cancelled_at; DDL in DD1

**Used by the deep dives**

- **outbox row** (DD2): one per applied change, keyed by the change id, written in the change's transaction; sent_at, set when the applier publishes it

## Part 2 · Design, step by step

Each step redraws the whole diagram. Blue = our services, white = external, circle = storage, orange outline or orange arrow = new or changed in that step.

### Step 0 · Baseline (high-level design)

![Step 0 · Baseline (high-level design)](diagrams/step-0.png)

#### Step 0: works, but has problems

**Core 1 · schedule:** the admin submits a change; the API writes one PENDING employee_history row per field with its effective date

**Core 2 · history:** the History tab lists the employee's history rows, scheduled and past, with their status

**Core 3 · take effect:** a daily job at midnight UTC finds PENDING rows with effective_date <= today, copies new_value into the employees row, marks them APPLIED and publishes an event that payroll reads

**Core 4 · backdate and cancel:** a backdated change is a PENDING row with a past date, picked up by the next run; cancel sets CANCELLED

**Why start here:** it reuses the existing row and the existing EmployeeHistory table, and reads stay a single row lookup

**Problems:**

1. Between midnight and the end of the job, or forever if it fails, every reader sees the old title with no error anywhere; midnight UTC is not the company's midnight; same-day submissions for one field have no reliable order
2. A job that runs twice, a stale worker, or a cancel at the same moment can apply twice or let cancel and apply both win; a crash between commit and publish means payroll never hears; \~2M changes fall due on one January 1
3. A backdated change applied as "the last write wins" overwrites a later-dated change that is already in effect; payroll isn't told it's retroactive; nobody can answer "what was the title on March 3"

**Next:** each deep dive fixes one problem; new or changed components get an orange outline

### Step 1 · DD1 Correct at midnight: overlay due history on reads

![Step 1 · DD1 Correct at midnight: overlay due history on reads](diagrams/step-1.png)

#### DD1 · Apply at write time or at read time?

**Problem:** what does a reader see at 00:01 on January 1 if the job that updates rows has not run yet, or failed?

**Options:** write time only: a job updates `employees` when the date comes; reads stay a single row lookup, but every reader is wrong until the job finishes, and a failed job leaves wrong data with no error anywhere. Read time only: every read folds history into the current state; always correct, but every reader of the table (reports, search indexing, exports) must change, and each read does more work. Both, with clear roles (chosen)

**Changed:** the prompt says to reuse EmployeeHistory, so a scheduled change is a history row; the API read path applies one rule, and the employees row becomes a cache of it

```sql
employee_history(
  id, company_id, employee_id,
  field,                 -- title | department | manager_id | salary
  new_value,
  effective_date,        -- calendar date, company time zone
  revision,              -- server sequence, taken after locking the employee row; never a client clock
  status,                -- PENDING | APPLIED | CANCELLED | FAILED
  created_by, created_at, cancelled_by, cancelled_at)
index (employee_id, field, effective_date, revision)
index (status, company_id, effective_date) -- for the applier, per company time zone (DD2)
index (company_id, field, new_value) WHERE status = 'PENDING' -- for filtered list reads
```

- One rule decides every field: among rows that are not CANCELLED or FAILED and have `effective_date <= today(company tz)`, the winner is the row with the largest `(effective_date, revision)`. The row in `employees` is only a cache of this rule
- The API read path runs it and always returns the winner's `new_value`, whatever its status; it never trusts the row for a field that has history. One indexed query on a handful of rows, so there is no gap between reading the row and reading history for the applier to commit into. So the API is right at the boundary whether or not the job ran, and an older pending row can never cover a newer applied one
- Existing EmployeeHistory entries get the new columns when this ships: status APPLIED at their own dates and the lowest revisions, in date order; a field with no history (and each field of a new hire, when the employee is created) gets one APPLIED row dated the hire date (or the creation date, if the hire date is still ahead), with the lowest revision, holding the row's current value. So the rule can read them from day one, and history alone answers "what was it on date D" (DD3)
- The applier still folds due rows into `employees` (still the daily job here; DD2 makes it run every few minutes per company time zone, so readers that query the table directly are right within minutes), and the row usually agrees with the overlay
- Every code path that reads the row today goes through one repository function; I list them (profile, org chart, search indexer, exports) and switch them to it; list reads run the same rule once for the page's ids (`WHERE employee_id = ANY(...)`), one query per page. Direct table readers that can't move are told the row may lag by the job's delay. A read that filters by a field (who reports to X) first adds the ids of due but unapplied changes to that value (partial index on (company_id, field, new_value) WHERE status = PENDING), then applies the rule and filters again
- Every write (schedule, PATCH, cancel, apply) first locks the employee row with `SELECT ... FOR UPDATE` and only then takes the revision, so revision order is commit order
- One submission with three fields writes three rows with the same revision. Per-field rows make the same-day rule simple: for each field, the row with the highest revision wins; rows for different fields never overwrite each other
- Changes due now are written like a PATCH: a direct PATCH, and any scheduled change whose effective date is today or earlier (a backdated one), is written as an APPLIED history row with a new revision and the row update (by the rule above), in one transaction (DD2 adds its outbox row to the same transaction). So the applier only ever handles future rows that become due
- A PATCH wins for today. A pending change for a later date still applies on its date; the UI shows "a change to this field is scheduled for Jan 1" when the admin edits, so nobody is surprised

**Size:** \~5k reads/s at peak, each one indexed query on a handful of history rows for one employee; one relational database handles it. One-time backfill: 20M employees × 4 fields ≈ 80M baseline rows, written in batches before the read path switches

**When things fail:** the applier is late or fails → API reads are still right, direct table readers lag by the job's delay; the applier commits in the middle of a read → the read is one query, so it still returns the new value

**Trade-off:** I chose an overlay on reads plus a background fold, over pure write-time application, because correctness at midnight no longer depends on a job; pure write-time is better when every reader hits the raw table and minutes of lag are fine; I'd switch if the overlay query showed up in read latency.

**In the interview:** "The first question is what a reader sees at 00:01 on January 1 if the job hasn't run. Applying only at write time makes every reader wrong until the job finishes; applying only at read time is always right but changes every reader. So I do both. One rule per field: among rows that aren't cancelled or failed and are dated today or earlier, the largest effective date, then revision, wins. The API read path runs that rule in one indexed query, so it's right at midnight even if the job is late, and the employees row is just a cache the job updates. Revision is a server sequence taken after locking the employee row, so same-day submissions order by commit. A PATCH or a change dated today or earlier is written as an applied row in the same transaction: dated today it wins, backdated it wins only if nothing later-dated is in effect. Here I'd do the math: about 5k reads a second at peak, each an indexed lookup on a handful of rows, which one database handles."

### Step 2 · DD2 Apply safely: row lock, conditional update, outbox

![Step 2 · DD2 Apply safely: row lock, conditional update, outbox](diagrams/step-2.png)

#### DD2 · Applying changes safely

**Problem:** the job can run twice or leave a stale worker behind, a cancel can race the apply, payroll must hear about every applied change, and \~2M changes fall due on one January 1

**Options:** a distributed lock around the applier, or a row lock plus a conditional status update in the database we already have (chosen); publish to the bus after commit (lost on a crash), or an outbox row in the same transaction (chosen)

**Changed:** the applier runs every few minutes from the existing job runner. Every run selects all `PENDING` rows with `effective_date <= today(company tz)`, using the `(status, company_id, effective_date)` index, not only companies whose date just moved, so a row committed a moment after midnight is still caught on the next run. An alert fires if any due row stays PENDING for more than an hour. Rows come in batches, grouped by employee. Per employee, in one transaction:

1. `SELECT ... FOR UPDATE` the employee row
2. For each field with due rows, re-read its history under the lock and set it to the winner from the rule in DD1 (not "the last pending row"). A pending Jan 1 row that a PATCH on Jan 1 already beat (same date, higher revision) changes nothing in the row
3. `UPDATE employee_history SET status = 'APPLIED' WHERE id IN (...) AND status = 'PENDING' RETURNING id` for every due row, winners and losers alike; losers still produce an event
4. Insert one outbox row per id that step 3 returned (only rows this transaction moved), keyed by the change id

**Added:** the outbox table; at the end of each run the applier also publishes unsent outbox rows to the bus and marks them sent (no separate relay process)

- Run twice, or a stale worker: step 3 only moves rows that are still PENDING, inside the same transaction that holds the row lock. A second worker blocks on the lock, then finds nothing pending and does nothing. A cancel also locks the employee row and checks `status = 'PENDING'`, so cancel and apply cannot both win
- Downstream (payroll): the outbox row is written in the same transaction as the change, so there is no "applied but never announced." The API's at-once writes (PATCH, a backdated change) insert their outbox row in their own write transaction the same way. The applier's next run publishes them to the event bus the company already runs, so payroll hears within a few minutes (or the consumers poll the outbox if there is no bus). Delivery is at least once; consumers dedupe on the change id, so the effect happens once
- Validation on writes: unknown employee or field → 404/422; effective date before hire date or after termination → 422; cancelling a change that is no longer PENDING, or whose effective date has arrived (readers already see it, even if the applier has not run) → 409. A change that took effect is corrected with a new row (DD3). Recording a termination cancels that employee's pending changes dated after it, in the same transaction

**Size:** the January 1 spike is 2M rows due on one date. The time zones spread it over a few hours (most companies sit in a few zones), and per company it is a batch job of short transactions: 2M over \~3 hours averages ≈ 200 transactions/s, but each zone's rows fall due at once: at \~1k short transactions/s, a zone holding 1M of them folds in \~17 min, well inside the one-hour alert. Reads are already correct through the overlay, so a slow fold is a lag, not an error. The event fan-out is the part to watch: payroll gets 2M events, and I let it consume at its own pace

**When things fail:** the applier crashes mid-batch → each employee is its own transaction, so the next run picks up the rest; a due row stays PENDING for over an hour → alert; the bus is down → outbox rows stay unsent and a later run publishes them

**Trade-off:** I chose a row lock plus a conditional status update over a distributed lock for the applier, because the database already gives me mutual exclusion per employee; a distributed lock is better when the work spans several databases; I'd switch if apply moved off the employee DB.

**In the interview:** "The applier runs every few minutes from the existing job runner and picks up every pending row that's due in its company's time zone, so a row committed after midnight is caught next run. Per employee, in one transaction, it locks the row, sets each field to the winner from the read rule, flips PENDING to APPLIED with a conditional update, and writes an outbox row. Running it twice does nothing, and cancel also locks the row and checks PENDING, so cancel and apply can't both win. I chose the row lock over a distributed lock because the database already gives me mutual exclusion per employee. Payroll hears through the outbox, at least once, deduped by change id. Here I'd do the math on January 1: 2M changes over about 3 hours of time zones averages 200 short transactions a second, and a zone with 1M of them folds in about 17 minutes at 1k a second. Reads are already right, so a slow fold is lag, not an error."

### Step 3 · DD3 Backdated changes and history

![Step 3 · DD3 Backdated changes and history](diagrams/step-3.png)

#### DD3 · Backdated changes and history

**Problem:** a backdated change ("salary should have been 120k since Oct 1") must not overwrite a later-dated change already in effect; we must answer "what was it on date D"; payroll must learn the change is retroactive

**Changed:** history is already the source of truth, keyed by effective date, so this is mostly free. A backdated change is a new row with a past effective date and a new revision. It is due already, so it is applied in the write transaction, like a PATCH (DD1)

- Computing state on any date: the same rule as DD1, with D in place of today: per field, among rows that are not CANCELLED or FAILED, the latest `effective_date <= D`, ties broken by revision. That one rule answers "current state," "what was the title on March 3," and "what will it be on Jan 1." The existing row is a cache of this rule for today
- Later changes stay in place: if a title change was effective Nov 1 and a backdated title change is effective Oct 1, the Nov 1 row still wins for today. Recompute per field, never by replaying "the last write wins"
- Audit trail: rows are never deleted and their field, value and dates are never edited; only status moves (PENDING to APPLIED, CANCELLED or FAILED). A correction is a new row; a cancel sets status and who did it. `created_at` records when we learned it; `effective_date` records when it is true. That is the two-time history auditors ask for, in one table
- Downstream: the outbox event carries the field, the change's own `new_value`, `effective_date`, `revision`, a `retroactive` flag and the field's winning value as of today. A losing change (a PATCH already beat it, or a later-dated row covers it) still sends an event, and events can arrive out of order, so consumers keep the highest `(effective_date, revision)` they have seen per field and apply the same rule as DD1. Payroll owns the money: it computes the back pay or the clawback for the closed periods

**Size:** a few hundred thousand changes a day ≈ 300k × 365 ≈ 110M history rows a year; over 20M employees that is \~5 rows per employee per year, so the per-employee index lookup still reads a handful of rows

**When things fail:** a losing change's event arrives after the winner's → the consumer keeps the highest `(effective_date, revision)`, so its value doesn't change; payroll is down → events wait on the bus and in the outbox, and it catches up at its own pace

**Trade-off:** I chose to store per-field effective-dated rows and compute state from them, over keeping full snapshots per date, because backdated changes and "state on date X" become one query; snapshots are better when most reads are full profiles as of past dates; I'd switch if such reads dominated.

**In the interview:** "Backdated changes are mostly free because history is already the source of truth, keyed by effective date. 'Salary should have been 120k since October 1' is just a new row with a past date and a new revision; it's already due, so it's applied in the write transaction like a PATCH. State on any date D is the same rule with D in place of today, so current state, the title on March 3 and the title on January 1 are one query. If a November 1 title change exists, it still wins for today, because I recompute per field instead of replaying last write wins. Payroll gets an event with the new value and a retroactive flag, and owns the back pay; events can arrive out of order, so consumers keep the highest effective date and revision per field. Here I'd do the math: a few hundred thousand changes a day is about 110M rows a year, around 5 per employee, indexed by employee, so each lookup still reads a handful of rows."

**If there's time:** reporting loops. A loop spans several employees, so every manager write (schedule, PATCH, cancel, apply) locks the company row before the employee row; a manager change is checked against the org chart on its date and every later date with a pending manager change, and again at apply; a loop found at apply marks the change FAILED (the read rule skips it) and alerts the admin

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
