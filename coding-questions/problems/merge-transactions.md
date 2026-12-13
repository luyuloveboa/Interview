# Merge Duplicate Transactions

**Company tags:** `Ramp`

Source: Ramp coding round, reported Nov 25, 2026

Each record is `[user_id, amount, merchant, timestamp]` (all strings). Records with the same user, amount and merchant whose timestamps chain with gaps of at most 60 seconds are one transaction (A~B and B~C put A, B, C together even if A and C are further apart). Return each group as its earliest record, ordered by timestamp, then user, then merchant, then amount (as a number).

| Version | Requirement |
|---------|-------------|
| base    | Batch: merge a list |
| FU1     | Streaming in time order: emit a group as soon as it can no longer grow, with bounded memory |
| FU2     | Records arrive out of order, at most `maxLateness` seconds behind the newest seen; records later than that are reported separately |

## base

Group by (user, amount, merchant), sort each group's timestamps, and start a new group wherever the gap to the previous timestamp is more than 60. Only sorted neighbours matter, so chaining is free. O(n log n) time, O(n) space. Malformed records fail before any work.

## FU1

Keep only open groups, in a `LinkedHashMap` ordered by each group's newest timestamp. Input time never goes down, so re-inserting a group on every update keeps the map sorted. A group is final once the stream passes newest + 60, so each new record (or `advanceTo(now)`) closes groups from the front of the map. Memory is the groups touched in the last 60 seconds. Each call returns its rows in base order; a global order across calls would need holding results back.

## FU2

Watermark = newest timestamp seen - `maxLateness` (clamped against overflow). Records wait in a min-heap and are released to the FU1 merger in timestamp order once they are at or behind the watermark; `advanceTo(watermark)` closes groups that the watermark alone makes final. A record already behind the watermark goes to a late list for a reconciliation pass instead of being merged wrong. `accept` after `flush` fails.

Trade-off: a bigger `maxLateness` tolerates more disorder but delays output by about `maxLateness` + 60 seconds and holds more records in memory.

## Code

Each version is complete on its own (later versions carry copies of the earlier classes they build on, which the tests also use as oracles): `src/mergetransactions/base/TransactionMerger.java`, `src/mergetransactions/fu1/StreamingMerger.java`, `src/mergetransactions/fu2/LateTolerantMerger.java`. Tests in `test/mergetransactions/`: examples and the 60-second boundary, randomized runs against a union-find oracle, exact emit timing, a memory bound, an independent late-record oracle, caller list reuse, and overflow edge cases.
