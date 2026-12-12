# Support Workflow

**Company tags:** `DoorDash`

> The statement is reconstructed from candidate reports; field names, the exact caps, which states exist and
> what happens when a refund breaks a limit may differ. Confirm them first.

A customer-support request has an id, a type, the order amount, the customer's tier and free text. Ordered
rules route it to an action: AUTO_REPLY, ESCALATE (to a human) or AUTO_REFUND. Money is `long` cents.

| Version | Requirement |
|---|---|
| base | Ordered rules (condition -> action), first match wins; no match -> ESCALATE |
| FU1 | Refunds with limits: per-order cap, per-customer daily cap, idempotent by request id, partial refunds |
| FU2 | Tickets with states (OPEN -> PENDING_INFO -> RESOLVED, ESCALATED), a flaky payment client (interface + fake) with retries, an audit log |

## base

### Thought process
1. A rule is `(name, Predicate<Request>, Action)`; keep them in a list and return the first match with its
   name (the name is what support staff ask about: "why was this auto-refunded?").
2. Default when nothing matches: ESCALATE, never a refund. An unknown case should cost a person's time, not money.
3. Small predicate helpers (`typeIs`, `amountAtMost`, `tierIn`, `textContains`) composed with
   `Predicate.and/or`; null type / text never match instead of crashing. Duplicate rule names are rejected.

### Complexity
`route` O(rules x cost of a condition).

## FU1: refunds with limits

### Thought process
1. The request grows `customerId`, `orderId`, `refundCents` (the amount asked for, so partial refunds are just
   smaller amounts) and `day`.
2. `handle(req)`: route; for AUTO_REFUND check, in order: amount > 0; order total after this refund <= amount
   paid; <= per-order cap; customer's total for that day <= daily cap. Check everything first, then record,
   so a refused refund changes nothing. A refund that does not fit is escalated whole, with the reason, not
   trimmed: trimming silently gives the customer less than they asked for.
3. Idempotency: store the outcome per request id; the same id returns the stored outcome and refunds nothing.
   The same id with a different payload is a caller bug and throws. Escalations are cached too.
4. Running totals in two maps, keyed by order and by `(customer, day)` records (not string concatenation,
   which can collide).

### Complexity
`handle` O(rules) + O(1) map work.

## FU2: workflow states, flaky payments, audit log

### Thought process
1. Each request becomes a ticket. Allowed transitions live in one table
   (`OPEN -> PENDING_INFO | ESCALATED | RESOLVED`, `PENDING_INFO -> OPEN | ESCALATED`, `ESCALATED -> RESOLVED`,
   `RESOLVED` final); every move goes through one `move()` that checks the table and writes the audit line.
2. AUTO_REFUND without an order id or amount -> PENDING_INFO. `provideInfo` updates the request, moves back to
   OPEN and routes again (the new data may change the route).
3. Payments: `PaymentClient.refund(idempotencyKey, orderId, cents)` throws `PaymentException(retryable)`. Reserve
   the limits before the call, then retry retryable errors up to `maxAttempts` with
   `min(max, base * 2^(n-1))` backoff through an injected `Sleeper` (tests record delays, never wait).
   The key is the ticket id on every attempt, so a retry after a lost response (the fake's
   `TIMEOUT_AFTER_SUCCESS`) is deduplicated by the provider instead of paying twice.
4. Failure handling has two cases: a final error (declined) means no money moved -> release the reservation,
   ESCALATED "payment declined"; retries exhausted means we do not know -> keep the reservation (the limits
   stay conservative) and ESCALATED "payment status unknown" for a human to reconcile.
5. Audit: append-only list of `(seq, ticket, event, detail)`; returned as read-only copies. Idempotent resubmits
   add no lines.
6. Single-threaded on purpose: the payment call and its sleeps must not run under a lock. With concurrency,
   reserve under a lock, call outside it, and finish under the lock again.

### Complexity
`submit` O(rules + attempts); `audit(ticket)` O(total log size) as written (a per-ticket index makes it O(k)).

## Running it as an AI-assisted round
- Split first: types + routing, refund limits (one check-then-record function), the state table, the payment
  retry loop, tests. Write the types and the state table yourself; hand the assistant the bodies.
- Prompt: "Java 17, no libraries. Given `Request`, `Limits`, `Outcome` [paste], write `Outcome handle(Request)`:
  first-match routing; for AUTO_REFUND check amount > 0, amount paid, per-order cap and per-customer-per-day cap
  BEFORE changing any state; idempotent by request id."
- Prompt: "Retry `PaymentClient.refund(key, order, cents)` only when `e.retryable`, at most N attempts,
  backoff capped at M via an injected `Sleeper`, same key every attempt; return paid / declined / unknown. Add
  tests with a scripted fake: 2 failures then OK, final failure, timeout after success, retries exhausted."
- Check: state changed before all checks passed, a new key per attempt, retrying final errors, releasing the
  reservation on an unknown outcome, off-by-one at exactly the cap.
- Say out loud: escalate rather than trim, default route is a human, unknown payment keeps the reservation,
  the order amount should come from the order service, not the request.
