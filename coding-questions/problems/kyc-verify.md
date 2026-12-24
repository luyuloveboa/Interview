# KYC Business Verification

**Company tags:** `Stripe`

Source: Stripe phone screen, reported on [PracHub](https://prachub.com/interview-experiences/stripe-software-engineer-interview-experience-three-parts-of-a-kyc-validation-problem) (Sep 2026; [question page](https://prachub.com/coding-questions/verify-business-records-with-field-and-name-rules)) and on [FastPrep](https://www.fastprep.io/problems/stripe-kyc-business-verification), which lists similar reports through Dec 18, 2026.

`validateBusinesses(csv)`: the input is a CSV string, a header line and then one business per line with six fields: `business_name, business_profile_name, full_statement_descriptor, short_statement_descriptor, url, product_description`. No field contains a comma. Return one line per record, in input order, with only the first failed check: `VERIFIED: <name> | OK` or `NOT VERIFIED: <name> | <REASON>`.

| Version | Requirement |
|---------|-------------|
| base | Parts 1-2: every field non-empty after trimming, else `MISSING_FIELD`; the full statement descriptor is 5 to 31 characters after trimming, else `INVALID_DESCRIPTOR_LENGTH` |
| FU1 | Part 3: the full descriptor must not be one of the generic values `online store, ecommerce, retail, shop, general merchandise` (whole value, ignoring case), else `GENERIC_DESCRIPTOR`; the product description must not contain a forbidden word or phrase, else `FORBIDDEN_DESCRIPTION` |
| FU2 | Part 4: business name and profile name must be similar. Upper-cased letter/digit tokens, duplicates removed, drop `THE, INC, LLC, LTD, CORP, COMPANY, CO`; both sets non-empty and shared tokens ≥ half of the smaller set (exactly half passes), else `NAME_MISMATCH` |

## base

Split into lines (`\r?\n`), skip the header, drop trailing blank lines. A blank line in the middle is still a record and fails `MISSING_FIELD` (its name prints as empty). Each line is `split(",", -1)` so trailing empty fields are kept, then trimmed. A row with fewer or more than six columns is malformed and also reports `MISSING_FIELD`. Checks run in a fixed order and stop at the first failure, so the output names one reason. Length is measured after trimming, inner spaces count. O(total characters).

## FU1

Generic descriptors are compared as whole values: trim, collapse repeated spaces, lower-case, then a `HashSet` lookup. So `ACME RETAIL` is fine but `Retail` is not. `shop` is only 4 characters, so it fails the length check first.

Forbidden phrases: the first version most people write is `description.contains(phrase)`, which also flags `Sloane` for `loan`. Here both the description and each phrase are split into lower-cased letter/digit words, and a phrase matches only as a contiguous run of whole words (`cash advance` hits `quick  Cash   Advance`, not `cash for an advance`). O(words × total length of all phrases) per record; with many phrases, index them by first word or build an Aho-Corasick automaton over word tokens. The generic list and the phrases are constructor arguments, so the rules are data, not code; the prompt supplies the forbidden list, and with none given the check never fires.

## FU2

`nameTokens` reuses the FU1 tokenizer, upper-cases, drops the filler set, and keeps a `HashSet` (duplicates counted once). Match when `2 * shared >= min(|A|, |B|)`, which keeps "exactly half" exact with no floating point; an empty set on either side fails (a name that is only `The Company` tells us nothing). `Bright Oak LLC` vs `Bright Pine`: {BRIGHT, OAK} and {BRIGHT, PINE}, 1 shared, 2·1 ≥ 2, passes. Tokens match whole, so `Acme` and `AcmeCorp` do not match. O(name length).

Not stated in the prompt (choices made here; confirm with the interviewer): malformed rows report `MISSING_FIELD`; the PracHub variant skips rows with a blank business name instead of reporting them, measures length on the untrimmed value, and counts repeated name words separately against a nickname field; a community follow-up asks whether the descriptor holds at least half the words of either name, which is the same `namesMatch` applied to the descriptor.

## Code

`src/kycverify/{base,fu1,fu2}/KycVerifier.java`. Tests in `test/kycverify/`: the prompt-style examples, whitespace-only and missing columns, extra columns, length 4/5/31/32, trailing and middle blank lines, CRLF, header only, generic values with case and spaces, whole-word vs substring matches, phrases across spaces, check order, exactly-half name overlap, filler-only names, duplicate tokens, digits, 10,000 rows.
