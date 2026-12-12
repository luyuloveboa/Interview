package tokenizer;

import java.util.*;

/** Character trie over the vocabulary. Each token's id is its index in the vocabulary list. */
public class Trie {
    static final class Node {
        final Map<Character, Node> next = new HashMap<>();
        int id = -1;                                               // -1 = no token ends here
    }

    private final Node root = new Node();

    public Trie(List<String> vocab) {
        for (int id = 0; id < vocab.size(); id++) {
            String t = vocab.get(id);
            if (t.isEmpty()) throw new IllegalArgumentException("empty token");
            Node n = root;
            for (char c : t.toCharArray()) n = n.next.computeIfAbsent(c, x -> new Node());
            if (n.id == -1) n.id = id;                             // a duplicate keeps its first id
        }
    }

    /**
     * Walks the text from {@code start} and returns {length, id} of every token that matches
     * there, shortest first. Cost O(L), L = longest token.
     */
    public List<int[]> matchesAt(String text, int start) {
        List<int[]> out = new ArrayList<>();
        Node n = root;
        for (int i = start; i < text.length(); i++) {
            n = n.next.get(text.charAt(i));
            if (n == null) break;
            if (n.id != -1) out.add(new int[]{i - start + 1, n.id});
        }
        return out;
    }
}
