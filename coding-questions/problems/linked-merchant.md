# Linked Merchant Matching (Any Field, Weighted Threshold, Two Hops)

**Company tags:** `Stripe`

Source: Stripe software engineer technical screen, Nov 2026, reported on [PracHub](https://prachub.com/interview-experiences/stripe-software-engineer-interview-experience-linked-merchant-matching-in-three-parts) and listed on 1point3acres (Linked Merchant – Any Field Match / Weighted Score Threshold / 2-Hop Match). A related Stripe variant uses free-form attributes and transitive links ([PracHub](https://prachub.com/coding-questions/find-transitively-related-merchants-from-weighted-shared-attributes)).

```
m1  Acme     a@acme.com        555-0100
m2  Acme     billing@acme.com  555-0199
m3  Beta Co  a@acme.com        555-0123
m4  Gamma    g@gamma.com       555-0199
m5  Delta    d@delta.com       555-0500
scores 20/30/50
linked(m1)                     -> [m2, m3]
threshold 20                   -> [m3]        (m2 scores exactly 20, not > 20)
threshold 0, 2 hops            -> [m2, m3, m4] (m4 shares a phone with m2)
```

| Version | Requirement |
|---------|-------------|
| base | Part 1: merchants that share at least one of companyName / email / phone with the source |
| FU1 | Part 2: each field has a score; a pair matches only when the sum over equal fields is strictly greater than the threshold |
| FU2 | Part 3: 2-hop matching (also merchants that match a hop-1 merchant); generalized to any attributes with weights and to transitive links (whole cluster) |

## base

One pass builds an index `field -> value -> ids`. The query looks up the source's three values and unions the three buckets, so it only touches merchants that share something with the source instead of comparing it to all n. Exact, case-sensitive comparison; empty or null values never match (otherwise every merchant with a blank phone would link). The source is removed; output is sorted by `String.compareTo` (`m10` before `m2`). O(n + k log k) per call, k = merchants that share a value.

## FU1

Same index. Walk the source's buckets and add that field's score to a running total per candidate; keep totals `> threshold`. A merchant that shares nothing scores 0 and can never beat a threshold ≥ 0, so skipping it is exact; that is why a negative threshold or score is rejected. Totals are `long` so three scores near `Integer.MAX_VALUE` don't wrap.

## FU2

`MerchantLinks` builds the index once (attribute name → value → ids, weight-0 attributes left out) and answers `linked(source, maxHops)` with a BFS: 1 hop = Part 2, 2 hops = Part 3 ("run the loop twice", with a seen set so no one is expanded twice or listed twice), `ALL` = transitive. Each step scores a merchant's direct links through the index exactly as in FU1. The source is never in the result, even when a hop-1 merchant links back to it.

- **Hot values:** if 20,000 merchants share one company name, walking that bucket once per member is O(n²) (about 30 s). A bucket whose weight alone beats the threshold links all its members, so after it is walked once they are all found; each such bucket is walked at most once per query. Weak buckets (weight ≤ threshold) still need per-pair scores.
- **Why not union-find:** with weights a link depends on everything the pair shares, so links must be scored per pair; union-find on single values is only right when one shared value always suffices, and it can't do a hop limit.

## Ambiguities to ask about

- `>` or `>=` the threshold (the prompt says "over": strictly greater).
- Normalization (lower-casing emails, digits-only phones) changes who matches; this solution compares exactly, as the prompt's version does.
- Should the source appear when reached through a cycle? No.
