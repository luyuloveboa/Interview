# Delivery Cost System

**Company tags:** `Rippling`

Source: Rippling tech phone screen (OOD + coding, about 45–60 min). Reported many times on 1point3acres, including “Rippling Software Engineer Phone Screen: Delivery Fee System OOD” (Nov 4, 2026, in the [Rippling list](https://www.1point3acres.com/interview/company/rippling)) and [“Delivery Cost and Driver Analysis”](https://www.1point3acres.com/interview/thread/1157302) (Oct–Dec 2025, with the max-drivers bonus); method list from [LeetCode Discuss](https://leetcode.com/discuss/post/7140667/rippling-sde-2-phone-screening-interview-u6ai/) and [PracHub](https://prachub.com/questions/3176).

Drivers get paid by the hour for the deliveries they make. Build an in-memory service.

| Version | Requirement                                                                                                       |
|---------|-------------------------------------------------------------------------------------------------------------------|
| base    | `addDriver(driverId, hourlyRateCents)`, `recordDelivery(driverId, start, end)`, `getTotalCost()` in O(1)          |
| FU1     | `payUpToTime(t)`: settle every delivery that ended at or before `t`; `getCostToBePaid()`: what is still owed      |
| FU2     | Bonus: `maxActiveDriversInLast24Hours(now)`: the most drivers delivering at the same moment in `[now − 24h, now)` |

## base

Times are epoch seconds (≥ 0, so `end − start` can’t overflow), intervals half-open `[start, end)`. Money is integer cents, never `double`. A delivery costs `rate × seconds / 3600` cents, which is usually a fraction of a cent, so the running total is kept in exact **cent-seconds** (`rate × seconds`, a `long`) and rounded half-up to cents only when read. Rounding each delivery first drifts: nine 1-second deliveries at \$10/h are 2.5 cents, but rounded one by one they come to 0. The rate is frozen into the delivery when it is recorded, so a later rate change (if the interviewer adds one) never reprices history. A driver’s own deliveries may not overlap (a `TreeMap<start, end>` per driver, check the neighbour on each side, O(log n)); back-to-back is fine. Unknown driver, duplicate driver, negative rate, `end <= start` are rejected. `getTotalCost` is O(1), `recordDelivery` O(log n).

## FU1

Choice (say it out loud): whole deliveries are paid, and only once they have ended by `t`, because a delivery is recorded only after it finishes. Unpaid deliveries sit in a min-heap by end time; `payUpToTime` pops while `end <= t`. A settled delivery leaves the heap, so nothing is ever paid twice; a repeat or earlier `t` pays only deliveries recorded since the last payout that ended by `t`. A delivery recorded late with an end before an earlier payout simply waits in the heap for the next payout.

Money stays exact the same way as base: keep the exact cumulative **paid** cent-seconds. A payout returns `round(paid after) − round(paid before)` and `getCostToBePaid() = round(total) − round(paid)`, so all payouts add up to exactly what was settled and paid + owed is always `getTotalCost()` to the cent. O(k log n) for k deliveries settled, O(1) to read what is owed.

Production talk (no code): the payout must be idempotent when the bank call is retried, so record “paid up to t” with an idempotency key before calling the bank; partial-slice settlement (pay the part of a running delivery up to t) is the alternative if the interviewer wants it.

## FU2

Each driver’s deliveries never overlap, so “drivers active at once” is “deliveries active at once”. Clip every delivery to the window `[now − 24h, now)`, then sweep +1 at start, −1 at end, with ends sorted before starts at the same second (half-open: one driver finishing at 10:00 and another starting at 10:00 is 1, not 2). To avoid scanning everything, all deliveries are also kept in a `TreeMap<start, list>` plus the longest delivery seen; only starts in `[now − 24h − longest, now)` can touch the window. O(log n + k log k) for k deliveries in that slice. Trade-off: one very long delivery widens the slice for every later query (worst case a full scan). That is fine when deliveries last a few hours; an interval tree is the answer if lengths are unbounded.

Not stated in the prompt (choices made here; confirm with the interviewer): seconds and half-open intervals, cents with half-up rounding at read time, overlapping deliveries for one driver rejected, whole-delivery payouts, rate frozen at record time.

## Code

`src/deliverycost/{base,fu1,fu2}/DeliveryCost.java`. Tests in `test/deliverycost/`: the \$20/h × 2h example, rounding without drift, overlap checks on both sides, pay at the exact end second, repeat and earlier payouts, late-recorded deliveries, paid + owed = total on random data, window edges, and FU2 against a brute force.
