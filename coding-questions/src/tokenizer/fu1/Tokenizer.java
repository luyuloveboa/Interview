package tokenizer.fu1;

import java.util.*;
import tokenizer.Trie;

/**
 * Greedy longest match that never fails: a character no token covers becomes UNK.
 * Also encodes to ids and decodes back.
 */
public class Tokenizer {
    public static final int UNK = -1;                              // [FU1 NEW]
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

    /** [FU1 NEW] Token ids; each uncovered character (code point) becomes one UNK. */
    public List<Integer> encode(String text) {
        List<Integer> out = new ArrayList<>();
        int i = 0;
        while (i < text.length()) {
            List<int[]> m = trie.matchesAt(text, i);
            if (m.isEmpty()) {                                     // [FU1 CHANGED] skip one char instead of failing
                out.add(UNK);
                i += Character.charCount(text.codePointAt(i));     // an emoji (surrogate pair) is one UNK
                continue;
            }
            int[] longest = m.get(m.size() - 1);
            out.add(longest[1]);
            i += longest[0];
        }
        return out;
    }

    /** [FU1 NEW] Joins the tokens; UNK cannot be decoded (the character is lost), so it throws. */
    public String decode(List<Integer> ids) {
        StringBuilder sb = new StringBuilder();
        for (int id : ids) {
            if (id < 0 || id >= vocab.size()) throw new IllegalArgumentException("cannot decode id " + id);
            sb.append(vocab.get(id));
        }
        return sb.toString();
    }
}
