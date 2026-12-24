# Monthly Calendar Without Date Libraries

**Company tags:** `Stripe`

Source: Stripe software engineer online assessment, Dec 2026, reported on
[PracHub](https://prachub.com/interview-experiences/stripe-software-engineer-interview-experience-printing-a-monthly-calendar-without-date-libraries).
No date or time library (`calendar`, `datetime`, `java.time`, …) may be used in the solution. The tests use
`java.time` only as an oracle.

| Version | Requirement | Package |
|---|---|---|
| base (Parts 1–2) | `dayOfWeek(year, month, day)` with January 1, 1900 = Monday; leap year = divisible by 4 and not by 100, or divisible by 400 | `monthcalendar/base/DateMath.java` |
| FU1 (Part 3) | Print a Sunday-first month for input `year month` (1900 ≤ year ≤ 9999) in the exact format below | `monthcalendar/fu1/MonthCalendar.java` |
| FU2 (common follow-up, not in the post) | Read the input line `year month` with validation; let the week start on any day (Monday-first is the usual ask) | `monthcalendar/fu2/CalendarPrinter.java` |

Output format (FU1):

- Line 1: `MonthName Year` centered in 27 columns exactly like Python's `str.center(27)`, trailing spaces stripped.
- Line 2: `Sun Mon Tue Wed Thu Fri Sat`.
- Then one line per week: each date right-aligned in a 3-wide cell, cells separated by one space, blank cells
  before day 1, trailing spaces stripped. Only dates of that month.

```
       February 2023
Sun Mon Tue Wed Thu Fri Sat
              1   2   3   4
  5   6   7   8   9  10  11
 12  13  14  15  16  17  18
 19  20  21  22  23  24  25
 26  27  28
```

## base: day of week

### Thought process
1. Count the days from the reference date, then `days % 7` gives the weekday (0 = Monday, because 1900-01-01 was
   a Monday).
2. Days before year `y`: `365 * (y - 1900)` plus the number of leap years in `[1900, y - 1]`. Count leap years in
   `[1, n]` in O(1) with `n/4 - n/100 + n/400`, and take `leapsUpTo(y - 1) - leapsUpTo(1899)`. Looping year by
   year also works for 8,100 years, but the formula is what interviewers like to hear.
3. Add the lengths of the earlier months of this year (February = 29 in a leap year), then `day - 1`.
4. Validate: year 1900..9999, month 1..12, day 1..daysInMonth. 1900 itself is not a leap year (divisible by 100),
   2000 is (divisible by 400) — both are classic traps.

Complexity: O(1) per date (12 months at most).

## FU1: print the month

### Thought process
1. Column of day 1 in a Sunday-first week: `(mondayIndex + 1) % 7`.
2. Emit `firstCol` blank cells (`"   "`), then each day as `%3d`, joining cells with one space; after 7 cells flush
   the line. Strip trailing spaces of every line (this removes the padding after the last day, and nothing else
   because the leading blanks are followed by a number).
3. **Title centering trap**: Python's `str.center` does not always put the odd extra space on the right. CPython
   computes `left = marg / 2 + (marg & width & 1)`; with width 27 (odd) and odd padding the extra space goes
   **left**. `May 2023` (8 chars) gets 10 spaces before it, not 9. Asking "is it exactly Python's center?" is a
   good clarifying question; matching it bit for bit is what the hidden tests check.
4. A month needs 4 to 6 week lines (February 2015 is exactly 4: it starts on Sunday and has 28 days).

## FU2: input line and configurable first day

### Thought process
1. Parse `year month` split on any whitespace; reject a wrong count, non-numbers, empty or null input, and
   out-of-range values with `IllegalArgumentException`.
2. First day of week `f` (0 = Monday … 6 = Sunday): header is the 7 short names starting at `f`, and day 1's
   column is `floorMod(mondayIndex - f, 7)`. Sunday-first (`f = 6`) must give exactly FU1's output.

## Ambiguities to ask about
- Is the title centered exactly like Python's `str.center(27)` (extra space on the left when odd)? Assumed yes.
- Should the output have a trailing newline? This solution returns lines joined by `\n`, no trailing newline.
- What should invalid input do? Assumed: reject with an error rather than print anything.
