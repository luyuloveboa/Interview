# Split Tender Payment Processing

**Company tags:** `Stripe`

Source: Stripe online assessment, four parts, listed on 1point3acres (Stripe problem list, updated Dec 13, 2026) and [PracHub](https://prachub.com/interview-questions/process-split-tender-payments-expirations-surcharges-and-refunds).

Process chronological comma-separated events and return one string per event. A charge spends the customer's gift-card money first and puts the rest on the credit card. Amounts are non-negative integer cents.

```
timestamp,ADD_GIFTCARD,customer_id,card_id,amount,valid_before   -> ""
timestamp,CHARGE,charge_id,customer_id,amount,zip_code           -> "credit[,card:used...]"
timestamp,REFUND,charge_id,refund_amount                         -> "cc_refund,gc_refund"   (FU2)
```

```
1,ADD_GIFTCARD,cust1,gc1,5000,
2,ADD_GIFTCARD,cust2,gc2,2000,
3,CHARGE,chg1,cust2,3000,94105
4,CHARGE,chg2,cust1,3000,94105
-> ["", "", "1000,gc2:2000", "0,gc1:3000"]
```

| Version | Requirement |
|---------|-------------|
| base | Part 1: at most one active gift card per customer; list only cards actually debited |
| FU1 | Part 2: several cards and expiry. Usable only while T \< valid_before; spend expiring cards by (valid_before, id), then non-expiring by id; output cards sorted by id |
| FU2 | Parts 3 and 4: ZIP-range surcharge (`start-end:rate`, inclusive) on the credit remainder only; refunds go to credit first (up to the stored credit charge, surcharge included), the rest becomes a new non-expiring card `REFUND_<charge_id>` |

## base

One `Card` per customer in a map. A charge uses `min(balance, amount)` and prints the rest as credit. A second card while the first still has money breaks the "one active card" rule, so it is rejected; once the old card is empty it is replaced. Duplicate charge or card ids, negative amounts and timestamps that go back are rejected. O(1) per event.

## FU1

Each customer's cards sit in a `TreeSet` ordered by (valid_before, card id), with "never expires" as `Long.MAX_VALUE`. Expired cards are always at the front, so a charge first pops them, then walks the set and removes each card it drains. The debited cards go into a `TreeMap` so the output is in card-id order (string order: `gc10` before `gc2`). A charge touching d cards costs O((d + 1) log n), and each card is removed at most once. This is the "heap" follow-up: a plain list would re-sort on every charge.

Why output order differs from spending order: spending order is the business rule (use money that expires first), output order is a stable format that doesn't leak the rule.

## FU2

Surcharge ranges go in a `TreeMap<startZip, endZip>`; lookup is `floorEntry` plus an end check, and overlapping ranges are rejected on load. The surcharge is `BigDecimal(credit) * rate`; the prompt says it is always whole cents, so anything else is rejected instead of rounded. Each charge stores (customer, credit charged with surcharge, total paid). A refund gives back `min(refund, credit)` to the card and the rest as a new gift card that joins the customer's set like any other card. The surcharge is stored, not recomputed, because rates can change between charge and refund and the customer must get back exactly what was charged. Refunds of unknown charges, a second refund, a refund above the total paid, or a `REFUND_<id>` that clashes with an existing card id are rejected.

Not stated in the prompt (choices made here; confirm with the interviewer): base ignores `valid_before`; in FU1/FU2 a card added already expired or with 0 balance is ignored; equal timestamps keep input order; card ids sort as strings.

## Code

`src/splittender/{base,fu1,fu2}/SplitTender.java`. Tests in `test/splittender/`: the prompt's examples, expiry exactly at `valid_before`, same-expiry and non-expiring tie-breaks, refunds of credit-only and gift-only charges, refund card used by a later charge, bad input, plus randomized comparison against a plain re-sorting implementation (`Brute.java`) for FU1 and FU2.
