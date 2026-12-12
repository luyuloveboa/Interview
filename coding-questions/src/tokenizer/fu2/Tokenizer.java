package tokenizer.fu2;

import java.util.*;
import tokenizer.Trie;

/**
 * Fewest tokens instead of greedy. Greedy can be worse or even get stuck: with vocab {ab, a, bc},
 * "abc" greedily takes "ab" and then "c" is UNK (2 tokens, one unknown), while "a" + "bc" covers it.
 *
 * DP from the right over the suffix text[i..]. The cost is compared as (number of UNKs, number of
 * tokens): first cover as much text as possible, then use as few tokens as possible. An uncovered
 * character costs one UNK, so every suffix has a cost. Ties keep the longest first token.
 */
public class Tokenizer {
    public static final int UNK = -1;
    private final Trie trie;
    private final List<String> vocab;

    public Tokenizer(List<String> vocab) {
        this.vocab = List.copyOf(vocab);
        trie = new Trie(vocab);
    }

    public List<String> tokenize(String text) {
        List<String> out = new ArrayList<>();
        for (int id : encode(text)) out.add(id == UNK ? "<unk>" : vocab.get(id));
        return out;
    }

    /** [FU2 CHANGED] O(n * L) time, O(n) space. */
    public List<Integer> encode(String text) {
        int n = text.length();
        int[] unk = new int[n + 1], count = new int[n + 1];       // cost of text[i..]; index n = empty suffix
        int[] len = new int[n], id = new int[n];                   // the chosen first token at i
        for (int i = n - 1; i >= 0; i--) {
            int cc = Character.charCount(text.codePointAt(i));     // an emoji (surrogate pair) is one UNK
            unk[i] = 1 + unk[i + cc];                              // fallback: one UNK character
            count[i] = 1 + count[i + cc];
            len[i] = cc;
            id[i] = UNK;
            for (int[] m : trie.matchesAt(text, i)) {              // shortest first, so <= keeps the longest tie
                int u = unk[i + m[0]], c = 1 + count[i + m[0]];
                if (u < unk[i] || (u == unk[i] && c <= count[i])) {
                    unk[i] = u;
                    count[i] = c;
                    len[i] = m[0];
                    id[i] = m[1];
                }
            }
        }
        List<Integer> out = new ArrayList<>();
        for (int i = 0; i < n; i += len[i]) out.add(id[i]);
        return out;
    }

    public String decode(List<Integer> ids) {
        StringBuilder sb = new StringBuilder();
        for (int x : ids) {
            if (x < 0 || x >= vocab.size()) throw new IllegalArgumentException("cannot decode id " + x);
            sb.append(vocab.get(x));
        }
        return sb.toString();
    }
}
