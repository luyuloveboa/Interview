# Subscription and Usage-Based Billing Calculator

**Company tags:** `Stripe`

Source: Stripe online assessment, the most reported Stripe question on [FastPrep](https://www.fastprep.io/problems/stripe-subscription-and-usage-billing-calculator) (listed under Dec 2026 on the [Stripe page](https://www.fastprep.io/stripe-interview); reports from Sep to Oct 2026 on the problem page). Parts 1-2 come from the reported question; FastPrep marks Parts 3-5 as its own practice parts, because the original later parts are not public. Here base = Parts 1-2, FU1 = Parts 3-4, FU2 = Part 5.

`calculateMonthlyCharges(...) -> String[][]`, rows `[user_id, total_cents]` sorted by user id. Money is in cents, a cycle is days 1..30, and only each user's final total is floored.

| Version | Input | Requirement |
|---------|-------|-------------|
| base | `subscriptions` `user,sub_id,monthly_cost`; `changes` `user,old_id,new_id,new_cost,change_day` | Sum of subscriptions per user. A change ends the old subscription on `change_day - 1` and starts the new one on `change_day`; prorate `cost * days / 30`. Changes arrive out of order and can chain (replace an earlier change's new id) |
| FU1 | + `pricing` `product,upper_bound,unit_price` (`-1` = unlimited), `usage` `user,product,quantity` | Sum quantity per (user, product), then price it marginally by tiers (each unit at its own tier's price; a flat price is one `-1` tier). Users with only usage get a row |
| FU2 | same | `old_id = -` is a pure addition. Same-day changes along one chain are not allowed (independent chains may share a day); new ids are globally fresh; every user that appears gets a row, also with 0 |

## base

The trap is rounding: `floor(1666.67) + floor(1466.67) = 3132`, but the answer floors once: `floor(3133.33) = 3133`. So never divide early. Keep every amount scaled by 30: a subscription contributes `monthly_cost * days_active`, a user's total is the sum, and the output is `scaled / 30`. Everything stays an exact `long`.

Each subscription is a record `{user, cost, start, end}`, start 1 and end 30 at first. A change sets `old.end = change_day - 1` and adds `{user, new_cost, change_day, 30}`. `days_active = max(0, end - start + 1)`, so a change on day 1 leaves the old one at 0 days.

Out of order and chains: a change can name an id that another change creates, so sort the changes by day and apply them in that order. Base does not forbid a chain inside one day (`s1 -> s2 -> s3` all on day 5, so `s2` gets 0 days), so within a day a row whose old id doesn't exist yet waits until the row that creates it has run; input order never changes the answer. Reject an unknown old id, an id replaced twice, a reused id, a day outside 1..30, a wrong field count, empty fields and negative amounts. O(n log n) for the sort.

## FU1

Usage does not touch subscriptions; it just adds `charge * 30` to the user's scaled total. Sum quantities per (user, product) first, because tiers apply to the combined quantity: two rows of 2 units with tiers 3 @ 100, rest @ 50 cost `3*100 + 1*50 = 350`, not `2 * 200`.

Tiers for a product: sort the rows by bound, treat `-1` as infinity, and walk: `units = min(q, bound) - prevBound` at that tier's price until `q` is used up. Marginal, so crossing a bound never reprices the earlier units. Validate: exactly one unlimited tier, distinct finite bounds >= 1, every used product priced. O(t log t) per product for the tiers plus O(tiers) per pair.

## FU2

Three small changes to base's change loop:

- `-` as old id: skip ending anything; the new subscription starts on `change_day`.
- Same-day chain: remember whether a subscription was created by a change; replacing such a subscription on its own start day is an error (in either input order). An initial subscription (start 1) may still be replaced on day 1. `-` is not allowed as a real id, neither in subscriptions nor as a new id.
- A change must come from the same user as the subscription it replaces; the new id may not be `-`.

Globally fresh ids and users with a 0 total come almost free: replaced subscriptions stay in the map with their shortened life, so a retired id is still taken, and every user who ever had a subscription keeps a row.

## Tests

`test/subbilling/`: the examples above, day 1 / day 30 / chained / out-of-order changes, flooring once, amounts past int range (a total past long range throws ArithmeticException), every validation error, tier edge cases, and 400 random cases each for base and FU2 (including day-1 replacements and independent chains on the same day, changes shuffled) checked against a day-by-day simulation that starts from the subscriptions and applies each day's changes.
