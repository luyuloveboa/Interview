# Merchant Payout Reserve Calculator

**Company tags:** `Stripe`

Source: Stripe technical screen (45 min), reported Nov 2026 on [PracHub](https://prachub.com/interview-experiences/stripe-software-engineer-interview-experience-merchant-payout-reserve-calculator-in-a-45-minute-coding-round) ([question page](https://prachub.com/interview-questions/compute-a-merchants-payout-reserve-with-capped-rates-and-per-source-policies)); also in the 1point3acres Stripe list (updated Dec 13, 2026).

A payments platform holds back part of what a merchant processes as a reserve. Inputs are built in code (no JSON parsing); write your own tests.

| Version | Requirement |
|---------|-------------|
| base | Part 1: `calculatePayoutReserve(merchant, policy)`. Merchant has `currentProcessingVolume` and `timestamp`; policy has `reserveRatePercent` (5.0 = 5%) and `maxReserve`. Reserve = rate × volume, then capped. 5%, cap \$1,500: \$15,000 → \$750; \$35,000 → \$1,500 |
| FU1 | Part 2: volume is a map source → amount, policy is a map source → (rate, cap). Cap each source on its own, then add. Unnamed sources use `default`. Prompt table: subscriptions 3%/\$750, advertising 6%/\$1,200, charity 0%/\$0, default 5%/\$1,000; \$10,000 subscriptions + \$2,000 charity → \$300 |
| FU2 | Interviewer follow-ups: policy sets have effective dates and the merchant's timestamp picks the one in force; an optional cap on the merchant's total, applied after the per-source caps; return a per-source breakdown |

## base

Money is integer cents (`long`), the rate is a `BigDecimal` built from a string, so `5.0%` of `$15,000` is exactly `75000` cents with no `double` drift. Rate first, then `min(raw, maxReserve)`. Fractions of a cent round half-up. Zero or negative volume (refunds bigger than sales) holds back nothing. A rate outside \[0, 100\] or a negative cap is rejected when the policy is built. O(1).

## FU1

One loop over the merchant's sources: look up the source's policy, else `default`, else reject (no silent zero). Each source is capped before summing, so the default cap of \$1,000 applies to `sales` and to `tips` separately. A negative source returns 0 and does not offset another source: a refund in one line of business doesn't release money held for another. The result carries a sorted, read-only per-source breakdown so support can explain the number. The policy map is copied once, so a null policy value is rejected instead of silently using `default`. The per-source function is the same one Part 1 uses. O(s) for s sources.

## FU2

Policy sets live in a `TreeMap<effectiveFrom, PolicySet>`; `floorEntry(timestamp)` picks the set in force (a set takes effect exactly at its timestamp). No set in force yet is an error. The total cap is applied after per-source caps: `min(sum of capped sources, totalCap)`. Each cap only lowers the number, so the result `min(Σ min(rᵢ, cᵢ), T)` is never more than a total cap alone, `min(Σ rᵢ, T)`. Order would only matter if the total cap were split back across the sources, which this code doesn't do. The breakdown stays per source before the total cap, and the result says which policy set was used. Lookup O(log p), then O(s).

Not stated in the prompt (choices made here; confirm with the interviewer): half-up rounding, negative volume → 0, the timestamp is ignored in base and FU1, the total cap is per policy set.

## Code

`src/payoutreserve/{base,fu1,fu2}/PayoutReserve.java`. Tests in `test/payoutreserve/`: the prompt's examples, at / below / above the cap, zero and negative volume, half-cent rounding, huge volume, default fallback and missing default, each source capped separately, effective-date boundaries, total cap order, bad input.
