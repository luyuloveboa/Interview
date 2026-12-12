package tokenizer.base;

import java.util.*;
import tokenizer.Trie;

/** Greedy longest-match tokenizer: at each position take the longest vocabulary token that matches. */
public class Tokenizer {
    private final Trie trie;

    public Tokenizer(List<String> vocab) {
        trie = new Trie(vocab);
    }

    /** Throws IllegalArgumentException when no token matches at some position. */
    public List<String> tokenize(String text) {
        List<String> out = new ArrayList<>();
        int i = 0;
        while (i < text.length()) {
            List<int[]> m = trie.matchesAt(text, i);
            if (m.isEmpty()) throw new IllegalArgumentException("no token matches at " + i);
            int len = m.get(m.size() - 1)[0];                      // longest match
            out.add(text.substring(i, i + len));
            i += len;
        }
        return out;
    }
}
