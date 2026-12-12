# Longest-Match Tokenizer

**Company tags:** `Anthropic`

> The statement is reconstructed from candidate reports. Ask whether unknown characters should fail, become
> an UNK token, or fall back to bytes, and whether "best" means greedy or fewest tokens.

Given a vocabulary (token id = index in the list), split a string into vocabulary tokens.

| Version | Requirement |
|---|---|
| base | Greedy: at each position take the longest token that matches; fail if none matches |
| FU1 | A character no token covers becomes `<unk>`; `encode` to ids and `decode` back |
| FU2 | Fewest tokens instead of greedy (fewest UNKs first, then fewest tokens) |

## base: greedy longest match

### Thought process
1. Build a character trie of the vocabulary; each node that ends a token stores its id.
2. At position `i`, walk the trie along the text; remember the last node that ended a token. That is the
   longest match, found in O(L) (L = longest token) instead of trying every length with `substring`.
3. Emit it and continue after it. No match -> error.

### Complexity
O(n * L) time; the trie takes O(total vocabulary length).

## FU1: UNK, encode and decode

### Thought process
No match at `i` -> emit UNK for one character and move on, so tokenizing never fails. `encode` returns ids
(UNK = -1); `decode` concatenates the tokens and rejects UNK, because the original character is lost (real
tokenizers avoid this with byte fallback: 256 single-byte tokens so every input is covered).

## FU2: fewest tokens

### Thought process
1. Greedy is not optimal: vocab `{ab, a, bc}`, text `abc` -> greedy `ab` + `<unk>`, but `a` + `bc` covers
   everything.
2. DP from the right: `cost[i]` = best (UNKs, tokens) for `text[i..]`; `cost[n] = (0, 0)`. At `i`, try one UNK
   character and every trie match at `i`; keep the smallest pair. Store the chosen length to rebuild the
   answer from the left.
3. Ties keep the longest first token (the matches come shortest first, so `<=` keeps the last), which gives
   the same answer as greedy whenever greedy is optimal.

### Complexity
O(n * L) time, O(n) space.
