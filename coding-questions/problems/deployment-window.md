# Deployment Window Scheduler

**Company tags:** `Stripe`

Source: Stripe online assessment, two parts, listed on 1point3acres (Stripe problem list, updated Dec 13, 2026) and [PracHub](https://prachub.com/interview-questions/deployment-window-scheduler-allowed-minus-freeze-windows-time-zones-filters). FU2 is built from the prompt's own follow-up questions.

A week is 10080 minutes (`minute_of_week` 0 to 10079). Records give allowed windows and freeze windows; return when the service may be deployed as `[start, end]` windows.

Conventions used here (the prompt asks you to pick them): both ends inclusive, length `end - start + 1`; `start > end` runs past the week end and continues from 0; overlapping or touching windows are merged; output sorted.

```
0,100,allowed
40,59,freeze
-> [[0, 39], [60, 100]]
```

| Version | Requirement |
|---------|-------------|
| base | Part 1: `start,end,type` records; allowed minus freeze; an optional header line (no numeric field) and blank lines are skipped |
| FU1 | Part 2: first data line (after an optional header) `utc_now,lead_time,min_continuous_minutes,k`; records add `timezone_offset` in minutes (`utc = local - offset`); keep windows starting at or after `utc_now + lead_time`, at least the minimum length, at most k |
| FU2 | Follow-ups: freezes added and removed while running; many queries "earliest window starting at or after t with at least m minutes" |

## base

Split wrapped windows in two, sort and merge each list, then subtract with two pointers: for each allowed window, skip freezes that end before it, cut out every freeze that starts inside it, keep the leftovers. One freeze can cut several allowed windows, so the freeze pointer is not advanced past a freeze that still reaches the next window. O(n log n).

## FU1

Convert each record to UTC with `floorMod(local - offset, 10080)`; a window that crosses the week end after conversion simply wraps. Compute the deployable pieces as in base, then join the piece ending at 10079 with the one starting at 0, because the week repeats and that is one continuous window. Length and the minimum check use the joined window.

The week repeats, so "starts at or after earliest" means "next start within the coming week": windows are ordered by `floorMod(start - earliest, 10080)` and the first k long-enough ones are returned. A window already open at `earliest` (started before it) is dropped: its start is in the past. Trimming it to start at `earliest` is the other reasonable reading; say which you pick. If every minute is allowed the answer is `[0, 10079]`.

The simplest reading, and the one to offer first, is linear: no cycle, keep windows with `start >= utc_now + lead_time` inside this week. The cyclic reading is used here because the schedule repeats every week, so a window near the week end that continues past 0 is one deployable window, and `utc_now + lead_time` can run past minute 10079.

## FU2

`DeploymentScheduler` uses the same window rules, except that a query answers "next start within one week", so a window open at t is returned as next week's occurrence if nothing else fits. It keeps the allowed windows and a map of freeze id to window. `addFreeze` and `removeFreeze` only mark the schedule stale. The next query rebuilds the window list (O(n log n)) and a max segment tree over window lengths. `earliest(t, m)` binary-searches the first window starting at or after t, descends the tree for the first one with length at least m, and if none is found searches again from index 0 (next week). O(log w) per query.

Trade-off: rebuilding on change is simple and fine when changes are rare next to queries. If freezes change constantly, keep the windows in a `TreeMap` and patch only the windows a freeze touches; a freeze removal then needs the overlapping freezes, so an interval tree of freezes. With the fixed 10080-minute domain, a per-minute count array is also O(10080) per query and much simpler, which is a fair first answer.

Daylight saving: one offset per record can't express a change mid-week; split the record at the change time with two offsets.

## Code

Each version is a standalone file, so the interval helpers (`addPieces`, `merge`, `subtract`) are repeated on purpose.

`src/deploywindow/base/DeploymentWindows.java`, `src/deploywindow/fu1/DeploymentWindows.java`, `src/deploywindow/fu2/DeploymentScheduler.java`. Tests in `test/deploywindow/`: split, partial overlap, containment, one freeze over several windows, touching ends, wrap at the week end, header lines, time-zone shifts both ways, join across the week end, lead time past a week, k = 0, add and remove freezes, plus randomized comparison against a minute-by-minute painting (`Brute.java`) for every version.
