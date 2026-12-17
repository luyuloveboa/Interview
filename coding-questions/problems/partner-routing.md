# Payment Partner Routing (Round-Robin and Percentage-Based)

**Company tags:** `Stripe`

Source: Stripe online assessment, listed on 1point3acres (Stripe problem list, updated Dec 13, 2026) and [PracHub](https://prachub.com/interview-questions/payment-partner-routing-round-robin-and-percentage-splits-with-bank-availability) (Nov 2026).

Pick a partner bank for each payment. Partners are configured by country, then currency; a separate availability list (which can change while running) says which banks are up. A bank missing from the list is available; an unavailable bank gets no payments.

```
US:  USD: chase, bank_of_america    EUR: wells, bank_of_america
UK:  USD: symphony, tello           EUR: bank2, bank9
availability:  Chase: no   bank_of_america: yes
route("US", "USD") -> "bank_of_america"
```

| Version | Requirement |
|---------|-------------|
| base | Part 1: `route(country, currency)` round-robin so banks are equally loaded, skipping unavailable banks; `setAvailability(bank, up)` |
| FU1 | Part 2: percentage splits per pool, e.g. US/USD 70% chase, 30% bank_of_america. Pools with no split keep Part 1 behavior |
| FU2 | Follow-ups: retry a declined payment on the other banks of the pool; keep it correct with concurrent callers |

## base

Pools are keyed `"US|USD"` (codes upper-cased, bank names lower-cased, because the prompt writes `Chase` in one list and `chase` in the other). Each pool keeps its own index. `route` walks at most n banks from the index, returns the first available one and moves the index just past it. A skipped bank rejoins the rotation in its normal order once it returns, with no burst of catch-up payments. Every bank down → `IllegalStateException`; unknown pool → `IllegalArgumentException`; a failed call leaves the index alone. O(n) worst case per call, O(1) when the next bank is up.

Load is per pool, not per bank: `bank_of_america` serves US/USD and US/EUR, and each pool is balanced on its own (a global per-bank balance would let one pool's traffic starve another's).

## FU1

Smooth weighted round-robin (the nginx algorithm). Each pool keeps a score per bank. On each call every available bank adds its weight to its score, the highest score wins (ties go to config order), and the winner subtracts the total weight of the available banks. While availability is stable, every run of 10 payments with 70/30 has exactly 7 chase and 3 bank_of_america, and chase never gets more than 3 in a row; a window that spans an availability change can be off by about one pick. Random choice would only hit 70/30 on average; a counter-based "fill chase to 70 then switch" is exact but bursty.

- **No split:** weight 1 each, which gives Part 1's order while availability is stable, so one code path covers both. After a bank goes down or comes back the order can differ from Part 1's pointer walk, but the load stays balanced.
- **Unavailable bank:** sits out; its share goes to the others in proportion to their weights (50/30/20 with the 50 down → 60/40).
- **Bank comes back:** when a bank's availability actually changes, only that bank's score goes back to 0, in every pool that holds it. A returning bank does not catch up on what it missed (that would flood a bank that just recovered), and the other banks keep their place. Resetting the whole pool instead would hand the next pick to the first bank every time, so a flapping bank could starve the middle ones.
- **Validation:** the split's banks must equal the pool's banks, every percent \> 0, total 100, and a split for a pool that doesn't exist is rejected.

O(n) per call.

## FU2

`routeWithRetry(country, currency, charge)` takes the first pick from `route` (that pick counts toward the split), then on a decline tries the other banks of the pool, each at most once, by weight high to low; ties go in config order starting just after the first pick, so the retry load spreads out instead of always landing on the first bank. Retries don't count toward the split: they are a fallback, not new traffic. Availability is checked again before each retry, because a bank can go down meanwhile. The result lists the bank that approved (or null) and every bank tried. If the charge call throws, the exception goes up to the caller instead of counting as a decline: the outcome is unknown, and retrying elsewhere could charge the customer twice.

State-changing methods are `synchronized`; the charge callback (a network call) runs outside the lock, so one slow bank does not block routing for everyone.

Talking points from the prompt's follow-ups: across several router servers, keep the score state per pool in one place (Redis with a Lua script), or let each server run its own exact cycle, which keeps the global split within a few payments of the target. For a bank that is "available" but failing a lot, a health check marks it down (`setAvailability(bank, false)`) after too many recent declines and brings it back after a cool-down.

Not stated in the prompt (choices made here; confirm with the interviewer): case-insensitive names, per-pool balance, load by count not amount, a changed bank's score reset to 0, retry order.

## Code

`src/partnerrouting/{base,fu1,fu2}/PartnerRouter.java`. Tests in `test/partnerrouting/`: the prompt's config and availability, separate pool pointers, a bank going down and coming back, 70/30 exact in every run of 10, randomized splits exact over 300 calls, share moving to the remaining banks, no catch-up, retry order and skipping banks that go down, a flapping bank not starving the others, a 70/30 run with a blip, 1,000 concurrent routes keeping the exact split, concurrent retries while another thread toggles availability, bad config.
